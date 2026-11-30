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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.Predicate;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * The Miniserver loses its power while a session is established — against
 * the real application and its real WebSocket client.
 *
 * <p>A power cut closes nothing: no Close frame, no reset, and whatever the
 * program writes is still accepted by its own system. Nothing reports it.
 * (On a real installation the session stayed RUNNING for three to four
 * minutes, and 52 commands were written into the void — production,
 * 2026-11-30.) The fake Miniserver is reached through a relay that cuts the
 * line exactly that way.
 *
 * <p>The IT checks, end to end, with a Ping after 0.3 s of silence and the
 * line lost after 1.5 s:
 * <ol>
 *   <li>a Miniserver that is there but has nothing to say is <b>not</b>
 *       lost: it answers the Pings, the session stays up well past the
 *       limit;</li>
 *   <li>once the line is cut the session is ended in seconds, with close
 *       code 1006, and a reconnection is under way — nobody asked for it;</li>
 *   <li>once the Miniserver is back that reconnection reaches RUNNING on its
 *       own, and the new connection is watched in its turn.</li>
 * </ol>
 */
@QuarkusIntegrationTest
@QuarkusTestResource( value = FakeMiniserverBehindARelayResource.class, restrictToAnnotatedClass = true,
                      initArgs = {
                              @ResourceArg( name = "loxone.miniserver.connection.ws.ping-after-silence", value = "PT0.3S" ),
                              @ResourceArg( name = "loxone.miniserver.connection.ws.lost-after-silence", value = "PT1.5S" ) } )
@DisplayName( "PowerCutIT — a Miniserver that vanishes is found out in seconds, and picked up again when it is back" )
class PowerCutIT
{
    private static final Duration LOST_AFTER = Duration.ofMillis( 1_500 );

    @AfterEach
    void miniserverIsBack()
    {
        FakeMiniserverBehindARelayResource.restoreTheLine();
    }

    @Test
    @DisplayName( "power cut on an established session ⇒ ended with code 1006 within seconds, reconnected by itself once the Miniserver is back" )
    void powerCut_isFoundOutInSeconds_thenTheSessionComesBack() throws InterruptedException, IOException
    {
        given().when().post( "/api/v1/bootstrap" ).then().statusCode( 200 );
        given().when().post( "/api/v1/connect" ).then().statusCode( 200 ).body( "state", equalTo( "RUNNING" ) );
        String connectedAt = sessionField( "connectedAt" );

        // 1. The Miniserver is there and says nothing: the session must hold,
        //    well past the limit — the Pings are answered.
        Thread.sleep( LOST_AFTER.multipliedBy( 3 ).toMillis() );
        assertThat( sessionField( "state" ) ).as( "an idle Miniserver that answers the Pings" ).isEqualTo( "RUNNING" );
        assertThat( sessionField( "connectedAt" ) ).as( "the same connection all along" ).isEqualTo( connectedAt );

        // 2. Power cut: nothing passes any more, nothing is closed.
        long cutAt = System.nanoTime();
        FakeMiniserverBehindARelayResource.cutTheLine();

        String after = await( "state", s -> !"RUNNING".equals( s ), Duration.ofSeconds( 20 ) );
        Duration took = Duration.ofNanos( System.nanoTime() - cutAt );
        assertThat( after ).as( "session state after the cut" ).isNotEqualTo( "RUNNING" );
        assertThat( took ).as( "time to find the cut out (limit %s)", LOST_AFTER ).isLessThan( Duration.ofSeconds( 8 ) );

        // The loss was reported as a closure with code 1006…
        String errors   = errorLog();
        long   deadline = System.nanoTime() + Duration.ofSeconds( 5 ).toNanos();
        while ( !errors.contains( "code=1006" ) && System.nanoTime() < deadline )
        {
            Thread.sleep( 100 );
            errors = errorLog();
        }
        assertThat( errors ).contains( "WS closed: code=1006" )
                            .contains( "nothing received from the Miniserver for" )
                            .contains( "CONNECTION_LOST" );
        // …and the reconnection is under way, without any request.
        assertThat( given().when().get( "/api/v1/state" ).then().statusCode( 200 )
                           .extract().jsonPath().getInt( "session.reconnect.attemptCount" ) )
                .isGreaterThanOrEqualTo( 1 );

        // 3. The Miniserver is back. Nobody calls /connect.
        FakeMiniserverBehindARelayResource.restoreTheLine();

        assertThat( await( "state", "RUNNING"::equals, Duration.ofSeconds( 60 ) ) )
                .as( "session state after the Miniserver came back" ).isEqualTo( "RUNNING" );
        String reconnectedAt = sessionField( "connectedAt" );
        assertThat( reconnectedAt ).as( "a new connection" ).isNotEqualTo( connectedAt );
        given().when()
               .get( "/api/v1/state" )
               .then()
               .statusCode( 200 )
               .body( "session.reconnect.attemptCount", equalTo( 0 ) )
               .body( "session.reconnect.pending", equalTo( false ) );

        // The new connection is watched too — and holds, since the
        // Miniserver answers again.
        Thread.sleep( LOST_AFTER.multipliedBy( 2 ).toMillis() );
        assertThat( sessionField( "state" ) ).isEqualTo( "RUNNING" );
        assertThat( sessionField( "connectedAt" ) ).isEqualTo( reconnectedAt );
    }

    /** The {@code error.log} of the program under test — found the way
     *  {@code ProgramErrorLogGuard} finds it: {@code ${LOG_DIR:logs}}, from
     *  the working directory the program shares with its tests. */
    private static String errorLog() throws IOException
    {
        String configured = System.getenv( "LOG_DIR" );
        Path   file       = Path.of( configured == null || configured.isBlank() ? "logs" : configured ).resolve( "error.log" );
        return Files.exists( file ) ? Files.readString( file ) : "";
    }

    private static String sessionField( String name )
    {
        return given().when().get( "/api/v1/state" ).then().statusCode( 200 )
                      .extract().jsonPath().getString( "session." + name );
    }

    /** Polls a field of the session until {@code wanted} accepts it, or the time is up. */
    private static String await( String field, Predicate< String > wanted, Duration timeout ) throws InterruptedException
    {
        long   deadline = System.nanoTime() + timeout.toNanos();
        String value    = sessionField( field );
        while ( !wanted.test( value ) && System.nanoTime() < deadline )
        {
            Thread.sleep( 100 );
            value = sessionField( field );
        }
        return value;
    }
}
