/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.http;

import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests {@link MiniserverHttpClient} against an embedded
 * {@link com.sun.net.httpserver.HttpServer} (JDK built-in, no extra deps).
 * <p>
 * The fake miniserver listens on a fixed port that's also pinned in the
 * Quarkus {@link QuarkusTestProfile} below. We use a fixed port (not an
 * ephemeral one) because {@code @TestProfile.getConfigOverrides()} runs
 * BEFORE {@code @BeforeAll} — so we cannot resolve a dynamic port at test
 * setup time and feed it back through the config layer. The fixed port
 * (19999) is in the 1024+ unprivileged range, unlikely to collide on a
 * dev/CI host.
 */
@QuarkusTest
@TestProfile( MiniserverHttpClientTest.FakeMiniserverProfile.class )
@DisplayName( "MiniserverHttpClient — GETs cfgApi + getPublicKey from an embedded HTTP server" )
class MiniserverHttpClientTest
{
    /** Fixed port — must match the value in {@link FakeMiniserverProfile}. */
    private static final int PORT = 19999;

    private static       HttpServer             server;
    private static final AtomicInteger          cfgApiCallCount    = new AtomicInteger();
    private static final AtomicInteger          publicKeyCallCount = new AtomicInteger();
    /** Per-path response body — mutated per test. */
    private static final Map< String, String >  RESPONSES          = new ConcurrentHashMap<>();
    /** Per-path HTTP status — defaults to 200 unless overridden. */
    private static final Map< String, Integer > STATUSES           = new ConcurrentHashMap<>();

    /** The paths as they arrived on the wire, before decoding. */
    private static final java.util.List< String > RAW_PATHS = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** The query strings as they arrived on the wire ({@code null} when there was none). */
    private static final java.util.List< String > RAW_QUERIES = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** A status that makes the server drop the connection without answering. */
    private static final int DROP_CONNECTION = -1;

    /** Per-path delay before the server answers, in milliseconds. */
    private static final Map< String, Integer > DELAYS_MS = new ConcurrentHashMap<>();

    @Inject
    MiniserverHttpClient client;

    public static class FakeMiniserverProfile implements QuarkusTestProfile
    {
        @Override
        public Map< String, String > getConfigOverrides()
        {
            return Map.of(
                    "loxone.miniserver.connection.host", "127.0.0.1",
                    "loxone.miniserver.connection.port", String.valueOf( PORT ),
                    "loxone.miniserver.connection.secure", "false"
                         );
        }
    }

    @BeforeAll
    static void startServer() throws IOException
    {
        server = HttpServer.create( new InetSocketAddress( "127.0.0.1", PORT ), 0 );
        server.createContext( "/", exchange ->
        {
            String path = exchange.getRequestURI().getPath();
            RAW_PATHS.add( exchange.getRequestURI().getRawPath() );
            RAW_QUERIES.add( String.valueOf( exchange.getRequestURI().getRawQuery() ) );
            if ( STATUSES.getOrDefault( path, 200 ) == DROP_CONNECTION )
            {
                exchange.close();
                return;
            }
            if ( path.endsWith( "/jdev/cfg/apiKey" ) )
            { cfgApiCallCount.incrementAndGet(); }
            if ( path.endsWith( "/jdev/sys/getPublicKey" ) )
            { publicKeyCallCount.incrementAndGet(); }

            Integer delay = DELAYS_MS.get( path );
            if ( delay != null )
            {
                try { Thread.sleep( delay ); }
                catch ( InterruptedException e ) { Thread.currentThread().interrupt(); }
            }
            String body    = RESPONSES.getOrDefault( path, "default" );
            int    code    = STATUSES.getOrDefault( path, 200 );
            byte[] payload = body.getBytes( StandardCharsets.UTF_8 );
            exchange.sendResponseHeaders( code, payload.length == 0 ? -1 : payload.length );
            try ( OutputStream os = exchange.getResponseBody() )
            {
                os.write( payload );
            }
        } );
        server.start();
    }

    @AfterAll
    static void stopServer()
    {
        if ( server != null )
        {
            server.stop( 0 );
        }
    }

    @BeforeEach
    void resetServerState()
    {
        RESPONSES.clear();
        STATUSES.clear();
        RAW_PATHS.clear();
        RAW_QUERIES.clear();
        DELAYS_MS.clear();
    }

    // ---------------------------------------------------------------- the hash key, for a caller that cannot wait

    @Test
    @DisplayName( "hash key asked with a deadline of its own: a Miniserver slower than that gives a failure at the deadline — not at the usual request timeout" )
    void hashKeyRequestHonoursItsOwnDeadline()
    {
        String path = "/jdev/sys/getkey/admin";
        RESPONSES.put( path, "{\"LL\":{\"control\":\"dev/sys/getkey\",\"value\":\"A1B2C3\",\"Code\":\"200\"}}" );
        DELAYS_MS.put( path, 700 );

        long started = System.nanoTime();
        assertThatThrownBy( () -> client.fetchHashKey( "admin", java.time.Duration.ofMillis( 150 ) ) )
                .isInstanceOf( InvalidLoxoneResponseException.class );
        long elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis( System.nanoTime() - started );
        assertThat( elapsed ).as( "gave up at its own deadline, before the answer" ).isLessThan( 600 );

        // The same slow answer, asked without a deadline of its own: it is waited for.
        assertThat( client.fetchHashKey( "admin" ) ).contains( "A1B2C3" );
    }

    // ---------------------------------------------------------------- what a failed admin request shows

    private static final String ACCESS_CODE_PATH = "jdev/sps/updateuseraccesscode/0a5fa72f-018b-0050-1900000000000000/246813";
    private static final String SHOWN_PATH       = "jdev/sps/updateuseraccesscode/0a5fa72f-018b-0050-1900000000000000/…";

    @Test
    @DisplayName( "admin request: sent complete — the command with its value, the authentication, the user with %20 for a space" )
    void adminRequestIsSentComplete()
    {
        RESPONSES.put( "/" + ACCESS_CODE_PATH, "{\"LL\":{\"Code\":\"200\"}}" );

        client.sendAuthenticatedAdminGet( ACCESS_CODE_PATH, "Jean Dupont", "A1B2C3D4E5F6" );

        assertThat( RAW_PATHS ).containsExactly( "/" + ACCESS_CODE_PATH );
        assertThat( RAW_QUERIES ).containsExactly( "autht=A1B2C3D4E5F6&user=Jean%20Dupont" );
    }

    @Test
    @DisplayName( "admin request refused (HTTP 500): the message shows the command — not the code, not what authenticates the request" )
    void refusedAdminRequestHidesItsSecrets()
    {
        STATUSES.put( "/" + ACCESS_CODE_PATH, 500 );

        assertThatThrownBy( () -> client.sendAuthenticatedAdminGet( ACCESS_CODE_PATH, "Jean Dupont", "A1B2C3D4E5F6" ) )
                .isInstanceOf( InvalidLoxoneResponseException.class )
                .hasMessageContaining( "HTTP 500" )
                .hasMessageContaining( SHOWN_PATH )
                .satisfies( MiniserverHttpClientTest::holdsNoSecret );
    }

    @Test
    @DisplayName( "admin request answered with an empty body: same discretion" )
    void emptyAdminAnswerHidesItsSecrets()
    {
        RESPONSES.put( "/" + ACCESS_CODE_PATH, "" );

        assertThatThrownBy( () -> client.sendAuthenticatedAdminGet( ACCESS_CODE_PATH, "Jean Dupont", "A1B2C3D4E5F6" ) )
                .isInstanceOf( InvalidLoxoneResponseException.class )
                .hasMessageContaining( "body is empty" )
                .hasMessageContaining( SHOWN_PATH )
                .satisfies( MiniserverHttpClientTest::holdsNoSecret );
    }

    @Test
    @DisplayName( "admin request cut by the network: same discretion" )
    void cutAdminRequestHidesItsSecrets()
    {
        STATUSES.put( "/" + ACCESS_CODE_PATH, DROP_CONNECTION );

        assertThatThrownBy( () -> client.sendAuthenticatedAdminGet( ACCESS_CODE_PATH, "Jean Dupont", "A1B2C3D4E5F6" ) )
                .isInstanceOf( InvalidLoxoneResponseException.class )
                .hasMessageContaining( "I/O failure" )
                .hasMessageContaining( SHOWN_PATH )
                .satisfies( MiniserverHttpClientTest::holdsNoSecret );
    }

    /** Neither the message of the failure nor the messages of its causes hold the code or the authentication. */
    private static void holdsNoSecret( Throwable failure )
    {
        for ( Throwable t = failure; t != null; t = t.getCause() )
        {
            assertThat( String.valueOf( t.getMessage() ) )
                    .doesNotContain( "246813" )
                    .doesNotContain( "A1B2C3D4E5F6" )
                    .doesNotContain( "autht" )
                    .doesNotContain( "Dupont" );
        }
    }

    @Test
    @DisplayName( "getkey2 / getkey: a user name with a space or an accent reaches the Miniserver, encoded for the address" )
    void userNameIsMadeFitForTheAddress()
    {
        RESPONSES.put( "/jdev/sys/getkey2/Jean Dupont", "KEY-AND-SALT" );
        RESPONSES.put( "/jdev/sys/getkey/Zoé Martin", "HASH-KEY" );

        // A space is what made the request fail before it left: an address
        // cannot hold one (the HTTP client encodes an accent by itself).
        assertThat( client.fetchKeyAndSalt( "Jean Dupont" ) ).isEqualTo( "KEY-AND-SALT" );
        assertThat( client.fetchHashKey( "Zoé Martin" ) ).isEqualTo( "HASH-KEY" );

        assertThat( RAW_PATHS ).containsExactly( "/jdev/sys/getkey2/Jean%20Dupont", "/jdev/sys/getkey/Zo%C3%A9%20Martin" );
    }

    @Test
    @DisplayName( "getkey2 / getkey: an ordinary user name is sent exactly as before" )
    void ordinaryUserNameIsSentUnchanged()
    {
        RESPONSES.put( "/jdev/sys/getkey2/admin", "A" );
        RESPONSES.put( "/jdev/sys/getkey/max.mustermann@example.com", "B" );

        client.fetchKeyAndSalt( "admin" );
        client.fetchHashKey( "max.mustermann@example.com" );

        assertThat( RAW_PATHS ).containsExactly( "/jdev/sys/getkey2/admin", "/jdev/sys/getkey/max.mustermann@example.com" );
    }

    @Test
    @DisplayName( "fetchCfgApi returns the body when the server replies 200" )
    void cfgApiHappy()
    {
        RESPONSES.put( "/jdev/cfg/apiKey", "FAKE-CFG-API-RESPONSE" );
        STATUSES.put( "/jdev/cfg/apiKey", 200 );
        int callsBefore = cfgApiCallCount.get();

        String body = client.fetchCfgApi();

        assertThat( body ).isEqualTo( "FAKE-CFG-API-RESPONSE" );
        assertThat( cfgApiCallCount.get() ).isEqualTo( callsBefore + 1 );
    }

    @Test
    @DisplayName( "fetchPublicKey returns the body when the server replies 200" )
    void publicKeyHappy()
    {
        RESPONSES.put( "/jdev/sys/getPublicKey", "FAKE-PUBKEY" );
        STATUSES.put( "/jdev/sys/getPublicKey", 200 );
        int callsBefore = publicKeyCallCount.get();

        String body = client.fetchPublicKey();

        assertThat( body ).isEqualTo( "FAKE-PUBKEY" );
        assertThat( publicKeyCallCount.get() ).isEqualTo( callsBefore + 1 );
    }

    @Test
    @DisplayName( "non-200 status throws InvalidLoxoneResponseException" )
    void non200Throws()
    {
        RESPONSES.put( "/jdev/cfg/apiKey", "not found" );
        STATUSES.put( "/jdev/cfg/apiKey", 503 );

        assertThatThrownBy( () -> client.fetchCfgApi() )
                .isInstanceOf( InvalidLoxoneResponseException.class )
                .hasMessageContaining( "HTTP 503" );
    }

    @Test
    @DisplayName( "empty body on 200 throws InvalidLoxoneResponseException" )
    void emptyBodyThrows()
    {
        RESPONSES.put( "/jdev/cfg/apiKey", "" );
        STATUSES.put( "/jdev/cfg/apiKey", 200 );

        assertThatThrownBy( () -> client.fetchCfgApi() )
                .isInstanceOf( InvalidLoxoneResponseException.class )
                .hasMessageContaining( "body is empty" );
    }

    // ============================================================
    //  Keep-alive / connection reuse
    // ============================================================

    @Test
    @DisplayName( "N successive GETs reuse the same TCP connection (keep-alive)" )
    void reuseConnectionsAcrossCalls() throws Exception
    {
        // Capture the remote port of each request on the server side.
        // If keep-alive is in effect, the JDK HttpClient keeps the
        // socket open and all N requests come from the SAME port (same
        // TCP connection). If keep-alive were disabled (for example by
        // forcing Connection: close), each request would open a new
        // ephemeral socket from a different port.
        java.util.Set< Integer > observedPorts =
                java.util.Collections.synchronizedSet( new java.util.HashSet<>() );
        com.sun.net.httpserver.HttpContext probe = server.createContext(
                "/jdev/cfg/apiKey", exchange ->
                {
                    observedPorts.add( exchange.getRemoteAddress().getPort() );
                    byte[] body = "FAKE".getBytes( StandardCharsets.UTF_8 );
                    exchange.sendResponseHeaders( 200, body.length );
                    try ( OutputStream os = exchange.getResponseBody() ) { os.write( body ); }
                } );
        try
        {
            long start = System.nanoTime();
            for ( int i = 0; i < 10; i++ )
            {
                String body = client.fetchCfgApi();
                assertThat( body ).isEqualTo( "FAKE" );
            }
            long elapsedMs = ( System.nanoTime() - start ) / 1_000_000;

            // Asserts:
            // (1) The JDK HttpClient pools connections —
            //     observedPorts should contain ONLY ONE port (the same
            //     TCP connection reused 10 times).
            // (2) Total time << 5s on loopback.
            assertThat( observedPorts )
                    .as( "keep-alive must reuse the same TCP connection" )
                    .hasSize( 1 );
            assertThat( elapsedMs ).isLessThan( 5_000L );
        }
        finally
        {
            server.removeContext( probe );
        }
    }
}
