/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Guards the WebSocket-lifecycle fix for issue #31 (periodic reconnect leaking
 * the previous Miniserver socket): a reconnect must never overwrite a live
 * socket without tearing its TCP connection down, and a graceful close that
 * cannot complete (half-open link) must fall back to a hard {@code abort()}.
 *
 * <p>Also guards the "one connection at a time, and it knows its owner"
 * rules: a WebSocket that finishes opening after its connect was abandoned is
 * dropped on arrival, and an action meant for one connection never lands on
 * the next one.
 *
 * <p>Pure POJO test — drives {@link JdkMiniserverWebSocket} directly with a
 * fake {@link WebSocket}, no CDI and no real network.
 */
class JdkMiniserverWebSocketTest
{
    @Test
    @DisplayName( "close() falls back to abort() when the graceful close cannot complete (half-open link)" )
    void closeAbortsWhenGracefulCloseFails()
    {
        JdkMiniserverWebSocket ws   = new JdkMiniserverWebSocket();
        FakeWebSocket          fake = new FakeWebSocket();
        // sendClose never completes cleanly — models the Miniserver gone silent.
        fake.closeResult = CompletableFuture.failedFuture( new IllegalStateException( "no close reply" ) );
        ws.socket = fake;

        ws.close( "test" );

        assertThat( fake.aborted ).as( "TCP hard-aborted after graceful close failed" ).isTrue();
        assertThat( ws.socket ).as( "socket reference cleared" ).isNull();
    }

    @Test
    @DisplayName( "close(): the closing message is written and the Miniserver answers nothing ⇒ the connection is dropped after a moment, not left open" )
    void closeDropsAConnectionWhoseCloseIsNotAnswered()
    {
        JdkMiniserverWebSocket ws   = new JdkMiniserverWebSocket();
        FakeWebSocket          fake = new FakeWebSocket();
        // Written without an error — and nobody reads it: no closure ever comes back.
        fake.closeResult = CompletableFuture.completedFuture( fake );
        ws.closeAnswerWait( Duration.ofMillis( 300 ) );
        ws.bind( new RecordingListener() ).onOpen( fake );

        long start = System.nanoTime();
        ws.close( "test" );
        Duration took = Duration.ofNanos( System.nanoTime() - start );

        assertThat( fake.closeCalls ).as( "the closing message was sent first" ).isEqualTo( 1 );
        assertThat( fake.aborted ).as( "connection dropped although the closing message was written" ).isTrue();
        assertThat( took ).as( "the answer was waited for" ).isGreaterThanOrEqualTo( Duration.ofMillis( 280 ) );
        assertThat( ws.socket ).isNull();
    }

    @Test
    @DisplayName( "close(): the Miniserver answers the closing message ⇒ no wait beyond its answer, and the listener is told of the closure" )
    void closeDoesNotWaitOnceTheMiniserverAnswered() throws Exception
    {
        JdkMiniserverWebSocket            ws       = new JdkMiniserverWebSocket();
        RecordingListener                 listener = new RecordingListener();
        FakeWebSocket                     fake     = new FakeWebSocket();
        fake.closeResult = CompletableFuture.completedFuture( fake );
        ws.closeAnswerWait( Duration.ofSeconds( 20 ) );
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );
        adapter.onOpen( fake );

        // The answer of the Miniserver arrives on a thread of the JDK, while
        // close() holds the transport.
        Thread reader = new Thread( () ->
        {
            try
            {
                Thread.sleep( 150 );
            }
            catch ( InterruptedException e )
            {
                return;
            }
            adapter.onClose( fake, WebSocket.NORMAL_CLOSURE, "normally closed" );
        }, "jdk-reader" );
        reader.start();

        long start = System.nanoTime();
        ws.close( "test" );
        Duration took = Duration.ofNanos( System.nanoTime() - start );
        reader.join( 5_000 );

        assertThat( took ).as( "close() returned with the answer, far before the limit of 20 s" ).isLessThan( Duration.ofSeconds( 5 ) );
        assertThat( fake.aborted ).as( "dropping a connection that has ended does nothing — and is done in every case" ).isTrue();
        assertThat( listener.closeCodes ).as( "the closure of the Miniserver reached the listener" )
                                         .containsExactly( WebSocket.NORMAL_CLOSURE );
    }

    @Test
    @DisplayName( "close(): the Miniserver had closed first ⇒ nothing is waited for" )
    void closeAfterTheMiniserverClosed_doesNotWait()
    {
        JdkMiniserverWebSocket            ws      = new JdkMiniserverWebSocket();
        FakeWebSocket                     fake    = new FakeWebSocket();
        fake.closeResult = CompletableFuture.completedFuture( fake );
        ws.closeAnswerWait( Duration.ofSeconds( 20 ) );
        JdkMiniserverWebSocket.JdkAdapter adapter = ws.bind( new RecordingListener() );
        adapter.onOpen( fake );
        adapter.onClose( fake, WebSocket.NORMAL_CLOSURE, "normally closed" );      // e.g. after a killtoken

        long start = System.nanoTime();
        ws.close( "test" );

        assertThat( Duration.ofNanos( System.nanoTime() - start ) ).isLessThan( Duration.ofSeconds( 5 ) );
        assertThat( fake.aborted ).isTrue();
    }

    @Test
    @DisplayName( "a reconnect aborts a lingering previous socket instead of leaking it" )
    void abortsLingeringSocketBeforeReconnect()
    {
        JdkMiniserverWebSocket ws   = new JdkMiniserverWebSocket();
        FakeWebSocket          fake = new FakeWebSocket();
        ws.socket = fake;

        // The first thing connect() does on a reconnect.
        ws.abortLingeringSocket();

        assertThat( fake.aborted ).as( "previous socket hard-closed before reconnecting" ).isTrue();
        assertThat( ws.socket ).isNull();
    }

    @Test
    @DisplayName( "abortLingeringSocket() is a no-op when there is no socket" )
    void abortLingeringSocketIsNoOpWhenAbsent()
    {
        JdkMiniserverWebSocket ws = new JdkMiniserverWebSocket();
        ws.socket = null;

        ws.abortLingeringSocket();   // must not throw

        assertThat( ws.socket ).isNull();
    }

    // ==========================================================================
    //  A WebSocket that opens too late must never come to life
    // ==========================================================================

    @Test
    @DisplayName( "normal case: the socket that opens for the current connect is published and its listener is told" )
    void openForCurrentConnect_isPublished()
    {
        JdkMiniserverWebSocket ws       = new JdkMiniserverWebSocket();
        RecordingListener      listener = new RecordingListener();
        FakeWebSocket          fake     = new FakeWebSocket();

        ws.bind( listener ).onOpen( fake );

        assertThat( ws.socket ).isSameAs( fake );
        assertThat( listener.opened ).isEqualTo( 1 );
        assertThat( fake.aborted ).isFalse();
    }

    @Test
    @DisplayName( "close() while the connect is still in flight ⇒ the socket that opens afterwards is aborted, its listener never called" )
    void openAfterClose_isAborted()
    {
        JdkMiniserverWebSocket            ws       = new JdkMiniserverWebSocket();
        RecordingListener                 listener = new RecordingListener();
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );

        // Operator disconnect while the WebSocket upgrade is on its way.
        ws.close( "operator disconnect" );

        FakeWebSocket late = new FakeWebSocket();
        adapter.onOpen( late );

        assertThat( late.aborted ).as( "late socket hard-closed" ).isTrue();
        assertThat( ws.socket ).as( "never published" ).isNull();
        assertThat( listener.opened ).as( "handshake never started" ).isZero();
    }

    @Test
    @DisplayName( "a newer connect replaces an older one still in flight ⇒ the older socket is aborted and cannot replace the live one" )
    void openOfSupersededConnect_cannotReplaceTheLiveSocket()
    {
        JdkMiniserverWebSocket            ws            = new JdkMiniserverWebSocket();
        RecordingListener                 firstListener = new RecordingListener();
        RecordingListener                 liveListener  = new RecordingListener();
        JdkMiniserverWebSocket.JdkAdapter first         = ws.bind( firstListener );
        JdkMiniserverWebSocket.JdkAdapter second        = ws.bind( liveListener );

        FakeWebSocket live = new FakeWebSocket();
        second.onOpen( live );
        FakeWebSocket late = new FakeWebSocket();
        first.onOpen( late );          // the first upgrade completes after the second

        assertThat( ws.socket ).as( "the live connection is untouched" ).isSameAs( live );
        assertThat( live.aborted ).isFalse();
        assertThat( late.aborted ).isTrue();
        assertThat( firstListener.opened ).isZero();
        assertThat( liveListener.opened ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "bind() for a new connect aborts the socket of the previous connection first (issue #31 guard kept)" )
    void bindAbortsThePreviousSocket()
    {
        JdkMiniserverWebSocket ws       = new JdkMiniserverWebSocket();
        FakeWebSocket          previous = new FakeWebSocket();
        ws.bind( new RecordingListener() ).onOpen( previous );

        ws.bind( new RecordingListener() );

        assertThat( previous.aborted ).isTrue();
        assertThat( ws.socket ).isNull();
    }

    @Test
    @DisplayName( "bind() for an attempt that has ended meanwhile ⇒ refused, and the connection in place — the one of a newer attempt — is left alone: socket, owner, line watch" )
    void bindForAnAttemptThatHasEnded_leavesTheConnectionInPlace()
    {
        JdkMiniserverWebSocket ws    = new JdkMiniserverWebSocket();
        ws.silenceLimits( Duration.ofSeconds( 20 ), Duration.ofSeconds( 60 ) );
        RecordingListener      newer = new RecordingListener();
        FakeWebSocket          live  = new FakeWebSocket();
        ws.bind( newer ).onOpen( live );
        ws.watchSilence( newer );
        try
        {
            // The thread of an older attempt reaches the transport only now:
            // the operator has disconnected and connected again meanwhile.
            RecordingListener ended = new RecordingListener();
            ended.wanted = false;

            assertThatThrownBy( () -> ws.bind( ended ) )
                    .isInstanceOf( SessionException.class )
                    .hasMessageContaining( "ended meanwhile" );

            assertThat( live.aborted ).as( "the connection of the newer attempt was not dropped" ).isFalse();
            assertThat( ws.socket ).isSameAs( live );
            assertThat( ws.lineWatched() ).as( "its line is still watched" ).isTrue();
            ws.sendText( newer, "still its connection" );
            assertThat( live.sent ).containsExactly( "still its connection" );
        }
        finally
        {
            ws.abort( newer );          // ends the watch
        }
    }

    // ==========================================================================
    //  An action meant for one connection never lands on the next one
    // ==========================================================================

    @Test
    @DisplayName( "close(owner): closes the owner's connection, ignores a connection that belongs to another listener" )
    void closeIsBoundToItsOwner()
    {
        JdkMiniserverWebSocket ws       = new JdkMiniserverWebSocket();
        RecordingListener      previous = new RecordingListener();
        RecordingListener      live     = new RecordingListener();
        FakeWebSocket          socket   = new FakeWebSocket();
        socket.closeResult = CompletableFuture.completedFuture( socket );
        ws.closeAnswerWait( Duration.ofMillis( 50 ) );
        ws.bind( live ).onOpen( socket );

        // Teardown of a previous connection arriving late: must not touch the live one.
        ws.close( previous, "late teardown of the previous connection" );
        assertThat( ws.socket ).isSameAs( socket );
        assertThat( socket.closeCalls ).isZero();

        ws.close( live, "its own close" );
        assertThat( socket.closeCalls ).isEqualTo( 1 );
        assertThat( ws.socket ).isNull();
    }

    @Test
    @DisplayName( "sendText(owner): sends on the owner's connection, refuses when the transport belongs to another listener" )
    void sendIsBoundToItsOwner()
    {
        JdkMiniserverWebSocket ws       = new JdkMiniserverWebSocket();
        RecordingListener      previous = new RecordingListener();
        RecordingListener      live     = new RecordingListener();
        FakeWebSocket          socket   = new FakeWebSocket();
        ws.bind( live ).onOpen( socket );

        assertThatThrownBy( () -> ws.sendText( previous, "frame of the previous handshake" ) )
                .isInstanceOf( SessionException.class )
                .hasMessageContaining( "replaced" );
        assertThat( socket.sent ).isEmpty();

        ws.sendText( live, "frame of this handshake" );
        assertThat( socket.sent ).containsExactly( "frame of this handshake" );
    }

    @Test
    @DisplayName( "abort(owner): drops the owner's socket at once, without the closing handshake; ignores another listener's" )
    void abortIsImmediateAndBoundToItsOwner()
    {
        JdkMiniserverWebSocket ws       = new JdkMiniserverWebSocket();
        RecordingListener      previous = new RecordingListener();
        RecordingListener      live     = new RecordingListener();
        FakeWebSocket          socket   = new FakeWebSocket();
        ws.bind( live ).onOpen( socket );

        ws.abort( previous );
        assertThat( socket.aborted ).isFalse();
        assertThat( ws.socket ).isSameAs( socket );

        ws.abort( live );
        assertThat( socket.aborted ).isTrue();
        assertThat( socket.closeCalls ).as( "no Close frame: the peer is not answering" ).isZero();
        assertThat( ws.socket ).isNull();

        // …and when the abort comes while the connect is still in flight, the
        // socket that opens afterwards is dropped on arrival.
        JdkMiniserverWebSocket.JdkAdapter inFlight = ws.bind( live );
        ws.abort( live );
        FakeWebSocket late = new FakeWebSocket();
        inFlight.onOpen( late );
        assertThat( late.aborted ).isTrue();
        assertThat( ws.socket ).isNull();
        assertThat( live.opened ).as( "only the first connection ever reached its listener" ).isEqualTo( 1 );
    }

    // ==========================================================================
    //  The callbacks arrive on threads of the JDK, which carry the JDK's class
    //  loader. The program's code must see its own (see AppThreads).
    // ==========================================================================

    @Test
    @DisplayName( "every callback reaches the listener with the program's class loader, and the JDK thread gets its own back" )
    void callbacksRunWithTheProgramClassLoader() throws Exception
    {
        JdkMiniserverWebSocket            ws       = new JdkMiniserverWebSocket();
        ClassLoaderRecorder               listener = new ClassLoaderRecorder();
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );
        FakeWebSocket                     fake     = new FakeWebSocket();

        // A class loader that knows nothing of the program, like the one the
        // workers of the JDK HTTP client carry in the packaged jar.
        ClassLoader                    foreign   = new ClassLoader( null ) { };
        AtomicReference< ClassLoader > afterward = new AtomicReference<>();
        Thread jdkWorker = new Thread( () ->
        {
            adapter.onOpen( fake );
            adapter.onText( fake, "text", true );
            adapter.onBinary( fake, ByteBuffer.wrap( new byte[]{ 1 } ), true );
            adapter.onClose( fake, 1000, "bye" );
            adapter.onError( fake, new IllegalStateException( "transport error" ) );
            afterward.set( Thread.currentThread().getContextClassLoader() );
        }, "fake-jdk-worker" );
        jdkWorker.setContextClassLoader( foreign );
        jdkWorker.start();
        jdkWorker.join( 5_000 );

        assertThat( listener.calls ).containsExactly( "open", "text", "binary", "close", "error" );
        assertThat( listener.loaders )
                .as( "class loader seen by the listener in each callback" )
                .hasSize( 5 )
                .containsOnly( JdkMiniserverWebSocket.class.getClassLoader() );
        assertThat( afterward.get() ).as( "the JDK thread keeps its own loader afterwards" ).isSameAs( foreign );
    }

    @Test
    @DisplayName( "a listener that throws is told through onError — still with the program's class loader" )
    void failingListenerIsReportedWithTheProgramClassLoader() throws Exception
    {
        JdkMiniserverWebSocket ws       = new JdkMiniserverWebSocket();
        ClassLoaderRecorder    listener = new ClassLoaderRecorder();
        listener.failOnText = true;
        JdkMiniserverWebSocket.JdkAdapter adapter = ws.bind( listener );
        FakeWebSocket                     fake    = new FakeWebSocket();

        Thread jdkWorker = new Thread( () -> adapter.onText( fake, "text", true ), "fake-jdk-worker" );
        jdkWorker.setContextClassLoader( new ClassLoader( null ) { } );
        jdkWorker.start();
        jdkWorker.join( 5_000 );

        assertThat( listener.calls ).containsExactly( "text", "error" );
        assertThat( listener.loaders ).containsOnly( JdkMiniserverWebSocket.class.getClassLoader() );
    }

    // ==========================================================================
    //  What the transport puts together is bounded: never past the ceiling of
    //  the connection, nor — when the header check is strict — past the length
    //  the header just before it announced.
    // ==========================================================================

    private static final int VALUES    = 2;
    private static final int TEXT      = 0;
    private static final int FILE      = 1;
    private static final int KEEPALIVE = 6;

    /** An 8-byte message header: identifier, info byte (1 = estimated), announced length. */
    private static ByteBuffer header( int identifier, int info, int length )
    {
        return ByteBuffer.allocate( 8 ).order( java.nio.ByteOrder.LITTLE_ENDIAN )
                         .put( ( byte ) 0x03 ).put( ( byte ) identifier ).put( ( byte ) info ).put( ( byte ) 0 )
                         .putInt( length ).flip();
    }

    private static ByteBuffer bytes( int size )
    {
        return ByteBuffer.wrap( new byte[ size ] );
    }

    @Test
    @DisplayName( "a message that arrives in pieces is handed over once, whole" )
    void piecesArePutTogether()
    {
        JdkMiniserverWebSocket            ws       = new JdkMiniserverWebSocket();
        MessageRecorder                   listener = new MessageRecorder();
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );
        FakeWebSocket                     fake     = new FakeWebSocket();

        adapter.onText( fake, "{\"LL\":", false );
        adapter.onText( fake, "{\"Code\":", false );
        adapter.onText( fake, "\"200\"}}", true );
        adapter.onBinary( fake, header( VALUES, 0, 48 ), true );
        adapter.onBinary( fake, bytes( 20 ), false );
        adapter.onBinary( fake, bytes( 20 ), false );
        adapter.onBinary( fake, bytes( 8 ), true );

        // 6 + 8 + 7 characters; 20 + 20 + 8 bytes.
        assertThat( listener.events ).containsExactly( "text 21 chars", "binary 8 bytes", "binary 48 bytes" );
    }

    @Test
    @DisplayName( "binary message that grows past the length its header announced ⇒ dropped while it is received; the next one is handed over" )
    void binaryPastItsAnnouncedLength_isDropped()
    {
        JdkMiniserverWebSocket            ws       = new JdkMiniserverWebSocket();
        MessageRecorder                   listener = new MessageRecorder();
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );
        FakeWebSocket                     fake     = new FakeWebSocket();

        adapter.onBinary( fake, header( VALUES, 0, 24 ), true );
        adapter.onBinary( fake, bytes( 16 ), false );
        adapter.onBinary( fake, bytes( 16 ), false );       // 32 > 24: nothing more is kept
        adapter.onBinary( fake, bytes( 16 ), true );
        adapter.onBinary( fake, header( VALUES, 0, 24 ), true );
        adapter.onBinary( fake, bytes( 24 ), true );

        assertThat( listener.events ).containsExactly(
                "binary 8 bytes",
                "dropped binary: 48 received, 24 allowed, past the announced length",
                "binary 8 bytes",
                "binary 24 bytes" );
    }

    @Test
    @DisplayName( "text message that grows past the length its header announced ⇒ dropped" )
    void textPastItsAnnouncedLength_isDropped()
    {
        JdkMiniserverWebSocket            ws       = new JdkMiniserverWebSocket();
        MessageRecorder                   listener = new MessageRecorder();
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );
        FakeWebSocket                     fake     = new FakeWebSocket();

        adapter.onBinary( fake, header( TEXT, 0, 10 ), true );
        adapter.onText( fake, "0123456", false );
        adapter.onText( fake, "789A", true );                // 11 characters > 10 bytes announced

        assertThat( listener.events ).containsExactly(
                "binary 8 bytes",
                "dropped text: 11 received, 10 allowed, past the announced length" );
    }

    @Test
    @DisplayName( "message that grows past the ceiling of the connection ⇒ dropped, with or without a header; the next one is handed over" )
    void messagePastTheCeiling_isDropped()
    {
        JdkMiniserverWebSocket ws = new JdkMiniserverWebSocket();
        ws.messageLimits( 1_000, true );
        MessageRecorder                   listener = new MessageRecorder();
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );
        FakeWebSocket                     fake     = new FakeWebSocket();

        // No header at all before it.
        adapter.onText( fake, "x".repeat( 600 ), false );
        adapter.onText( fake, "x".repeat( 600 ), true );
        // Announced larger than the ceiling: the ceiling decides.
        adapter.onBinary( fake, header( FILE, 0, 5_000 ), true );
        adapter.onBinary( fake, bytes( 800 ), false );
        adapter.onBinary( fake, bytes( 800 ), true );
        adapter.onText( fake, "small", true );

        assertThat( listener.events ).containsExactly(
                "dropped text: 1200 received, 1000 allowed, past the ceiling",
                "binary 8 bytes",
                "dropped binary: 1600 received, 1000 allowed, past the ceiling",
                "text 5 chars" );
    }

    @Test
    @DisplayName( "a header is never held against the message before it: after a header alone (keepalive answer, length 0) the next header passes" )
    void headerAfterAHeaderThatAnnouncedNothing_passes()
    {
        JdkMiniserverWebSocket            ws       = new JdkMiniserverWebSocket();
        MessageRecorder                   listener = new MessageRecorder();
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );
        FakeWebSocket                     fake     = new FakeWebSocket();

        adapter.onBinary( fake, header( KEEPALIVE, 0, 0 ), true );
        adapter.onBinary( fake, header( VALUES, 0, 24 ), true );
        adapter.onBinary( fake, bytes( 24 ), true );

        assertThat( listener.events ).containsExactly( "binary 8 bytes", "binary 8 bytes", "binary 24 bytes" );
    }

    @Test
    @DisplayName( "an estimated header announces no exact size ⇒ only the ceiling applies to the message that follows" )
    void estimatedHeader_onlyTheCeilingApplies()
    {
        JdkMiniserverWebSocket            ws       = new JdkMiniserverWebSocket();
        MessageRecorder                   listener = new MessageRecorder();
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );
        FakeWebSocket                     fake     = new FakeWebSocket();

        adapter.onBinary( fake, header( FILE, 1, 10 ), true );
        adapter.onText( fake, "x".repeat( 50 ), true );

        assertThat( listener.events ).containsExactly( "binary 8 bytes", "text 50 chars" );
    }

    @Test
    @DisplayName( "header-check=observe ⇒ a message larger than announced still reaches the session: only the ceiling applies" )
    void observe_onlyTheCeilingApplies()
    {
        JdkMiniserverWebSocket ws = new JdkMiniserverWebSocket();
        ws.messageLimits( 1_000, false );
        MessageRecorder                   listener = new MessageRecorder();
        JdkMiniserverWebSocket.JdkAdapter adapter  = ws.bind( listener );
        FakeWebSocket                     fake     = new FakeWebSocket();

        adapter.onBinary( fake, header( VALUES, 0, 24 ), true );
        adapter.onBinary( fake, bytes( 48 ), true );
        adapter.onBinary( fake, header( VALUES, 0, 24 ), true );
        adapter.onBinary( fake, bytes( 1_001 ), true );

        assertThat( listener.events ).containsExactly(
                "binary 8 bytes",
                "binary 48 bytes",
                "binary 8 bytes",
                "dropped binary: 1001 received, 1000 allowed, past the ceiling" );
    }

    /** Records what the transport hands over, and what it says it dropped. */
    private static final class MessageRecorder implements MiniserverWebSocket.Listener
    {
        final List< String > events = new CopyOnWriteArrayList<>();

        @Override public void onOpen() { }

        @Override public void onText( String message ) { events.add( "text " + message.length() + " chars" ); }

        @Override public void onBinary( byte[] data ) { events.add( "binary " + data.length + " bytes" ); }

        @Override public void onClose( int statusCode, String reason ) { }

        @Override public void onError( Throwable error ) { events.add( "error " + error ); }

        @Override
        public void onMessageDropped( String kind, long received, long allowed, boolean overAnnouncedLength )
        {
            events.add( "dropped " + kind + ": " + received + " received, " + allowed + " allowed, past the "
                        + ( overAnnouncedLength ? "announced length" : "ceiling" ) );
        }
    }

    /** Records, for each callback, the context class loader the listener sees. */
    private static final class ClassLoaderRecorder implements MiniserverWebSocket.Listener
    {
        final List< String >      calls   = new CopyOnWriteArrayList<>();
        final List< ClassLoader > loaders = new CopyOnWriteArrayList<>();
        volatile boolean          failOnText;

        private void record( String call )
        {
            calls.add( call );
            loaders.add( Thread.currentThread().getContextClassLoader() );
        }

        @Override public void onOpen() { record( "open" ); }

        @Override public void onText( String message )
        {
            record( "text" );
            if ( failOnText )
            {
                throw new IllegalStateException( "listener failure" );
            }
        }

        @Override public void onBinary( byte[] data ) { record( "binary" ); }

        @Override public void onClose( int statusCode, String reason ) { record( "close" ); }

        @Override public void onError( Throwable error ) { record( "error" ); }
    }

    /** Counts {@code onOpen}; the other callbacks are not exercised here. */
    private static final class RecordingListener implements MiniserverWebSocket.Listener
    {
        int                   opened     = 0;
        final List< Integer > closeCodes = new CopyOnWriteArrayList<>();
        /** What the attempt of this listener answers to the transport. */
        volatile boolean      wanted     = true;

        @Override public boolean stillWanted() { return wanted; }

        @Override public void onOpen() { opened++; }

        @Override public void onText( String message ) { }

        @Override public void onBinary( byte[] data ) { }

        @Override public void onClose( int statusCode, String reason ) { closeCodes.add( statusCode ); }

        @Override public void onError( Throwable error ) { }
    }

    // ==========================================================================
    //  Minimal fake java.net.http.WebSocket — records abort(), controls close()
    // ==========================================================================

    private static final class FakeWebSocket implements WebSocket
    {
        volatile boolean                        aborted     = false;
        CompletableFuture< WebSocket >          closeResult = CompletableFuture.completedFuture( null );
        final List< String >                    sent        = new ArrayList<>();
        int                                     closeCalls  = 0;

        @Override
        public void abort()
        {
            aborted = true;
        }

        @Override
        public CompletableFuture< WebSocket > sendClose( int statusCode, String reason )
        {
            closeCalls++;
            return closeResult;
        }

        @Override
        public CompletableFuture< WebSocket > sendText( CharSequence data, boolean last )
        {
            sent.add( data.toString() );
            return CompletableFuture.completedFuture( this );
        }

        @Override
        public CompletableFuture< WebSocket > sendBinary( ByteBuffer data, boolean last )
        {
            return CompletableFuture.completedFuture( this );
        }

        @Override
        public CompletableFuture< WebSocket > sendPing( ByteBuffer message )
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
