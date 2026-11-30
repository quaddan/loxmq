/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import com.quaddan.iot.loxmq.testresources.FakeMiniserverFullResource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.ResourceArg;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * A Miniserver that accepts the WebSocket and then says nothing — against the
 * real application and its real WebSocket client.
 *
 * <p>This is the situation no close code and no transport error ever reports:
 * the connection is open, the first handshake command is sent, and no answer
 * comes. Before the handshake deadline existed the session stayed half-way
 * through its handshake for good, and every later connect was refused as
 * "already in progress".
 *
 * <p>The IT checks, end to end:
 * <ol>
 *   <li>the attempt is abandoned at the deadline (pinned to 2 s here) and the
 *       caller gets a clear error;</li>
 *   <li>loxmq retries by itself — nobody calls {@code /connect} again;</li>
 *   <li>once the Miniserver answers again, that automatic retry brings the
 *       session to RUNNING. The new connection uses a new encryption key,
 *       which the fake Miniserver learns from the new key exchange — the
 *       handshake could not complete otherwise.</li>
 * </ol>
 */
@QuarkusIntegrationTest
@QuarkusTestResource( value = FakeMiniserverFullResource.class, restrictToAnnotatedClass = true,
                      initArgs = @ResourceArg( name = "loxone.miniserver.connection.ws.handshake-timeout", value = "PT2S" ) )
@DisplayName( "SilentMiniserverIT — handshake deadline + automatic retry on the real WebSocket client" )
class SilentMiniserverIT
{
    @AfterEach
    void miniserverAnswersAgain()
    {
        FakeMiniserverFullResource.silent( false );
    }

    @Test
    @DisplayName( "Miniserver silent after the connection opens ⇒ attempt abandoned at the deadline, retried by itself, RUNNING once it answers" )
    void silentMiniserver_isAbandonedThenRetried()
    {
        given().when()
               .post( "/api/v1/bootstrap" )
               .then()
               .statusCode( 200 );

        // The Miniserver now accepts WebSocket connections but answers nothing.
        FakeMiniserverFullResource.silent( true );

        // The caller is told within the deadline (2 s) — not after its own
        // patience (13 s), and not never.
        long before = System.nanoTime();
        given().when()
               .post( "/api/v1/connect" )
               .then()
               .statusCode( 502 )
               .body( "error", equalTo( "handshake_failed" ) )
               .body( "message", containsString( "Handshake not completed" ) );
        assertThat( Duration.ofNanos( System.nanoTime() - before ) ).isLessThan( Duration.ofSeconds( 10 ) );

        // A retry is planned or already under way — without any new request.
        assertThat( given().when().get( "/api/v1/state" ).then().statusCode( 200 )
                           .extract().jsonPath().getInt( "session.reconnect.attemptCount" ) )
                .isGreaterThanOrEqualTo( 1 );

        // The Miniserver answers again. Nobody calls /connect: the automatic
        // retry must reach RUNNING on its own.
        FakeMiniserverFullResource.silent( false );

        String state    = null;
        long   deadline = System.nanoTime() + Duration.ofSeconds( 45 ).toNanos();
        while ( System.nanoTime() < deadline )
        {
            state = given().when().get( "/api/v1/state" ).then().statusCode( 200 )
                           .extract().jsonPath().getString( "session.state" );
            if ( "RUNNING".equals( state ) )
            {
                break;
            }
            try
            {
                Thread.sleep( 250 );
            }
            catch ( InterruptedException e )
            {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertThat( state ).as( "session state after the Miniserver answered again" ).isEqualTo( "RUNNING" );

        // Back to normal: the backoff is reset and nothing is pending.
        given().when()
               .get( "/api/v1/state" )
               .then()
               .statusCode( 200 )
               .body( "session.reconnect.attemptCount", equalTo( 0 ) )
               .body( "session.reconnect.pending", equalTo( false ) );
    }
}
