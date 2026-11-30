/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The watch on the line, in the transport: a Miniserver that vanishes sends
 * neither a Close frame nor an error — the transport must find it out from
 * the silence, end the connection itself and tell the session with close
 * code 1006.
 *
 * <p>Pure POJO test, like {@link JdkMiniserverWebSocketTest}: the transport
 * is driven directly with a fake {@link WebSocket}. The watch runs for real,
 * with short spans: a Ping after 60 ms of silence, the line lost after
 * 300 ms. (The rules themselves — when a Ping, when a loss — are tested
 * without waiting in {@link LineWatchTest}.)
 */
@DisplayName( "JdkMiniserverWebSocket — a silent line is probed, then ended with close code 1006" )
@Timeout( value = 20, unit = TimeUnit.SECONDS )
class JdkMiniserverWebSocketSilenceTest
{
    private static final Duration PING_AFTER = Duration.ofMillis( 60 );
    private static final Duration LOST_AFTER = Duration.ofMillis( 300 );
    /** Long enough for a line that should be lost to have been lost several times over. */
    private static final Duration WELL_PAST  = Duration.ofMillis( 1_000 );

    private JdkMiniserverWebSocket ws;

    private JdkMiniserverWebSocket transport()
    {
        ws = new JdkMiniserverWebSocket();
        ws.silenceLimits( PING_AFTER, LOST_AFTER );
        return ws;
    }

    @AfterEach
    void stop()
    {
        if ( ws != null )
        {
            ws.stopWatching();
        }
    }

    @Test
    @DisplayName( "nothing comes any more: Pings go out, then the session is told — closure 1006 — and the socket is dropped" )
    void silentLine_isPinged_thenEndedWithCode1006()
    {
        JdkMiniserverWebSocket transport = transport();
        FakeSocket             socket    = new FakeSocket();
        ClosureRecorder        session   = new ClosureRecorder( socket );
        transport.bind( session ).onOpen( socket );

        assertThat( transport.lineWatched() ).as( "not watched before the session asks" ).isFalse();
        long asked = System.nanoTime();
        transport.watchSilence( session );
        assertThat( transport.lineWatched() ).isTrue();

        await( () -> session.closes.get() > 0, Duration.ofSeconds( 10 ) );
        Duration took = Duration.ofNanos( System.nanoTime() - asked );

        assertThat( session.closes.get() ).as( "the session is told once" ).isEqualTo( 1 );
        assertThat( session.code ).as( "close code" ).isEqualTo( 1006 );
        assertThat( session.reason ).contains( "nothing received from the Miniserver for" );
        assertThat( took ).as( "not before the limit" ).isGreaterThanOrEqualTo( LOST_AFTER );
        assertThat( socket.pings.get() ).as( "Pings sent while the line was silent" ).isGreaterThanOrEqualTo( 2 );
        assertThat( session.errors.get() ).isZero();

        await( () -> socket.aborted, Duration.ofSeconds( 5 ) );
        assertThat( socket.aborted ).as( "socket dropped" ).isTrue();
        assertThat( socket.closeFrames.get() ).as( "no closing handshake with a peer that is gone" ).isZero();
        assertThat( transport.isOpen() ).isFalse();
        assertThat( session.socketWasDroppedWhenTold )
                .as( "the session is told first, the socket is dropped after" ).isFalse();
        assertThat( transport.lineWatched() ).as( "the watch ended with the connection" ).isFalse();
    }

    @Test
    @DisplayName( "a Miniserver that answers the Pings is there: the connection is kept" )
    void aMiniserverThatAnswersThePings_isNotLost() throws InterruptedException
    {
        JdkMiniserverWebSocket            transport = transport();
        FakeSocket                        socket    = new FakeSocket();
        ClosureRecorder                   session   = new ClosureRecorder( socket );
        JdkMiniserverWebSocket.JdkAdapter adapter   = transport.bind( session );
        adapter.onOpen( socket );
        socket.onPing = () -> adapter.onPong( socket, ByteBuffer.allocate( 0 ) );       // the Miniserver answers

        transport.watchSilence( session );
        Thread.sleep( WELL_PAST.toMillis() );

        assertThat( session.closes.get() ).as( "no closure reported" ).isZero();
        assertThat( socket.aborted ).isFalse();
        assertThat( transport.isOpen() ).isTrue();
        assertThat( socket.pings.get() ).as( "it was probed, since it sent nothing by itself" ).isGreaterThanOrEqualTo( 2 );
    }

    @Test
    @DisplayName( "text that keeps arriving is a sign of life: the connection is kept, though nobody answers the Pings" )
    void textArriving_keepsTheConnection() throws InterruptedException
    {
        // Wide spans: whether no Ping at all goes out while data flows is a
        // rule tested without waiting (LineWatchTest); here only the fact
        // that an arrival of text reaches the watch — and a thread of the
        // test held up for a moment must not look like a silent Miniserver.
        ws = new JdkMiniserverWebSocket();
        ws.silenceLimits( Duration.ofMillis( 200 ), Duration.ofMillis( 1_500 ) );
        FakeSocket                        socket  = new FakeSocket();
        ClosureRecorder                   session = new ClosureRecorder( socket );
        JdkMiniserverWebSocket.JdkAdapter adapter = ws.bind( session );
        adapter.onOpen( socket );
        ws.watchSilence( session );

        long until = System.nanoTime() + Duration.ofMillis( 4_000 ).toNanos();
        while ( System.nanoTime() < until )
        {
            adapter.onText( socket, "a state", true );
            Thread.sleep( 20 );
        }

        assertThat( session.closes.get() ).as( "no closure while states arrive" ).isZero();
        assertThat( socket.aborted ).isFalse();
        assertThat( ws.lineWatched() ).isTrue();
    }

    @Test
    @DisplayName( "a piece of a binary message counts as much as a whole one: the line is alive while a large message arrives" )
    void piecesOfAMessage_keepTheLineAlive() throws InterruptedException
    {
        ws = new JdkMiniserverWebSocket();
        ws.silenceLimits( Duration.ofMillis( 200 ), Duration.ofMillis( 1_500 ) );
        FakeSocket                        socket  = new FakeSocket();
        ClosureRecorder                   session = new ClosureRecorder( socket );
        JdkMiniserverWebSocket.JdkAdapter adapter = ws.bind( session );
        adapter.onOpen( socket );
        ws.watchSilence( session );

        long until = System.nanoTime() + Duration.ofMillis( 4_000 ).toNanos();
        while ( System.nanoTime() < until )
        {
            adapter.onBinary( socket, ByteBuffer.wrap( new byte[ 64 ] ), false );       // never the last piece
            Thread.sleep( 20 );
        }

        assertThat( session.closes.get() ).as( "no closure while the pieces arrive" ).isZero();
        assertThat( socket.aborted ).isFalse();
        assertThat( ws.lineWatched() ).isTrue();
    }

    @Test
    @DisplayName( "a line that goes silent after a text message was handled is found out just the same" )
    void aLineSilentAfterATextMessage_isStillFoundOut()
    {
        JdkMiniserverWebSocket            transport = transport();
        FakeSocket                        socket    = new FakeSocket();
        ClosureRecorder                   session   = new ClosureRecorder( socket );
        JdkMiniserverWebSocket.JdkAdapter adapter   = transport.bind( session );
        adapter.onOpen( socket );
        transport.watchSilence( session );

        // The session lives: a text is handled — and then nothing comes any more.
        adapter.onText( socket, "a state", true );
        await( () -> session.closes.get() > 0, Duration.ofSeconds( 10 ) );

        assertThat( session.closes.get() ).isEqualTo( 1 );
        assertThat( session.code ).isEqualTo( 1006 );
    }

    @Test
    @DisplayName( "a line that goes silent after a binary message was handled is found out just the same" )
    void aLineSilentAfterABinaryMessage_isStillFoundOut()
    {
        JdkMiniserverWebSocket            transport = transport();
        FakeSocket                        socket    = new FakeSocket();
        ClosureRecorder                   session   = new ClosureRecorder( socket );
        JdkMiniserverWebSocket.JdkAdapter adapter   = transport.bind( session );
        adapter.onOpen( socket );
        transport.watchSilence( session );

        // The session lives: a state table is handled — and then nothing comes any more.
        adapter.onBinary( socket, ByteBuffer.wrap( new byte[ 8 ] ), true );
        await( () -> session.closes.get() > 0, Duration.ofSeconds( 10 ) );

        assertThat( session.closes.get() ).isEqualTo( 1 );
        assertThat( session.code ).isEqualTo( 1006 );
    }

    @Test
    @DisplayName( "a message that takes long to handle is not a silence of the Miniserver: nothing can be received meanwhile, the connection is kept" )
    void slowHandling_isNotTakenForASilentMiniserver() throws Exception
    {
        JdkMiniserverWebSocket transport = transport();
        FakeSocket             socket    = new FakeSocket();
        // Handling one message takes 900 ms: three times the limit.
        ClosureRecorder session = new ClosureRecorder( socket )
        {
            @Override
            public void onText( String message )
            {
                try
                {
                    Thread.sleep( 900 );
                }
                catch ( InterruptedException e )
                {
                    Thread.currentThread().interrupt();
                }
            }
        };
        JdkMiniserverWebSocket.JdkAdapter adapter = transport.bind( session );
        adapter.onOpen( socket );
        // The Miniserver is there: its Pongs are received as soon as the
        // reader is free again — never while it is busy.
        java.util.concurrent.atomic.AtomicBoolean readerBusy = new java.util.concurrent.atomic.AtomicBoolean();
        socket.onPing = () ->
        {
            if ( !readerBusy.get() )
            {
                adapter.onPong( socket, ByteBuffer.allocate( 0 ) );
            }
        };
        transport.watchSilence( session );

        Thread reader = new Thread( () ->
        {
            readerBusy.set( true );
            adapter.onText( socket, "a message that is long to handle", true );
            readerBusy.set( false );
        }, "fake-reader" );
        reader.start();
        reader.join( 5_000 );
        Thread.sleep( WELL_PAST.toMillis() );

        assertThat( session.closes.get() ).as( "no closure: the Miniserver never stopped answering" ).isZero();
        assertThat( socket.aborted ).isFalse();
        assertThat( transport.lineWatched() ).isTrue();
    }

    @Test
    @DisplayName( "the watch stops with the connection: closed by the session ⇒ no Ping, no closure 1006 afterwards" )
    void watchStopsWhenTheConnectionIsClosed() throws InterruptedException
    {
        JdkMiniserverWebSocket transport = transport();
        FakeSocket             socket    = new FakeSocket();
        ClosureRecorder        session   = new ClosureRecorder( socket );
        transport.bind( session ).onOpen( socket );
        transport.watchSilence( session );

        transport.close( session, "operator disconnect" );
        assertThat( transport.lineWatched() ).as( "the watch ended with the connection" ).isFalse();
        int pingsAtClose = socket.pings.get();
        Thread.sleep( WELL_PAST.toMillis() );

        assertThat( session.closes.get() ).as( "no closure 1006 for a connection closed on purpose" ).isZero();
        assertThat( socket.pings.get() ).as( "no Ping after the close" ).isEqualTo( pingsAtClose );
    }

    @Test
    @DisplayName( "the watch stops with the connection: dropped by the session ⇒ no Ping, no closure 1006 afterwards" )
    void watchStopsWhenTheConnectionIsAborted() throws InterruptedException
    {
        JdkMiniserverWebSocket transport = transport();
        FakeSocket             socket    = new FakeSocket();
        ClosureRecorder        session   = new ClosureRecorder( socket );
        transport.bind( session ).onOpen( socket );
        transport.watchSilence( session );

        transport.abort( session );
        assertThat( transport.lineWatched() ).as( "the watch ended with the connection" ).isFalse();
        int pingsAtAbort = socket.pings.get();
        Thread.sleep( WELL_PAST.toMillis() );

        assertThat( session.closes.get() ).isZero();
        assertThat( socket.pings.get() ).isEqualTo( pingsAtAbort );
    }

    @Test
    @DisplayName( "the watch stops with the connection: closed by the Miniserver (restart announced) ⇒ that closure only, no closure 1006 seconds later" )
    void watchStopsWhenTheMiniserverClosesTheConnection() throws InterruptedException
    {
        JdkMiniserverWebSocket            transport = transport();
        FakeSocket                        socket    = new FakeSocket();
        ClosureRecorder                   session   = new ClosureRecorder( socket );
        JdkMiniserverWebSocket.JdkAdapter adapter   = transport.bind( session );
        adapter.onOpen( socket );
        transport.watchSilence( session );

        adapter.onClose( socket, 4007, "Miniserver is updating" );
        assertThat( transport.lineWatched() ).as( "the watch ended with the connection" ).isFalse();
        int pingsAtClose = socket.pings.get();
        Thread.sleep( WELL_PAST.toMillis() );

        assertThat( session.closes.get() ).as( "told once: the closure of the Miniserver" ).isEqualTo( 1 );
        assertThat( session.code ).isEqualTo( 4007 );
        assertThat( socket.pings.get() ).as( "no Ping after the closure" ).isEqualTo( pingsAtClose );
    }

    @Test
    @DisplayName( "the watch stops with the connection: transport error ⇒ no closure 1006 seconds later" )
    void watchStopsWhenTheTransportBreaks() throws InterruptedException
    {
        JdkMiniserverWebSocket            transport = transport();
        FakeSocket                        socket    = new FakeSocket();
        ClosureRecorder                   session   = new ClosureRecorder( socket );
        JdkMiniserverWebSocket.JdkAdapter adapter   = transport.bind( session );
        adapter.onOpen( socket );
        transport.watchSilence( session );

        adapter.onError( socket, new java.io.IOException( "Connection reset by peer" ) );
        assertThat( transport.lineWatched() ).as( "the watch ended with the connection" ).isFalse();
        Thread.sleep( WELL_PAST.toMillis() );

        assertThat( session.errors.get() ).isEqualTo( 1 );
        assertThat( session.closes.get() ).as( "no closure 1006 for a loss already reported" ).isZero();
    }

    @Test
    @DisplayName( "the late closure of a connection that was replaced does not stop the watch of the current one" )
    void lateClosureOfAReplacedConnection_leavesTheCurrentWatchAlone()
    {
        JdkMiniserverWebSocket            transport   = transport();
        FakeSocket                        firstSocket = new FakeSocket();
        ClosureRecorder                   first       = new ClosureRecorder( firstSocket );
        JdkMiniserverWebSocket.JdkAdapter replaced    = transport.bind( first );
        replaced.onOpen( firstSocket );

        FakeSocket                        secondSocket = new FakeSocket();
        ClosureRecorder                   second       = new ClosureRecorder( secondSocket );
        JdkMiniserverWebSocket.JdkAdapter live         = transport.bind( second );
        live.onOpen( secondSocket );
        secondSocket.onPing = () -> live.onPong( secondSocket, ByteBuffer.allocate( 0 ) );
        transport.watchSilence( second );
        assertThat( transport.lineWatched() ).isTrue();

        // What the JDK still reports for the first connection, long after.
        replaced.onClose( firstSocket, 1000, "normally closed" );
        replaced.onError( firstSocket, new java.io.IOException( "closed" ) );

        assertThat( transport.lineWatched() ).as( "the current connection is still watched" ).isTrue();
    }

    @Test
    @DisplayName( "a new connection is not ended by the watch of the previous one — and is not watched before its session asks" )
    void aNewConnection_isNotEndedByTheWatchOfThePreviousOne() throws InterruptedException
    {
        JdkMiniserverWebSocket transport   = transport();
        FakeSocket             firstSocket = new FakeSocket();
        ClosureRecorder        first       = new ClosureRecorder( firstSocket );
        transport.bind( first ).onOpen( firstSocket );
        transport.watchSilence( first );

        // Reconnection: a new connection takes the place of the first one.
        FakeSocket      secondSocket = new FakeSocket();
        ClosureRecorder second       = new ClosureRecorder( secondSocket );
        JdkMiniserverWebSocket.JdkAdapter replacing = transport.bind( second );
        assertThat( transport.lineWatched() ).as( "the watch of the first connection ended when it was replaced" ).isFalse();
        replacing.onOpen( secondSocket );
        Thread.sleep( WELL_PAST.toMillis() );

        assertThat( second.closes.get() ).as( "the new connection is not ended" ).isZero();
        assertThat( secondSocket.aborted ).isFalse();
        assertThat( secondSocket.pings.get() ).as( "its handshake is not disturbed by Pings" ).isZero();
        assertThat( first.closes.get() ).as( "the replaced connection gets no closure 1006 either" ).isZero();
        assertThat( transport.isOpen() ).isTrue();
    }

    @Test
    @DisplayName( "asked by a listener that does not own the connection ⇒ ignored" )
    void watchAskedByAnotherListener_isIgnored() throws InterruptedException
    {
        JdkMiniserverWebSocket transport = transport();
        FakeSocket             socket    = new FakeSocket();
        ClosureRecorder        owner     = new ClosureRecorder( socket );
        ClosureRecorder        stranger  = new ClosureRecorder( socket );
        transport.bind( owner ).onOpen( socket );

        transport.watchSilence( stranger );
        assertThat( transport.lineWatched() ).isFalse();
        Thread.sleep( WELL_PAST.toMillis() );

        assertThat( socket.pings.get() ).isZero();
        assertThat( owner.closes.get() ).isZero();
        assertThat( stranger.closes.get() ).isZero();
        assertThat( socket.aborted ).isFalse();
    }

    @Test
    @DisplayName( "lost-after-silence = 0 ⇒ the line is not watched" )
    void limitOfZero_lineNotWatched() throws InterruptedException
    {
        ws = new JdkMiniserverWebSocket();
        ws.silenceLimits( PING_AFTER, Duration.ZERO );
        FakeSocket      socket  = new FakeSocket();
        ClosureRecorder session = new ClosureRecorder( socket );
        ws.bind( session ).onOpen( socket );

        ws.watchSilence( session );
        assertThat( ws.lineWatched() ).isFalse();
        Thread.sleep( WELL_PAST.toMillis() );

        assertThat( socket.pings.get() ).isZero();
        assertThat( session.closes.get() ).isZero();
        assertThat( socket.aborted ).isFalse();
    }

    @Test
    @DisplayName( "asked twice for the same connection ⇒ one watch: no forgotten first watch that hears nothing and ends a connection that is alive" )
    void watchAskedTwice_leavesOneWatch() throws InterruptedException
    {
        JdkMiniserverWebSocket            transport = transport();
        FakeSocket                        socket    = new FakeSocket();
        ClosureRecorder                   session   = new ClosureRecorder( socket );
        JdkMiniserverWebSocket.JdkAdapter adapter   = transport.bind( session );
        adapter.onOpen( socket );
        socket.onPing = () -> adapter.onPong( socket, ByteBuffer.allocate( 0 ) );       // the Miniserver answers

        transport.watchSilence( session );
        transport.watchSilence( session );
        Thread.sleep( WELL_PAST.toMillis() );

        // A first watch left running would be told of no arrival any more:
        // it would find the line silent and end a connection that is alive.
        assertThat( session.closes.get() ).as( "the connection is alive: no closure" ).isZero();
        assertThat( socket.aborted ).isFalse();
        assertThat( transport.lineWatched() ).isTrue();
    }

    @Test
    @DisplayName( "a Ping span that leaves no time for an answer (1 s for a limit of 300 ms) is replaced by a third of the limit" )
    void pingSpanNotShorterThanTheLimit_isReplaced()
    {
        ws = new JdkMiniserverWebSocket();
        ws.silenceLimits( Duration.ofSeconds( 1 ), LOST_AFTER );
        FakeSocket      socket  = new FakeSocket();
        ClosureRecorder session = new ClosureRecorder( socket );
        ws.bind( session ).onOpen( socket );

        ws.watchSilence( session );
        await( () -> session.closes.get() > 0, Duration.ofSeconds( 10 ) );

        assertThat( session.code ).isEqualTo( 1006 );
        assertThat( socket.pings.get() ).as( "the Miniserver was asked before being given up" ).isGreaterThanOrEqualTo( 1 );
    }

    @Test
    @DisplayName( "a Ping that cannot be sent is not a verdict: the silence decides, at its limit" )
    void aPingThatCannotBeSent_isNotAVerdict()
    {
        JdkMiniserverWebSocket transport = transport();
        FakeSocket             socket    = new FakeSocket();
        socket.pingResult = CompletableFuture.failedFuture( new IllegalStateException( "a Ping is already on its way" ) );
        ClosureRecorder session = new ClosureRecorder( socket );
        transport.bind( session ).onOpen( socket );

        long asked = System.nanoTime();
        transport.watchSilence( session );
        await( () -> session.closes.get() > 0, Duration.ofSeconds( 10 ) );

        assertThat( Duration.ofNanos( System.nanoTime() - asked ) ).isGreaterThanOrEqualTo( LOST_AFTER );
        assertThat( session.code ).isEqualTo( 1006 );
        assertThat( session.errors.get() ).as( "nothing reported as an error" ).isZero();
    }

    @Test
    @DisplayName( "a tick that fails in an unforeseen way does not stop the watch: the silent line is still found out" )
    void unforeseenFailureInATick_doesNotStopTheWatch()
    {
        JdkMiniserverWebSocket transport = transport();
        FakeSocket             socket    = new FakeSocket();
        // Not a RuntimeException: nothing in the tick expects it. The
        // executor would drop the periodic task for good, silently.
        socket.pingFailsOnceWith = new NoClassDefFoundError( "simulated: a class could not be loaded on this thread" );
        ClosureRecorder session = new ClosureRecorder( socket );
        transport.bind( session ).onOpen( socket );

        transport.watchSilence( session );
        await( () -> session.closes.get() > 0, Duration.ofSeconds( 10 ) );

        assertThat( session.code ).isEqualTo( 1006 );
        assertThat( socket.pings.get() ).as( "the Ping whose send failed was attempted, and others after it" ).isGreaterThanOrEqualTo( 2 );
    }

    // ==========================================================================
    //  Helpers
    // ==========================================================================

    private static void await( BooleanSupplier condition, Duration timeout )
    {
        long deadline = System.nanoTime() + timeout.toNanos();
        while ( !condition.getAsBoolean() && System.nanoTime() < deadline )
        {
            try
            {
                Thread.sleep( 5 );
            }
            catch ( InterruptedException e )
            {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** The session side: records how the end of the connection is reported. */
    private static class ClosureRecorder implements MiniserverWebSocket.Listener
    {
        private final FakeSocket socket;
        final AtomicInteger      closes = new AtomicInteger();
        final AtomicInteger      errors = new AtomicInteger();
        volatile int             code;
        volatile String          reason;
        volatile Boolean         socketWasDroppedWhenTold;

        ClosureRecorder( FakeSocket socket )
        {
            this.socket = socket;
        }

        @Override public void onOpen() { }

        @Override public void onText( String message ) { }

        @Override public void onBinary( byte[] data ) { }

        @Override
        public void onClose( int statusCode, String reason )
        {
            this.socketWasDroppedWhenTold = socket.aborted;
            this.code   = statusCode;
            this.reason = reason;
            closes.incrementAndGet();
        }

        @Override public void onError( Throwable error ) { errors.incrementAndGet(); }
    }

    /** Minimal fake {@link WebSocket}: counts the Pings, records abort(). */
    private static final class FakeSocket implements WebSocket
    {
        final AtomicInteger                     pings       = new AtomicInteger();
        final AtomicInteger                     closeFrames = new AtomicInteger();
        volatile boolean                        aborted;
        /** Run at each Ping — what the peer does when it receives one. */
        volatile Runnable                       onPing;
        /** What a Ping send returns; a completed send by default. */
        volatile CompletableFuture< WebSocket > pingResult;
        /** Thrown by the next Ping only. */
        volatile Error                          pingFailsOnceWith;

        @Override
        public CompletableFuture< WebSocket > sendPing( ByteBuffer message )
        {
            pings.incrementAndGet();
            Error once = pingFailsOnceWith;
            if ( once != null )
            {
                pingFailsOnceWith = null;
                throw once;
            }
            Runnable peer = onPing;
            if ( peer != null )
            {
                peer.run();
            }
            CompletableFuture< WebSocket > result = pingResult;
            return result != null ? result : CompletableFuture.completedFuture( this );
        }

        @Override
        public void abort()
        {
            aborted = true;
        }

        @Override
        public CompletableFuture< WebSocket > sendClose( int statusCode, String reason )
        {
            closeFrames.incrementAndGet();
            return CompletableFuture.completedFuture( this );
        }

        @Override
        public CompletableFuture< WebSocket > sendText( CharSequence data, boolean last )
        {
            return CompletableFuture.completedFuture( this );
        }

        @Override
        public CompletableFuture< WebSocket > sendBinary( ByteBuffer data, boolean last )
        {
            return CompletableFuture.completedFuture( this );
        }

        @Override
        public CompletableFuture< WebSocket > sendPong( ByteBuffer message )
        {
            return CompletableFuture.completedFuture( this );
        }

        @Override
        public void request( long n )
        {
        }

        @Override
        public String getSubprotocol()
        {
            return "remotecontrol";
        }

        @Override
        public boolean isOutputClosed()
        {
            return aborted;
        }

        @Override
        public boolean isInputClosed()
        {
            return aborted;
        }
    }
}
