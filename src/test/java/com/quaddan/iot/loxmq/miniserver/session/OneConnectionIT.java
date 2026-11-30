/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import com.quaddan.iot.loxmq.testresources.FakeMiniserverBehindARelayResource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.ResourceArg;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.function.IntSupplier;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * How many connections the packaged program holds to the Miniserver — counted
 * where the Miniserver would count them: at the relay in front of the fake
 * one, which knows every connection the program opened and whether it was
 * ended.
 *
 * <p>The rule: one WebSocket while the session is established, none once it
 * is over — whatever ended it — and never two at the same time. A connection
 * left open behind the program is a slot the Miniserver cannot give to
 * anyone else.
 *
 * <p>The line is watched closely here (a loss is declared after 1.5 s of
 * silence) so that a power cut is found out within the test. What the
 * program does when it closes a connection the Miniserver no longer answers
 * on is in {@link StuckMiniserverCloseIT}.
 */
@QuarkusIntegrationTest
@QuarkusTestResource( value = FakeMiniserverBehindARelayResource.class, restrictToAnnotatedClass = true,
                      initArgs = {
                              @ResourceArg( name = "loxone.miniserver.connection.ws.ping-after-silence", value = "PT0.3S" ),
                              @ResourceArg( name = "loxone.miniserver.connection.ws.lost-after-silence", value = "PT1.5S" ) } )
@DisplayName( "OneConnectionIT — one WebSocket to the Miniserver while connected, none afterwards, never two" )
class OneConnectionIT
{
    private ConnectionSampler sampler;

    @BeforeEach
    void watchTheConnections()
    {
        sampler = new ConnectionSampler( FakeMiniserverBehindARelayResource::openWebSockets );
    }

    @AfterEach
    void miniserverIsBack()
    {
        sampler.stop();
        FakeMiniserverBehindARelayResource.restoreTheLine();
    }

    @Test
    @DisplayName( "ten disconnects and connects by the operator ⇒ one connection while connected, none while disconnected" )
    void operatorDisconnectsAndConnects() throws InterruptedException
    {
        running();
        for ( int i = 1; i <= 10; i++ )
        {
            given().when().post( "/api/v1/disconnect" ).then().statusCode( 200 ).body( "state", equalTo( "CLOSED" ) );
            assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 0, Duration.ofSeconds( 10 ) ) )
                    .as( "WebSocket connections still held after disconnect %d", i ).isZero();

            given().when().post( "/api/v1/connect" ).then().statusCode( 200 ).body( "state", equalTo( "RUNNING" ) );
            assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 1, Duration.ofSeconds( 10 ) ) )
                    .as( "WebSocket connections held after connect %d", i ).isEqualTo( 1 );
        }
        assertThat( sampler.longestTimeWithMoreThanOne() ).as( "time spent with two WebSockets open" )
                                                           .isLessThan( Duration.ofSeconds( 1 ) );
    }

    @Test
    @DisplayName( "ten forced reconnections in a row ⇒ ten new connections, and only the last one is left" )
    void forcedReconnections() throws InterruptedException
    {
        running();
        int before = FakeMiniserverBehindARelayResource.webSocketsEverOpened();
        for ( int i = 1; i <= 10; i++ )
        {
            given().when().post( "/api/v1/reconnect" ).then().statusCode( 200 ).body( "state", equalTo( "RUNNING" ) );
        }
        assertThat( FakeMiniserverBehindARelayResource.webSocketsEverOpened() - before )
                .as( "connections opened by ten reconnections" ).isEqualTo( 10 );
        assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 1, Duration.ofSeconds( 10 ) ) )
                .as( "WebSocket connections held after ten reconnections" ).isEqualTo( 1 );
        assertThat( sampler.longestTimeWithMoreThanOne() ).as( "time spent with two WebSockets open" )
                                                           .isLessThan( Duration.ofSeconds( 1 ) );
    }

    @Test
    @DisplayName( "three power cuts ⇒ each time the connection is let go of within seconds, and one connection once the Miniserver is back" )
    void powerCuts() throws InterruptedException
    {
        running();
        for ( int i = 1; i <= 3; i++ )
        {
            FakeMiniserverBehindARelayResource.cutTheLine();
            // Nothing is closed by the cut: only the program can end the
            // connection it holds — once its watch on the line found out.
            assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 0, Duration.ofSeconds( 15 ) ) )
                    .as( "WebSocket connections still held after power cut %d", i ).isZero();
            assertThat( sessionState() ).as( "session state during power cut %d", i ).isNotEqualTo( "RUNNING" );

            FakeMiniserverBehindARelayResource.restoreTheLine();
            assertThat( awaitState( "RUNNING", Duration.ofSeconds( 60 ) ) )
                    .as( "session state after the Miniserver came back from cut %d", i ).isEqualTo( "RUNNING" );
            assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 1, Duration.ofSeconds( 10 ) ) )
                    .as( "WebSocket connections held after the Miniserver came back from cut %d", i ).isEqualTo( 1 );
        }
        assertThat( sampler.longestTimeWithMoreThanOne() ).as( "time spent with two WebSockets open" )
                                                           .isLessThan( Duration.ofSeconds( 1 ) );
    }

    @Test
    @DisplayName( "the connections of the HTTP requests to the Miniserver are given back: none is left a minute and a half after the last one" )
    void httpConnectionsAreGivenBack() throws InterruptedException
    {
        running();
        // One more request over HTTP (the handshake made some already).
        given().when().post( "/api/v1/sdcard/test" ).then().statusCode( 200 );
        int  justAfter = FakeMiniserverBehindARelayResource.openHttpConnections();
        long start     = System.nanoTime();
        // The HTTP client keeps a connection for a while, to use it again
        // (30 s unless the JDK is told otherwise), then closes it.
        int  left      = eventually( FakeMiniserverBehindARelayResource::openHttpConnections, 0, Duration.ofSeconds( 90 ) );
        long seconds   = Duration.ofNanos( System.nanoTime() - start ).toSeconds();
        System.out.printf( "[OneConnectionIT] HTTP connections to the Miniserver: %d just after the last request, %d after %d s%n",
                           justAfter, left, seconds );

        assertThat( left ).as( "HTTP connections still held %d s after the last request (%d just after it)", seconds, justAfter ).isZero();
        assertThat( FakeMiniserverBehindARelayResource.openWebSockets() ).as( "and the WebSocket is still there" ).isEqualTo( 1 );
    }

    // ---------------------------------------------------------------- helpers

    /** Brings the session to RUNNING, whatever the previous test left. */
    static void running()
    {
        if ( !"RUNNING".equals( sessionState() ) )
        {
            given().when().post( "/api/v1/bootstrap" ).then().statusCode( 200 );
            given().when().post( "/api/v1/connect" ).then().statusCode( 200 ).body( "state", equalTo( "RUNNING" ) );
        }
    }

    static String sessionState()
    {
        return given().when().get( "/api/v1/state" ).then().statusCode( 200 )
                      .extract().jsonPath().getString( "session.state" );
    }

    static String awaitState( String wanted, Duration timeout ) throws InterruptedException
    {
        long   deadline = System.nanoTime() + timeout.toNanos();
        String state    = sessionState();
        while ( !wanted.equals( state ) && System.nanoTime() < deadline )
        {
            Thread.sleep( 100 );
            state = sessionState();
        }
        return state;
    }

    /** Waits until the count is the expected one, and gives the last count read. */
    static int eventually( IntSupplier count, int expected, Duration timeout ) throws InterruptedException
    {
        long deadline = System.nanoTime() + timeout.toNanos();
        int  value    = count.getAsInt();
        while ( value != expected && System.nanoTime() < deadline )
        {
            Thread.sleep( 50 );
            value = count.getAsInt();
        }
        return value;
    }

    /**
     * Reads the count every 20 ms and keeps the longest time it stayed above
     * one. (A moment above one is not a fault by itself: the relay learns
     * that a connection was dropped a few milliseconds after the program
     * dropped it.)
     */
    static final class ConnectionSampler
    {
        private final Thread     thread;
        private volatile boolean stopped;
        private volatile long    longestNanos;

        ConnectionSampler( IntSupplier count )
        {
            thread = new Thread( () ->
            {
                long since = -1;
                while ( !stopped )
                {
                    long now = System.nanoTime();
                    if ( count.getAsInt() > 1 )
                    {
                        if ( since < 0 )
                        {
                            since = now;
                        }
                        longestNanos = Math.max( longestNanos, now - since );
                    }
                    else
                    {
                        since = -1;
                    }
                    try
                    {
                        Thread.sleep( 20 );
                    }
                    catch ( InterruptedException e )
                    {
                        return;
                    }
                }
            }, "connection-sampler" );
            thread.setDaemon( true );
            thread.start();
        }

        Duration longestTimeWithMoreThanOne()
        {
            return Duration.ofNanos( longestNanos );
        }

        void stop()
        {
            stopped = true;
            thread.interrupt();
        }
    }
}
