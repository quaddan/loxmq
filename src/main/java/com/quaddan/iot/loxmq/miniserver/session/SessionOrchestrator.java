/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.command.*;
import com.quaddan.iot.loxmq.miniserver.connection.Endpoint;
import com.quaddan.iot.loxmq.miniserver.connection.EndpointResolver;
import com.quaddan.iot.loxmq.miniserver.crypto.KeyAndSalt;
import com.quaddan.iot.loxmq.miniserver.crypto.LoxoneCryptoService;
import com.quaddan.iot.loxmq.miniserver.http.LoxoneJsonParser;
import com.quaddan.iot.loxmq.miniserver.http.MiniserverHttpClient;
import com.quaddan.iot.loxmq.miniserver.message.BinaryStatesDecoder;
import com.quaddan.iot.loxmq.miniserver.message.MessageGate;
import com.quaddan.iot.loxmq.miniserver.message.MiniserverOutOfServiceEvent;
import com.quaddan.iot.loxmq.miniserver.state.MiniserverState;
import com.quaddan.iot.loxmq.util.AppThreads;
import com.quaddan.iot.loxmq.util.logging.LogText;
import io.quarkus.runtime.Shutdown;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Drives the WebSocket handshake state machine from {@link SessionState#DISCONNECTED}
 * up to {@link SessionState#RUNNING}.
 *
 * <h3>Step sequence</h3>
 * <ol>
 *   <li><b>Open WS</b> → {@code wss://miniserver.host:port/ws/rfc6455} with
 *       {@code remotecontrol} subprotocol. State: {@link SessionState#CONNECTING}.</li>
 *   <li><b>Send keyexchange</b> → {@code jdev/sys/keyexchange/{base64(RSA(aesKey:iv))}}
 *       (cleartext frame; the crypto layer's
 *       {@link LoxoneCryptoService#wrappedSessionKey()} returns the wrapped key).
 *       State: {@link SessionState#AWAITING_KEY_EXCHANGE_REPLY}.</li>
 *   <li><b>Validate keyexchange reply</b> (any 200 envelope is OK — the
 *       miniserver echoes the encrypted session key back).</li>
 *   <li><b>HTTP GET getkey2</b> → user salt + HMAC key + hashAlg. Done over
 *       HTTP (not encrypted WS) because the miniserver accepts both — keeps
 *       the orchestrator's flow linear.</li>
 *   <li><b>Send encrypted getjwt</b> →
 *       {@code jdev/sys/enc/{AES(jdev/sys/getjwt/{hash}/{user}/{permission}/{uuid}/{info}\0)}}.
 *       The hash is {@code HMAC(hmacKey, user:HASH(password:salt))}.
 *       State: {@link SessionState#AWAITING_TOKEN_REPLY}.</li>
 *   <li><b>Validate token reply</b>, parse {@link TokenValue} from {@code LL.value},
 *       translate to {@link MiniserverToken} and store in {@link SessionTracker}.
 *       State: {@link SessionState#AWAITING_STRUCTURE_VERSION_REPLY}.</li>
 * </ol>
 *
 * <h3>Async + synchronous wait</h3>
 * The state machine is event-driven (driven by WS callbacks on the JDK
 * reader thread). {@link #connect()} returns a {@link CompletableFuture}
 * that completes when the state reaches {@link SessionState#RUNNING}
 * or {@link SessionState#FAILED}; callers can synchronously
 * {@code .get(timeout)} to bridge it back into REST endpoint threads.
 *
 * <h3>Scope</h3>
 * Owns the full session lifecycle: the keyexchange + JWT token handshake,
 * the post-token structure-file load, keepalive, token refresh and
 * reconnect scheduling.
 *
 * <h3>How a connection lives and ends</h3>
 * Every call to {@link #connect()} creates one {@code Attempt}; when its
 * handshake succeeds the same object is the established session. An attempt
 * ends in exactly one of two ways, decided under a single lock:
 * <ul>
 *   <li><b>lost</b> — the Miniserver or the network went away, a handshake
 *       step failed, or the handshake did not complete before its deadline.
 *       Whoever notices first (close frame, transport error, the watch
 *       on the line, deadline) handles it once: state, timers, socket, and the
 *       reconnection, which is planned right there — it never waits for the
 *       Miniserver to send anything back;</li>
 *   <li><b>stopped</b> — the operator disconnected, a newer attempt replaced
 *       it, or the application is shutting down. Nothing that still arrives
 *       for it (a late open, a late reply, the Close echo, a reconnect timer)
 *       can bring it back.</li>
 * </ul>
 * The details are next to the "Lifecycle state" fields and in
 * {@code endLost}.
 */
@ApplicationScoped
public class SessionOrchestrator
{
    private static final Logger LOG = Logger.getLogger( SessionOrchestrator.class );

    @Inject
    LoxoneConfig                            config;
    @Inject
    EndpointResolver                        endpointResolver;
    @Inject
    LoxoneCryptoService                     crypto;
    @Inject
    MiniserverHttpClient                    http;
    @Inject
    LoxoneJsonParser                        parser;
    @Inject
    MiniserverWebSocket                     webSocket;
    @Inject
    SessionTracker                          tracker;
    @Inject
    ObjectMapper                            jsonMapper;
    @Inject
    LoxApp3Cache                            loxApp3Cache;
    @Inject
    ReconnectScheduler                      reconnectScheduler;
    @Inject
    TokenRefreshScheduler                   tokenRefreshScheduler;
    @Inject
    BinaryStatesDecoder                     binaryDecoder;
    @Inject
    MessageGate                             messageGate;
    @Inject
    MiniserverState                         miniserverState;
    @Inject
    Event< MiniserverCommandResponseEvent > commandResponseEvent;
    @Inject
    Event< MiniserverConnectedEvent >       miniserverConnectedEvent;

    /** Lazy lookup (cycle-safe: the keepalive scheduler looks this class up
     *  the same way) — the keepalive schedule is stopped as soon as a session
     *  ends. */
    @Inject
    Instance< KeepAliveScheduler >          keepAliveInstance;

    // ==========================================================================
    //  Lifecycle state
    //  ─────────────────────────────────────────────────────────────────────────
    //  Many threads have a say in the life of a connection: the WebSocket
    //  reader (handshake replies, close, error), REST workers (operator
    //  connect / disconnect), the watch on the line, the reconnect timer and
    //  the handshake deadline. Three rules keep them from stepping on each
    //  other:
    //
    //    1. Every decision ("is this attempt still alive?", "who handles its
    //       end?", "is a reconnection planned?") is taken under lifecycleLock.
    //    2. An attempt ends exactly ONCE: the first report wins and does the
    //       whole teardown; every later report for the same attempt is a
    //       no-op.
    //    3. The lock is never held during I/O (WebSocket connect / send /
    //       close, HTTP calls) — only around in-memory state changes.
    // ==========================================================================

    private final Object lifecycleLock = new Object();

    /** The latest connection attempt — and, once its handshake succeeded, the
     *  session it became. Written under {@link #lifecycleLock}. */
    private volatile Attempt current;

    /** Set at shutdown: no new attempt may start. Guarded by {@link #lifecycleLock}. */
    private boolean shuttingDown;

    /** The notification, still under way or finished, of the observers told
     *  that a session was established. {@link #shutdown()} waits a moment
     *  for it. {@code null} until a first session. */
    private volatile CompletionStage< MiniserverConnectedEvent > establishedNotification;

    /** The longest {@link #shutdown()} waits for that notification. */
    private static final long ESTABLISHED_NOTIFICATION_WAIT_MS = 2_000;

    /** {@code loxone.miniserver.security.token.kill-on-close}: a session
     *  closed on purpose first has its token cancelled on the Miniserver.
     *  Read once in {@link #prewarmInjectedBeans()}. */
    private volatile boolean killTokenOnClose = true;

    /** The longest a close waits for the cancellation of the token: the
     *  request for the hash key, the command and its answer, all together. */
    static final long TOKEN_CANCEL_WAIT_MS = 2_000;

    private volatile long tokenCancelWaitMs = TOKEN_CANCEL_WAIT_MS;

    /**
     * Logins refused in a row by the Miniserver (code 401). Guarded by
     * {@code lifecycleLock}. Back to zero when a session is established and
     * when the operator connects or disconnects.
     */
    private int loginRefusals;

    /**
     * From this many refused logins in a row on, the next attempt waits for
     * {@code loxone.miniserver.reconnect.long-pause}. The first ones are
     * retried at the usual pace: code 401 also stands for an encrypted request
     * the Miniserver could not process, which a new attempt cures. A wrong
     * password is not cured by trying again, and too many failed logins get
     * the client blocked (close code 4003).
     */
    static final int LOGIN_REFUSALS_BEFORE_LONG_PAUSE = 3;

    /**
     * {@code reason} of a {@code 401} answered to the right password when the
     * user has to set a new one first — "Communicating with the Miniserver"
     * (Config 17.3), §"Required password change".
     */
    static final String PASSWORD_CHANGE_REQUIRED = "pwdChangeRequired";

    /**
     * Is {@code code} one of the answers of the Multi-Factor Authentication:
     * {@code 460} to {@code 466} in place of the token, {@code 467} for a
     * login with the password alone — "Communicating with the Miniserver"
     * (Config 17.3), §"Multi-Factor Authentication", "Return codes".
     */
    static boolean isLoginCodeAnswer( String code )
    {
        if ( code == null || code.length() != 3 || !code.chars().allMatch( Character::isDigit ) )
        {
            return false;
        }
        int value = Integer.parseInt( code );
        return value >= 460 && value <= 467;
    }

    /** Fires the handshake deadline of the attempt in progress. */
    private ScheduledExecutorService handshakeWatchdog;

    /**
     * Pre-warm injected beans whose first lazy access would otherwise land
     * on a non-Quarkus thread (JDK WebSocket reader or our own reconnect
     * scheduler). ArC's @{@link io.quarkus.runtime.Startup} only forces
     * client-proxy creation; the delegate (with its @Inject fields resolved)
     * is materialised on first method call. When that first method call
     * happens on a thread that carries the JDK's class loader as context
     * class loader, the injection throws "Error injecting LoxoneConfig" (the
     * Java version only — see {@link AppThreads} for the cause).
     *
     * <p>{@link AppThreads} now removes the cause: the WebSocket callbacks
     * and our own threads always see the program's class loader. This
     * pre-warm stays as a second layer.
     *
     * <p>This {@code @PostConstruct} runs when SessionOrchestrator itself is
     * first invoked — which is always either {@code Application.onStart}
     * (Quarkus Main Thread, auto-connect path) or
     * {@code SessionResource.connect} (Quarkus REST worker, manual
     * trigger). Both are sane Quarkus threads. By touching the downstream
     * beans here, we force their delegate creation on the calling thread,
     * before any WS callback can hit them.
     *
     * <p>Once a delegate exists, all subsequent method calls (from any
     * thread) reuse the same instance — the race window closes for the
     * lifetime of the process.
     */
    @PostConstruct
    void prewarmInjectedBeans()
    {
        // Touch a side-effect-free method on each lazy-init-prone bean.
        // The actual return value is discarded; what matters is that the
        // delegate is created + injected synchronously on this thread.
        loxApp3Cache.directoryPath();
        reconnectScheduler.attemptCount();
        tokenRefreshScheduler.isRefreshPending();
        keepAliveInstance.get().isScheduled();
        binaryDecoder.toString();           // forces ArC to materialise the BinaryStatesDecoder delegate
        messageGate.enforcing();
        LOG.debug( "SessionOrchestrator pre-warmed downstream beans (LoxApp3Cache, ReconnectScheduler, "
                   + "TokenRefreshScheduler, KeepAliveScheduler, BinaryStatesDecoder, MessageGate)" );

        handshakeWatchdog = Executors.newSingleThreadScheduledExecutor( AppThreads.daemon( "loxone-handshake-watchdog" ) );

        killTokenOnClose = config.miniserver().security().token().killOnClose();
    }

    /** Switches the cancellation of the token at close on or off — for the
     *  tests: the setting itself is read once, at start-up. A method, not a
     *  field: the tests hold a proxy of this bean. */
    void killTokenOnClose( boolean enabled )
    {
        killTokenOnClose = enabled;
    }

    /** How long a close waits for the cancellation of the token — for the tests. */
    void tokenCancelWait( Duration wait )
    {
        tokenCancelWaitMs = wait.toMillis();
    }

    /**
     * Application shutdown: stop every timer, cancel the token on the
     * Miniserver (it will not be used again — see {@link #cancelTokenOf}),
     * then close the Miniserver connection with a proper Close frame instead
     * of letting the process exit drop the TCP socket. The attempt is marked
     * stopped first, so the Close that comes back cannot plan a reconnection.
     */
    @Shutdown
    void shutdown()
    {
        awaitEstablishedNotification();

        Attempt         attempt;
        MiniserverToken token = null;
        synchronized ( lifecycleLock )
        {
            shuttingDown = true;
            attempt      = current;
            if ( attempt != null )
            {
                if ( killTokenOnClose && attempt.established && attempt.outcome == Outcome.OPEN )
                {
                    token = tracker.token().orElse( null );
                }
                attempt.outcome = Outcome.STOPPED;
                cancelDeadline( attempt );
            }
            reconnectScheduler.cancel();
            stopSessionTimers();
        }
        if ( attempt != null )
        {
            if ( token != null )
            {
                cancelTokenOf( attempt, token );
            }
            try
            {
                if ( webSocket.isOpen() )
                {
                    LOG.info( "Closing the Miniserver connection (application shutdown)" );
                }
                webSocket.close( attempt, "loxmq is shutting down" );
            }
            catch ( RuntimeException e )
            {
                LOG.debugf( "Miniserver connection could not be closed cleanly at shutdown: %s", LogText.reason( e ) );
            }
        }
        if ( handshakeWatchdog != null )
        {
            handshakeWatchdog.shutdownNow();
        }
    }

    /**
     * Lets the observers told that a session was established finish their
     * work (index the structure file, publish it) before the application
     * goes on stopping. An observer still running once the container is gone
     * fails, and leaves an ERROR line in the log at every such stop. Bounded:
     * a stop never waits more than {@value #ESTABLISHED_NOTIFICATION_WAIT_MS} ms
     * for it. Called without {@code lifecycleLock}.
     */
    private void awaitEstablishedNotification()
    {
        CompletionStage< MiniserverConnectedEvent > notification = establishedNotification;
        if ( notification == null )
        {
            return;
        }
        try
        {
            notification.toCompletableFuture().get( ESTABLISHED_NOTIFICATION_WAIT_MS, TimeUnit.MILLISECONDS );
        }
        catch ( InterruptedException e )
        {
            Thread.currentThread().interrupt();
        }
        catch ( ExecutionException | TimeoutException | RuntimeException e )
        {
            LOG.debugf( "Observers of the established session did not finish cleanly before shutdown: %s", e.toString() );
        }
    }

    // ==========================================================================
    //  Public API
    // ==========================================================================

    /**
     * Kick off the handshake. Returns immediately with a future that completes
     * when {@link SessionState#RUNNING} is reached, or fails with a
     * {@link SessionException} on any error.
     *
     * <p>Called while a session is established, it replaces that session by a
     * fresh one. Called while a handshake is already in progress, it is
     * refused.
     */
    public CompletableFuture< MiniserverToken > connect()
    {
        return startAttempt( null );
    }

    /**
     * Start a connection attempt.
     *
     * @param reconnectOf when the call comes from the reconnect timer: the
     *                    lost attempt that planned it. The timer is honoured
     *                    only if that attempt is still the latest one and is
     *                    still waiting to be retried — an operator connect or
     *                    disconnect in the meantime makes it void.
     */
    private CompletableFuture< MiniserverToken > startAttempt( Attempt reconnectOf )
    {
        // What must be in place before anything is attempted. A failure here
        // needs the operator (bootstrap not run, unusable address), so it is
        // reported but never retried automatically.
        String prerequisite = null;
        URI    uri          = null;
        if ( !crypto.hasPublicKey() )
        {
            prerequisite = "Public key not loaded — run bootstrap (POST /api/v1/bootstrap) before connecting";
        }
        else
        {
            try
            {
                Endpoint endpoint = endpointResolver.wsEndpoint();
                uri = endpoint.toUri();
            }
            catch ( RuntimeException e )
            {
                prerequisite = "Miniserver WebSocket address is not usable: " + LogText.reason( e );
            }
        }

        Attempt          attempt    = new Attempt();
        RuntimeException keyFailure = null;
        synchronized ( lifecycleLock )
        {
            if ( shuttingDown )
            {
                return refused( "loxmq is shutting down" );
            }
            Attempt previous = current;
            if ( reconnectOf != null && ( previous != reconnectOf || reconnectOf.outcome != Outcome.LOST ) )
            {
                LOG.debug( "Reconnect timer fired for a connection that was replaced or stopped — ignored" );
                return refused( "Reconnect no longer wanted" );
            }
            if ( previous != null && previous.outcome == Outcome.OPEN && !previous.established )
            {
                return refused( "Session handshake already in progress" );
            }
            if ( prerequisite != null )
            {
                // Nothing was started: an established session is left alone.
                if ( previous == null || previous.outcome != Outcome.OPEN )
                {
                    tracker.fail( prerequisite );
                }
                return refused( prerequisite );
            }

            // This attempt takes over: whatever came before is over, and so
            // are its timers. Late callbacks of the previous attempt are
            // ignored from here on.
            if ( previous != null )
            {
                previous.outcome = Outcome.STOPPED;
                cancelDeadline( previous );
            }
            stopSessionTimers();

            current = attempt;
            if ( reconnectOf != null )
            {
                // Fired by the reconnect timer: the backoff ladder goes on.
                LOG.info( "Reconnect attempt — connecting" );
            }
            else
            {
                // Asked by the operator (or at start-up): any pending
                // automatic attempt is void, and the backoff starts afresh.
                reconnectScheduler.reset();
                loginRefusals = 0;
            }
            // A fresh AES key, IV and salt for this connection (the Miniserver
            // learns them through the keyexchange sent from onOpen). HERE,
            // where the attempt takes over, and not after the lock: the key
            // is one for the whole program, and the thread of an attempt that
            // is held up after this point would otherwise replace the key of
            // the attempt that has taken over meanwhile. No I/O: random
            // numbers only.
            try
            {
                crypto.renewSessionKey();
            }
            catch ( RuntimeException e )
            {
                keyFailure = e;
            }
            tracker.transition( SessionState.CONNECTING );
            armDeadline( attempt );
        }

        try
        {
            if ( keyFailure != null )
            {
                throw keyFailure;
            }
            // onOpen fires from inside connect() and continues the handshake;
            // the future completes asynchronously. The transport opens
            // nothing for an attempt that has ended meanwhile (stillWanted).
            webSocket.connect( uri, attempt );
        }
        catch ( RuntimeException e )
        {
            // Not reachable, refused, timed out… — typical while the
            // Miniserver reboots. Retried with the usual backoff.
            endLost( attempt, Phase.CONNECT, LogText.reason( e ),
                     e instanceof SessionException ? e.getCause() : e,
                     LoxoneCloseCode.ReconnectPolicy.NORMAL, Teardown.ABORT );
        }
        return attempt.future;
    }

    private static CompletableFuture< MiniserverToken > refused( String reason )
    {
        return CompletableFuture.failedFuture( new SessionException( reason ) );
    }

    /**
     * Convenience: connect and synchronously wait for completion. Used by the
     * REST endpoint to translate the async handshake into a 200/502 response.
     *
     * <p>If the caller's patience runs out first, the attempt is stopped like
     * an operator disconnect (no automatic retry). Callers that want the
     * automatic retry to take over wait a little longer than
     * {@code loxone.miniserver.connection.ws.handshake-timeout}: the
     * orchestrator's own deadline then fails the attempt first and plans the
     * reconnection.
     */
    public MiniserverToken connectAndWait( long timeoutSeconds )
    {
        try
        {
            return connect().get( timeoutSeconds, TimeUnit.SECONDS );
        }
        catch ( TimeoutException e )
        {
            disconnect( "handshake timeout" );
            throw new SessionException( "Handshake timed out after " + timeoutSeconds + "s", e );
        }
        catch ( java.util.concurrent.ExecutionException e )
        {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if ( cause instanceof SessionException se )
            {
                throw se;
            }
            throw new SessionException( "Handshake failed: " + LogText.reason( cause ), cause );
        }
        catch ( InterruptedException e )
        {
            Thread.currentThread().interrupt();
            throw new SessionException( "Handshake interrupted", e );
        }
    }

    /**
     * How long a caller should wait in {@link #connectAndWait} to let the
     * orchestrator's own handshake deadline decide first (see there).
     */
    public long handshakeWaitSeconds()
    {
        return config.miniserver().connection().ws().handshakeTimeout().toSeconds() + 5;
    }

    /**
     * Callback fired by {@link ReconnectScheduler} when its backoff timer
     * elapses, for the attempt that planned it. Starts a new attempt
     * fire-and-forget; if that one fails too, its own failure plans the next
     * backoff step. The cycle stops when the policy becomes
     * {@link LoxoneCloseCode.ReconnectPolicy#DO_NOT_RECONNECT} or when an
     * attempt reaches RUNNING (which calls
     * {@link ReconnectScheduler#notifySuccess()}).
     */
    private void doReconnect( Attempt lost )
    {
        startAttempt( lost );
    }

    /**
     * The session goes down and STAYS down until the next connect. Its token
     * is left as it is: this is the close of a session that is about to be
     * opened again (a forced reconnect), or of one that was never established
     * (a connect that gave up waiting).
     *
     * @see #disconnectAndCancelToken(String)
     */
    public void disconnect( String reason )
    {
        stop( reason, false );
    }

    /**
     * Operator-initiated disconnect: the session goes down, stays down until
     * the next connect, and leaves nothing behind — its token is cancelled on
     * the Miniserver first, unless
     * {@code loxone.miniserver.security.token.kill-on-close} says otherwise.
     *
     * @return what became of the cancellation
     */
    public TokenCancellation disconnectAndCancelToken( String reason )
    {
        if ( !killTokenOnClose )
        {
            stop( reason, false );
            return TokenCancellation.NOT_ASKED;
        }
        return stop( reason, true );
    }

    /**
     * Ends the current attempt on purpose.
     *
     * <p>The attempt is marked stopped and the state becomes CLOSED at once,
     * BEFORE anything is sent or closed: the Close frame the Miniserver sends
     * back, a late onOpen, a reconnect timer about to fire — none of them can
     * bring the session back. Only then is the token cancelled (when asked
     * for, and when a session was established), and the socket closed.
     */
    private TokenCancellation stop( String reason, boolean cancelToken )
    {
        Attempt         attempt;
        MiniserverToken token = null;
        synchronized ( lifecycleLock )
        {
            attempt = current;
            if ( attempt != null )
            {
                if ( cancelToken && attempt.established && attempt.outcome == Outcome.OPEN )
                {
                    // Read now: the transition below makes the tracker forget it.
                    token = tracker.token().orElse( null );
                }
                attempt.outcome = Outcome.STOPPED;
                cancelDeadline( attempt );
            }
            reconnectScheduler.reset();
            loginRefusals = 0;
            stopSessionTimers();
            tracker.transition( SessionState.CLOSED );
        }

        TokenCancellation cancellation = !cancelToken ? TokenCancellation.NOT_ASKED
                                         : token == null ? TokenCancellation.NO_SESSION
                                                         : cancelTokenOf( attempt, token );
        if ( attempt != null )
        {
            webSocket.close( attempt, reason );
            if ( !attempt.future.isDone() )
            {
                attempt.future.completeExceptionally( new SessionException( "Disconnected: " + reason ) );
            }
        }
        else
        {
            webSocket.close( reason );
        }
        return cancellation;
    }

    /**
     * Invoked by {@link KeepAliveScheduler} when a {@code keepalive} could
     * not even be written to the connection: the transport is broken.
     *
     * <p>(A Miniserver that vanishes without closing anything is not found
     * out here — a write to such a connection succeeds. The transport watches
     * the line and reports that case through {@code onClose} with code 1006,
     * see {@link MiniserverWebSocket#watchSilence}.)
     *
     * <p>Tears the session down and schedules a reconnect (NORMAL backoff —
     * no close code is available). No-op unless a session is established: an
     * operator close, a handshake in progress or a reconnection already
     * planned own the lifecycle.
     */
    public void onConnectionDead( String reason )
    {
        Attempt attempt = current;
        if ( attempt == null || !attempt.established || attempt.outcome != Outcome.OPEN )
        {
            return;
        }
        LOG.warnf( "Miniserver connection broken (%s) — tearing down and scheduling reconnect", reason );
        // The peer does not answer any more: drop the socket at once instead
        // of waiting for a Close reply that will not come.
        endLost( attempt, Phase.ESTABLISHED, "connection broken: " + reason, null,
                 LoxoneCloseCode.ReconnectPolicy.NORMAL, Teardown.ABORT );
    }

    // ==========================================================================
    //  The single way a connection ends unexpectedly
    // ==========================================================================

    /** How an {@link Attempt} stands. */
    private enum Outcome
    {
        /** Handshake in progress, or session established. */
        OPEN,
        /** Lost, or its handshake failed. Handled: the reconnection is
         *  planned (unless the policy forbids one). */
        LOST,
        /** Ended on purpose — operator disconnect, replaced by a newer
         *  attempt, application shutdown. Nothing may be planned for it. */
        STOPPED
    }

    /** Which phase a failure report applies to. */
    private enum Phase
    {
        /** Whatever the attempt was doing (a close, a transport error). */
        ANY,
        /** The WebSocket could not even be opened — the ordinary failure
         *  while the Miniserver is down. Handled like {@link #ANY}, but
         *  logged at INFO: it repeats at every retry. */
        CONNECT,
        /** Only while the handshake is in progress (a step failed, the
         *  deadline passed). */
        HANDSHAKE,
        /** Only once the session is established (a keepalive that could
         *  not be written). */
        ESTABLISHED
    }

    /** What to do with the socket once the attempt is marked lost. */
    private enum Teardown
    {
        /** Nothing: the peer closed it. */
        NONE,
        /** Closing handshake — the peer is alive and just answered. */
        CLOSE,
        /** Drop it at once — the peer is silent or the transport is broken. */
        ABORT
    }

    /**
     * The connection of {@code attempt} is lost, or its handshake failed.
     *
     * <p>Handled exactly once: the first report wins, does the whole teardown
     * and plans the reconnection; any later report for the same attempt (the
     * Close frame that follows our own close, a second error for the same
     * loss, the watch on the line arriving after the transport error…)
     * returns {@code false} and changes nothing. The reconnection therefore
     * never depends on the Miniserver sending anything back.
     *
     * @param error      what goes to {@code lastError} — for an established
     *                   session, why it was lost — and to the caller of
     *                   {@link #connect()} when the handshake was not finished
     * @param basePolicy policy implied by the report (close code, or NORMAL);
     *                   upgraded by {@link #effectivePolicy}
     * @return {@code true} when this call handled the loss
     */
    private boolean endLost( Attempt attempt, Phase phase, String error, Throwable cause,
                             LoxoneCloseCode.ReconnectPolicy basePolicy, Teardown teardown )
    {
        synchronized ( lifecycleLock )
        {
            if ( attempt.outcome != Outcome.OPEN )
            {
                return false;
            }
            boolean wasEstablished = attempt.established;
            if ( ( phase == Phase.HANDSHAKE && wasEstablished ) || ( phase == Phase.ESTABLISHED && !wasEstablished ) )
            {
                return false;
            }

            attempt.outcome = Outcome.LOST;
            cancelDeadline( attempt );
            // The session is gone: no point keeping the daily token refresh
            // or the keepalive alive while waiting for the reconnection. The
            // next successful handshake re-arms both.
            stopSessionTimers();

            if ( wasEstablished )
            {
                tracker.lost( error );
            }
            else
            {
                if ( phase == Phase.CONNECT )
                {
                    // The Miniserver cannot be reached: ordinary during an
                    // outage and repeated at every retry, so INFO — warn.log
                    // is not filled with one line per attempt. Whoever asked
                    // for the connection (start-up, REST) reports the failure
                    // itself; the loss of a session was reported when it
                    // happened.
                    LOG.infof( "Connection attempt failed: %s", error );
                }
                else
                {
                    LOG.warnf( "Handshake FAILED: %s", error );
                }
                tracker.fail( error );
            }

            // No close frame ⇒ no close code ⇒ NORMAL exponential backoff;
            // effectivePolicy() upgrades it to the fixed out-of-service
            // cadence while a Miniserver reboot is pending (the retries then
            // fail with "connection refused", not with a 4009 close).
            attempt.plannedPolicy = effectivePolicy( basePolicy );
            reconnectScheduler.scheduleReconnect( () -> doReconnect( attempt ), attempt.plannedPolicy );
        }

        try
        {
            switch ( teardown )
            {
                case CLOSE -> webSocket.close( attempt, "handshake failed" );
                case ABORT -> webSocket.abort( attempt );
                case NONE ->
                {
                }
            }
        }
        catch ( RuntimeException e )
        {
            LOG.debugf( "Socket teardown after a lost connection failed: %s", LogText.reason( e ) );
        }

        if ( !attempt.future.isDone() )
        {
            attempt.future.completeExceptionally( cause != null
                                                  ? new SessionException( error, cause )
                                                  : new SessionException( error ) );
        }
        return true;
    }

    /**
     * A WebSocket close code that arrives AFTER the loss was already handled
     * can tell more about its reason (login blocked, user disabled,
     * Miniserver going out of service…). The reconnection that was planned is
     * then re-planned under the policy of that code — without counting a new
     * attempt.
     */
    private void refinePlan( Attempt attempt, int statusCode, LoxoneCloseCode lcc )
    {
        if ( lcc.policy() == LoxoneCloseCode.ReconnectPolicy.NORMAL )
        {
            return;     // nothing more specific than what was planned
        }
        synchronized ( lifecycleLock )
        {
            if ( attempt != current || attempt.outcome != Outcome.LOST )
            {
                return;     // stopped or replaced meanwhile
            }
            if ( attempt.plannedPolicy == LoxoneCloseCode.ReconnectPolicy.DO_NOT_RECONNECT )
            {
                return;     // waits for the operator: no close code plans a retry in its place
            }
            LoxoneCloseCode.ReconnectPolicy refined = effectivePolicy( lcc.policy() );
            if ( refined == attempt.plannedPolicy )
            {
                return;
            }
            LOG.infof( "Close code %d (%s) says more than the failure already handled — reconnection re-planned (%s → %s)",
                       ( Integer ) statusCode, lcc, attempt.plannedPolicy, refined );
            attempt.plannedPolicy = refined;
            reconnectScheduler.replan( () -> doReconnect( attempt ), refined );
        }
    }

    /** Stop the timers that only make sense while a session is established.
     *  Non-blocking; safe under {@link #lifecycleLock}. */
    private void stopSessionTimers()
    {
        tokenRefreshScheduler.cancel();
        try
        {
            keepAliveInstance.get().cancel();
        }
        catch ( RuntimeException e )
        {
            LOG.debugf( "Keepalive schedule could not be cancelled: %s", LogText.reason( e ) );
        }
    }

    // ---------- handshake deadline ----------

    /** Caller holds {@link #lifecycleLock}. */
    private void armDeadline( Attempt attempt )
    {
        Duration timeout = config.miniserver().connection().ws().handshakeTimeout();
        if ( timeout == null || timeout.isZero() || timeout.isNegative() )
        {
            return;     // misconfigured to "none": better no deadline than an attempt that fails at once, forever
        }
        try
        {
            attempt.deadline = handshakeWatchdog.schedule( () -> onHandshakeDeadline( attempt, timeout ),
                                                           timeout.toMillis(), TimeUnit.MILLISECONDS );
        }
        catch ( RejectedExecutionException stopping )
        {
            LOG.debug( "Handshake watchdog is shut down — no deadline armed" );
        }
    }

    /** Caller holds {@link #lifecycleLock}. */
    private void cancelDeadline( Attempt attempt )
    {
        ScheduledFuture< ? > deadline = attempt.deadline;
        attempt.deadline = null;
        if ( deadline != null )
        {
            deadline.cancel( false );
        }
    }

    /**
     * The attempt did not reach RUNNING in time. Without this deadline a
     * Miniserver that accepts the connection and then stays silent would
     * leave the session stuck half-way through its handshake for good: no
     * close, no error, nothing to trigger a retry — and every later connect
     * refused as "already in progress".
     */
    private void onHandshakeDeadline( Attempt attempt, Duration timeout )
    {
        endLost( attempt, Phase.HANDSHAKE,
                 "Handshake not completed after " + timeout + " — the Miniserver stopped answering",
                 null, LoxoneCloseCode.ReconnectPolicy.NORMAL, Teardown.ABORT );
    }

    // ==========================================================================
    //  Out-of-service (Miniserver reboot / firmware update) reconnect cadence
    // ==========================================================================

    /**
     * Latched when the Miniserver fires its documented OUT_OF_SERVICE binary
     * indicator (Loxone "identifier 5"). While set, every reconnect attempt
     * uses the fixed {@link LoxoneCloseCode.ReconnectPolicy#OUT_OF_SERVICE}
     * cadence (initial delay + retry interval) instead of exponential
     * backoff — the retries during a reboot fail with generic transport
     * errors (connection refused), not a 4009 close, so the close-code policy
     * alone wouldn't carry the whole sequence. Cleared on the next RUNNING.
     */
    private volatile boolean outOfServiceLatch = false;

    /**
     * Arm the OUT_OF_SERVICE reconnect cadence. Observes the Miniserver's
     * documented out-of-service indicator (the same event
     * {@code OutOfServiceMqttReconnector} uses for the MQTT side). Synchronous
     * so the latch is set before the WS close for the same event is handled —
     * which is why {@code BinaryStatesDecoder} fires this event with
     * {@code fire()} in addition to {@code fireAsync()}: a {@code fireAsync}
     * alone never reaches an {@code @Observes} method.
     */
    void onOutOfService( @Observes MiniserverOutOfServiceEvent event )
    {
        LOG.info( "Miniserver OUT_OF_SERVICE signaled — next reconnects use the fixed OOS cadence "
                  + "(initial delay + retry interval) until the session is back" );
        outOfServiceLatch = true;
    }

    /**
     * The effective reconnect policy: upgrades {@code base} to
     * {@link LoxoneCloseCode.ReconnectPolicy#OUT_OF_SERVICE} while an
     * out-of-service is pending (unless {@code base} is
     * {@link LoxoneCloseCode.ReconnectPolicy#DO_NOT_RECONNECT}, which must
     * always win — e.g. a disabled user).
     */
    private LoxoneCloseCode.ReconnectPolicy effectivePolicy( LoxoneCloseCode.ReconnectPolicy base )
    {
        if ( outOfServiceLatch && base != LoxoneCloseCode.ReconnectPolicy.DO_NOT_RECONNECT )
        {
            return LoxoneCloseCode.ReconnectPolicy.OUT_OF_SERVICE;
        }
        return base;
    }

    /** True between a Miniserver out-of-service notice and the next RUNNING —
     *  while it is set, reconnects use the fixed out-of-service cadence. */
    public boolean isOutOfServicePending()
    {
        return outOfServiceLatch;
    }

    // ==========================================================================
    //  One connection attempt — driven by WebSocket callbacks
    // ==========================================================================

    /**
     * One connection attempt and, once its handshake succeeded, the session
     * it became. It is also the listener of its own WebSocket, so every
     * callback knows which attempt it belongs to.
     *
     * <p>As soon as the attempt is no longer {@link Outcome#OPEN} — lost,
     * stopped by the operator, replaced by a newer attempt — its callbacks do
     * nothing more: a frame, a close or an error that arrives late can
     * neither disturb the attempt that followed nor bring a stopped session
     * back.
     */
    private final class Attempt implements MiniserverWebSocket.Listener
    {
        /** Completes with the token when RUNNING is reached, or fails. */
        final CompletableFuture< MiniserverToken > future = new CompletableFuture<>();

        // Written under lifecycleLock; volatile so that the frame callbacks
        // can read them without taking the lock.
        volatile Outcome      outcome     = Outcome.OPEN;
        volatile boolean      established = false;
        /** The handshake step this attempt is waiting on. */
        volatile SessionState step        = SessionState.CONNECTING;

        /** Policy the reconnection was planned with, once LOST. Guarded by lifecycleLock. */
        LoxoneCloseCode.ReconnectPolicy plannedPolicy;
        /** Handshake deadline timer. Guarded by lifecycleLock. */
        ScheduledFuture< ? >            deadline;

        /** Token acquired by this attempt (reader thread only). */
        private MiniserverToken token;

        /**
         * How the Miniserver reacts to the cancellation of this session's
         * token, while {@link #cancelTokenOf} waits for it: a reply, or the
         * end of the connection. {@code null} when nothing is awaited.
         */
        volatile CompletableFuture< CancelEnd > cancelReply;

        /**
         * LoxAPP3.json content between its fetch / cache load and RUNNING
         * (reader thread only). Dropped once RUNNING is reached — it can be
         * MB-sized and downstream publishers reload it from the disk cache.
         */
        private String pendingLoxApp3;

        // ---------- helpers ----------

        /**
         * Move this attempt to its next handshake step — unless it has ended
         * meanwhile, in which case nothing changes and the caller must stop.
         * Check and transition are one indivisible step, so a handshake reply
         * can never overwrite the state set by an operator disconnect or by
         * a failure handled on another thread.
         *
         * @param firstUnderLock optional action applied just before the
         *                       transition, under the same lock
         */
        private boolean advance( SessionState next, Runnable firstUnderLock )
        {
            synchronized ( lifecycleLock )
            {
                if ( outcome != Outcome.OPEN )
                {
                    return false;
                }
                if ( firstUnderLock != null )
                {
                    firstUnderLock.run();
                }
                step = next;
                tracker.transition( next );
                return true;
            }
        }

        private boolean advance( SessionState next )
        {
            return advance( next, null );
        }

        /** Send a handshake frame on THIS attempt's connection. */
        private void send( String frame )
        {
            webSocket.sendText( this, frame );
        }

        /** The handshake of this attempt failed on a reply we could read: the
         *  Miniserver is alive, so the socket is closed politely. */
        private void fail( String reason, Throwable cause )
        {
            endLost( this, Phase.HANDSHAKE, reason, cause,
                     LoxoneCloseCode.ReconnectPolicy.NORMAL, Teardown.CLOSE );
        }

        /**
         * The Miniserver answered the token request with a refusal — spec
         * §"What can go wrong?" / §"Error-Codes": {@code 401} invalid user
         * name or password, {@code 423} the user is disabled. Since 17.2,
         * {@code 460} to {@code 467}: the user needs a login code
         * (§"Multi-Factor Authentication"). Since 17.3, {@code 401} with the
         * reason {@code pwdChangeRequired}: the password is the right one but
         * has to be changed first (§"Required password change").
         *
         * <p>A refusal is not cured by trying again, and every attempt is one
         * more failed login on the Miniserver, which ends up blocking the
         * client. So: a disabled user is not retried (as for close code
         * 4006); a 401 is retried at the usual pace only
         * {@link #LOGIN_REFUSALS_BEFORE_LONG_PAUSE} times in a row, then at
         * the long pause.
         *
         * <p>A login that needs a code, or a new password, waits for a person
         * as well and is not retried either. With a code there is one more
         * reason: each attempt makes the Miniserver send a login code to the
         * e-mail address of the user, as soon as the previous code has
         * expired — a program that keeps trying fills a mailbox.
         *
         * @param miniserverReason the {@code reason} of the reply, empty when
         *                         it carries none
         */
        private void loginRefused( String code, String miniserverReason )
        {
            boolean                         disabled = "423".equals( code );
            boolean                         needsCode   = isLoginCodeAnswer( code );
            boolean                         newPassword = "401".equals( code )
                                                          && PASSWORD_CHANGE_REQUIRED.equals( miniserverReason );
            boolean                         waitsForAPerson = disabled || needsCode || newPassword;
            LoxoneCloseCode.ReconnectPolicy policy;
            int                             refusals;
            synchronized ( lifecycleLock )
            {
                if ( outcome != Outcome.OPEN )
                {
                    return;     // this attempt is over already: nothing to count
                }
                refusals = ++loginRefusals;
                // The Miniserver answered a login: whatever restart was
                // announced is over. The pace chosen here must not be turned
                // back into the quick out-of-service cadence.
                outOfServiceLatch = false;
                policy = waitsForAPerson
                                  ? LoxoneCloseCode.ReconnectPolicy.DO_NOT_RECONNECT
                                  : refusals >= LOGIN_REFUSALS_BEFORE_LONG_PAUSE
                                    ? LoxoneCloseCode.ReconnectPolicy.LONG_PAUSE
                                    : LoxoneCloseCode.ReconnectPolicy.NORMAL;
            }
            String reason;
            if ( disabled )
            {
                reason = "The Miniserver refused the login: the user is disabled (Code=423). "
                         + "Enable the user on the Miniserver, then connect again.";
            }
            else if ( needsCode )
            {
                reason = "The Miniserver refused the login: this user needs a login code (Multi-Factor "
                         + "Authentication, Code=" + code + ") and loxmq cannot enter one. Give loxmq a user "
                         + "without Multi-Factor Authentication — neither on the user nor through one of its "
                         + "groups — then connect again.";
            }
            else if ( newPassword )
            {
                reason = "The Miniserver refused the login: this user has to set a new password first "
                         + "(Code=401, " + PASSWORD_CHANGE_REQUIRED + "). Set a new password for it on the "
                         + "Miniserver, put it in loxone.miniserver.security.credentials.password, then "
                         + "restart loxmq.";
            }
            else
            {
                reason = "The Miniserver refused the login: wrong user name or password (Code=401, "
                         + "refusal " + refusals + " in a row). Check loxone.miniserver.security.credentials.*";
            }
            endLost( this, Phase.HANDSHAKE, reason, new LoginRefusedException( reason, code ), policy, Teardown.CLOSE );
        }

        // ---------- WebSocket callbacks ----------

        /**
         * Asked by the transport before it opens a connection for this
         * attempt: once the attempt is over — stopped by the operator,
         * replaced, lost — a connect that comes late must open nothing and
         * leave the connection of the newer attempt alone.
         */
        @Override
        public boolean stillWanted()
        {
            return outcome == Outcome.OPEN;
        }

        @Override
        public void onOpen()
        {
            if ( !advance( SessionState.AWAITING_KEY_EXCHANGE_REPLY ) )
            {
                // Ended while the socket was opening (operator disconnect,
                // deadline…): do not leave a connection open behind us.
                LOG.debug( "WebSocket opened for an attempt that has already ended — dropped" );
                webSocket.abort( this );
                return;
            }
            // Every message of this connection is held against the header
            // sent just before it: the one a previous connection left behind
            // says nothing about them.
            messageGate.reset();
            try
            {
                // Step 2: send the keyexchange command (cleartext, just contains
                // the RSA-wrapped session key).
                LOG.debug( "→ keyexchange" );
                send( config.miniserver().cmd().keyExchange() + crypto.wrappedSessionKey() );
            }
            catch ( Exception e )
            {
                fail( "keyexchange send failed: " + LogText.reason( e ), e );
            }
        }

        @Override
        public void onText( String message )
        {
            if ( outcome != Outcome.OPEN )
            {
                // A session being closed on our side still waits for one
                // frame: the answer to the cancellation of its token.
                if ( !onCancelReply( message ) )
                {
                    LOG.debugf( "Text frame for a connection that has ended — ignored (%d chars)",
                                ( Integer ) message.length() );
                }
                return;
            }

            // Held against the header that announced it, BEFORE anything is
            // done with it: one message per header, its size in bytes equal
            // to the announced length (see MessageGate). A reply that fails
            // ends the handshake — a new attempt is planned; on an
            // established session it is dropped (counted and logged by the
            // gate) and the session carries on.
            MessageGate.Verdict verdict = messageGate.text( MessageGate.utf8Length( message ) );
            if ( verdict.refused() )
            {
                if ( !established )
                {
                    fail( "Reply received at handshake step " + step + " does not match its header: " + verdict.problem()
                          + " (loxone.miniserver.header-check=enforce)", null );
                }
                return;
            }

            // An ESTABLISHED session is never brought down by one text frame
            // we cannot handle (not valid JSON, a downstream publisher that
            // throws…): the frame is dropped, the session carries on. Only
            // the handshake below is allowed to fail on a bad frame.
            if ( established )
            {
                try
                {
                    onEstablishedText( message );
                }
                catch ( Exception e )
                {
                    LOG.warnf( e, "Text frame could not be processed on an established session — dropped (%d chars)",
                               ( Integer ) message.length() );
                }
                return;
            }

            try
            {
                JsonNode root = jsonMapper.readTree( message );
                switch ( step )
                {
                    case AWAITING_KEY_EXCHANGE_REPLY -> onKeyExchangeReply( root );
                    case AWAITING_TOKEN_REPLY -> onTokenReply( root );
                    case AWAITING_STRUCTURE_VERSION_REPLY -> onStructureVersionReply( root );
                    case AWAITING_STRUCTURE_FILE -> onStructureFile( root, message );
                    case AWAITING_STATUS_UPDATE_REPLY -> onStatusUpdateReply( root );
                    default -> LOG.warnf( "Unexpected text frame at handshake step %s — ignored (%d chars)",
                                          step, ( Integer ) message.length() );
                }
            }
            catch ( JsonProcessingException e )
            {
                fail( "Could not parse miniserver text frame: " + e.getOriginalMessage(), e );
            }
            catch ( Exception e )
            {
                fail( "Unexpected error processing miniserver frame: " + LogText.reason( e ), e );
            }
        }

        /**
         * Is this frame the answer awaited by {@link #cancelTokenOf}? If so,
         * hands its code over. Never throws: it runs for a connection that is
         * already stopped.
         */
        private boolean onCancelReply( String message )
        {
            CompletableFuture< CancelEnd > awaited = cancelReply;
            if ( awaited == null )
            {
                return false;
            }
            try
            {
                JsonNode root = jsonMapper.readTree( message );
                if ( startsWithCommand( plainControl( root ), config.miniserver().cmd().killToken() ) )
                {
                    awaited.complete( CancelEnd.replied( codeOf( root ) ) );
                    return true;
                }
            }
            catch ( Exception notTheAnswer )
            {
                // Not JSON, or a control that cannot be read: not what is awaited.
            }
            return false;
        }

        /** This connection is over: whoever waits for the Miniserver's
         *  reaction to the cancellation of its token is told how it ended. */
        private void endCancelWait( CancelEnd how )
        {
            CompletableFuture< CancelEnd > awaited = cancelReply;
            if ( awaited != null )
            {
                awaited.complete( how );
            }
        }

        @Override
        public void onBinary( byte[] data )
        {
            if ( outcome != Outcome.OPEN )
            {
                return;       // no log: binary frames can be high-volume once RUNNING.
            }
            // Binary frames carry state-update event-tables. They only flow
            // once the session is RUNNING — anything earlier is out-of-band
            // and dropped (the Miniserver shouldn't send any, but a stray
            // header during a slow handshake shouldn't crash us either).
            //
            // Header / payload is a two-call sequence: a header frame (8
            // bytes starting with 0x03) is kept by the MessageGate; the next
            // frame is then interpreted as the payload for that header.
            // Calling decode() here from the WS reader thread keeps that
            // ordering trivially correct — a single thread, one frame at a
            // time. The decoder itself uses Event.fireAsync() so subscribers
            // don't block this thread.
            if ( established )
            {
                // decode() never throws by contract; the catch is a last line
                // of defence so that no frame can ever reach the transport
                // error path (which would close and rebuild the session).
                try
                {
                    binaryDecoder.decode( ByteBuffer.wrap( data ) );
                }
                catch ( RuntimeException e )
                {
                    LOG.warnf( e, "Binary frame could not be processed (%d bytes) — dropped",
                               ( Integer ) data.length );
                }
            }
            else if ( MessageGate.isHeader( data ) )
            {
                // The header of the reply that comes next (every reply of the
                // handshake has one): kept, so that the reply can be held
                // against it.
                messageGate.header( data );
                if ( LOG.isTraceEnabled() )
                {
                    LOG.tracef( "Header received at handshake step %s: %s", step, BinaryStatesDecoder.describeFrame( data ) );
                }
            }
            else
            {
                if ( LOG.isTraceEnabled() )
                {
                    LOG.tracef( "Binary frame received at handshake step %s — ignored (handshake not complete): %s",
                                step, BinaryStatesDecoder.describeFrame( data ) );
                }
            }
        }

        @Override
        public void onMessageDropped( String kind, long received, long allowed, boolean overAnnouncedLength )
        {
            if ( outcome != Outcome.OPEN )
            {
                return;
            }
            String what = overAnnouncedLength
                          ? "a " + kind + " message grew past the " + allowed + " bytes its header announced"
                          : "a " + kind + " message grew past " + allowed
                            + " bytes (loxone.miniserver.connection.ws.max-message-bytes)";
            messageGate.dropped( overAnnouncedLength, what );
            binaryDecoder.messageDropped( "Message dropped while it was being received: " + what );
            if ( !established )
            {
                // The reply this step waits for will not come: no point in
                // waiting for the deadline.
                fail( "A message of the handshake was dropped: " + what, null );
            }
        }

        @Override
        public void onClose( int statusCode, String reason )
        {
            // Map the WS close code to its Loxone-specific meaning + reconnect policy.
            LoxoneCloseCode lcc = LoxoneCloseCode.from( statusCode );

            // ERROR only when this close is the first news of the loss. The
            // Close frame that follows our own teardown, an operator
            // disconnect or a replaced connection are routine: INFO, so
            // error.log is not polluted by them.
            Outcome before = outcome;
            endCancelWait( CancelEnd.closed( statusCode ) );
            if ( before == Outcome.OPEN )
            {
                LOG.errorf( "WS closed: code=%d reason=%s lcc=%s policy=%s",
                            ( Integer ) statusCode, reason, lcc, lcc.policy() );
            }
            else
            {
                LOG.infof( "WS closed: code=%d reason=%s lcc=%s policy=%s (%s)",
                           ( Integer ) statusCode, reason, lcc, lcc.policy(),
                           before == Outcome.STOPPED ? "connection stopped on our side"
                                                     : "follows a failure already handled" );
            }

            // Established session ⇒ DISCONNECTED, with why it ended: what
            // the closure says (the silence that was measured, for a 1006
            // of the watch on the line), or what its code means. Handshake
            // in progress ⇒ FAILED. Either way the reconnection is planned
            // with the policy of the close code.
            String why = established
                         ? ( reason == null || reason.isBlank() ? lcc.message() : LogText.oneLine( reason ) )
                           + " (close code " + statusCode + ")"
                         : "WS closed during handshake (code=" + statusCode
                           + " reason=" + reason + " — " + lcc.message() + ")";
            boolean handled = endLost( this, Phase.ANY, why, null, lcc.policy(), Teardown.NONE );
            if ( !handled )
            {
                refinePlan( this, statusCode, lcc );
            }
        }

        @Override
        public void onError( Throwable error )
        {
            if ( outcome != Outcome.OPEN )
            {
                LOG.debugf( "WS error for a connection that has ended — ignored: %s", LogText.reason( error ) );
                endCancelWait( CancelEnd.LOST );
                return;
            }
            if ( established )
            {
                // Transport error on a LIVE session — typically a TCP reset /
                // broken pipe when the Miniserver reboots or the network
                // drops. The JDK WebSocket delivers these as onError, never a
                // clean onClose frame, so THIS path must drive the reconnect
                // itself — otherwise the binding stays offline until a manual
                // reconnect.
                LOG.errorf( error, "WS transport error on RUNNING session: %s", LogText.reason( error ) );
            }
            // The transport is broken: drop the socket, no closing handshake.
            endLost( this, Phase.ANY, "WS error: " + LogText.reason( error ), error,
                     LoxoneCloseCode.ReconnectPolicy.NORMAL, Teardown.ABORT );
        }

        // ---------- handshake step handlers ----------

        private void onKeyExchangeReply( JsonNode root )
        {
            if ( !checkOk( root ) )
            {
                fail( "keyexchange rejected by miniserver: " + describe( root ), null );
                return;
            }
            LOG.debug( "← keyexchange OK" );

            // Step 3: fetch hash key + salt over HTTP. The URL path takes the
            // DECODED username — same as the getjwt step below. Passing the
            // Base64-encoded form is technically accepted by
            // the miniserver (it returns 200) but with a "neutral" salt that
            // makes every subsequent hash check fail at getjwt with a 401.
            KeyAndSalt keyAndSalt;
            try
            {
                String userForUrl = decodeBase64( config.miniserver().security().credentials().user() );
                String body       = http.fetchKeyAndSalt( userForUrl );
                keyAndSalt = parser.parseKeyAndSalt( body );
            }
            catch ( Exception e )
            {
                fail( "getkey2 failed: " + LogText.reason( e ), e );
                return;
            }

            // Step 4: build the encrypted getjwt command.
            //
            // Both the user-hash AND the URL path use the DECODED user — the config
            // value is Base64-encoded for storage hygiene, but the miniserver
            // expects the plaintext username in the path. Sending the encoded form
            // is what triggered the 401 we observed in real-world testing
            // ("YWRtaW4=" instead of "admin").
            try
            {
                String user     = decodeBase64( config.miniserver().security().credentials().user() );
                String password = decodeBase64( config.miniserver().security().credentials().password() );
                String hash     = crypto.createUserHash( user, password, keyAndSalt );
                String plain = config.miniserver().cmd().requestToken()
                               + hash + "/"
                               + user + "/"
                               + config.miniserver().app().permission() + "/"
                               + config.miniserver().app().id() + "/"
                               + config.miniserver().app().info();
                String encrypted = crypto.encryptCommand( plain );
                if ( !advance( SessionState.AWAITING_TOKEN_REPLY ) )
                {
                    return;
                }
                LOG.debug( "→ encrypted getjwt" );
                send( encrypted );
            }
            catch ( Exception e )
            {
                fail( "getjwt build/send failed: " + LogText.reason( e ), e );
            }
        }

        private void onTokenReply( JsonNode root )
        {
            if ( !checkOk( root ) )
            {
                String code = codeOf( root );
                if ( "401".equals( code ) || "423".equals( code ) || isLoginCodeAnswer( code ) )
                {
                    loginRefused( code, reasonOf( root ) );
                    return;
                }
                fail( "getjwt rejected by miniserver: " + describe( root ), null );
                return;
            }
            try
            {
                JsonNode   valueNode = root.path( "LL" ).path( "value" );
                TokenValue tv        = jsonMapper.treeToValue( valueNode, TokenValue.class );
                if ( tv.token() == null || tv.key() == null || tv.validUntil() == null )
                {
                    fail( "getjwt reply missing required field (token/key/validUntil)", null );
                    return;
                }
                MiniserverToken acquired = new MiniserverToken(
                        tv.token(),
                        tv.key(),
                        tv.validUntil(),
                        tv.tokenRights() != null ? tv.tokenRights() : 0,
                        Boolean.TRUE.equals( tv.unsecurePass() ) );

                // Probe the LoxAPP3 version BEFORE downloading the
                // (potentially MB-sized) structure file. Plain WS send — these
                // post-token commands are protocol bookkeeping, not sensitive.
                if ( !advance( SessionState.AWAITING_STRUCTURE_VERSION_REPLY, () -> tracker.setToken( acquired ) ) )
                {
                    return;
                }
                token = acquired;
                LOG.infof( "Token acquired (expires %s, rights=%d, unsecurePass=%s)",
                           acquired.expiresAt(), ( Integer ) acquired.tokenRights(),
                           ( Object ) acquired.unsecurePass() );
                LOG.debug( "→ LoxAPPversion3 (probe cache)" );
                send( config.miniserver().cmd().requestStructureFileVersion() );
            }
            catch ( Exception e )
            {
                fail( "getjwt reply parse failed: " + LogText.reason( e ), e );
            }
        }

        /**
         * Handles the {@code jdev/sps/LoxAPPversion3} reply: a JSON envelope
         * whose {@code LL.value} is the {@code lastModified} timestamp string.
         * Compares against the on-disk cache and either reuses the cached
         * structure file (cache hit) or kicks off a full
         * {@code data/LoxAPP3.json} download (cache miss).
         *
         * <p>Reference: V17.0 §Structure-File: LoxAPP3.json — Download and
         * caching, p.22-23.
         */
        private void onStructureVersionReply( JsonNode root )
        {
            if ( !checkOk( root ) )
            {
                // Per spec, a non-200 here is unusual but recoverable — fall
                // through to a full structure-file download.
                LOG.warnf( "LoxAPPversion3 non-200 reply (%s) — falling back to full download",
                           describe( root ) );
                requestFullStructureFile();
                return;
            }

            String remoteLastModified = root.path( "LL" ).path( "value" ).asText( "" );
            if ( remoteLastModified.isEmpty() )
            {
                LOG.warn( "LoxAPPversion3 reply has no LL.value — falling back to full structure-file download" );
                requestFullStructureFile();
                return;
            }

            if ( loxApp3Cache.isHit( remoteLastModified ) )
            {
                Optional< String > cached = loxApp3Cache.load();
                if ( cached.isPresent() )
                {
                    LOG.infof( "LoxAPP3 cache HIT (lastModified=%s, %d chars) — skipping download",
                               remoteLastModified, ( Integer ) cached.get().length() );
                    pendingLoxApp3 = cached.get();
                    if ( !advance( SessionState.AWAITING_STATUS_UPDATE_REPLY ) )
                    {
                        return;
                    }
                    LOG.debug( "→ enablebinstatusupdate (cache-hit path)" );
                    send( config.miniserver().cmd().requestStatusUpdate() );
                    return;
                }
                // Cache reported hit but file disappeared between calls — recoverable.
                LOG.warn( "LoxApp3 cache reported hit but on-disk read failed; falling back to full download" );
            }
            else
            {
                LOG.infof( "LoxAPP3 cache MISS (remote lastModified=%s) — downloading", remoteLastModified );
            }
            requestFullStructureFile();
        }

        private void requestFullStructureFile()
        {
            if ( !advance( SessionState.AWAITING_STRUCTURE_FILE ) )
            {
                return;
            }
            LOG.debug( "→ data/LoxAPP3.json" );
            send( config.miniserver().cmd().requestStructureFile() );
        }

        /**
         * Handles the {@code data/LoxAPP3.json} reply: the full structure file
         * as a JSON object with a top-level {@code lastModified} field. Stores
         * it in cache (if {@code lastModified} present) and triggers the
         * status-update subscription.
         */
        private void onStructureFile( JsonNode root, String rawMessage )
        {
            // The structure file is the FULL JSON payload — we don't unpack it
            // here — downstream consumers read it via the LoxApp3 event. Store the raw
            // text so the cache keeps byte-for-byte fidelity.
            pendingLoxApp3 = rawMessage;

            String lastModified = root.path( "lastModified" ).asText( "" );
            if ( lastModified.isEmpty() )
            {
                LOG.warn( "Structure file has no top-level 'lastModified' field — not caching (next reconnect will re-download)" );
            }
            else
            {
                loxApp3Cache.store( rawMessage, lastModified );
            }

            if ( !advance( SessionState.AWAITING_STATUS_UPDATE_REPLY ) )
            {
                return;
            }
            LOG.debug( "→ enablebinstatusupdate (download path)" );
            send( config.miniserver().cmd().requestStatusUpdate() );
        }

        /**
         * Handles the {@code jdev/sps/enablebinstatusupdate} reply — the final
         * handshake ack. Transitions to {@link SessionState#RUNNING} and
         * completes the handshake future.
         *
         * <p>After this point the miniserver pushes binary state-update frames;
         * the binary-states decoder consumes them and emits the decoded state
         * events.
         */
        private void onStatusUpdateReply( JsonNode root )
        {
            if ( !checkOk( root ) )
            {
                fail( "enablebinstatusupdate rejected: " + describe( root ), null );
                return;
            }
            if ( token == null )
            {
                fail( "enablebinstatusupdate acknowledged but no token was acquired", null );
                return;
            }

            synchronized ( lifecycleLock )
            {
                if ( outcome != Outcome.OPEN )
                {
                    return;     // ended meanwhile (deadline, operator disconnect)
                }
                established = true;
                step        = SessionState.RUNNING;
                cancelDeadline( this );
                tracker.transition( SessionState.RUNNING );

                // Session is back — clear any pending OUT_OF_SERVICE latch so the
                // next unrelated disconnect uses the normal policy again.
                outOfServiceLatch = false;
                loginRefusals     = 0;
                // A refresh that was in flight on the previous connection is void.
                refreshPending = false;

                // Reset the reconnect backoff — next disconnect starts fresh from
                // initialDelay rather than the cumulative ladder from whatever
                // failures preceded this success.
                reconnectScheduler.notifySuccess();

                // Schedule the first JWT refresh. The token validUntil
                // is ~3 months out; we refresh every `period` (default 24h) to keep
                // a wide safety margin. If the refresh fails the binding stays
                // RUNNING with the old token; reconnect at expiry would still
                // recover the session.
                tokenRefreshScheduler.scheduleNext( SessionOrchestrator.this::refreshToken );
            }

            // From now on the transport watches the line. A Miniserver that
            // vanishes (power cut, cable) sends neither a Close frame nor an
            // error — only its silence tells. The transport then ends the
            // connection itself and reports it through onClose() with code
            // 1006: the loss is handled there, like any other closure.
            webSocket.watchSilence( this );

            LOG.infof( "Miniserver session ESTABLISHED (LoxAPP3 size=%d chars)",
                       ( Integer ) ( pendingLoxApp3 == null ? 0 : pendingLoxApp3.length() ) );
            // Drop the in-memory copy — downstream publishers reload the
            // structure file from the on-disk cache when needed. Holding onto
            // an MB-sized string for the lifetime of the session is wasteful.
            pendingLoxApp3 = null;

            // Signal RUNNING to downstream publishers (AppInfo +
            // LoxApp3 retained publishes). Async fire — the publishers may
            // take ~hundreds of ms to serialise + send a ~258 KB LoxAPP3
            // payload, we don't block the WS reader thread on that.
            // Fired ONLY here: this is the single place where a session
            // becomes RUNNING (a token refresh does not leave that state),
            // so the event always means "a fresh connection".
            establishedNotification = miniserverConnectedEvent.fireAsync(
                    new MiniserverConnectedEvent( java.time.Instant.now(),
                                                  miniserverState.identity() ) );

            // Complete the handshake future with the token.
            future.complete( token );
        }
    }

    // ==========================================================================
    //  Token refresh + kill
    // ==========================================================================

    /**
     * Periodic JWT refresh, fired by {@link TokenRefreshScheduler}. Sends
     * {@code jdev/sys/refreshjwt/{hash}/{user}} (encrypted) over the WS;
     * reply lands in {@link #onTokenRefreshReply}.
     *
     * <p>Per V17.0 §"Refresh JWT token": {@code hash} is
     * {@code HMAC(refreshHashKey, currentTokenString)}. The
     * {@code refreshHashKey} is fetched fresh over HTTP from
     * {@code jdev/sys/getkey/{user}} (different endpoint from the {@code getkey2}
     * used at handshake time — simpler response shape).
     *
     * <p>The session stays {@link SessionState#RUNNING} during the whole
     * exchange — state updates, commands and keepalive answers are not
     * interrupted. The reply is picked out of the incoming text frames by its
     * content ({@link #isTokenRefreshReply}); it is never forwarded to MQTT.
     *
     * <p>If anything fails (network blip on getkey, crypto error, send
     * error, a reply that never comes) we keep the existing token and the
     * scheduler retries at the next period. The session is not impacted.
     *
     * <p>Public so the operator can trigger a manual refresh from the
     * dashboard / REST endpoint (POST /api/v1/token/refresh). The
     * guards above (state == RUNNING + token present) make a
     * UI-triggered call safe ; if either guard fails the method
     * silently returns. The same legitimate
     * {@link TokenRefreshScheduler}-triggered call also goes through
     * this entry point — no duplication of business logic.
     */
    public void refreshToken()
    {
        Attempt session = current;
        if ( tracker.state() != SessionState.RUNNING )
        {
            LOG.debugf( "Skip refresh: state is %s (not RUNNING)", tracker.state() );
            return;
        }
        MiniserverToken token = tracker.token().orElse( null );
        if ( token == null )
        {
            LOG.warn( "Skip refresh: no token in tracker" );
            return;
        }

        try
        {
            String userDecoded = decodeBase64( config.miniserver().security().credentials().user() );

            // 1. Fetch the HMAC hash key over HTTP.
            String body    = http.fetchHashKey( userDecoded );
            String hashKey = parser.parseHashKey( body );

            // 2. Compute token hash.
            String tokenHash = crypto.hashToken( hashKey, token.token() );

            // 3. Build + encrypt the refresh command.
            String plain     = config.miniserver().cmd().refreshToken() + "/" + tokenHash + "/" + userDecoded;
            String encrypted = crypto.encryptCommand( plain );

            // 4. Send over WS. The session STAYS in RUNNING: state updates,
            //    commands and keepalive answers keep flowing while the reply
            //    is on its way. The reply is recognised by its content (see
            //    isTokenRefreshReply), not by a dedicated session state.
            //    Mark "pending" BEFORE the send so that a reply arriving
            //    immediately is already expected.
            refreshSentAtNanos = System.nanoTime();
            refreshPending     = true;
            LOG.debug( "→ encrypted refreshjwt" );
            webSocket.sendText( encrypted );
        }
        catch ( Exception e )
        {
            refreshPending = false;
            LOG.warnf( "Token refresh failed (will retry at next period): %s", LogText.reason( e ) );
        }

        // Re-arm the periodic refresh HERE, whatever happened above. It must
        // not depend on the reply arriving: a lost reply would otherwise end
        // the refresh cycle for good. Only while this very session is still
        // up, though: if it was lost or stopped meanwhile its timers were
        // cancelled on purpose, and the next successful handshake schedules a
        // fresh cycle.
        synchronized ( lifecycleLock )
        {
            if ( session != null && session == current && session.outcome == Outcome.OPEN )
            {
                tokenRefreshScheduler.scheduleNext( this::refreshToken );
            }
        }
    }

    /**
     * Handle the {@code jdev/sys/refreshjwt} reply. On success: update the
     * token in the tracker (new {@code validUntil}, new token string — spec
     * §"Refreshing tokens": "the response will contain an updated
     * {validUntil}-value, an updated {unsecurePass}-flag and a new {token}
     * attribute"). On failure: keep the old token — the session continues and
     * the next periodic refresh, or the next reconnect, sorts it out.
     *
     * <p>The session state is not touched: it stayed RUNNING all along.
     */
    private void onTokenRefreshReply( JsonNode root )
    {
        refreshPending = false;
        try
        {
            if ( checkOk( root ) )
            {
                JsonNode   valueNode = root.path( "LL" ).path( "value" );
                TokenValue tv        = jsonMapper.treeToValue( valueNode, TokenValue.class );
                if ( tv != null && tv.validUntil() != null )
                {
                    MiniserverToken oldToken = tracker.token().orElse( null );
                    MiniserverToken newToken = new MiniserverToken(
                            tv.token() != null ? tv.token() : ( oldToken != null ? oldToken.token() : null ),
                            tv.key() != null ? tv.key() : ( oldToken != null ? oldToken.key() : null ),
                            tv.validUntil(),
                            tv.tokenRights() != null ? tv.tokenRights() : ( oldToken != null ? oldToken.tokenRights() : 0 ),
                            Boolean.TRUE.equals( tv.unsecurePass() ) );
                    tracker.setToken( newToken );
                    LOG.infof( "Token refreshed — new expiry %s (rights=%d)",
                               newToken.expiresAt(), ( Integer ) newToken.tokenRights() );
                }
                else
                {
                    LOG.warn( "refreshjwt reply lacked validUntil — token state unchanged" );
                }
            }
            else
            {
                LOG.warnf( "refreshjwt rejected by miniserver (Code=%s) — keeping the existing token",
                           codeOf( root ) );
            }
        }
        catch ( Exception e )
        {
            LOG.warnf( "refreshjwt reply parse failed: %s — keeping the existing token", LogText.reason( e ) );
        }
    }

    // ==========================================================================
    //  Text frames on an established session
    // ==========================================================================

    /** How long after a refresh was sent a reply may still be recognised by
     *  its shape alone (see {@link #isTokenRefreshReply}). */
    private static final long REFRESH_REPLY_WINDOW_NANOS = TimeUnit.SECONDS.toNanos( 60 );

    /** True while a {@code refreshjwt} was sent and its reply not yet seen. */
    private volatile boolean refreshPending     = false;
    /** {@link System#nanoTime()} of the last {@code refreshjwt} send. */
    private volatile long    refreshSentAtNanos = 0L;

    /**
     * Route a text frame received on an established session:
     * <ul>
     *   <li>the reply to our own {@code refreshjwt} → update the token;</li>
     *   <li>the reply to another token command → nothing to do (the answer
     *       to a {@code killtoken} of ours arrives on a session that is
     *       already stopped — see {@link Attempt#onCancelReply});</li>
     *   <li>anything else is the Miniserver's answer to a command → forwarded
     *       to the observers ({@code CommandResponsePublisher} republishes it
     *       on the {@code command_response} MQTT topic).</li>
     * </ul>
     * Token replies are NEVER forwarded: a {@code refreshjwt} reply carries
     * the new token, and {@code killtoken} echoes the token hash and the user
     * name — none of that belongs on the MQTT broker.
     */
    private void onEstablishedText( String message )
    {
        JsonNode root = null;
        try
        {
            root = jsonMapper.readTree( message );
        }
        catch ( JsonProcessingException notJson )
        {
            // Not JSON — cannot be a token reply. Forward as is; the
            // publisher logs it and republishes it verbatim.
        }

        if ( root != null )
        {
            String control = plainControl( root );
            if ( isTokenRefreshReply( root, control ) )
            {
                LOG.debug( "← refreshjwt reply" );
                onTokenRefreshReply( root );
                return;
            }
            if ( isTokenCommand( control ) )
            {
                LOG.debugf( "← reply to a token command (Code=%s) — not forwarded to MQTT", codeOf( root ) );
                return;
            }
        }
        commandResponseEvent.fire( new MiniserverCommandResponseEvent( message ) );
    }

    /**
     * The {@code LL.control} of a reply, in clear. The Miniserver echoes the
     * command it answers; for a command we sent encrypted the echo is the
     * encrypted form, which we decrypt with the session key. Returns the raw
     * value when it is not encrypted, {@code null} when there is none.
     */
    private String plainControl( JsonNode root )
    {
        JsonNode controlNode = root.path( "LL" ).path( "control" );
        if ( !controlNode.isTextual() )
        {
            return null;
        }
        String raw = controlNode.asText();
        try
        {
            return crypto.decryptControl( raw );
        }
        catch ( RuntimeException notEncrypted )
        {
            return raw;
        }
    }

    /**
     * Is this frame the reply to our {@code refreshjwt}?
     * <ol>
     *   <li>Normal case — the echoed command says so.</li>
     *   <li>Safety net — a refresh was sent less than a minute ago and the
     *       reply has the shape of a token ({@code LL.value} is an object
     *       with {@code validUntil}), which no answer to a control command
     *       has. Covers a control echo we could not read.</li>
     * </ol>
     */
    private boolean isTokenRefreshReply( JsonNode root, String control )
    {
        if ( startsWithCommand( control, config.miniserver().cmd().refreshToken() ) )
        {
            return true;
        }
        if ( refreshPending && System.nanoTime() - refreshSentAtNanos < REFRESH_REPLY_WINDOW_NANOS )
        {
            JsonNode value = root.path( "LL" ).path( "value" );
            return value.isObject() && value.has( "validUntil" );
        }
        return false;
    }

    /** A reply to one of the token commands (get / refresh / kill). */
    private boolean isTokenCommand( String control )
    {
        var cmd = config.miniserver().cmd();
        return startsWithCommand( control, cmd.refreshToken() )
               || startsWithCommand( control, cmd.killToken() )
               || startsWithCommand( control, cmd.requestToken() );
    }

    /**
     * {@code control} starts with the command stem. The Miniserver echoes a
     * {@code jdev/…} request either as {@code jdev/…} or as {@code dev/…},
     * so the leading {@code j} is ignored on both sides.
     */
    private static boolean startsWithCommand( String control, String stem )
    {
        if ( control == null || stem == null || stem.isBlank() )
        {
            return false;
        }
        return withoutJsonPrefix( control ).startsWith( withoutJsonPrefix( stem ) );
    }

    private static String withoutJsonPrefix( String command )
    {
        return command.startsWith( "jdev/" ) ? command.substring( 1 ) : command;
    }

    /** {@code LL.Code} / {@code LL.code} of a reply, {@code "?"} when absent. */
    private static String codeOf( JsonNode root )
    {
        JsonNode ll = root.path( "LL" );
        return ll.path( "Code" ).asText( ll.path( "code" ).asText( "?" ) );
    }

    /** The {@code LL.reason} of a reply, empty when it carries none. */
    private static String reasonOf( JsonNode root )
    {
        return root.path( "LL" ).path( "reason" ).asText( "" );
    }

    /**
     * How the wait for the Miniserver's reaction to a {@code killtoken}
     * ended: a reply carrying {@code replyCode}, a Close frame carrying
     * {@code closeCode}, or neither — the connection was lost.
     */
    private record CancelEnd( String replyCode, Integer closeCode )
    {
        static final CancelEnd LOST = new CancelEnd( null, null );

        static CancelEnd replied( String code )
        {
            return new CancelEnd( code, null );
        }

        static CancelEnd closed( int code )
        {
            return new CancelEnd( null, code );
        }
    }

    /** What became of a request to cancel the token on the Miniserver. */
    public enum TokenCancellation
    {
        /** The Miniserver confirmed it — by a reply, or the way it was seen to: by closing the connection. */
        CONFIRMED( "cancelled on the Miniserver" ),
        /** The Miniserver answered with a refusal. */
        REFUSED( "the Miniserver refused the cancellation — the token stays valid until it expires" ),
        /** The request was sent; the session was closed without an answer. */
        NO_ANSWER( "the Miniserver did not answer the cancellation — not confirmed" ),
        /** The request could not be made: hash key not obtained, frame not sent. */
        NOT_SENT( "the cancellation could not be sent to the Miniserver — the token stays valid until it expires" ),
        /** No established session, hence no token to cancel. */
        NO_SESSION( "no established session — no token to cancel" ),
        /** Not asked for: {@code loxone.miniserver.security.token.kill-on-close=false}. */
        NOT_ASKED( "left as it is (loxone.miniserver.security.token.kill-on-close=false)" );

        private final String description;

        TokenCancellation( String description )
        {
            this.description = description;
        }

        /** True when the Miniserver confirmed the cancellation. */
        public boolean confirmed()
        {
            return this == CONFIRMED;
        }

        /** A few words for the operator. */
        public String description()
        {
            return description;
        }
    }

    /**
     * Operator-triggered token kill: asks the Miniserver to cancel the token,
     * whatever {@code loxone.miniserver.security.token.kill-on-close} says,
     * then closes the session — whatever the answer: the operator's intent
     * is to drop it. The session stays down until the next connect.
     *
     * @return what became of the cancellation
     */
    public TokenCancellation killToken()
    {
        return stop( "token killed (miniserver-side + local)", true );
    }

    /**
     * Asks the Miniserver to cancel {@code token} and waits for its answer.
     *
     * <p>"Communicating with the Miniserver", §Killing tokens: a token is to
     * be killed as soon as it is no longer needed — it keeps the token
     * storage of the Miniserver clean. The command is
     * {@code jdev/sys/killtoken/{tokenHash}/{user}}, sent encrypted like the
     * refresh, with the same hash: HMAC of the token under the key of a
     * {@code getkey} request.
     *
     * <p><b>How the Miniserver answers — measured, the document does not say</b>
     * (Gen2, firmware 17.3.11.12, 2026-11-29): it sends no reply. About ten
     * milliseconds after the command it closes the WebSocket with a normal
     * closure (code 1000). The token is cancelled: a {@code checktoken} made
     * with it on the next connection is refused (code 401), and the next
     * login receives another token. That closure is therefore taken as the
     * confirmation. A reply with code 200 — what the document promises of any
     * command — is one too; a reply with another code is a refusal; a
     * connection that ends otherwise (transport error, another close code)
     * confirms nothing.
     *
     * <p>Called for a session that is ALREADY marked stopped (see
     * {@link #stop} and {@link #shutdown()}), on its still open socket:
     * whatever the Miniserver does in return — a close, an answer, nothing —
     * cannot bring the session back, and is neither an error nor a reason to
     * reconnect. A reply is picked out of the frames of that stopped
     * connection by {@link Attempt#onCancelReply}; its end is reported by
     * {@link Attempt#endCancelWait}.
     *
     * <p>Bounded: the request for the key, the command and the wait for the
     * Miniserver take {@value #TOKEN_CANCEL_WAIT_MS} ms at most all together.
     * Never throws, never holds {@code lifecycleLock} (HTTP and WebSocket
     * I/O).
     */
    private TokenCancellation cancelTokenOf( Attempt session, MiniserverToken token )
    {
        long                           deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos( tokenCancelWaitMs );
        CompletableFuture< CancelEnd > answer   = new CompletableFuture<>();
        session.cancelReply = answer;
        try
        {
            try
            {
                String user    = decodeBase64( config.miniserver().security().credentials().user() );
                String hashKey = parser.parseHashKey( http.fetchHashKey( user, Duration.ofMillis( millisLeft( deadline ) ) ) );
                // cmd.killToken() ends with a slash (jdev/sys/killtoken/).
                String plain = config.miniserver().cmd().killToken() + crypto.hashToken( hashKey, token.token() ) + "/" + user;
                LOG.info( "→ encrypted killtoken (the token is cancelled on the Miniserver before the session is closed)" );
                webSocket.sendText( session, crypto.encryptCommand( plain ) );
            }
            catch ( Exception e )
            {
                LOG.warnf( "The token could not be cancelled on the Miniserver (%s) — it stays valid until it expires",
                           LogText.reason( e ) );
                return TokenCancellation.NOT_SENT;
            }

            CancelEnd end;
            try
            {
                end = answer.get( millisLeft( deadline ), TimeUnit.MILLISECONDS );
            }
            catch ( InterruptedException e )
            {
                Thread.currentThread().interrupt();
                LOG.warn( "Interrupted while waiting for the Miniserver to confirm the cancellation of the token — not confirmed" );
                return TokenCancellation.NO_ANSWER;
            }
            catch ( ExecutionException | TimeoutException e )
            {
                LOG.warnf( "The Miniserver neither answered nor closed the connection within %d ms of the cancellation of the token — not confirmed",
                           ( Long ) tokenCancelWaitMs );
                return TokenCancellation.NO_ANSWER;
            }

            if ( end.replyCode() != null )
            {
                if ( "200".equals( end.replyCode() ) )
                {
                    LOG.info( "Token cancelled on the Miniserver (it answered Code=200)" );
                    return TokenCancellation.CONFIRMED;
                }
                LOG.warnf( "The Miniserver refused to cancel the token (Code=%s) — it stays valid until it expires", end.replyCode() );
                return TokenCancellation.REFUSED;
            }
            if ( end.closeCode() != null && end.closeCode() == java.net.http.WebSocket.NORMAL_CLOSURE )
            {
                LOG.info( "Token cancelled on the Miniserver (it closed the connection: its way of answering a killtoken)" );
                return TokenCancellation.CONFIRMED;
            }
            LOG.warnf( "The connection ended (%s) before the Miniserver confirmed the cancellation of the token — not confirmed",
                       end.closeCode() == null ? "connection lost" : "close code " + end.closeCode() );
            return TokenCancellation.NO_ANSWER;
        }
        finally
        {
            session.cancelReply = null;
        }
    }

    /** Milliseconds left before {@code deadlineNanos} — at least one, so that
     *  it is always a valid timeout. */
    private static long millisLeft( long deadlineNanos )
    {
        return Math.max( 1L, TimeUnit.NANOSECONDS.toMillis( deadlineNanos - System.nanoTime() ) );
    }

    // ==========================================================================
    //  Helpers
    // ==========================================================================

    /** {@code LL.Code == "200"} (case-insensitive — Loxone alternates casing). */
    private boolean checkOk( JsonNode root )
    {
        JsonNode ll = root.path( "LL" );
        if ( ll.isMissingNode() || ll.isNull() )
        {
            return false;
        }
        String code = ll.path( "Code" ).asText( ll.path( "code" ).asText( "" ) );
        return "200".equals( code );
    }

    private String describe( JsonNode root )
    {
        JsonNode ll   = root.path( "LL" );
        String   code = ll.path( "Code" ).asText( ll.path( "code" ).asText( "?" ) );
        return "Code=" + code + " body=" + root.toString();
    }

    private static String decodeBase64( String value )
    {
        if ( value == null || value.isBlank() )
        {
            return "";
        }
        return new String( Base64.getDecoder().decode( value ), java.nio.charset.StandardCharsets.UTF_8 );
    }
}
