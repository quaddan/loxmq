/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import com.quaddan.iot.loxmq.miniserver.crypto.LoxoneCryptoService;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code loxone.miniserver.security.token.kill-on-close=false}, given as a
 * setting — not switched by a test hook: the program then stops without
 * asking the Miniserver to cancel its token.
 *
 * <p>The other side — the token IS cancelled at shutdown and at an operator
 * disconnect — is in {@link SessionOrchestratorTest}, which runs with the
 * default ({@code true}). A class of its own because an application can be
 * shut down only once.
 */
@QuarkusTest
@TestProfile( TokenKeptAtShutdownTest.KillOnCloseOffProfile.class )
@DisplayName( "Token — kill-on-close=false: nothing is asked of the Miniserver when the program stops" )
class TokenKeptAtShutdownTest
{
    /** Fixed port — embedded HTTP server for the getkey2 step of the handshake. */
    private static final int HTTP_PORT = 19996;

    private static HttpServer httpServer;
    /** The paths asked of the embedded HTTP server. Other requests than the
     *  ones of the handshake arrive there too: a session that becomes
     *  RUNNING starts its diagnostics. */
    private static final List< String > httpPaths = new CopyOnWriteArrayList<>();

    private static final java.nio.file.Path TEST_CACHE_DIR =
            java.nio.file.Path.of( System.getProperty( "java.io.tmpdir" ),
                                   "loxone-token-kept-test-" + System.nanoTime() );

    @Inject
    SessionOrchestrator orchestrator;

    @Inject
    SessionTracker tracker;

    @Inject
    LoxoneCryptoService crypto;

    public static class KillOnCloseOffProfile implements QuarkusTestProfile
    {
        @Override
        public Map< String, String > getConfigOverrides()
        {
            return Map.of(
                    "loxone.miniserver.security.token.kill-on-close", "false",
                    "loxone.miniserver.connection.host", "127.0.0.1",
                    "loxone.miniserver.connection.port", String.valueOf( HTTP_PORT ),
                    "loxone.miniserver.connection.secure", "false",
                    "loxone.miniserver.security.credentials.user", "YWRtaW4=",        // Base64("admin")
                    "loxone.miniserver.security.credentials.password", "cGFzc3dvcmQ=",    // Base64("password")
                    "loxone.miniserver.cache.directory", TEST_CACHE_DIR.toString()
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
            byte[] payload = """
                             {"LL":{"control":"dev/sys/getkey2/YWRtaW4=","value":\
                             {"key":"0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF",\
                             "salt":"DEADBEEF","hashAlg":"SHA256"},"code":"200"}}""".getBytes( StandardCharsets.UTF_8 );
            exchange.sendResponseHeaders( 200, payload.length );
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
        {
            httpServer.stop( 0 );
        }
    }

    @Test
    @DisplayName( "shutdown of an established session ⇒ a clean Close, and nothing else: no request for the hash key, no killtoken" )
    void shutdown_asksNothingOfTheMiniserver() throws Exception
    {
        SessionOrchestratorTest.FakeMiniserverWebSocket fakeWs = new SessionOrchestratorTest.FakeMiniserverWebSocket();
        QuarkusMock.installMockForType( fakeWs, JdkMiniserverWebSocket.class );
        KeyPairGenerator rsa = KeyPairGenerator.getInstance( "RSA" );
        rsa.initialize( 2048 );
        crypto.loadPublicKey( Base64.getEncoder().encodeToString( rsa.generateKeyPair().getPublic().getEncoded() ) );

        long validUntil = ChronoUnit.SECONDS.between(
                LocalDateTime.of( 2009, 1, 1, 0, 0, 0 ).atZone( ZoneId.of( "UTC" ) ).toInstant(),
                Instant.now().plusSeconds( 86_400 ) );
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
        assertThat( tracker.token() ).isPresent();
        int framesOfTheHandshake = fakeWs.outboundFrames().size();
        // Were the token cancelled, its answer would be here to be read.
        fakeWs.queueReply( """
                           {"LL":{"control":"dev/sys/killtoken/ABCDEF0123/admin","value":"","Code":"200"}}""" );

        orchestrator.shutdown();

        assertThat( fakeWs.outboundFrames() ).as( "no killtoken" ).hasSize( framesOfTheHandshake );
        // The handshake asked for getkey2; a cancellation would start with getkey.
        assertThat( httpPaths ).as( "the handshake did ask for its key" ).anyMatch( path -> path.startsWith( "/jdev/sys/getkey2/" ) );
        assertThat( httpPaths ).as( "no request for the hash key" ).noneMatch( path -> path.startsWith( "/jdev/sys/getkey/" ) );
        assertThat( fakeWs.closeReasons ).containsExactly( "loxmq is shutting down" );
        assertThat( fakeWs.isOpen() ).isFalse();
    }
}
