/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import com.sun.net.httpserver.HttpServer;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverApiConnectorSetCommand;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverApiConnectorSetCommandEvent;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommand;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommandEvent;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommandResponseEvent;
import com.quaddan.iot.loxmq.miniserver.crypto.LoxoneCryptoService;
import com.quaddan.iot.loxmq.miniserver.message.BinaryStatesDecoder;
import com.quaddan.iot.loxmq.miniserver.message.MessageGate;
import com.quaddan.iot.loxmq.miniserver.message.MessageGateAccess;
import com.quaddan.iot.loxmq.miniserver.message.ValueStatesEvent;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Drives {@link SessionOrchestrator} through the full handshake using a
 * fake {@link MiniserverWebSocket} and an embedded HTTP server
 * (for the {@code getkey2} step which the orchestrator does over HTTP).
 *
 * <h3>Why a fake WS instead of an embedded server</h3>
 * The JDK doesn't ship an embedded WebSocket server; spinning one up
 * (Jetty/Vert.x/Tyrus) would add a test dep and make the test slower.
 * The {@link MiniserverWebSocket} interface was designed exactly for this
 * test seam — production injects {@link JdkMiniserverWebSocket}, the test
 * swaps in {@link FakeMiniserverWebSocket} via {@link QuarkusMock}.
 *
 * <h3>Test fixture: pre-loaded RSA key</h3>
 * The orchestrator refuses to connect if {@code LoxoneCryptoService.hasPublicKey()}
 * is false. Each test calls {@link #primeCrypto()} in {@code @BeforeEach}
 * to load a fresh public key — analogous to what the bootstrap
 * orchestrator would have done in production.
 */
@QuarkusTest
@TestProfile( SessionOrchestratorTest.FakeMiniserverProfile.class )
@TestMethodOrder( MethodOrderer.OrderAnnotation.class )     // only to run the shutdown test last — see there
@DisplayName( "SessionOrchestrator — full handshake with fake WS + embedded HTTP server" )
class SessionOrchestratorTest
{
    /** Fixed port — embedded HTTP server for the getkey2 step. */
    private static final int        HTTP_PORT        = 19997;
    private static       HttpServer httpServer;
    private static       String     keyAndSaltResponseBody;
    private static       int        keyAndSaltStatus = 200;
    /** Run by the embedded HTTP server while it handles a request — lets a
     *  test make something happen "in the middle" of a handshake step or of
     *  a token refresh (both call the Miniserver over HTTP). */
    private static volatile Runnable duringHttpCall;
    /** The paths asked of the embedded HTTP server during the current test.
     *  Other requests than the ones under test arrive there too: a session
     *  that becomes RUNNING starts its diagnostics (SD-card self-test). */
    private static final List< String > httpPaths = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Handshake deadline pinned by the test profile. */
    private static final java.time.Duration HANDSHAKE_TIMEOUT = java.time.Duration.ofSeconds( 2 );

    @Inject
    io.micrometer.core.instrument.MeterRegistry meterRegistry;

    @Inject
    SessionOrchestrator orchestrator;

    @Inject
    CommandSender commandSender;

    @Inject
    SessionTracker tracker;

    @Inject
    LoxoneCryptoService crypto;

    @Inject
    LoxApp3Cache loxApp3Cache;

    @Inject
    Event< MiniserverCommandEvent > commandBus;

    @Inject
    Event< MiniserverApiConnectorSetCommandEvent > apiSetBus;

    @Inject
    CommandResponseRecorder responseRecorder;

    @Inject
    ReconnectScheduler reconnectScheduler;

    @Inject
    BinaryStatesDecoder decoder;

    @Inject
    MessageGate gate;

    @Inject
    ValueStatesRecorder valueRecorder;

    @Inject
    KeepAliveScheduler keepAlive;

    @Inject
    TokenRefreshScheduler tokenRefreshScheduler;

    /** RSA pair whose public half is loaded into the crypto service — the
     *  private half lets a test read the session key out of a keyexchange. */
    private KeyPair rsaPair;

    /** Production WS impl is swapped for a fake captured here for assertions. */
    private FakeMiniserverWebSocket fakeWs;

    /** Isolated cache dir for this test class — prevents cross-test contamination. */
    private static final java.nio.file.Path TEST_CACHE_DIR =
            java.nio.file.Path.of( System.getProperty( "java.io.tmpdir" ),
                                   "loxone-session-test-" + System.nanoTime() );

    public static class FakeMiniserverProfile implements QuarkusTestProfile
    {
        @Override
        public Map< String, String > getConfigOverrides()
        {
            // Point HTTP at the embedded server. secure=false so the orchestrator
            // uses ws:// (matched by FakeMiniserverWebSocket). Cache dir is
            // pinned to /tmp/loxone-session-test-<nano> so the LoxAPP3 cache
            // starts EMPTY for this test class (avoids cross-class contamination
            // with LoxApp3CacheTest which writes to a different /tmp path).
            return Map.of(
                    "loxone.miniserver.connection.host", "127.0.0.1",
                    "loxone.miniserver.connection.port", String.valueOf( HTTP_PORT ),
                    "loxone.miniserver.connection.secure", "false",
                    "loxone.miniserver.security.credentials.user", "YWRtaW4=",        // Base64("admin")
                    "loxone.miniserver.security.credentials.password", "cGFzc3dvcmQ=",    // Base64("password")
                    "loxone.miniserver.cache.directory", TEST_CACHE_DIR.toString(),
                    // Short handshake deadline so the "Miniserver stops answering
                    // half-way" test does not have to wait the default 30 s. The
                    // scripted handshakes complete in milliseconds.
                    "loxone.miniserver.connection.ws.handshake-timeout", HANDSHAKE_TIMEOUT.toString()
                         );
        }
    }

    @BeforeAll
    static void startHttp() throws IOException
    {
        httpServer = HttpServer.create( new InetSocketAddress( "127.0.0.1", HTTP_PORT ), 0 );
        httpServer.createContext( "/", exchange ->
        {
            httpPaths.add( exchange.getRequestURI().getPath() );
            Runnable hook = duringHttpCall;
            if ( hook != null )
            {
                duringHttpCall = null;      // one shot
                hook.run();
            }
            String body    = keyAndSaltResponseBody != null ? keyAndSaltResponseBody : "missing";
            byte[] payload = body.getBytes( StandardCharsets.UTF_8 );
            exchange.sendResponseHeaders( keyAndSaltStatus, payload.length );
            try ( OutputStream os = exchange.getResponseBody() )
            {
                os.write( payload );
            }
        } );
        httpServer.start();
    }

    @AfterAll
    static void stopHttp()
    {
        if ( httpServer != null )
        { httpServer.stop( 0 ); }
    }

    @BeforeEach
    void perTestSetup()
    {
        // Ensure cache is empty between tests so happyPathCacheMiss is
        // ACTUALLY a cache miss every run (otherwise a previous test's
        // stored lastModified value would trigger a cache HIT — wrong
        // codepath, wrong outbound frame count).
        loxApp3Cache.clear();

        fakeWs = new FakeMiniserverWebSocket();
        // Replace the production JdkMiniserverWebSocket with our fake.
        // QuarkusMock requires the mock to be assignable from the bean's
        // CONCRETE type — so the fake extends JdkMiniserverWebSocket
        // (not just implements MiniserverWebSocket). The @PostConstruct of
        // the parent will still run (allocating an HttpClient we'll never
        // use), but that's a cheap one-time cost per test class boot.
        QuarkusMock.installMockForType( fakeWs, JdkMiniserverWebSocket.class );
        keyAndSaltResponseBody = """
                                 {"LL":{"control":"dev/sys/getkey2/YWRtaW4=","value":\
                                 {"key":"0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF",\
                                 "salt":"DEADBEEF","hashAlg":"SHA256"},"code":"200"}}""";
        keyAndSaltStatus       = 200;
        duringHttpCall         = null;
        httpPaths.clear();
        orchestrator.killTokenOnClose( true );
        orchestrator.tokenCancelWait( java.time.Duration.ofMillis( SessionOrchestrator.TOKEN_CANCEL_WAIT_MS ) );
        MessageGateAccess.enforce( gate, true );
        primeCrypto();
        tracker.transition( SessionState.DISCONNECTED );
    }

    @AfterEach
    void perTestCleanup()
    {
        orchestrator.disconnect( "test teardown" );
        tracker.transition( SessionState.DISCONNECTED );
    }

    private void primeCrypto()
    {
        try
        {
            KeyPairGenerator g = KeyPairGenerator.getInstance( "RSA" );
            g.initialize( 2048 );
            rsaPair = g.generateKeyPair();
            crypto.loadPublicKey( Base64.getEncoder().encodeToString( rsaPair.getPublic().getEncoded() ) );
        }
        catch ( Exception e )
        {
            throw new RuntimeException( e );
        }
    }

    // ==========================================================================
    //  Happy path
    // ==========================================================================

    @Test
    @DisplayName( "full handshake (cache miss): keyexchange → getkey2 → getjwt → version → file → status → RUNNING" )
    void happyPathCacheMiss()
    {
        // Compute the Loxone validUntil for "1 day from now": seconds since 2009-01-01 UTC.
        long validUntil = ChronoUnit.SECONDS.between(
                LocalDateTime.of( 2009, 1, 1, 0, 0, 0 ).atZone( ZoneId.of( "UTC" ) ).toInstant(),
                java.time.Instant.now().plusSeconds( 86_400 ) );

        // Scripted responses the fake WS will deliver in order:
        //  1. keyexchange ack
        //  2. token reply
        //  3. LoxAPPversion3 reply (some lastModified timestamp, doesn't match cache → miss)
        //  4. LoxAPP3.json (full structure file)
        //  5. enablebinstatusupdate ack
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sys/keyexchange/...","value":"ack","Code":"200"}}""" );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sys/getjwt/...","value":\
                           {"token":"abc.def.ghi","key":"0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF",\
                           "validUntil":%d,"tokenRights":4,"unsecurePass":false},"Code":"200"}}""".formatted( validUntil ) );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sps/LoxAPPversion3","value":"2026-05-18 12:00:00","Code":"200"}}""" );
        fakeWs.queueReply( """
                           {"lastModified":"2026-05-18 12:00:00","fixture":"fake LoxAPP3.json contents"}""" );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sps/enablebinstatusupdate","value":"1","Code":"200"}}""" );

        MiniserverToken token = orchestrator.connectAndWait( 5 );

        assertThat( token.token() ).isEqualTo( "abc.def.ghi" );
        assertThat( token.tokenRights() ).isEqualTo( 4 );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( tracker.token() ).isPresent();
        assertThat( tracker.connectedAt() ).isPresent();

        // 5 outbound frames in order — covers the full handshake.
        assertThat( fakeWs.outboundFrames() ).hasSize( 5 );
        assertThat( fakeWs.outboundFrames().get( 0 ) ).startsWith( "jdev/sys/keyexchange/" );
        assertThat( fakeWs.outboundFrames().get( 1 ) ).startsWith( "jdev/sys/enc/" );          // encrypted getjwt
        assertThat( fakeWs.outboundFrames().get( 2 ) ).isEqualTo( "jdev/sps/LoxAPPversion3" );
        assertThat( fakeWs.outboundFrames().get( 3 ) ).isEqualTo( "data/LoxAPP3.json" );
        assertThat( fakeWs.outboundFrames().get( 4 ) ).isEqualTo( "jdev/sps/enablebinstatusupdate" );
    }

    // ==========================================================================
    //  Reconnect after an ESTABLISHED session dies (Miniserver reboot)
    // ==========================================================================

    @Test
    @DisplayName( "onError on a RUNNING session (TCP reset) ⇒ DISCONNECTED + reconnect scheduled" )
    void onError_onRunningSession_schedulesReconnect()
    {
        driveToRunning();
        // Reaching RUNNING resets the backoff counter.
        assertThat( reconnectScheduler.attemptCount() ).isZero();

        // Abrupt transport death — the JDK WS reports this via onError, NOT a
        // clean onClose frame. Before the fix this left the session FAILED
        // with no reconnect scheduled (operator had to reconnect by hand).
        fakeWs.fireError( new java.io.IOException( "Connection reset by peer" ) );

        assertThat( tracker.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( reconnectScheduler.attemptCount() ).isGreaterThan( 0 );
        assertThat( tracker.lastError() ).as( "why the session was lost" )
                                         .hasValue( "WS error: Connection reset by peer" );

        reconnectScheduler.cancel(); // don't let the pending attempt fire during teardown
    }

    @Test
    @DisplayName( "the transport is asked to watch the line once the session is established — not while the handshake is in progress" )
    void establishedSession_asksTheTransportToWatchTheLine()
    {
        // Half-way through a handshake: the getjwt gets no answer.
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        orchestrator.connect();
        assertThat( tracker.state() ).isEqualTo( SessionState.AWAITING_TOKEN_REPLY );
        assertThat( fakeWs.watched ).as( "during the handshake" ).isEmpty();
        orchestrator.disconnect( "test: handshake left unfinished" );

        driveToRunning();

        assertThat( fakeWs.watched ).as( "once established: asked once, for this connection" )
                                    .containsExactly( fakeWs.listener() );
    }

    @Test
    @DisplayName( "the Miniserver vanished (closure 1006 from the transport) on a RUNNING session ⇒ DISCONNECTED, reconnection planned at once (NORMAL), nothing sent to the dead line" )
    void lineLost_onRunningSession_schedulesReconnect()
    {
        driveToRunning();
        assertThat( reconnectScheduler.attemptCount() ).isZero();
        int sentBefore = fakeWs.outboundFrames().size();

        // What the transport reports when nothing came for too long: it has
        // already dropped the socket.
        fakeWs.fireClose( 1006, "nothing received from the Miniserver for 10.2 s" );

        assertThat( tracker.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( reconnectScheduler.isReconnectPending() ).isTrue();
        assertThat( reconnectScheduler.attemptCount() ).isEqualTo( 1 );
        assertThat( reconnectScheduler.lastPlannedPolicy() ).isEqualTo( LoxoneCloseCode.ReconnectPolicy.NORMAL );
        assertThat( reconnectScheduler.lastPlannedDelay() ).as( "first attempt about a second later" )
                                                           .isLessThanOrEqualTo( java.time.Duration.ofSeconds( 2 ) );
        assertThat( fakeWs.outboundFrames() ).as( "no closing handshake, no command on a line that is gone" )
                                             .hasSize( sentBefore );
        assertThat( fakeWs.closeReasons ).as( "the transport dropped the socket itself" ).isEmpty();
        assertThat( tracker.lastError() ).as( "why the session was lost — what the miniserver_status topic tells" )
                                         .hasValue( "nothing received from the Miniserver for 10.2 s (close code 1006)" );

        reconnectScheduler.cancel();
    }

    @Test
    @DisplayName( "closure of a RUNNING session with a code and no text ⇒ the reason kept is what the code means, with the code" )
    void closureWithoutText_onRunningSession_keepsTheMeaningOfTheCode()
    {
        driveToRunning();

        fakeWs.fireClose( 4007, "" );

        assertThat( tracker.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( tracker.lastError() ).hasValueSatisfying( why ->
                assertThat( why ).startsWith( LoxoneCloseCode.MINISERVER_UPDATING.message() )
                                 .endsWith( "(close code 4007)" ) );

        reconnectScheduler.cancel();
    }

    @Test
    @DisplayName( "the reason of a loss is forgotten when the next attempt starts, and gone once the session is back" )
    void reasonOfALoss_doesNotOutliveIt()
    {
        driveToRunning();
        fakeWs.fireClose( 1006, "nothing received from the Miniserver for 10.2 s" );
        assertThat( tracker.lastError() ).isPresent();
        reconnectScheduler.cancel();

        loxApp3Cache.clear();       // the script of driveToRunning() sends the structure file again
        driveToRunning();

        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( tracker.lastError() ).isEmpty();
    }

    @Test
    @DisplayName( "onConnectionDead on a RUNNING session (a keepalive that could not be written) ⇒ DISCONNECTED + reconnect scheduled" )
    void onConnectionDead_onRunningSession_schedulesReconnect()
    {
        driveToRunning();
        assertThat( reconnectScheduler.attemptCount() ).isZero();

        orchestrator.onConnectionDead( "keepalive send failed (test)" );

        assertThat( tracker.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( reconnectScheduler.attemptCount() ).isGreaterThan( 0 );
        assertThat( tracker.lastError() ).hasValue( "connection broken: keepalive send failed (test)" );

        reconnectScheduler.cancel();
    }

    @Test
    @DisplayName( "onConnectionDead when NOT running ⇒ no-op (no reconnect scheduled)" )
    void onConnectionDead_whenNotRunning_isNoOp()
    {
        tracker.transition( SessionState.DISCONNECTED );
        int before = reconnectScheduler.attemptCount();

        orchestrator.onConnectionDead( "spurious call while not connected" );

        assertThat( tracker.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( reconnectScheduler.attemptCount() ).isEqualTo( before );
    }

    /** Drive a full handshake to RUNNING via scripted replies (same script as
     *  {@link #happyPathCacheMiss()}). Leaves the session RUNNING with the
     *  reconnect backoff reset to zero. */
    private void driveToRunning()
    {
        long validUntil = ChronoUnit.SECONDS.between(
                LocalDateTime.of( 2009, 1, 1, 0, 0, 0 ).atZone( ZoneId.of( "UTC" ) ).toInstant(),
                java.time.Instant.now().plusSeconds( 86_400 ) );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sys/keyexchange/...","value":"ack","Code":"200"}}""" );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sys/getjwt/...","value":\
                           {"token":"abc.def.ghi","key":"0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF",\
                           "validUntil":%d,"tokenRights":4,"unsecurePass":false},"Code":"200"}}""".formatted( validUntil ) );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sps/LoxAPPversion3","value":"2026-05-18 12:00:00","Code":"200"}}""" );
        fakeWs.queueReply( """
                           {"lastModified":"2026-05-18 12:00:00","fixture":"fake LoxAPP3.json contents"}""" );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sps/enablebinstatusupdate","value":"1","Code":"200"}}""" );
        orchestrator.connectAndWait( 5 );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
    }

    // ==========================================================================
    //  Failure paths
    // ==========================================================================

    @Test
    @DisplayName( "keyexchange rejected (non-200) → FAILED + clear message" )
    void keyExchangeRejected()
    {
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sys/keyexchange/...","value":"forbidden","Code":"401"}}""" );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .hasMessageContaining( "keyexchange rejected" )
                .hasMessageContaining( "Code=401" );

        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( tracker.lastError() ).hasValueSatisfying( e -> assertThat( e ).contains( "keyexchange" ) );
    }

    @Test
    @DisplayName( "getkey2 HTTP 503 → FAILED, getjwt never sent" )
    void getkey2HttpFailure()
    {
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sys/keyexchange/...","value":"ack","Code":"200"}}""" );
        keyAndSaltStatus       = 503;
        keyAndSaltResponseBody = "service unavailable";

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .hasMessageContaining( "getkey2 failed" );

        // Only the keyexchange frame should have been sent.
        assertThat( fakeWs.outboundFrames() ).hasSize( 1 );
        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
    }

    @Test
    @DisplayName( "getjwt reply missing token field → FAILED with parse message" )
    void getjwtMissingFields()
    {
        long validUntil = ChronoUnit.SECONDS.between(
                LocalDateTime.of( 2009, 1, 1, 0, 0, 0 ).atZone( ZoneId.of( "UTC" ) ).toInstant(),
                java.time.Instant.now().plusSeconds( 3600 ) );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sys/keyexchange/...","value":"ack","Code":"200"}}""" );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sys/getjwt/...","value":\
                           {"validUntil":%d,"tokenRights":4,"unsecurePass":false},"Code":"200"}}""".formatted( validUntil ) );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .hasMessageContaining( "missing required field" );

        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
    }

    @Test
    @DisplayName( "connect without bootstrap (no public key) → immediate failure" )
    void connectWithoutBootstrap()
    {
        // Override @BeforeEach's primeCrypto: we want crypto in a fresh boot
        // state. The simplest way without adding a public clear() to the prod
        // bean is to just create a NEW CryptoService instance via reflection —
        // which is also overkill for this test. Instead, we install a Mock
        // crypto where hasPublicKey() returns false.
        QuarkusMock.installMockForType(
                new LoxoneCryptoService()
                {
                    @Override
                    public boolean hasPublicKey() { return false; }
                },
                LoxoneCryptoService.class );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .hasMessageContaining( "Public key not loaded" );

        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
    }

    // ==========================================================================
    //  Outbound commands + command responses
    // ==========================================================================

    /** Poll until the condition holds or the timeout elapses. Inbound command
     *  dispatch runs on a dedicated worker thread, so outbound frames appear
     *  asynchronously. */
    private static void awaitUntil( java.util.function.BooleanSupplier cond, java.time.Duration timeout )
    {
        long deadline = System.nanoTime() + timeout.toNanos();
        while ( System.nanoTime() < deadline && !cond.getAsBoolean() )
        {
            try { Thread.sleep( 5 ); }
            catch ( InterruptedException e ) { Thread.currentThread().interrupt(); return; }
        }
    }

    /** Drives the orchestrator through the happy-path handshake so the
     *  session reaches RUNNING. Returns nothing — the caller asserts on
     *  fakeWs.outboundFrames() / tracker.state() afterwards. */
    private void runHandshakeToRunning()
    {
        queueHandshakeReplies();
        orchestrator.connectAndWait( 5 );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
    }

    private static final String KEYEXCHANGE_ACK = """
                                                  {"LL":{"control":"jdev/sys/keyexchange/...","value":"ack","Code":"200"}}""";

    private static String tokenReply()
    {
        return """
               {"LL":{"control":"jdev/sys/getjwt/...","value":\
               {"token":"abc.def.ghi","key":"0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF",\
               "validUntil":%d,"tokenRights":4,"unsecurePass":false},"Code":"200"}}""".formatted( loxoneSecondsFromNow( 86_400 ) );
    }

    /** The five replies of a complete handshake (cache-miss path), in order. */
    private void queueHandshakeReplies()
    {
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( tokenReply() );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sps/LoxAPPversion3","value":"2026-05-18 12:00:00","Code":"200"}}""" );
        fakeWs.queueReply( """
                           {"lastModified":"2026-05-18 12:00:00","fixture":"fake LoxAPP3.json contents"}""" );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sps/enablebinstatusupdate","value":"1","Code":"200"}}""" );
    }

    private static final String KEYEXCHANGE_REJECTED = """
                                                       {"LL":{"control":"jdev/sys/keyexchange/...","value":"forbidden","Code":"401"}}""";

    /** A handshake that fails at its first step (keyexchange rejected). */
    private void failAHandshake()
    {
        fakeWs.queueReply( KEYEXCHANGE_REJECTED );
        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) ).isInstanceOf( SessionException.class );
        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
    }

    @Test
    @DisplayName( "MiniserverCommandEvent in RUNNING → encrypted jdev/sys/enc/ frame sent" )
    void commandEventInRunning_sendsEncryptedFrame()
    {
        runHandshakeToRunning();
        int beforeCount = fakeWs.outboundFrames().size();

        commandBus.fire( new MiniserverCommandEvent(
                new MiniserverCommand( "1072755d-024f-4540-ffff112233445566/AI1", "on" ) ) );

        // Dispatch is async (dedicated worker) — await the outbound frame.
        awaitUntil( () -> fakeWs.outboundFrames().size() >= beforeCount + 1, java.time.Duration.ofSeconds( 2 ) );
        assertThat( fakeWs.outboundFrames() ).hasSize( beforeCount + 1 );
        String sent = fakeWs.outboundFrames().get( beforeCount );
        assertThat( sent ).startsWith( "jdev/sys/enc/" );
    }

    @Test
    @DisplayName( "MiniserverApiConnectorSetCommandEvent in RUNNING → encrypted SET frame sent" )
    void apiSetEventInRunning_sendsEncryptedFrame()
    {
        runHandshakeToRunning();
        int beforeCount = fakeWs.outboundFrames().size();

        apiSetBus.fire( new MiniserverApiConnectorSetCommandEvent(
                new MiniserverApiConnectorSetCommand( "VTI-LumiereBureau", "Lico", "Lc1", "Pulse" ) ) );

        awaitUntil( () -> fakeWs.outboundFrames().size() >= beforeCount + 1, java.time.Duration.ofSeconds( 2 ) );
        assertThat( fakeWs.outboundFrames() ).hasSize( beforeCount + 1 );
        assertThat( fakeWs.outboundFrames().get( beforeCount ) ).startsWith( "jdev/sys/enc/" );
    }

    @Test
    @DisplayName( "MiniserverCommandEvent while NOT in RUNNING ⇒ dropped (no outbound frame)" )
    void commandEventBeforeRunning_isDropped()
    {
        // Tracker stays at DISCONNECTED (no handshake driven). The dispatch
        // worker checks RUNNING at send time and drops (DROP-NOT-RUNNING) —
        // no outbound frame. Wait a bounded window for a (would-be-buggy)
        // frame to appear; it must not.
        int beforeCount = fakeWs.outboundFrames().size();
        io.micrometer.core.instrument.Counter notRunning =
                meterRegistry.find( "binding.mqtt.inbound.dropped" ).tag( "reason", "not_running" ).counter();
        double droppedBefore = notRunning.count();

        commandBus.fire( new MiniserverCommandEvent(
                new MiniserverCommand( "any-uuid", "on" ) ) );
        awaitUntil( () -> fakeWs.outboundFrames().size() > beforeCount, java.time.Duration.ofMillis( 300 ) );
        assertThat( fakeWs.outboundFrames() ).hasSize( beforeCount );

        // The drop is visible to the operator: counted under its own reason.
        awaitUntil( () -> notRunning.count() > droppedBefore, java.time.Duration.ofSeconds( 2 ) );
        assertThat( notRunning.count() - droppedBefore ).isEqualTo( 1d );
    }

    @Test
    @DisplayName( "command in RUNNING that the connection does not take ⇒ counted as not sent, the session stays up" )
    void commandThatCannotBeSent_isCounted()
    {
        runHandshakeToRunning();
        int beforeCount = fakeWs.outboundFrames().size();
        io.micrometer.core.instrument.Counter sendFailed =
                meterRegistry.find( "binding.mqtt.inbound.dropped" ).tag( "reason", "send_failed" ).counter();
        double failedBefore = sendFailed.count();

        fakeWs.failNextSend = true;
        commandBus.fire( new MiniserverCommandEvent( new MiniserverCommand( "uuid-1", "on" ) ) );

        awaitUntil( () -> sendFailed.count() > failedBefore, java.time.Duration.ofSeconds( 2 ) );
        assertThat( sendFailed.count() - failedBefore ).isEqualTo( 1d );
        assertThat( fakeWs.outboundFrames() ).hasSize( beforeCount );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );

        // The next command goes through: one failure is not the end of anything.
        commandBus.fire( new MiniserverCommandEvent( new MiniserverCommand( "uuid-1", "off" ) ) );
        awaitUntil( () -> fakeWs.outboundFrames().size() > beforeCount, java.time.Duration.ofSeconds( 2 ) );
        assertThat( fakeWs.outboundFrames() ).hasSize( beforeCount + 1 );
        assertThat( sendFailed.count() - failedBefore ).isEqualTo( 1d );
    }

    @Test
    @DisplayName( "burst of commands in RUNNING ⇒ all dispatched (no loss within capacity), encrypted" )
    void commandBurst_allDispatched()
    {
        runHandshakeToRunning();
        int beforeCount = fakeWs.outboundFrames().size();
        int n           = 5;

        for ( int i = 0; i < n; i++ )
        {
            commandBus.fire( new MiniserverCommandEvent(
                    new MiniserverCommand( "burst-uuid-" + i, "on" ) ) );
        }

        awaitUntil( () -> fakeWs.outboundFrames().size() >= beforeCount + n, java.time.Duration.ofSeconds( 3 ) );
        assertThat( fakeWs.outboundFrames() ).hasSize( beforeCount + n );
        assertThat( fakeWs.outboundFrames().subList( beforeCount, beforeCount + n ) )
                .allMatch( frame -> frame.startsWith( "jdev/sys/enc/" ) );
    }

    @Test
    @DisplayName( "sendCommand (REST/Commands-page path) in RUNNING ⇒ SENT + encrypted frame (synchronous)" )
    void sendCommand_inRunning_sent()
    {
        runHandshakeToRunning();
        int before = fakeWs.outboundFrames().size();

        CommandSender.SendResult result = commandSender.sendCommand( "uuid-1", "on" );

        // Synchronous on the caller thread (not the async MQTT queue) — frame is there immediately.
        assertThat( result ).isEqualTo( CommandSender.SendResult.SENT );
        assertThat( fakeWs.outboundFrames() ).hasSize( before + 1 );
        assertThat( fakeWs.outboundFrames().get( before ) ).startsWith( "jdev/sys/enc/" );
    }

    @Test
    @DisplayName( "sendCommand when NOT running ⇒ NOT_RUNNING, no frame" )
    void sendCommand_notRunning()
    {
        tracker.transition( SessionState.DISCONNECTED );
        int before = fakeWs.outboundFrames().size();

        CommandSender.SendResult result = commandSender.sendCommand( "uuid-1", "on" );

        assertThat( result ).isEqualTo( CommandSender.SendResult.NOT_RUNNING );
        assertThat( fakeWs.outboundFrames() ).hasSize( before );
    }

    @Test
    @DisplayName( "text frame in RUNNING state ⇒ MiniserverCommandResponseEvent fired (verbatim)" )
    void textFrameInRunning_firesCommandResponseEvent()
    {
        runHandshakeToRunning();
        responseRecorder.clear();

        // Queue a synthetic command-response reply and trigger its delivery
        // by sending any text on the fake WS (sendText delivers one queued
        // reply per call; the WS reader thread invokes the listener's
        // onText, which in RUNNING state hits the new default branch
        // → commandResponseEvent.fire).
        String reply = "{\"LL\":{\"control\":\"jdev/sps/io/abc/on\",\"value\":\"1\",\"Code\":\"200\"}}";
        fakeWs.queueReply( reply );
        // sendText is the trigger: any frame works. Use a no-op style frame.
        fakeWs.sendText( "test-trigger" );

        assertThat( responseRecorder.responses ).hasSize( 1 );
        assertThat( responseRecorder.responses.get( 0 ).response() ).isEqualTo( reply );
    }

    // ==========================================================================
    //  Token refresh — the session stays RUNNING for the whole exchange
    // ==========================================================================

    /** {@code jdev/sys/getkey} reply served by the embedded HTTP server while a
     *  refresh is prepared (the orchestrator fetches the hash key over HTTP). */
    private static final String GETKEY_BODY = """
                                              {"LL":{"control":"dev/sys/getkey","value":\
                                              "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF","Code":"200"}}""";

    private static final String COMMAND_REPLY =
            "{\"LL\":{\"control\":\"jdev/sps/io/abc/on\",\"value\":\"1\",\"Code\":\"200\"}}";

    private static long loxoneSecondsFromNow( long seconds )
    {
        return ChronoUnit.SECONDS.between(
                LocalDateTime.of( 2009, 1, 1, 0, 0, 0 ).atZone( ZoneId.of( "UTC" ) ).toInstant(),
                java.time.Instant.now().plusSeconds( seconds ) );
    }

    /** 8-byte binary message header announcing {@code identifier} + payload length. */
    private static byte[] binaryHeader( int identifier, int payloadLength )
    {
        return ByteBuffer.allocate( 8 ).order( ByteOrder.LITTLE_ENDIAN )
                         .put( ( byte ) 0x03 ).put( ( byte ) identifier ).put( ( byte ) 0 ).put( ( byte ) 0 )
                         .putInt( payloadLength ).array();
    }

    /** A value-states payload with one entry (16-byte UUID + double). */
    private static byte[] oneValueState( double value )
    {
        return ByteBuffer.allocate( 24 ).order( ByteOrder.LITTLE_ENDIAN )
                         .putInt( 0x11223344 ).putShort( ( short ) 0 ).putShort( ( short ) 0 )
                         .put( new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } )
                         .putDouble( value ).array();
    }

    @Test
    @DisplayName( "token refresh ⇒ stays RUNNING; states + command answers keep flowing; the reply updates the token and is NOT forwarded" )
    void tokenRefresh_keepsRunning_andRoutesTheReply()
    {
        runHandshakeToRunning();
        java.time.Instant connectedAt = tracker.connectedAt().orElseThrow();
        responseRecorder.clear();
        valueRecorder.clear();
        keyAndSaltResponseBody = GETKEY_BODY;

        // No reply queued on the fake WS: the refresh is "on its way".
        orchestrator.refreshToken();

        // 1. The session did not leave RUNNING.
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        String refreshFrame = fakeWs.outboundFrames().getLast();
        assertThat( refreshFrame ).startsWith( "jdev/sys/enc/" );

        // 2. A state update arriving meanwhile is decoded, not dropped.
        fakeWs.fireBinary( binaryHeader( 2, 24 ) );
        fakeWs.fireBinary( oneValueState( 42.0 ) );
        awaitUntil( () -> valueRecorder.count() == 1, java.time.Duration.ofSeconds( 2 ) );
        assertThat( valueRecorder.count() ).isEqualTo( 1 );

        // 3. A command answer arriving meanwhile is forwarded — it is not
        //    mistaken for the refresh reply, and the token is untouched.
        fakeWs.fireText( COMMAND_REPLY );
        assertThat( responseRecorder.responses ).hasSize( 1 );
        assertThat( tracker.token().orElseThrow().token() ).isEqualTo( "abc.def.ghi" );

        // 4. The refresh reply itself: the Miniserver echoes the encrypted
        //    command as `control`. It updates the token…
        fakeWs.fireText( """
                         {"LL":{"control":"%s","value":{"token":"new.jwt.token","validUntil":%d,\
                         "tokenRights":4,"unsecurePass":false},"Code":"200"}}"""
                                 .formatted( refreshFrame, loxoneSecondsFromNow( 172_800 ) ) );

        assertThat( tracker.token().orElseThrow().token() ).isEqualTo( "new.jwt.token" );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        // …is NOT forwarded (it carries the new token)…
        assertThat( responseRecorder.responses ).hasSize( 1 );
        // …and "connected since" is not reset by a refresh.
        assertThat( tracker.connectedAt() ).contains( connectedAt );
    }

    @Test
    @DisplayName( "refresh reply whose control cannot be read ⇒ still recognised by its shape while a refresh is pending" )
    void tokenRefresh_replyRecognisedByShape_whenControlUnreadable()
    {
        runHandshakeToRunning();
        responseRecorder.clear();
        keyAndSaltResponseBody = GETKEY_BODY;

        orchestrator.refreshToken();
        fakeWs.fireText( """
                         {"LL":{"control":"dev/sys/enc/not-decryptable","value":{"token":"new.jwt.token",\
                         "validUntil":%d,"tokenRights":4,"unsecurePass":false},"Code":"200"}}"""
                                 .formatted( loxoneSecondsFromNow( 172_800 ) ) );

        assertThat( tracker.token().orElseThrow().token() ).isEqualTo( "new.jwt.token" );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( responseRecorder.responses ).isEmpty();
    }

    @Test
    @DisplayName( "token refresh rejected by the Miniserver ⇒ old token kept, session stays RUNNING" )
    void tokenRefresh_rejected_keepsOldToken()
    {
        runHandshakeToRunning();
        responseRecorder.clear();
        keyAndSaltResponseBody = GETKEY_BODY;

        orchestrator.refreshToken();
        String refreshFrame = fakeWs.outboundFrames().getLast();
        fakeWs.fireText( """
                         {"LL":{"control":"%s","value":"","Code":"401"}}""".formatted( refreshFrame ) );

        assertThat( tracker.token().orElseThrow().token() ).isEqualTo( "abc.def.ghi" );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( responseRecorder.responses ).isEmpty();
    }

    @Test
    @DisplayName( "reply to a token command (killtoken) on a RUNNING session ⇒ never forwarded" )
    void tokenCommandReply_isNotForwarded()
    {
        runHandshakeToRunning();
        responseRecorder.clear();

        // Echoed without the leading "j", as the Miniserver often does.
        fakeWs.fireText( """
                         {"LL":{"control":"dev/sys/killtoken/ABCDEF0123/admin","value":"","Code":"200"}}""" );

        assertThat( responseRecorder.responses ).isEmpty();
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
    }

    // ==========================================================================
    //  One bad frame must never bring an established session down
    // ==========================================================================

    @Test
    @DisplayName( "text frame that is not JSON on a RUNNING session ⇒ stays RUNNING, forwarded as is, no reconnect" )
    void nonJsonTextFrame_onRunning_doesNotTearDown()
    {
        runHandshakeToRunning();
        responseRecorder.clear();

        fakeWs.fireText( "<html>not json</html>" );

        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( reconnectScheduler.attemptCount() ).isZero();
        assertThat( responseRecorder.responses ).hasSize( 1 );
        assertThat( responseRecorder.responses.get( 0 ).response() ).isEqualTo( "<html>not json</html>" );
    }

    @Test
    @DisplayName( "a command-response observer that throws ⇒ session stays RUNNING, no reconnect" )
    void failingObserver_onRunning_doesNotTearDown()
    {
        runHandshakeToRunning();
        responseRecorder.clear();
        responseRecorder.failNext = true;

        fakeWs.fireText( COMMAND_REPLY );

        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( reconnectScheduler.attemptCount() ).isZero();

        // …and the next frame goes through normally.
        fakeWs.fireText( COMMAND_REPLY );
        assertThat( responseRecorder.responses ).hasSize( 1 );
    }

    @Test
    @DisplayName( "undecodable binary frame on a RUNNING session ⇒ stays RUNNING, no reconnect, failure counted" )
    void undecodableBinaryFrame_onRunning_doesNotTearDown()
    {
        runHandshakeToRunning();
        long failuresBefore = decoder.decodingFailures();

        // A daytimer table that announces one 24-byte entry but carries 2 bytes.
        byte[] truncated = ByteBuffer.allocate( 16 + 8 + 4 + 2 ).order( ByteOrder.LITTLE_ENDIAN )
                                     .putInt( 0x11223344 ).putShort( ( short ) 0 ).putShort( ( short ) 0 )
                                     .put( new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } )
                                     .putDouble( 19.0 ).putInt( 1 ).put( new byte[ 2 ] ).array();
        fakeWs.fireBinary( binaryHeader( 4, truncated.length ) );
        fakeWs.fireBinary( truncated );

        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( reconnectScheduler.attemptCount() ).isZero();
        assertThat( decoder.decodingFailures() ).isEqualTo( failuresBefore + 1 );
    }

    @Test
    @DisplayName( "state table that does not match its header on a RUNNING session ⇒ not decoded, counted, stays RUNNING" )
    void tableThatDoesNotMatchItsHeader_onRunning_isDroppedAndTheSessionStaysUp()
    {
        runHandshakeToRunning();
        valueRecorder.clear();
        long mismatchesBefore = gate.mismatches();
        long failuresBefore   = decoder.decodingFailures();

        // 48 bytes announced, 24 received — a well-formed table of one value all the same.
        fakeWs.fireBinary( binaryHeader( 2, 48 ) );
        fakeWs.fireBinary( oneValueState( 42.0 ) );
        // The next pair is fine: it is decoded, and its value is the only one to arrive.
        fakeWs.fireBinary( binaryHeader( 2, 24 ) );
        fakeWs.fireBinary( oneValueState( 7.0 ) );
        awaitUntil( () -> valueRecorder.values().contains( 7.0 ), java.time.Duration.ofSeconds( 2 ) );

        assertThat( valueRecorder.values() ).as( "tables decoded, in order" ).containsExactly( 7.0 );
        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore + 1 );
        assertThat( decoder.decodingFailures() ).isEqualTo( failuresBefore + 1 );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( reconnectScheduler.attemptCount() ).isZero();
    }

    @Test
    @DisplayName( "a header received on a connection that was lost is not applied to the first message of the next connection" )
    void headerOfALostConnection_isForgottenByTheNextConnection()
    {
        runHandshakeToRunning();
        // A header arrives — it announces exactly the first reply of a
        // handshake — and the connection is lost before its message.
        int ackBytes = KEYEXCHANGE_ACK.getBytes( StandardCharsets.UTF_8 ).length;
        fakeWs.fireBinary( FakeMiniserverWebSocket.textHeader( ackBytes ) );
        fakeWs.fireError( new java.io.IOException( "Connection reset by peer" ) );
        long mismatchesBefore = gate.mismatches();

        // The new connection: its first reply comes without a header of its
        // own. The one left by the previous connection must not serve.
        loxApp3Cache.clear();
        fakeWs.nextTextWithoutHeader = true;
        fakeWs.queueReply( KEYEXCHANGE_ACK );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .hasMessageContaining( "no header was received before it" );
        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore + 1 );
        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
    }

    // ==========================================================================
    //  Every text message is held against its header, before anything is done
    //  with it ("Communicating with the Miniserver", §Message Header; measured:
    //  35 text messages out of 35 preceded by a header that gives their size
    //  in bytes).
    // ==========================================================================

    @Test
    @DisplayName( "handshake reply that is not the size its header announced ⇒ the attempt fails there, nothing is done with the reply, a new attempt is planned" )
    void handshakeReplyThatDoesNotMatchItsHeader_failsTheAttempt()
    {
        long mismatchesBefore = gate.mismatches();
        fakeWs.nextTextHeader = FakeMiniserverWebSocket.textHeader( 9_999 );
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( tokenReply() );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .hasMessageContaining( "does not match its header" )
                .hasMessageContaining( "announced 9999 bytes" )
                .hasMessageContaining( "loxone.miniserver.header-check=enforce" );

        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore + 1 );
        assertThat( fakeWs.outboundFrames() ).as( "only the keyexchange went out: the reply was not acted upon" ).hasSize( 1 );
        awaitUntil( () -> tracker.state() == SessionState.FAILED && reconnectScheduler.isReconnectPending(),
                    java.time.Duration.ofSeconds( 2 ) );
        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( reconnectScheduler.isReconnectPending() ).isTrue();
    }

    @Test
    @DisplayName( "text on a RUNNING session that is not the size its header announced ⇒ dropped (not forwarded), counted, the session stays up" )
    void textThatDoesNotMatchItsHeader_onRunning_isDropped()
    {
        runHandshakeToRunning();
        responseRecorder.clear();
        long mismatchesBefore = gate.mismatches();
        int  replyBytes       = COMMAND_REPLY.getBytes( StandardCharsets.UTF_8 ).length;

        // Five bytes more announced than received.
        fakeWs.fireBinary( FakeMiniserverWebSocket.textHeader( replyBytes + 5 ) );
        fakeWs.fireTextAlone( COMMAND_REPLY );

        assertThat( responseRecorder.responses ).as( "not forwarded" ).isEmpty();
        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore + 1 );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();

        // The next one, announced truly, goes through.
        fakeWs.fireText( COMMAND_REPLY );
        assertThat( responseRecorder.responses ).hasSize( 1 );
    }

    @Test
    @DisplayName( "a text with accented characters is held against its size in BYTES — the unit of the announced length — not its number of characters" )
    void textWithAccents_isHeldAgainstItsSizeInBytes()
    {
        runHandshakeToRunning();
        responseRecorder.clear();
        long mismatchesBefore = gate.mismatches();
        String reply = "{\"LL\":{\"control\":\"jdev/sps/io/abc/état\",\"value\":\"Séjour 21,5 °C — Küche\",\"Code\":\"200\"}}";
        assertThat( reply.getBytes( StandardCharsets.UTF_8 ).length ).as( "more bytes than characters" ).isGreaterThan( reply.length() );

        // The fake announces it as a Miniserver does: by its size in bytes.
        fakeWs.fireText( reply );

        assertThat( responseRecorder.responses ).as( "forwarded" ).hasSize( 1 );
        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore );

        // Announced by its number of characters, it is not the message announced.
        fakeWs.fireBinary( FakeMiniserverWebSocket.textHeader( reply.length() ) );
        fakeWs.fireTextAlone( reply );
        assertThat( responseRecorder.responses ).hasSize( 1 );
        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore + 1 );
    }

    @Test
    @DisplayName( "text on a RUNNING session without a header of its own — after another text, after a table ⇒ dropped" )
    void textWithoutAHeaderOfItsOwn_onRunning_isDropped()
    {
        runHandshakeToRunning();
        responseRecorder.clear();
        long mismatchesBefore = gate.mismatches();

        // After a text: its header was the first one's.
        fakeWs.fireText( COMMAND_REPLY );
        fakeWs.fireTextAlone( COMMAND_REPLY );
        // After a table of states: the header announced the table.
        fakeWs.fireBinary( binaryHeader( 2, 24 ) );
        fakeWs.fireBinary( oneValueState( 42.0 ) );
        fakeWs.fireTextAlone( COMMAND_REPLY );

        assertThat( responseRecorder.responses ).as( "only the text that was announced" ).hasSize( 1 );
        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore + 2 );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
    }

    @Test
    @DisplayName( "a renewal reply that does not match its header is not acted upon: the token stays the one in hand" )
    void refreshReplyThatDoesNotMatchItsHeader_isNotActedUpon()
    {
        runHandshakeToRunning();
        keyAndSaltResponseBody = GETKEY_BODY;
        orchestrator.refreshToken();
        String reply = """
                       {"LL":{"control":"dev/sys/refreshjwt/ABCDEF0123/admin","value":{"token":"new.jwt.token",\
                       "validUntil":%d,"tokenRights":4,"unsecurePass":false},"Code":"200"}}"""
                .formatted( loxoneSecondsFromNow( 172_800 ) );

        fakeWs.fireBinary( FakeMiniserverWebSocket.textHeader( 12 ) );
        fakeWs.fireTextAlone( reply );

        assertThat( tracker.token().orElseThrow().token() ).isEqualTo( TOKEN );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
    }

    @Test
    @DisplayName( "header-check=observe ⇒ the same texts are processed as before, and counted all the same" )
    void observeMode_textsAreProcessedAndCounted()
    {
        MessageGateAccess.enforce( gate, false );
        long mismatchesBefore = gate.mismatches();

        // A handshake whose first reply is announced with another size.
        fakeWs.nextTextHeader = FakeMiniserverWebSocket.textHeader( 9_999 );
        queueHandshakeReplies();
        orchestrator.connectAndWait( 5 );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        responseRecorder.clear();

        fakeWs.fireTextAlone( COMMAND_REPLY );      // no header of its own

        assertThat( responseRecorder.responses ).as( "forwarded as before" ).hasSize( 1 );
        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore + 2 );
    }

    @Test
    @DisplayName( "a message dropped by the transport on a RUNNING session ⇒ counted, the session stays up" )
    void messageDroppedByTheTransport_onRunning_isCounted()
    {
        runHandshakeToRunning();
        long mismatchesBefore = gate.mismatches();
        long failuresBefore   = decoder.decodingFailures();

        // Past the length its header announced: a mismatch, and a message that could not be read.
        fakeWs.listener().onMessageDropped( "binary", 48, 24, true );
        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore + 1 );
        assertThat( decoder.decodingFailures() ).isEqualTo( failuresBefore + 1 );

        // Past the ceiling of the connection: not a mismatch, still a message that could not be read.
        fakeWs.listener().onMessageDropped( "text", 20_000_000, 16_777_216, false );
        assertThat( gate.mismatches() ).isEqualTo( mismatchesBefore + 1 );
        assertThat( decoder.decodingFailures() ).isEqualTo( failuresBefore + 2 );

        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
    }

    @Test
    @DisplayName( "a message dropped by the transport during the handshake ⇒ the attempt fails at once (the reply it waits for will not come), a new one is planned" )
    void messageDroppedByTheTransport_duringTheHandshake_failsTheAttempt()
    {
        // No reply scripted: the attempt waits for the answer to its keyexchange.
        CompletableFuture< MiniserverToken > attempt = orchestrator.connect();
        assertThat( tracker.state() ).isEqualTo( SessionState.AWAITING_KEY_EXCHANGE_REPLY );

        fakeWs.listener().onMessageDropped( "text", 20_000_000, 16_777_216, false );

        awaitUntil( () -> tracker.state() == SessionState.FAILED && attempt.isDone() && reconnectScheduler.isReconnectPending(),
                    java.time.Duration.ofSeconds( 2 ) );
        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( tracker.lastError() ).hasValueSatisfying( e -> assertThat( e )
                .contains( "was dropped" ).contains( "loxone.miniserver.connection.ws.max-message-bytes" ) );
        assertThat( attempt ).isCompletedExceptionally();
        assertThat( reconnectScheduler.isReconnectPending() ).isTrue();
    }

    // ==========================================================================
    //  Out-of-service notice → reconnect cadence
    // ==========================================================================

    @Test
    @DisplayName( "out-of-service notice on the live session ⇒ reconnect cadence armed at once; cleared on the next RUNNING" )
    void outOfServiceNotice_armsTheReconnectCadence()
    {
        runHandshakeToRunning();
        assertThat( orchestrator.isOutOfServicePending() ).isFalse();

        // The notice is a header-only binary message (identifier 5). It goes
        // through the real decoder and the real CDI event bus.
        fakeWs.fireBinary( binaryHeader( 5, 0 ) );

        // Armed synchronously — before the close of the same connection.
        assertThat( orchestrator.isOutOfServicePending() ).isTrue();

        fakeWs.fireClose( 4009, "out of service" );
        reconnectScheduler.cancel();        // do not let the scheduled attempt fire during the test
        assertThat( tracker.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( orchestrator.isOutOfServicePending() ).isTrue();

        // Back up → the cadence is disarmed. (Empty the structure-file cache
        // first so this second handshake follows the same scripted path as
        // the first one — otherwise it would be a cache hit.)
        loxApp3Cache.clear();
        runHandshakeToRunning();
        assertThat( orchestrator.isOutOfServicePending() ).isFalse();
    }

    // ==========================================================================
    //  A lost connection is handled once, by us — without waiting for the peer
    // ==========================================================================

    // ==========================================================================
    //  Login refused by the Miniserver (spec: 401 invalid credentials, 423 user
    //  disabled). Trying again does not cure it, and every attempt is one more
    //  failed login: too many get the client blocked.
    // ==========================================================================

    private static String tokenRefusal( String code )
    {
        return """
               {"LL":{"control":"jdev/sys/getjwt/...","value":"","Code":"%s"}}""".formatted( code );
    }

    @Test
    @DisplayName( "wrong password (401): reported as a refused login, retried at the usual pace twice, then only after the long pause" )
    void refusedLogin_isRetriedAFewTimes_thenWaitsForTheLongPause()
    {
        for ( int i = 0; i < SessionOrchestrator.LOGIN_REFUSALS_BEFORE_LONG_PAUSE; i++ )
        {
            fakeWs.queueReply( KEYEXCHANGE_ACK );
            fakeWs.queueReply( tokenRefusal( "401" ) );
        }

        // First refusal: the caller is told it is a refused login, and the
        // next attempt is planned as after any failed handshake.
        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .matches( LoginRefusedException::isIn, "caused by a refused login" )
                .hasMessageContaining( "wrong user name or password" );
        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( tracker.lastError() ).hasValueSatisfying( e -> assertThat( e ).contains( "Code=401" ) );
        assertThat( reconnectScheduler.lastPlannedPolicy() ).isEqualTo( LoxoneCloseCode.ReconnectPolicy.NORMAL );

        // The timer retries by itself; the third refusal in a row ends the quick retries.
        awaitUntil( () -> reconnectScheduler.lastPlannedPolicy() == LoxoneCloseCode.ReconnectPolicy.LONG_PAUSE,
                    java.time.Duration.ofSeconds( 12 ) );

        assertThat( reconnectScheduler.lastPlannedPolicy() ).isEqualTo( LoxoneCloseCode.ReconnectPolicy.LONG_PAUSE );
        assertThat( reconnectScheduler.lastPlannedDelay() ).isEqualTo( java.time.Duration.ofHours( 2 ) );
        assertThat( reconnectScheduler.isReconnectPending() ).as( "still retried — much later" ).isTrue();
        assertThat( fakeWs.outboundFrames() ).as( "three logins were sent, not more" )
                                             .hasSize( 2 * SessionOrchestrator.LOGIN_REFUSALS_BEFORE_LONG_PAUSE );

        // The operator corrects the password and connects: the count starts again.
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( tokenRefusal( "401" ) );
        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) ).isInstanceOf( SessionException.class );
        assertThat( reconnectScheduler.lastPlannedPolicy() )
                .as( "a connect asked by the operator is the first refusal again" )
                .isEqualTo( LoxoneCloseCode.ReconnectPolicy.NORMAL );
    }

    @Test
    @DisplayName( "disabled user (423): refused login, NOT retried — like close code 4006" )
    void disabledUser_isNotRetried()
    {
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( tokenRefusal( "423" ) );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .matches( LoginRefusedException::isIn, "caused by a refused login" )
                .hasMessageContaining( "user is disabled" );

        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( reconnectScheduler.isReconnectPending() ).as( "nothing planned: the operator has to act" ).isFalse();
    }

    @Test
    @DisplayName( "a session established in between ends the series: the next refusal is a first one again" )
    void establishedSession_endsTheSeriesOfRefusals()
    {
        // Refusal 1 (operator connect), refusal 2 (automatic retry), then the
        // automatic retry after that succeeds.
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( tokenRefusal( "401" ) );
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( tokenRefusal( "401" ) );
        queueHandshakeReplies();
        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) ).isInstanceOf( SessionException.class );
        awaitUntil( () -> tracker.state() == SessionState.RUNNING, java.time.Duration.ofSeconds( 12 ) );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );

        // The session is lost and the login is refused again: without the
        // reset this would be the third refusal in a row.
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( tokenRefusal( "401" ) );
        fakeWs.fireClose( 1000, "bye" );
        // FAILED is published a few statements before the reconnection is
        // planned: wait for both, as everything asserted below.
        awaitUntil( () -> tracker.state() == SessionState.FAILED && reconnectScheduler.isReconnectPending(),
                    java.time.Duration.ofSeconds( 8 ) );

        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( reconnectScheduler.lastPlannedPolicy() ).isEqualTo( LoxoneCloseCode.ReconnectPolicy.NORMAL );
    }

    @Test
    @DisplayName( "any other refusal of the token request (e.g. 500) stays an ordinary handshake failure" )
    void otherTokenRejection_isAnOrdinaryFailure()
    {
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( tokenRefusal( "500" ) );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .matches( e -> !LoginRefusedException.isIn( e ), "not a refused login" )
                .hasMessageContaining( "getjwt rejected" );
        assertThat( reconnectScheduler.lastPlannedPolicy() ).isEqualTo( LoxoneCloseCode.ReconnectPolicy.NORMAL );
    }

    // ==========================================================================
    //  Logins that wait for a person (Config 17.3 of "Communicating with the
    //  Miniserver"): the user needs a login code — Multi-Factor Authentication,
    //  460 to 467, since 17.2 — or has to set a new password first — 401 with
    //  the reason "pwdChangeRequired", since 17.3. loxmq can do neither: it
    //  says so and does not try again. With a code, every attempt makes the
    //  Miniserver send one more e-mail to the user.
    // ==========================================================================

    /** The reply of the document, §"Multi-Factor Authentication", "Response format". */
    private static String loginCodeAnswer( String code )
    {
        return """
               {"LL":{"control":"jdev/sys/getjwt/...","value":{"otp":{"mail":"sent","to":"a***@example.com","length":6,"expiresIn":600,"resendIn":30}},"code":"%s"}}""".formatted( code );
    }

    /** The reply of the document, §"Required password change". */
    private static final String PASSWORD_TO_CHANGE_FIRST = """
            {"LL":{"control":"jdev/sys/getjwt/...","value":{},"code":"401","reason":"pwdChangeRequired"}}""";

    @Test
    @DisplayName( "login that needs a code (460): reported as a refused login that says why, and NOT retried" )
    void loginThatNeedsACode_isNotRetried_andSaysWhy()
    {
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( loginCodeAnswer( "460" ) );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .matches( LoginRefusedException::isIn, "caused by a refused login" )
                .hasMessageContaining( "needs a login code" )
                .hasMessageContaining( "Code=460" );

        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( tracker.lastError() ).hasValueSatisfying(
                e -> assertThat( e ).contains( "Multi-Factor Authentication" )
                                    .as( "the address the code went to is not copied into the reason" )
                                    .doesNotContain( "example.com" ) );
        assertThat( reconnectScheduler.isReconnectPending() ).as( "nothing planned: the operator has to act" ).isFalse();
        assertThat( fakeWs.outboundFrames() ).as( "one login was sent, not more" ).hasSize( 2 );
    }

    @Test
    @DisplayName( "the other answers of the Multi-Factor Authentication (461 to 467) are refused logins of the same kind" )
    void everyAnswerOfTheLoginCode_isNotRetried()
    {
        for ( String code : List.of( "461", "462", "463", "464", "465", "466", "467" ) )
        {
            fakeWs.queueReply( KEYEXCHANGE_ACK );
            fakeWs.queueReply( loginCodeAnswer( code ) );

            assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                    .as( "code %s", code )
                    .isInstanceOf( SessionException.class )
                    .matches( LoginRefusedException::isIn, "caused by a refused login" )
                    .hasMessageContaining( "Code=" + code );
            assertThat( reconnectScheduler.isReconnectPending() ).as( "code %s: nothing planned", code ).isFalse();
        }
    }

    @Test
    @DisplayName( "only 460 to 467 are answers of the login code: the codes next to them are not" )
    void onlyTheCodesOfTheDocumentAreLoginCodeAnswers()
    {
        for ( String code : List.of( "460", "461", "462", "463", "464", "465", "466", "467" ) )
        {
            assertThat( SessionOrchestrator.isLoginCodeAnswer( code ) ).as( code ).isTrue();
        }
        for ( String code : List.of( "459", "468", "46", "4600", "46x", "", "200", "401", "423", "?" ) )
        {
            assertThat( SessionOrchestrator.isLoginCodeAnswer( code ) ).as( "'%s'", code ).isFalse();
        }
        assertThat( SessionOrchestrator.isLoginCodeAnswer( null ) ).isFalse();

        // And such a neighbour stays an ordinary failure of the handshake.
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( loginCodeAnswer( "468" ) );
        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .matches( e -> !LoginRefusedException.isIn( e ), "not a refused login" );
        assertThat( reconnectScheduler.lastPlannedPolicy() ).isEqualTo( LoxoneCloseCode.ReconnectPolicy.NORMAL );
    }

    @Test
    @DisplayName( "password to change first (401, reason pwdChangeRequired): a refused login that says why — not a wrong password — and NOT retried" )
    void passwordToChangeFirst_isNotRetried_andSaysWhy()
    {
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( PASSWORD_TO_CHANGE_FIRST );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .matches( LoginRefusedException::isIn, "caused by a refused login" )
                .hasMessageContaining( "has to set a new password first" )
                .hasMessageContaining( "pwdChangeRequired" );

        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( tracker.lastError() ).hasValueSatisfying(
                e -> assertThat( e ).doesNotContain( "wrong user name or password" ) );
        assertThat( reconnectScheduler.isReconnectPending() ).as( "nothing planned: the operator has to act" ).isFalse();
    }

    @Test
    @DisplayName( "a 401 with another reason stays a wrong user name or password, retried as before" )
    void a401WithAnotherReason_staysAWrongPassword()
    {
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( """
                           {"LL":{"control":"jdev/sys/getjwt/...","value":"","code":"401","reason":"somethingElse"}}""" );

        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) )
                .isInstanceOf( SessionException.class )
                .matches( LoginRefusedException::isIn, "caused by a refused login" )
                .hasMessageContaining( "wrong user name or password" );
        assertThat( reconnectScheduler.lastPlannedPolicy() ).isEqualTo( LoxoneCloseCode.ReconnectPolicy.NORMAL );
        assertThat( reconnectScheduler.isReconnectPending() ).as( "retried, as any first refusal" ).isTrue();
    }

    @Test
    @DisplayName( "the close that follows such a refusal never plans a retry in its place, whatever its code" )
    void closeCodeAfterARefusalThatWaitsForTheOperator_plansNothing()
    {
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( loginCodeAnswer( "460" ) );
        assertThatThrownBy( () -> orchestrator.connectAndWait( 5 ) ).isInstanceOf( SessionException.class );
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();

        // "On a websocket every response other than 200 closes the
        // connection" — the document does not say with which code. As the
        // first news, 4003 would plan a long pause and 4007 the quick
        // rhythm of a restart.
        fakeWs.fireClose( 4003, "blocked" );
        assertThat( reconnectScheduler.isReconnectPending() ).as( "after 4003" ).isFalse();
        fakeWs.fireClose( 4007, "update" );
        assertThat( reconnectScheduler.isReconnectPending() ).as( "after 4007" ).isFalse();
        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
    }

    @Test
    @DisplayName( "session closed with 4004 because the password has to be changed: loxmq logs in again, is refused, and stops there" )
    void sessionClosedForAPasswordToChange_endsInARefusalThatIsNotRetried()
    {
        loxApp3Cache.clear();
        runHandshakeToRunning();

        // "Open App connections of the user are closed with 4004 and the
        // reason pwdChangeRequired": an ordinary reconnection follows, and
        // its login gets the 401 that says why.
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( PASSWORD_TO_CHANGE_FIRST );
        fakeWs.fireClose( 4004, "pwdChangeRequired" );

        // Everything asserted below is part of the wait: FAILED is published
        // before the plan is settled.
        awaitUntil( () -> tracker.state() == SessionState.FAILED
                          && tracker.lastError().filter( e -> e.contains( "pwdChangeRequired" ) ).isPresent()
                          && !reconnectScheduler.isReconnectPending(),
                    java.time.Duration.ofSeconds( 12 ) );

        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( tracker.lastError() ).hasValueSatisfying(
                e -> assertThat( e ).contains( "has to set a new password first" ) );
        assertThat( reconnectScheduler.isReconnectPending() ).as( "no further attempt" ).isFalse();
    }

    @Test
    @DisplayName( "handshake fails ⇒ the reconnect is planned at once — no Close from the Miniserver needed" )
    void handshakeFailure_plansTheReconnect_withoutAnyCloseFromThePeer()
    {
        failAHandshake();

        // The fake WebSocket never calls onClose by itself: nothing came back
        // from the peer, and yet the retry is planned.
        assertThat( reconnectScheduler.isReconnectPending() ).isTrue();
        assertThat( reconnectScheduler.attemptCount() ).isEqualTo( 1 );
        assertThat( reconnectScheduler.lastPlannedPolicy() ).isEqualTo( LoxoneCloseCode.ReconnectPolicy.NORMAL );
        assertThat( fakeWs.closeReasons ).containsExactly( "handshake failed" );
    }

    @Test
    @DisplayName( "the Close (or an error) that comes back after our own failure handling is not a second failure" )
    void closeAfterOurOwnFailure_isNotCountedAgain()
    {
        failAHandshake();

        fakeWs.fireClose( 1000, "handshake failed" );          // the Miniserver echoes our Close
        fakeWs.fireError( new java.io.IOException( "late error on the same connection" ) );

        assertThat( reconnectScheduler.attemptCount() ).isEqualTo( 1 );
        assertThat( reconnectScheduler.liveTimers() ).isEqualTo( 1 );
        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
    }

    @Test
    @DisplayName( "close code 4006 (user disabled) arriving after the failure ⇒ the planned reconnect is cancelled" )
    void lateCloseCode_userDisabled_cancelsThePlannedReconnect()
    {
        failAHandshake();
        assertThat( reconnectScheduler.isReconnectPending() ).isTrue();

        fakeWs.fireClose( 4006, "user disabled" );

        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
        assertThat( reconnectScheduler.attemptCount() ).isZero();
    }

    @Test
    @DisplayName( "close code 4003 (login blocked) arriving after the failure ⇒ the plan becomes a long pause — same attempt, not a new one" )
    void lateCloseCode_loginBlocked_turnsThePlanIntoALongPause()
    {
        failAHandshake();

        fakeWs.fireClose( 4003, "blocked" );

        assertThat( reconnectScheduler.isReconnectPending() ).isTrue();
        assertThat( reconnectScheduler.lastPlannedPolicy() ).isEqualTo( LoxoneCloseCode.ReconnectPolicy.LONG_PAUSE );
        assertThat( reconnectScheduler.lastPlannedDelay() ).isEqualTo( java.time.Duration.ofHours( 2 ) );
        assertThat( reconnectScheduler.attemptCount() ).as( "re-planned, not counted twice" ).isEqualTo( 1 );
        assertThat( reconnectScheduler.liveTimers() ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "a late close code changes nothing once the operator has disconnected" )
    void lateCloseCode_afterOperatorDisconnect_plansNothing()
    {
        failAHandshake();
        orchestrator.disconnect( "operator" );

        fakeWs.fireClose( 4003, "blocked" );

        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
    }

    @Test
    @DisplayName( "after a failed handshake the reconnect really happens by itself (timer → new handshake → RUNNING)" )
    void reconnectHappensByItself_afterAHandshakeFailure()
    {
        failAHandshake();

        // Script the next handshake. Nobody calls connect() — the timer does.
        queueHandshakeReplies();
        // The timer's thread makes the session RUNNING and resets the backoff
        // a few statements later, under a lock this thread does not take:
        // seeing RUNNING is not yet seeing the reset. Wait for both — the
        // reset is what this test is about (it failed once on that instant).
        awaitUntil( () -> tracker.state() == SessionState.RUNNING && reconnectScheduler.attemptCount() == 0
                          && !reconnectScheduler.isReconnectPending(),
                    java.time.Duration.ofSeconds( 6 ) );

        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( reconnectScheduler.attemptCount() ).as( "backoff reset by the success" ).isZero();
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
    }

    @Test
    @DisplayName( "the same loss reported by the transport error, a keepalive that could not be written and the watch on the line ⇒ handled once" )
    void sameLossReportedThreeTimes_isHandledOnce()
    {
        runHandshakeToRunning();

        fakeWs.fireError( new java.io.IOException( "Connection reset by peer" ) );
        orchestrator.onConnectionDead( "keepalive send failed (test)" );
        fakeWs.fireClose( 1006, "nothing received from the Miniserver for 10.2 s" );

        assertThat( tracker.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( reconnectScheduler.attemptCount() ).as( "one loss, one planned attempt" ).isEqualTo( 1 );
        assertThat( reconnectScheduler.liveTimers() ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "session lost ⇒ its keepalive and token-refresh timers are stopped at once" )
    void sessionLost_stopsItsTimers() throws InterruptedException
    {
        // Let any notification of an earlier test land, then start clean.
        Thread.sleep( 200 );
        keepAlive.cancel();

        runHandshakeToRunning();
        // The keepalive is armed by an asynchronous notification.
        awaitUntil( keepAlive::isScheduled, java.time.Duration.ofSeconds( 3 ) );
        assertThat( keepAlive.isScheduled() ).isTrue();
        assertThat( tokenRefreshScheduler.isRefreshPending() ).isTrue();

        fakeWs.fireError( new java.io.IOException( "Connection reset by peer" ) );

        assertThat( keepAlive.isScheduled() ).as( "no keepalive on a dead or reconnecting link" ).isFalse();
        assertThat( tokenRefreshScheduler.isRefreshPending() ).isFalse();
    }

    @Test
    @DisplayName( "session lost while a token refresh is being prepared ⇒ the refresh timer is not re-armed for the dead session" )
    void tokenRefresh_isNotReArmed_whenTheSessionWasLostMeanwhile()
    {
        runHandshakeToRunning();
        keyAndSaltResponseBody = GETKEY_BODY;
        // The refresh first fetches a key over HTTP; the connection drops exactly then.
        duringHttpCall = () -> fakeWs.fireError( new java.io.IOException( "Connection reset by peer" ) );

        orchestrator.refreshToken();

        assertThat( tracker.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( tokenRefreshScheduler.isRefreshPending() ).isFalse();
    }

    // ==========================================================================
    //  Handshake deadline
    // ==========================================================================

    @Test
    @DisplayName( "Miniserver stops answering half-way ⇒ the attempt is abandoned at the deadline and retried — never stuck" )
    void stuckHandshake_isAbandonedAtTheDeadline()
    {
        // Only the first reply is scripted: the getjwt that follows gets no answer.
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        CompletableFuture< MiniserverToken > attempt = orchestrator.connect();

        assertThat( tracker.state() ).isEqualTo( SessionState.AWAITING_TOKEN_REPLY );
        assertThat( attempt ).isNotDone();
        // While it hangs, any other connect is refused…
        assertThat( orchestrator.connect() ).isCompletedExceptionally();
        assertThat( tracker.state() ).isEqualTo( SessionState.AWAITING_TOKEN_REPLY );

        // …so without a deadline this would last forever. FAILED is
        // published first; the reconnection is planned, the socket dropped
        // and the caller told a few statements later, on the watchdog
        // thread: wait for everything that is asserted below.
        awaitUntil( () -> tracker.state() == SessionState.FAILED && attempt.isDone()
                          && reconnectScheduler.isReconnectPending(),
                    HANDSHAKE_TIMEOUT.plusSeconds( 4 ) );

        assertThat( tracker.state() ).isEqualTo( SessionState.FAILED );
        assertThat( tracker.lastError() ).hasValueSatisfying( e -> assertThat( e ).contains( "Handshake not completed" ) );
        assertThat( attempt ).isCompletedExceptionally();
        assertThat( fakeWs.isOpen() ).as( "silent socket dropped" ).isFalse();
        assertThat( reconnectScheduler.attemptCount() ).isEqualTo( 1 );
        assertThat( reconnectScheduler.isReconnectPending() ).isTrue();

        // The way is free again: a connect is accepted and succeeds.
        queueHandshakeReplies();
        orchestrator.connectAndWait( 5 );
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
    }

    @Test
    @DisplayName( "a handshake completed in time is left alone when its deadline passes" )
    void deadline_doesNotTouchAnEstablishedSession() throws InterruptedException
    {
        runHandshakeToRunning();

        Thread.sleep( HANDSHAKE_TIMEOUT.plusMillis( 500 ).toMillis() );

        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( reconnectScheduler.attemptCount() ).isZero();
        assertThat( fakeWs.isOpen() ).isTrue();
    }

    // ==========================================================================
    //  The operator's disconnect always wins
    // ==========================================================================

    @Test
    @DisplayName( "operator disconnect while the WebSocket is still opening ⇒ the socket that opens afterwards is dropped, the session stays down" )
    void operatorDisconnect_whileTheSocketIsStillOpening_staysDown()
    {
        fakeWs.deferOpen = true;
        CompletableFuture< MiniserverToken > attempt = orchestrator.connect();
        assertThat( tracker.state() ).isEqualTo( SessionState.CONNECTING );

        orchestrator.disconnect( "operator" );
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
        assertThat( attempt ).isCompletedExceptionally();

        // The upgrade completes now — too late.
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.fireOpen();

        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
        assertThat( fakeWs.outboundFrames() ).as( "no handshake started" ).isEmpty();
        assertThat( fakeWs.isOpen() ).as( "late socket dropped" ).isFalse();
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
    }

    @Test
    @DisplayName( "operator disconnect while a handshake step is running ⇒ the step stops there: state stays CLOSED, nothing more is sent" )
    void operatorDisconnect_duringAHandshakeStep_wins()
    {
        fakeWs.queueReply( KEYEXCHANGE_ACK );
        fakeWs.queueReply( tokenReply() );
        // The key-exchange reply makes the orchestrator call the Miniserver
        // over HTTP (getkey2). The operator disconnects exactly then.
        duringHttpCall = () -> orchestrator.disconnect( "operator" );

        CompletableFuture< MiniserverToken > attempt = orchestrator.connect();

        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
        assertThat( attempt ).isCompletedExceptionally();
        assertThat( fakeWs.outboundFrames() ).as( "only the keyexchange went out — no getjwt after the disconnect" )
                                             .hasSize( 1 );
        assertThat( tracker.token() ).isEmpty();
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
    }

    @Test
    @DisplayName( "a manual connect makes the pending automatic reconnect void" )
    void manualConnect_cancelsThePendingAutomaticReconnect()
    {
        runHandshakeToRunning();
        fakeWs.fireError( new java.io.IOException( "Connection reset by peer" ) );
        assertThat( reconnectScheduler.isReconnectPending() ).isTrue();

        loxApp3Cache.clear();
        runHandshakeToRunning();           // the operator does not wait for the timer

        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
        assertThat( reconnectScheduler.liveTimers() ).isZero();
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
    }

    @Test
    @DisplayName( "connect while a session is established ⇒ fresh session; what still arrives from the previous one is ignored" )
    void connectWhileEstablished_replacesTheSession()
    {
        runHandshakeToRunning();
        MiniserverWebSocket.Listener previous = fakeWs.listener();

        loxApp3Cache.clear();
        runHandshakeToRunning();
        assertThat( fakeWs.listener() ).isNotSameAs( previous );
        responseRecorder.clear();

        previous.onText( COMMAND_REPLY );
        previous.onClose( 1006, "late close of the previous connection" );
        previous.onError( new java.io.IOException( "late error of the previous connection" ) );

        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( responseRecorder.responses ).isEmpty();
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
        assertThat( reconnectScheduler.attemptCount() ).isZero();
    }

    // ==========================================================================
    //  An attempt that is held up and replaced meanwhile
    //
    //  The thread of an attempt leaves the session's lock before it opens the
    //  WebSocket (no lock is held during I/O). Held up there, it can arrive at
    //  the transport after the operator has disconnected and connected again:
    //  it must then open nothing, touch nothing, and change no key.
    // ==========================================================================

    @Test
    @DisplayName( "an attempt held up before it opens its WebSocket and replaced meanwhile ⇒ its late connect opens nothing and leaves the newer session alone" )
    void attemptReplacedBeforeItOpened_leavesTheNewerSessionAlone()
    {
        queueHandshakeReplies();            // for the newer attempt: the first one never opens
        java.util.concurrent.atomic.AtomicBoolean       firstConnect = new java.util.concurrent.atomic.AtomicBoolean( true );
        AtomicReference< MiniserverWebSocket.Listener > newer        = new AtomicReference<>();
        fakeWs.beforeConnect = () ->
        {
            if ( !firstConnect.compareAndSet( true, false ) )
            {
                return;
            }
            // The thread of the first attempt is here: out of the session's
            // lock, not yet at the transport. The operator disconnects and
            // connects again — a whole session is established meanwhile.
            orchestrator.disconnect( "operator" );
            orchestrator.connectAndWait( 5 );
            newer.set( fakeWs.listener() );
        };

        CompletableFuture< MiniserverToken > first = orchestrator.connect();

        assertThat( first ).isCompletedExceptionally();
        assertThat( newer.get() ).isNotNull();
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        assertThat( fakeWs.listener() ).as( "the transport still belongs to the newer attempt" ).isSameAs( newer.get() );
        assertThat( fakeWs.isOpen() ).as( "its connection was not dropped" ).isTrue();
        assertThat( fakeWs.closeReasons ).as( "nothing was closed or aborted" ).isEmpty();
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();

        // …and that session still works.
        int before = fakeWs.outboundFrames().size();
        assertThat( commandSender.sendCommand( "uuid-1", "on" ) ).isEqualTo( CommandSender.SendResult.SENT );
        assertThat( fakeWs.outboundFrames() ).hasSize( before + 1 );
    }

    @Test
    @DisplayName( "the session key is renewed where the attempt takes over ⇒ an attempt held up afterwards never replaces the key of the session that took its place" )
    void attemptReplacedBeforeItOpened_doesNotReplaceTheKeyOfTheNewerSession() throws Exception
    {
        queueHandshakeReplies();            // for the newer attempt
        Thread testThread = Thread.currentThread();
        Thread operator   = new Thread( () ->
        {
            orchestrator.disconnect( "operator" );
            orchestrator.connectAndWait( 5 );
        }, "test-operator" );
        java.util.concurrent.atomic.AtomicBoolean firstRenewal = new java.util.concurrent.atomic.AtomicBoolean( true );
        QuarkusMock.installMockForType( cryptoWhoseRenewalFirstRuns( () ->
        {
            if ( firstRenewal.compareAndSet( true, false ) )
            {
                // The key of the first attempt is about to be renewed. On
                // another thread the operator disconnects and connects again
                // right now, and is given a second to get through. Where the
                // attempt takes over, nobody gets in.
                operator.start();
                try { operator.join( 1_000 ); }
                catch ( InterruptedException e ) { Thread.currentThread().interrupt(); }
            }
        } ), LoxoneCryptoService.class );
        // The thread of the first attempt reaches the transport only once the
        // operator is done.
        fakeWs.beforeConnect = () ->
        {
            if ( Thread.currentThread() == testThread )
            {
                try { operator.join( 10_000 ); }
                catch ( InterruptedException e ) { Thread.currentThread().interrupt(); }
            }
        };

        orchestrator.connect();             // the first attempt, on this thread
        operator.join( 10_000 );

        assertThat( operator.isAlive() ).isFalse();
        assertThat( tracker.state() ).isEqualTo( SessionState.RUNNING );
        // The first attempt never opened: the first frame is the keyexchange
        // of the session that runs.
        String announced = sessionKeyOf( fakeWs.outboundFrames().get( 0 ) );
        String inPlace   = sessionKeyOf( "jdev/sys/keyexchange/" + crypto.wrappedSessionKey() );
        assertThat( inPlace ).as( "the key in place is the one the running session gave the Miniserver" )
                             .isEqualTo( announced );
    }

    /**
     * A crypto service in the state of the real one — public key, settings —
     * whose key renewal first runs {@code before}. The hook runs outside the
     * monitor of the service (the renewal itself takes it): another thread
     * can renew meanwhile, as it could between two statements of the program.
     */
    private LoxoneCryptoService cryptoWhoseRenewalFirstRuns( Runnable before ) throws Exception
    {
        LoxoneCryptoService real   = io.quarkus.arc.ClientProxy.unwrap( crypto );
        LoxoneCryptoService hooked = new LoxoneCryptoService()
        {
            @Override
            public void renewSessionKey()
            {
                before.run();
                super.renewSessionKey();
            }
        };
        for ( java.lang.reflect.Field field : LoxoneCryptoService.class.getDeclaredFields() )
        {
            if ( !java.lang.reflect.Modifier.isStatic( field.getModifiers() ) )
            {
                field.setAccessible( true );
                field.set( hooked, field.get( real ) );
            }
        }
        return hooked;
    }

    // ==========================================================================
    //  One encryption key per connection
    // ==========================================================================

    @Test
    @DisplayName( "each connection gets its own AES key and IV — never the ones of the previous connection" )
    void eachConnection_usesAFreshSessionKey() throws Exception
    {
        runHandshakeToRunning();
        String first = sessionKeyOf( fakeWs.outboundFrames().get( 0 ) );

        int framesBefore = fakeWs.outboundFrames().size();
        orchestrator.disconnect( "reconnect" );
        loxApp3Cache.clear();
        runHandshakeToRunning();
        String second = sessionKeyOf( fakeWs.outboundFrames().get( framesBefore ) );

        // hex(AES-256 key) : hex(16-byte IV)
        assertThat( first ).matches( "[0-9a-f]{64}:[0-9a-f]{32}" );
        assertThat( second ).matches( "[0-9a-f]{64}:[0-9a-f]{32}" );
        assertThat( second ).isNotEqualTo( first );
    }

    /** Reads {@code hex(key):hex(iv)} out of a keyexchange frame — what the
     *  Miniserver does with its private key. */
    private String sessionKeyOf( String keyExchangeFrame ) throws Exception
    {
        String prefix = "jdev/sys/keyexchange/";
        assertThat( keyExchangeFrame ).startsWith( prefix );
        byte[]              wrapped = Base64.getDecoder().decode( keyExchangeFrame.substring( prefix.length() ) );
        javax.crypto.Cipher rsa     = javax.crypto.Cipher.getInstance( "RSA/ECB/PKCS1Padding" );
        rsa.init( javax.crypto.Cipher.DECRYPT_MODE, rsaPair.getPrivate() );
        return new String( rsa.doFinal( wrapped ), StandardCharsets.UTF_8 );
    }

    // ==========================================================================
    //  The token is cancelled when the session is closed on purpose
    //
    //  "Communicating with the Miniserver", §Killing tokens: a token is to be
    //  killed as soon as it is no longer needed.
    // ==========================================================================

    /** The value of {@link #GETKEY_BODY}: the key the token is hashed with. */
    private static final String HASH_KEY = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF";

    /** The token of {@link #tokenReply()}. */
    private static final String TOKEN = "abc.def.ghi";

    /** The Miniserver's answer to a {@code killtoken} — echoed without the leading "j". */
    private static String killReply( String code )
    {
        return """
               {"LL":{"control":"dev/sys/killtoken/ABCDEF0123/admin","value":"","Code":"%s"}}""".formatted( code );
    }

    /** Requests for the hash key ({@code jdev/sys/getkey/…} — the handshake
     *  asks for {@code getkey2}) made during the current test: the first
     *  step of a cancellation. */
    private static long hashKeyRequests()
    {
        return httpPaths.stream().filter( path -> path.startsWith( "/jdev/sys/getkey/" ) ).count();
    }

    /** The command the orchestrator is expected to send to cancel {@link #TOKEN}. */
    private String expectedKillCommand()
    {
        return "jdev/sys/killtoken/" + crypto.hashToken( HASH_KEY, TOKEN ) + "/admin";
    }

    @Test
    @DisplayName( "operator disconnect ⇒ the token is cancelled on the Miniserver first, then the socket is closed; the answer is never forwarded" )
    void operatorDisconnect_cancelsTheToken_thenCloses()
    {
        runHandshakeToRunning();
        int handshakeFrames = fakeWs.outboundFrames().size();
        responseRecorder.clear();
        keyAndSaltResponseBody = GETKEY_BODY;
        fakeWs.queueReply( killReply( "200" ) );

        SessionOrchestrator.TokenCancellation result = orchestrator.disconnectAndCancelToken( "operator" );

        assertThat( result ).isEqualTo( SessionOrchestrator.TokenCancellation.CONFIRMED );
        // One frame more, encrypted: the killtoken of the token of THIS session, for this user.
        assertThat( fakeWs.outboundFrames() ).hasSize( handshakeFrames + 1 );
        String frame = fakeWs.outboundFrames().getLast();
        assertThat( frame ).startsWith( "jdev/sys/enc/" );
        assertThat( crypto.decryptControl( frame ) ).isEqualTo( expectedKillCommand() );
        // It went out while the socket was open (the fake refuses a send on a
        // closed socket); the socket is closed afterwards, once.
        assertThat( fakeWs.closeReasons ).containsExactly( "operator" );
        assertThat( fakeWs.isOpen() ).isFalse();
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
        assertThat( tracker.token() ).isEmpty();
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
        assertThat( responseRecorder.responses ).as( "the answer echoes the token hash and the user" ).isEmpty();
    }

    @Test
    @DisplayName( "the Miniserver refuses the cancellation ⇒ reported as refused; the session is closed all the same" )
    void cancellationRefused_isReported_andTheSessionIsClosed()
    {
        runHandshakeToRunning();
        keyAndSaltResponseBody = GETKEY_BODY;
        fakeWs.queueReply( killReply( "401" ) );

        assertThat( orchestrator.disconnectAndCancelToken( "operator" ) )
                .isEqualTo( SessionOrchestrator.TokenCancellation.REFUSED );
        assertThat( fakeWs.isOpen() ).isFalse();
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
    }

    @Test
    @DisplayName( "no answer to the cancellation ⇒ the close waits its bounded time and no longer; an answer that comes later changes nothing" )
    void noAnswerToTheCancellation_closesAfterTheWait()
    {
        runHandshakeToRunning();
        responseRecorder.clear();
        keyAndSaltResponseBody = GETKEY_BODY;
        orchestrator.tokenCancelWait( java.time.Duration.ofMillis( 400 ) );

        long                                  started = System.nanoTime();
        SessionOrchestrator.TokenCancellation result  = orchestrator.disconnectAndCancelToken( "operator" );
        long                                  elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis( System.nanoTime() - started );

        assertThat( result ).isEqualTo( SessionOrchestrator.TokenCancellation.NO_ANSWER );
        assertThat( elapsed ).as( "it waited for the answer…" ).isGreaterThanOrEqualTo( 300 );
        assertThat( elapsed ).as( "…for the time it was given, not the two seconds of the program" ).isLessThan( 1_700 );
        assertThat( fakeWs.isOpen() ).isFalse();
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );

        // The answer comes after all: nobody waits for it any more.
        fakeWs.fireText( killReply( "200" ) );
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
        assertThat( responseRecorder.responses ).isEmpty();
    }

    /**
     * An operator disconnect started in the background; once the killtoken
     * is out, the "Miniserver" reacts. The close is given thirty seconds for
     * its wait: getting its result within five proves the reaction ended it.
     */
    private SessionOrchestrator.TokenCancellation cancellationWhenTheMiniserver( Runnable reacts ) throws Exception
    {
        runHandshakeToRunning();
        int handshakeFrames = fakeWs.outboundFrames().size();
        keyAndSaltResponseBody = GETKEY_BODY;
        orchestrator.tokenCancelWait( java.time.Duration.ofSeconds( 30 ) );

        CompletableFuture< SessionOrchestrator.TokenCancellation > closing =
                CompletableFuture.supplyAsync( () -> orchestrator.disconnectAndCancelToken( "operator" ) );
        awaitUntil( () -> fakeWs.outboundFrames().size() > handshakeFrames, java.time.Duration.ofSeconds( 5 ) );
        reacts.run();
        return closing.get( 5, java.util.concurrent.TimeUnit.SECONDS );
    }

    @Test
    @DisplayName( "the Miniserver closes the connection (normal closure) instead of replying — what a real one does ⇒ that is its confirmation; nothing is planned" )
    void miniserverClosesTheConnection_thatIsItsConfirmation() throws Exception
    {
        // Measured on a Gen2, firmware 17.3.11.12: no reply to a killtoken,
        // the WebSocket closed with code 1000 about ten milliseconds later.
        SessionOrchestrator.TokenCancellation result =
                cancellationWhenTheMiniserver( () -> fakeWs.fireClose( 1000, "normally closed" ) );

        assertThat( result ).isEqualTo( SessionOrchestrator.TokenCancellation.CONFIRMED );
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
        assertThat( reconnectScheduler.isReconnectPending() ).as( "a close we asked for is not a loss" ).isFalse();
        assertThat( reconnectScheduler.attemptCount() ).isZero();
    }

    @Test
    @DisplayName( "the connection is lost while the Miniserver is asked ⇒ nothing is confirmed; the wait ends at once" )
    void connectionLostDuringTheCancellation_confirmsNothing() throws Exception
    {
        SessionOrchestrator.TokenCancellation result =
                cancellationWhenTheMiniserver( () -> fakeWs.fireError( new java.io.IOException( "Connection reset by peer" ) ) );

        assertThat( result ).isEqualTo( SessionOrchestrator.TokenCancellation.NO_ANSWER );
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
        assertThat( reconnectScheduler.attemptCount() ).isZero();
    }

    @Test
    @DisplayName( "the Miniserver closes with another code than a normal closure ⇒ nothing is confirmed" )
    void closeWithAnotherCode_confirmsNothing() throws Exception
    {
        // 4005: "the user currently connected has been changed".
        SessionOrchestrator.TokenCancellation result =
                cancellationWhenTheMiniserver( () -> fakeWs.fireClose( 4005, "user changed" ) );

        assertThat( result ).isEqualTo( SessionOrchestrator.TokenCancellation.NO_ANSWER );
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
    }

    @Test
    @DisplayName( "the hash key cannot be fetched ⇒ nothing is sent; the session is closed all the same" )
    void hashKeyNotObtained_nothingIsSent()
    {
        runHandshakeToRunning();
        int handshakeFrames = fakeWs.outboundFrames().size();
        keyAndSaltStatus = 500;

        assertThat( orchestrator.disconnectAndCancelToken( "operator" ) )
                .isEqualTo( SessionOrchestrator.TokenCancellation.NOT_SENT );
        assertThat( fakeWs.outboundFrames() ).hasSize( handshakeFrames );
        assertThat( fakeWs.isOpen() ).isFalse();
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
    }

    @Test
    @DisplayName( "disconnect() — the close of a session about to be opened again (forced reconnect) — asks the Miniserver nothing: the token is kept" )
    void plainDisconnect_keepsTheToken()
    {
        runHandshakeToRunning();
        int handshakeFrames = fakeWs.outboundFrames().size();
        keyAndSaltResponseBody = GETKEY_BODY;

        orchestrator.disconnect( "operator-triggered reconnect" );

        assertThat( fakeWs.outboundFrames() ).as( "no killtoken" ).hasSize( handshakeFrames );
        assertThat( hashKeyRequests() ).as( "not even the request for the hash key" ).isZero();
        assertThat( fakeWs.closeReasons ).containsExactly( "operator-triggered reconnect" );
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
    }

    @Test
    @DisplayName( "kill-on-close switched off ⇒ an operator disconnect leaves the token alone" )
    void killOnCloseOff_operatorDisconnectLeavesTheToken()
    {
        orchestrator.killTokenOnClose( false );
        runHandshakeToRunning();
        int handshakeFrames = fakeWs.outboundFrames().size();
        keyAndSaltResponseBody = GETKEY_BODY;
        fakeWs.queueReply( killReply( "200" ) );

        assertThat( orchestrator.disconnectAndCancelToken( "operator" ) )
                .isEqualTo( SessionOrchestrator.TokenCancellation.NOT_ASKED );
        assertThat( fakeWs.outboundFrames() ).hasSize( handshakeFrames );
        assertThat( hashKeyRequests() ).isZero();
        assertThat( fakeWs.isOpen() ).isFalse();
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
    }

    @Test
    @DisplayName( "\"Kill token\" cancels the token whatever kill-on-close says, then closes the session" )
    void killToken_cancelsWhateverTheSetting()
    {
        orchestrator.killTokenOnClose( false );
        runHandshakeToRunning();
        int handshakeFrames = fakeWs.outboundFrames().size();
        keyAndSaltResponseBody = GETKEY_BODY;
        fakeWs.queueReply( killReply( "200" ) );

        assertThat( orchestrator.killToken() ).isEqualTo( SessionOrchestrator.TokenCancellation.CONFIRMED );
        assertThat( fakeWs.outboundFrames() ).hasSize( handshakeFrames + 1 );
        assertThat( crypto.decryptControl( fakeWs.outboundFrames().getLast() ) ).isEqualTo( expectedKillCommand() );
        assertThat( fakeWs.isOpen() ).isFalse();
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
    }

    @Test
    @DisplayName( "no established session ⇒ no token to cancel: the Miniserver is asked nothing, the attempt is stopped as before" )
    void withoutAnEstablishedSession_nothingIsCancelled()
    {
        // Nothing was ever connected.
        assertThat( orchestrator.killToken() ).isEqualTo( SessionOrchestrator.TokenCancellation.NO_SESSION );
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );

        // A connection whose handshake has not even begun.
        fakeWs.deferOpen = true;
        CompletableFuture< MiniserverToken > attempt = orchestrator.connect();
        assertThat( orchestrator.disconnectAndCancelToken( "operator" ) )
                .isEqualTo( SessionOrchestrator.TokenCancellation.NO_SESSION );

        assertThat( attempt ).isCompletedExceptionally();
        assertThat( fakeWs.outboundFrames() ).isEmpty();
        assertThat( hashKeyRequests() ).isZero();
        assertThat( tracker.state() ).isEqualTo( SessionState.CLOSED );
    }

    // ==========================================================================
    //  Application shutdown
    // ==========================================================================

    @Test
    @Order( Integer.MAX_VALUE )
    @DisplayName( "application shutdown ⇒ token cancelled, then a clean Close sent to the Miniserver; timers stopped, nothing can bring the session back" )
    void shutdown_closesTheConnection_andNothingComesBack()
    {
        // MUST RUN LAST (hence @Order): after shutdown() this orchestrator
        // refuses every new connection for the rest of this application
        // instance — exactly what it has to do in production.
        runHandshakeToRunning();
        awaitUntil( keepAlive::isScheduled, java.time.Duration.ofSeconds( 3 ) );
        int handshakeFrames = fakeWs.outboundFrames().size();
        keyAndSaltResponseBody = GETKEY_BODY;
        fakeWs.queueReply( killReply( "200" ) );

        orchestrator.shutdown();

        // The token will not be used again: cancelled on the still open
        // socket (the fake refuses a send on a closed one), before the Close.
        assertThat( fakeWs.outboundFrames() ).hasSize( handshakeFrames + 1 );
        assertThat( crypto.decryptControl( fakeWs.outboundFrames().getLast() ) ).isEqualTo( expectedKillCommand() );
        assertThat( fakeWs.closeReasons ).containsExactly( "loxmq is shutting down" );
        assertThat( fakeWs.isOpen() ).isFalse();
        assertThat( keepAlive.isScheduled() ).isFalse();
        assertThat( tokenRefreshScheduler.isRefreshPending() ).isFalse();

        // What may still arrive from the closing connection plans nothing.
        fakeWs.fireClose( 1000, "loxmq is shutting down" );
        fakeWs.fireError( new java.io.IOException( "socket closed" ) );
        assertThat( reconnectScheduler.isReconnectPending() ).isFalse();
        assertThat( reconnectScheduler.attemptCount() ).isZero();

        // And no new attempt can start.
        assertThatThrownBy( () -> orchestrator.connectAndWait( 2 ) )
                .isInstanceOf( SessionException.class )
                .hasMessageContaining( "shutting down" );
    }

    /** Captures MiniserverCommandResponseEvent so the test can assert.
     *  {@code @Singleton} rather than {@code @ApplicationScoped} — with
     *  the latter, ArC's normal-scope proxy interferes with sync observer
     *  delivery in @QuarkusTest inner classes (observed empirically:
     *  {@code commandEvent.fire(...)} returns cleanly but the observer
     *  method is never invoked). Same trick used in CommandSubscriberTest. */
    @Singleton
    public static class CommandResponseRecorder
    {
        final java.util.List< MiniserverCommandResponseEvent > responses =
                new java.util.concurrent.CopyOnWriteArrayList<>();

        /** When set, the next notification throws — simulates a downstream
         *  publisher that fails (it must not bring the session down). */
        volatile boolean failNext = false;

        public void on( @Observes MiniserverCommandResponseEvent event )
        {
            if ( failNext )
            {
                failNext = false;
                throw new IllegalStateException( "simulated publisher failure" );
            }
            responses.add( event );
        }

        public void clear()
        {
            responses.clear();
            failNext = false;
        }
    }

    /** Counts decoded value-state tables (delivered asynchronously). */
    @Singleton
    public static class ValueStatesRecorder
    {
        private final AtomicInteger  count  = new AtomicInteger();
        private final List< Double > values = new java.util.concurrent.CopyOnWriteArrayList<>();

        public void on( @ObservesAsync ValueStatesEvent event )
        {
            values.add( event.valueStates().values().get( 0 ).value() );
            count.incrementAndGet();
        }

        public int count() { return count.get(); }

        /** The first value of every table decoded, in the order they were delivered. */
        public List< Double > values() { return List.copyOf( values ); }

        public void clear()
        {
            count.set( 0 );
            values.clear();
        }
    }

    // ==========================================================================
    //  Fake WebSocket
    // ==========================================================================

    /**
     * Records outbound text frames, lets the test queue inbound replies
     * delivered to the listener after each {@code sendText} call. Extends
     * {@link JdkMiniserverWebSocket} so {@link QuarkusMock} can substitute
     * it for the production bean (assignability requirement).
     */
    static class FakeMiniserverWebSocket extends JdkMiniserverWebSocket
    {
        private final    java.util.List< String >        outbound    = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final    ConcurrentLinkedQueue< String > replies     = new ConcurrentLinkedQueue<>();
        private final    AtomicReference< Listener >     listenerRef = new AtomicReference<>();
        private volatile boolean                         open;
        /** Reasons passed to {@code close(…)}, in order. */
        final            java.util.List< String >        closeReasons = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** When set, {@code connect()} returns without calling {@code onOpen}
         *  — the WebSocket upgrade is "still on its way" until
         *  {@link #fireOpen()}. */
        volatile         boolean                         deferOpen;
        /** When set, the next {@code sendText} fails (once) — the frame is not sent. */
        volatile         boolean                         failNextSend;
        /** When set, the next text is delivered WITHOUT the header a
         *  Miniserver sends before every message (once). */
        volatile         boolean                         nextTextWithoutHeader;
        /** When set, the next text is preceded by THIS header instead of
         *  the one that announces it truly (once). */
        volatile         byte[]                          nextTextHeader;
        /** The listeners the transport was asked to watch the line for, in order. */
        final            java.util.List< Listener >      watched      = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** Run at the entry of every {@code connect()}, on the thread that
         *  calls it, before anything else: the moment between the decision of
         *  the session to connect and the arrival of its thread at the
         *  transport. */
        volatile         Runnable                        beforeConnect;

        void queueReply( String reply )
        {
            replies.add( reply );
        }

        java.util.List< String > outboundFrames()
        {
            return outbound;
        }

        @Override
        public void connect( URI uri, Listener listener )
        {
            Runnable hook = beforeConnect;
            if ( hook != null )
            {
                hook.run();
            }
            // Same rule as the real transport (bind): for an attempt that has
            // ended meanwhile nothing is opened, and what is in place — the
            // connection of a newer attempt — is not touched.
            if ( !listener.stillWanted() )
            { throw new SessionException( "fake WS: the attempt has ended meanwhile" ); }
            listenerRef.set( listener );
            if ( deferOpen )
            {
                return;
            }
            open = true;
            // JDK WS fires onOpen on its reader thread; we just call it inline
            // — the orchestrator must be thread-safe enough that this works.
            listener.onOpen();
        }

        /** Test hook: the WebSocket upgrade of a deferred connect completes now. */
        void fireOpen()
        {
            open = true;
            Listener l = listenerRef.get();
            if ( l != null )
            {
                l.onOpen();
            }
        }

        /** The listener of the connection opened last. */
        Listener listener()
        {
            return listenerRef.get();
        }

        @Override
        public void sendText( String text )
        {
            if ( !open )
            { throw new SessionException( "fake WS not open" ); }
            if ( failNextSend )
            {
                failNextSend = false;
                throw new SessionException( "fake WS: this send fails" );
            }
            outbound.add( text );
            // Deliver the next queued reply, if any.
            String   reply = replies.poll();
            Listener l     = listenerRef.get();
            if ( reply != null && l != null )
            {
                deliverText( l, reply );
            }
        }

        /**
         * A text message as a Miniserver sends it: its header first — type
         * {@code TEXT_MESSAGE}, the length of the text in bytes — then the
         * text. (Measured: 35 text messages out of 35.)
         */
        private void deliverText( Listener l, String text )
        {
            byte[] forced = nextTextHeader;
            nextTextHeader = null;
            if ( nextTextWithoutHeader )
            {
                nextTextWithoutHeader = false;
            }
            else
            {
                l.onBinary( forced != null ? forced : textHeader( text.getBytes( StandardCharsets.UTF_8 ).length ) );
            }
            l.onText( text );
        }

        /** The 8-byte header that announces a text message of {@code bytes} bytes. */
        static byte[] textHeader( int bytes )
        {
            return ByteBuffer.allocate( 8 ).order( ByteOrder.LITTLE_ENDIAN )
                             .put( ( byte ) 0x03 ).put( ( byte ) 0 ).put( ( byte ) 0 ).put( ( byte ) 0 )
                             .putInt( bytes ).array();
        }

        /** Test hook: simulate a transport error on the live listener — a TCP
         *  reset / broken pipe, the typical signature of a Miniserver reboot.
         *  The JDK WebSocket delivers these via {@code onError}, not a clean
         *  {@code onClose} frame. */
        void fireError( Throwable error )
        {
            Listener l = listenerRef.get();
            if ( l != null )
            {
                l.onError( error );
            }
        }

        /** Test hook: a text message pushed by the Miniserver — its header, then the text. */
        void fireText( String text )
        {
            Listener l = listenerRef.get();
            if ( l != null )
            {
                deliverText( l, text );
            }
        }

        /** Test hook: a text frame alone — whatever header comes before it is the test's business. */
        void fireTextAlone( String text )
        {
            Listener l = listenerRef.get();
            if ( l != null )
            {
                l.onText( text );
            }
        }

        /** Test hook: a binary frame pushed by the Miniserver. */
        void fireBinary( byte[] data )
        {
            Listener l = listenerRef.get();
            if ( l != null )
            {
                l.onBinary( data );
            }
        }

        /** Test hook: simulate a peer-initiated close frame. */
        void fireClose( int statusCode, String reason )
        {
            Listener l = listenerRef.get();
            if ( l != null )
            {
                l.onClose( statusCode, reason );
            }
        }

        @Override
        public void close( String reason )
        {
            closeReasons.add( reason );
            open = false;
        }

        // The operations tied to one connection are re-implemented here, not
        // inherited: the production ones serialise on the transport's monitor,
        // which this fake must not hold while it delivers a scripted reply
        // from inside sendText (the real transport delivers replies on its
        // reader thread, never from inside a send). Same rule as production:
        // only the listener of the current connection may act on it.

        @Override
        public void sendText( Listener owner, String text )
        {
            if ( owner != listenerRef.get() )
            { throw new SessionException( "fake WS: connection has been replaced" ); }
            sendText( text );
        }

        @Override
        public void close( Listener owner, String reason )
        {
            if ( owner == listenerRef.get() )
            { close( reason ); }
        }

        @Override
        public void abort( Listener owner )
        {
            if ( owner == listenerRef.get() )
            { close( "aborted" ); }
        }

        /** Recorded only: this fake has no line to watch. A test plays the
         *  transport's verdict with {@code fireClose( 1006, … )}. */
        @Override
        public void watchSilence( Listener owner )
        {
            watched.add( owner );
        }

        @Override
        public boolean isOpen()
        {
            return open;
        }
    }
}
