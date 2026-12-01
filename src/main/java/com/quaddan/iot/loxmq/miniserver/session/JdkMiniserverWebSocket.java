/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import com.quaddan.iot.loxmq.miniserver.connection.MiniserverHttpClientFactory;
import com.quaddan.iot.loxmq.miniserver.message.MessageGate;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.util.AppThreads;
import com.quaddan.iot.loxmq.util.logging.LogText;
import io.quarkus.arc.DefaultBean;
import io.quarkus.runtime.Shutdown;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Production {@link MiniserverWebSocket} implementation on top of the JDK's
 * {@link java.net.http.WebSocket}. Built-in since JDK 11, zero extra deps,
 * works for both {@code ws://} and {@code wss://}, native-image friendly.
 *
 * <h3>Why @{@link DefaultBean}</h3>
 * Marks this as the fallback CDI bean for {@link MiniserverWebSocket}.
 * Tests can declare a {@code @Mock @ApplicationScoped} alternative that
 * Quarkus selects instead, without having to qualify every {@code @Inject}.
 *
 * <h3>Multi-fragment text reassembly</h3>
 * The JDK WebSocket delivers text in possibly-multiple {@code onText} calls
 * (when {@code last == false}). Loxone single text frames are small but
 * a malformed JSON spanning fragments would otherwise be silently parsed
 * as garbage. We accumulate in a per-session {@link StringBuilder} and
 * forward the joined string only when {@code last == true}.
 *
 * <h3>Multi-fragment binary reassembly</h3>
 * Same problem on the binary path. Observed against a Gen2 Miniserver
 * firmware 17.0.3.31: a 5840-byte VALUE-STATES event-table arrived as
 * four {@code onBinary} calls of ~1460 bytes each (TCP segment size, MTU
 * 1500 minus headers), with {@code last=true} only on the last fragment.
 * Without reassembly the decoder saw each fragment as a standalone frame
 * and produced cascading "size not divisible by 24" warnings + garbage
 * text-state lengths (`577072481`, `1734439521`, …) from random bytes
 * being read as uint32. We accumulate in a per-session
 * {@link ByteArrayOutputStream} and forward the joined payload only when
 * {@code last == true}.
 *
 * <h3>What is put together is bounded</h3>
 * A message made of pieces is held in memory until its last piece. Two
 * limits keep that from growing without end:
 * <ul>
 *   <li>the ceiling of {@code loxone.miniserver.connection.ws.max-message-bytes},
 *       always;</li>
 *   <li>with {@code loxone.miniserver.header-check=enforce}, the length the
 *       header just before it announced — the Miniserver says how large each
 *       message is going to be before it sends it. (With {@code observe} a
 *       message of another size must still reach the session, so only the
 *       ceiling applies.)</li>
 * </ul>
 * A message that goes past its limit is dropped while it is being received:
 * what was kept of it is freed, the rest is swallowed, and the listener is
 * told through {@code onMessageDropped}. A header frame is never held against
 * the limit of the message before it: it is what announces the next one.
 *
 * <h3>One connection at a time, and it knows its owner</h3>
 * {@link #current} is the adapter of the connection being opened or
 * currently open. A WebSocket that finishes opening after its connect was
 * abandoned (timed out, closed by the operator meanwhile, replaced by a newer
 * connect) is aborted on arrival and its listener is never called — it can
 * neither leak nor take the place of the live connection. The
 * {@code (Listener owner, …)} variants refuse to act when the transport has
 * been handed to another listener.
 *
 * <h3>The line is watched</h3>
 * A Miniserver that vanishes — power cut, cable pulled, frozen — sends
 * neither a Close frame nor an error: what is written to the connection is
 * still accepted by the system, for many minutes, and nothing comes back.
 * (The JDK client gives no access to the options of its socket, so the
 * system cannot be asked to watch the connection itself.) Once the session
 * asked for it ({@link #watchSilence}), the transport therefore notes every
 * arrival — data, Pong — and a {@link LineWatch} decides: after
 * {@code loxone.miniserver.connection.ws.ping-after-silence} without
 * receiving anything a WebSocket Ping is sent, which a Miniserver answers at
 * once (measured on a Gen2, firmware 17.3.11.12: 170 Pings, 170 Pongs, 2 ms);
 * after {@code …ws.lost-after-silence} the connection is lost. The listener is
 * then told like for any other end of a connection — {@code onClose} with
 * code 1006, the code the WebSocket standard keeps for a connection that
 * ended without a Close frame (the JDK client reports the same code when a
 * connection is ended under it without one) — and the socket is dropped. The
 * watch ends with its connection, whoever ends it: the session (close,
 * abort), a new connect, or the Miniserver (closure, transport error). The Ping is a
 * control frame of the WebSocket protocol: it has nothing to do with the
 * Loxone {@code keepalive} command, whose only purpose is to tell the
 * Miniserver that this client is still there.
 */
@ApplicationScoped
@DefaultBean
public class JdkMiniserverWebSocket implements MiniserverWebSocket
{
    private static final Logger LOG = Logger.getLogger( JdkMiniserverWebSocket.class );

    @Inject
    LoxoneConfig config;

    @Inject
    MiniserverHttpClientFactory clientFactory;

    private          HttpClient httpClient;
    // Package-private (not private) so JdkMiniserverWebSocketTest can install a
    // fake socket and assert the reconnect / close abort behaviour (issue #31).
    volatile WebSocket socket;

    /** Adapter of the connection being opened or currently open; {@code null}
     *  when there is none. Guarded by {@code this}. */
    private JdkAdapter current;

    /** {@code loxone.miniserver.connection.ws.max-message-bytes}: the largest
     *  message put together in memory. Read once in {@link #init()}. */
    private volatile int maxMessageBytes = 16 * 1024 * 1024;

    /** {@code loxone.miniserver.header-check=enforce}: a message is not
     *  allowed to grow past the length its header announced either. */
    private volatile boolean boundByHeader = true;

    // ---- the watch on the line (see LineWatch) ----
    /** {@code …ws.ping-after-silence}, in nanoseconds. */
    private volatile long pingAfterSilence = Duration.ofSeconds( 3 ).toNanos();
    /** {@code …ws.lost-after-silence}, in nanoseconds; zero or less: no watch. */
    private volatile long lostAfterSilence = Duration.ofSeconds( 10 ).toNanos();
    /** Runs the watch; created when it is first needed. Guarded by {@code this}. */
    private ScheduledExecutorService lineWatchExecutor;
    /** The watch of the current connection; {@code null} when the line is
     *  not watched. Guarded by {@code this}. */
    private ScheduledFuture< ? >     lineWatchTask;

    /** How long the answer of the Miniserver to a closing message is waited
     *  for before the connection is dropped, in nanoseconds (see
     *  {@link #close(String)}). A Miniserver that is there answers in
     *  milliseconds. */
    private volatile long closeAnswerWait = Duration.ofSeconds( 1 ).toNanos();

    /** For the tests: they do not wait a second for an answer nobody sends. */
    void closeAnswerWait( Duration wait )
    {
        closeAnswerWait = wait.toNanos();
    }

    @PostConstruct
    void init()
    {
        // The JDK WS reuses an HttpClient. We use a dedicated instance (not
        // MiniserverHttpClient's) because we want a different connect timeout
        // — the WS connect spans both the TCP handshake AND the HTTP Upgrade
        // roundtrip; give it more headroom than the 3-second HTTP timeout.
        // Route through MiniserverHttpClientFactory so the TLS posture
        // (skip-hostname-verification opt-in) applies to the WSS upgrade
        // the same way it applies to the REST bootstrap calls.
        httpClient = clientFactory.newHttpClient( Duration.ofSeconds( 10 ) );

        maxMessageBytes = config.miniserver().connection().ws().maxMessageBytes();
        boundByHeader   = config.miniserver().headerCheck() == LoxoneConfig.Miniserver.HeaderCheck.ENFORCE;
        silenceLimits( config.miniserver().connection().ws().pingAfterSilence(),
                       config.miniserver().connection().ws().lostAfterSilence() );
    }

    /** The limits of what is put together — for the tests: the settings are
     *  read once, at start-up. */
    void messageLimits( int maxMessageBytes, boolean boundByHeader )
    {
        this.maxMessageBytes = maxMessageBytes;
        this.boundByHeader   = boundByHeader;
    }

    /**
     * After how much silence a Ping is sent, and after how much the
     * connection is lost — read once, at start-up (and set by the tests).
     * {@code lostAfter} zero or negative: the line is not watched. A
     * {@code pingAfter} that leaves no Ping the time to be answered is
     * replaced by a third of {@code lostAfter}.
     */
    void silenceLimits( Duration pingAfter, Duration lostAfter )
    {
        long lost = lostAfter == null ? 0 : lostAfter.toNanos();
        long ping = pingAfter == null ? 0 : pingAfter.toNanos();
        if ( lost > 0 && ( ping <= 0 || ping >= lost ) )
        {
            long third = Math.max( 1, lost / 3 );
            LOG.warnf( "loxone.miniserver.connection.ws.ping-after-silence (%s) must be shorter than "
                       + "lost-after-silence (%s): no Ping would have the time to be answered — %s is used instead",
                       pingAfter, lostAfter, Duration.ofNanos( third ) );
            ping = third;
        }
        pingAfterSilence = ping;
        lostAfterSilence = lost;
    }

    @Override
    public void connect( URI uri, Listener listener )
    {
        // Never overwrite a live socket. A reconnect reaches connect() while the
        // previous WebSocket may still be around — e.g. a half-open link whose
        // graceful close timed out, or a remote onClose that transitioned the
        // session without a local close(). Overwriting `socket` would drop the
        // only reference to the old WebSocket WITHOUT tearing down its TCP
        // connection, leaking one ESTABLISHED socket to the Miniserver per
        // reconnect until it hits its connection cap (issue #31). bind()
        // hard-aborts any lingering socket first so that can never happen.
        JdkAdapter adapter = bind( listener );

        LOG.infof( "WS connect → %s", uri );
        Duration handshakeTimeout = config.miniserver().connection().http().requestTimeout()
                                          .plusSeconds( 5 );
        try
        {
            // The socket is published by the adapter's onOpen, which the JDK
            // invokes before this future completes — so the listener can send
            // from inside its own onOpen. The value returned here is the same
            // object and is deliberately not used.
            httpClient.newWebSocketBuilder()
                      .subprotocols( "remotecontrol" )
                      .connectTimeout( handshakeTimeout )
                      .buildAsync( uri, adapter )
                      .get( handshakeTimeout.toSeconds(), TimeUnit.SECONDS );
        }
        catch ( InterruptedException e )
        {
            Thread.currentThread().interrupt();
            abandon( adapter );
            throw new SessionException( "WS connect interrupted", e );
        }
        catch ( ExecutionException e )
        {
            abandon( adapter );
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new SessionException( "WS connect failed: " + LogText.reason( cause ), cause );
        }
        catch ( TimeoutException e )
        {
            abandon( adapter );
            throw new SessionException( "WS connect timed out after " + handshakeTimeout, e );
        }

        // Closed by someone else while it was being opened (operator
        // disconnect, a newer connect): the socket was aborted on arrival.
        synchronized ( this )
        {
            if ( current != adapter )
            {
                throw new SessionException( "WS connection was closed while it was being opened" );
            }
        }
    }

    /**
     * Start a new connection attempt for {@code listener}: hard-abort whatever
     * socket is still there, then make the returned adapter the current one.
     * Package-private so the "opened too late" guard can be unit-tested
     * without a real server.
     *
     * <p>Refused — nothing is touched — when the attempt of {@code listener}
     * has ended meanwhile. The thread of an attempt can be held up between
     * the moment the session decided to connect and this call; an operator
     * disconnect and a new connect may have happened in between, and the
     * socket in place is then the one of the NEWER attempt. The question is
     * asked under the monitor every connect goes through: an attempt is
     * marked as ended before its successor comes here, so either this call
     * sees it, or the successor has not bound yet and will replace what this
     * call sets up.
     *
     * @throws SessionException when the attempt of {@code listener} is over
     */
    JdkAdapter bind( Listener listener )
    {
        JdkAdapter adapter = new JdkAdapter( listener );
        synchronized ( this )
        {
            if ( !listener.stillWanted() )
            {
                LOG.debug( "WS connect for an attempt that has ended meanwhile — nothing opened, nothing touched" );
                throw new SessionException( "WS connect given up: the attempt it was for has ended meanwhile" );
            }
            stopLineWatch();
            abortLingeringSocket();
            current = adapter;
        }
        return adapter;
    }

    /**
     * The connect of {@code adapter} failed or timed out. Make sure nothing
     * of it survives: forget the adapter — a WebSocket that still manages to
     * open later is then aborted on arrival — and abort the socket it may
     * have published just before the timeout.
     */
    private synchronized void abandon( JdkAdapter adapter )
    {
        if ( current == adapter )
        {
            current = null;
            stopLineWatch();
            abortLingeringSocket();
        }
    }

    /** True when the transport is bound to a listener other than
     *  {@code owner}. Caller holds the monitor. */
    private boolean boundToAnother( Listener owner )
    {
        return current != null && current.listener != owner;
    }

    // sendText() + close() are `synchronized` to serialise outbound frames.
    // The JDK WebSocket forbids overlapping sends (IllegalStateException if a
    // send is issued before the prior CompletableFuture completes). In RUNNING
    // state there are up to four independent caller threads — the HiveMQ
    // event-loop (MQTT commands), the keepalive scheduler (~60s), the
    // token-refresh scheduler (~24h) and a REST worker (killToken). The
    // monitor guarantees one in-flight send at a time and honours the
    // thread-safety contract MiniserverWebSocket#sendText already advertises.
    @Override
    public synchronized void sendText( String text )
    {
        WebSocket s = socket;
        if ( s == null )
        {
            throw new SessionException( "WS not connected" );
        }
        try
        {
            s.sendText( text, true ).get( 5, TimeUnit.SECONDS );
        }
        catch ( InterruptedException e )
        {
            Thread.currentThread().interrupt();
            throw new SessionException( "WS send interrupted", e );
        }
        catch ( ExecutionException e )
        {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new SessionException( "WS send failed: " + LogText.reason( cause ), cause );
        }
        catch ( TimeoutException e )
        {
            throw new SessionException( "WS send timed out", e );
        }
    }

    @Override
    public synchronized void sendText( Listener owner, String text )
    {
        if ( boundToAnother( owner ) )
        {
            throw new SessionException( "WS connection has been replaced — frame not sent" );
        }
        sendText( text );
    }

    @Override
    public synchronized void close( Listener owner, String reason )
    {
        if ( boundToAnother( owner ) )
        {
            LOG.debug( "close() for a connection that has been replaced — ignored" );
            return;
        }
        close( reason );
    }

    @Override
    public synchronized void abort( Listener owner )
    {
        if ( boundToAnother( owner ) )
        {
            LOG.debug( "abort() for a connection that has been replaced — ignored" );
            return;
        }
        current = null;
        stopLineWatch();
        abortLingeringSocket();
    }

    @Override
    public synchronized void close( String reason )
    {
        // Forget the adapter first: a connect still in flight that completes
        // after this point is aborted on arrival instead of coming to life
        // behind the caller's back.
        JdkAdapter adapter = current;
        current = null;
        stopLineWatch();
        WebSocket s = socket;
        socket = null;
        if ( s == null )
        {
            return;
        }
        try
        {
            s.sendClose( WebSocket.NORMAL_CLOSURE, reason ).get( 5, TimeUnit.SECONDS );
        }
        catch ( Exception e )
        {
            // The closing message could not be sent — almost always a
            // half-open link where the Miniserver stopped responding (no RST).
            // abort() force-closes the connection so we don't leak it (#31).
            LOG.debugf( "Graceful WS close did not complete (%s) — aborting", LogText.reason( e ) );
            abortQuietly( s );
            return;
        }
        // The closing message is written — which says nothing about the
        // Miniserver: the system accepts it even when nobody reads it any
        // more. A Miniserver that is there answers with its own closing
        // message and the connection ends by itself. One that is stuck or
        // gone answers nothing: the JDK then keeps the connection open,
        // waiting for an answer, and nothing here holds it any more to end it
        // (measured: still ESTABLISHED 70 s later). So: a moment for the
        // answer — it comes in milliseconds — then the connection is dropped
        // in every case; dropping one that has ended does nothing.
        if ( adapter != null && !answered( adapter ) )
        {
            LOG.infof( "The Miniserver did not answer the closing of the connection within %s — connection dropped",
                       Duration.ofNanos( closeAnswerWait ) );
        }
        abortQuietly( s );
    }

    /**
     * Waits for the end of the connection of {@code adapter} — what the
     * answer of the Miniserver to a closing message brings — for at most
     * {@link #closeAnswerWait}. Caller holds the monitor: the adapter says
     * so ({@code ended}) before it asks for that monitor itself.
     */
    private boolean answered( JdkAdapter adapter )
    {
        try
        {
            adapter.ended.get( closeAnswerWait, TimeUnit.NANOSECONDS );
            return true;
        }
        catch ( InterruptedException e )
        {
            Thread.currentThread().interrupt();
            return true;        // nobody waits any longer: not a silence of the Miniserver
        }
        catch ( ExecutionException | TimeoutException e )
        {
            return false;
        }
    }

    /**
     * Hard-close any socket still referenced by {@link #socket}, then clear the
     * field — before a (re)connect, when a connect is abandoned, or when a
     * silent connection is dropped. Package-private so the reconnect-leak
     * guard can be unit-tested.
     */
    void abortLingeringSocket()
    {
        WebSocket previous = socket;
        if ( previous != null )
        {
            LOG.debug( "Aborting the WebSocket still held by the transport" );
            abortQuietly( previous );
            socket = null;
        }
    }

    /**
     * Force-close a WebSocket's TCP connection immediately, swallowing any
     * error. Unlike {@link WebSocket#sendClose} this does not wait for the
     * remote's Close reply, so it reliably tears down a half-open or
     * unresponsive link instead of leaving it ESTABLISHED.
     */
    private static void abortQuietly( WebSocket s )
    {
        if ( s != null )
        {
            try
            {
                s.abort();
            }
            catch ( RuntimeException ignored )
            {
                // best-effort hard close — nothing else we can do
            }
        }
    }

    @Override
    public boolean isOpen()
    {
        WebSocket s = socket;
        return s != null && !s.isOutputClosed() && !s.isInputClosed();
    }

    // ==========================================================================
    //  The watch on the line
    // ==========================================================================

    @Override
    public synchronized void watchSilence( Listener owner )
    {
        JdkAdapter adapter = current;
        if ( adapter == null || adapter.listener != owner || socket == null )
        {
            LOG.debug( "watchSilence() for a connection that is closed or has been replaced — ignored" );
            return;
        }
        stopLineWatch();
        long lostAfter = lostAfterSilence;
        if ( lostAfter <= 0 )
        {
            LOG.info( "The line is not watched (loxone.miniserver.connection.ws.lost-after-silence is zero): "
                      + "a Miniserver that vanishes without closing the connection is only noticed when the system gives the connection up" );
            return;
        }
        long      pingAfter = pingAfterSilence;
        long      period    = LineWatch.periodFor( pingAfter );
        LineWatch watch     = new LineWatch( pingAfter, lostAfter, period, System.nanoTime() );
        adapter.watch = watch;
        if ( lineWatchExecutor == null )
        {
            lineWatchExecutor = Executors.newSingleThreadScheduledExecutor( AppThreads.daemon( "loxone-line-watch" ) );
        }
        lineWatchTask = lineWatchExecutor.scheduleWithFixedDelay( () -> lineTick( adapter, watch ),
                                                                  period, period, TimeUnit.NANOSECONDS );
        LOG.infof( "Line watch ARMED — a Ping after %s without receiving anything, connection lost after %s",
                   Duration.ofNanos( pingAfter ), Duration.ofNanos( lostAfter ) );
    }

    /** True while the line of the current connection is watched — for the
     *  tests: a watch must never outlive its connection. */
    synchronized boolean lineWatched()
    {
        return lineWatchTask != null && !lineWatchTask.isCancelled();
    }

    /** Caller holds the monitor. */
    private void stopLineWatch()
    {
        ScheduledFuture< ? > task = lineWatchTask;
        lineWatchTask = null;
        if ( task != null )
        {
            task.cancel( false );
        }
    }

    /**
     * One tick of the watch on the connection of {@code adapter}. Nothing may
     * escape: the executor would drop the watch for good, without a word, and
     * a Miniserver that vanishes would never be noticed again.
     */
    private void lineTick( JdkAdapter adapter, LineWatch watch )
    {
        try
        {
            WebSocket s;
            synchronized ( this )
            {
                if ( current != adapter )
                {
                    return;     // closed or replaced meanwhile: this tick was already under way
                }
                s = socket;
            }
            switch ( watch.tick( System.nanoTime(), adapter.handingOver ) )
            {
                case PING -> ping( s );
                case LOST -> lineLost( adapter, watch );
                case NOTHING ->
                {
                }
            }
        }
        catch ( Throwable unforeseen )
        {
            LOG.errorf( unforeseen, "Line watch tick failed unexpectedly — it runs again at the next interval" );
        }
    }

    /** Asks the peer for a sign of life. A Ping that cannot be sent is not a
     *  verdict: the silence decides. */
    private static void ping( WebSocket s )
    {
        if ( s == null )
        {
            return;
        }
        try
        {
            s.sendPing( ByteBuffer.allocate( 0 ) )
             .exceptionally( e ->
                             {
                                 LOG.debugf( "Ping not sent: %s", LogText.reason( e ) );
                                 return null;
                             } );
        }
        catch ( RuntimeException e )
        {
            LOG.debugf( "Ping not sent: %s", LogText.reason( e ) );
        }
    }

    /**
     * Nothing came from the Miniserver for too long: the connection is lost.
     * The listener is told first — a closure with code 1006, like the end of
     * any connection — and the socket is dropped after it: whatever the JDK
     * reports because of that abort then belongs to a connection that has
     * already ended.
     */
    private void lineLost( JdkAdapter adapter, LineWatch watch )
    {
        WebSocket s;
        synchronized ( this )
        {
            if ( current != adapter )
            {
                return;
            }
            current = null;
            stopLineWatch();
            s      = socket;
            socket = null;
        }
        String reason = String.format( Locale.ROOT, "nothing received from the Miniserver for %.1f s",
                                       watch.silence( System.nanoTime() ) / 1e9 );
        LOG.debugf( "Line lost (%s) — closure %d reported, socket dropped", reason,
                    ( Integer ) LoxoneCloseCode.CONNECTION_LOST.code() );
        try
        {
            AppThreads.inAppContext( () -> adapter.listener.onClose( LoxoneCloseCode.CONNECTION_LOST.code(), reason ) );
        }
        catch ( RuntimeException e )
        {
            try { AppThreads.inAppContext( () -> adapter.listener.onError( e ) ); }
            catch ( RuntimeException ignored ) { /* listener already in error state */ }
        }
        abortQuietly( s );
    }

    @Shutdown
    void stopWatching()
    {
        synchronized ( this )
        {
            stopLineWatch();
            if ( lineWatchExecutor != null )
            {
                lineWatchExecutor.shutdownNow();
                lineWatchExecutor = null;
            }
        }
    }

    /** Size of a message header: such a frame is always put together. */
    private static final int HEADER_BYTES = 8;

    // ==========================================================================
    //  JDK Listener adapter
    // ==========================================================================

    /**
     * Bridges JDK WebSocket callbacks into our simpler {@link Listener} shape,
     * with text-fragment reassembly.
     *
     * <h3>Non-static on purpose: race fix</h3>
     * The JDK's {@code buildAsync(uri, adapter)} returns a future that
     * completes AFTER the listener's {@code onOpen} has already fired
     * (on the WS reader thread). If we waited for {@code future.get()} in
     * {@link #connect} to assign {@link #socket}, our user's
     * {@code onOpen} → {@code sendText(...)} chain would dereference a
     * null socket. The adapter receives the {@code WebSocket} object in
     * its {@code onOpen} callback — we publish it to the outer's
     * {@link #socket} field there, BEFORE invoking the user's onOpen.
     */
    class JdkAdapter implements WebSocket.Listener
    {
        private final Listener        listener;
        private StringBuilder         textBuffer   = new StringBuilder();
        /** Per-WebSocket-message buffer for binary fragments. The JDK may
         *  split a single Loxone binary message into multiple {@code onBinary}
         *  calls (TCP segmentation). We append each fragment here and only
         *  forward to the listener when {@code last=true}. */
        private ByteArrayOutputStream binaryBuffer = new ByteArrayOutputStream();

        // ---- the message being put together (reader thread only) ----
        /** How large it may become, in bytes. */
        private long    allowed   = maxMessageBytes;
        /** {@code true} when {@link #allowed} is the length announced by the
         *  header received just before; {@code false} when it is the ceiling. */
        private boolean announced = false;
        /** What was received of it so far: bytes, or characters for a text
         *  (never more than its bytes, so the comparison errs on the side of
         *  letting it through). */
        private long    received  = 0;
        /** It went past {@link #allowed}: nothing more is kept of it. */
        private boolean overflowed = false;

        /** The watch on the line of this connection, once the session asked
         *  for it ({@link #watchSilence}); {@code null} before. */
        volatile LineWatch watch;
        /** {@code true} while a message is being handed to the listener: the
         *  JDK hands over nothing more of this connection until that returns,
         *  whatever arrives — not a silence of the Miniserver. */
        volatile boolean   handingOver;
        /** Completed when the connection of this adapter has ended — closed
         *  by the Miniserver, or broken. {@link #close(String)} waits on it
         *  for the answer to its closing message; completed before anything
         *  that needs the monitor of the transport, which {@code close} holds
         *  meanwhile. */
        final CompletableFuture< Void > ended = new CompletableFuture<>();

        JdkAdapter( Listener listener )
        {
            this.listener = listener;
        }

        /**
         * The connection of this adapter has ended — closed by the Miniserver,
         * or broken: nothing is left to watch. Without this the watch would
         * go on until the silence limit and report the loss a second time,
         * seconds after the session was told (a Miniserver that announces a
         * restart is not reconnected to for half a minute).
         */
        private void endWatch()
        {
            synchronized ( JdkMiniserverWebSocket.this )
            {
                if ( current == this )
                {
                    stopLineWatch();
                }
            }
        }

        /** Something came from the Miniserver — a piece of a message, a Pong:
         *  the line is alive. */
        private void arrived()
        {
            LineWatch w = watch;
            if ( w != null )
            {
                w.arrived( System.nanoTime() );
            }
        }

        /**
         * Counts one more piece of the message being put together.
         *
         * @param floor a size that is let through whatever the limit says
         * @return {@code false} once the message is past what it may become
         */
        private boolean accept( int size, long floor )
        {
            received += size;
            if ( !overflowed && received > Math.max( allowed, floor ) )
            {
                overflowed = true;
            }
            return !overflowed;
        }

        /**
         * The message is complete (delivered or dropped): get ready for the
         * next one. When what was just received is a header that announces
         * an exact length, that length is all the next message may become.
         */
        private void nextMessage( byte[] justReceived )
        {
            received   = 0;
            overflowed = false;
            long exact = boundByHeader ? MessageGate.exactLengthAnnounced( justReceived ) : -1;
            announced = exact >= 0 && exact <= maxMessageBytes;
            allowed   = announced ? exact : maxMessageBytes;
        }

        /** Tells the listener that the message just completed was dropped. */
        private void dropped( String kind )
        {
            long    size  = received;
            long    limit = allowed;
            boolean over  = announced;
            nextMessage( null );
            try { AppThreads.inAppContext( () -> listener.onMessageDropped( kind, size, limit, over ) ); }
            catch ( RuntimeException e ) { AppThreads.inAppContext( () -> listener.onError( e ) ); }
        }

        @Override
        public void onOpen( WebSocket webSocket )
        {
            synchronized ( JdkMiniserverWebSocket.this )
            {
                if ( current != this )
                {
                    // The connect this socket belongs to was abandoned while
                    // it was opening (timed out, closed, replaced by a newer
                    // connect). Nobody is waiting for it: drop it now, so it
                    // can neither leak nor replace the live connection.
                    LOG.debug( "WebSocket opened after its connect was abandoned — aborted" );
                    abortQuietly( webSocket );
                    return;
                }
                // Publish the WebSocket BEFORE the user's onOpen so any
                // sendText() the user issues immediately can find the socket.
                socket = webSocket;
            }
            WebSocket.Listener.super.onOpen( webSocket );
            try { AppThreads.inAppContext( listener::onOpen ); }
            catch ( RuntimeException e ) { AppThreads.inAppContext( () -> listener.onError( e ) ); }
        }

        @Override
        public CompletionStage< ? > onText( WebSocket webSocket, CharSequence data, boolean last )
        {
            arrived();
            if ( accept( data.length(), 0 ) )
            {
                textBuffer.append( data );
            }
            else if ( textBuffer.length() > 0 )
            {
                textBuffer = new StringBuilder();       // what was kept of it is freed
            }
            if ( last )
            {
                if ( overflowed )
                {
                    dropped( "text" );
                }
                else
                {
                    String full = textBuffer.toString();
                    textBuffer.setLength( 0 );
                    nextMessage( null );
                    handingOver = true;
                    try { AppThreads.inAppContext( () -> listener.onText( full ) ); }
                    catch ( RuntimeException e ) { AppThreads.inAppContext( () -> listener.onError( e ) ); }
                    finally { handingOver = false; }
                }
            }
            return WebSocket.Listener.super.onText( webSocket, data, last );
        }

        @Override
        public CompletionStage< ? > onBinary( WebSocket webSocket, ByteBuffer data, boolean last )
        {
            // Accumulate this fragment. The JDK WebSocket may split a single
            // Loxone binary message across multiple onBinary calls (typically
            // along TCP segment boundaries). Only the fragment with last=true
            // marks the end of the message — that's when we hand the joined
            // bytes to the listener so the decoder sees one complete frame.
            //
            // The Loxone protocol itself is "8-byte header frame, then payload
            // frame" — both end up as `last=true` messages here. Without this
            // reassembly the decoder saw TCP fragments as standalone Loxone
            // frames (sizes 1456 / 4380 / 5840 = ~1×MTU, ~3×MTU, ~4×MTU) and
            // produced cascading decoding failures.
            //
            // A header (8 bytes) is let through whatever the previous header
            // announced: a header alone (keepalive answer, length 0) is
            // followed by another header, not by a payload.
            arrived();
            if ( accept( data.remaining(), HEADER_BYTES ) )
            {
                byte[] chunk = new byte[ data.remaining() ];
                data.get( chunk );
                binaryBuffer.write( chunk, 0, chunk.length );
            }
            else if ( binaryBuffer.size() > 0 )
            {
                binaryBuffer = new ByteArrayOutputStream();     // what was kept of it is freed
            }

            if ( last )
            {
                if ( overflowed )
                {
                    dropped( "binary" );
                }
                else
                {
                    byte[] full = binaryBuffer.toByteArray();
                    binaryBuffer.reset();
                    nextMessage( full );
                    handingOver = true;
                    try { AppThreads.inAppContext( () -> listener.onBinary( full ) ); }
                    catch ( RuntimeException e ) { AppThreads.inAppContext( () -> listener.onError( e ) ); }
                    finally { handingOver = false; }
                }
            }
            return WebSocket.Listener.super.onBinary( webSocket, data, last );
        }

        /** The answer to a Ping of the watch: the Miniserver is there. */
        @Override
        public CompletionStage< ? > onPong( WebSocket webSocket, ByteBuffer message )
        {
            arrived();
            return WebSocket.Listener.super.onPong( webSocket, message );
        }

        /** A Ping of the Miniserver (the JDK answers it by itself): it is
         *  there too. */
        @Override
        public CompletionStage< ? > onPing( WebSocket webSocket, ByteBuffer message )
        {
            arrived();
            return WebSocket.Listener.super.onPing( webSocket, message );
        }

        @Override
        public CompletionStage< ? > onClose( WebSocket webSocket, int statusCode, String reason )
        {
            ended.complete( null );
            endWatch();
            try { AppThreads.inAppContext( () -> listener.onClose( statusCode, reason ) ); }
            catch ( RuntimeException e ) { AppThreads.inAppContext( () -> listener.onError( e ) ); }
            return CompletableFuture.completedFuture( null );
        }

        @Override
        public void onError( WebSocket webSocket, Throwable error )
        {
            ended.complete( null );
            endWatch();
            try { AppThreads.inAppContext( () -> listener.onError( error ) ); }
            catch ( RuntimeException ignored ) { /* listener already in error state */ }
        }
    }
}
