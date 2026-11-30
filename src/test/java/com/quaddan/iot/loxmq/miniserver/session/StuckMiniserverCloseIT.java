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

import java.time.Duration;

import static com.quaddan.iot.loxmq.miniserver.session.OneConnectionIT.awaitState;
import static com.quaddan.iot.loxmq.miniserver.session.OneConnectionIT.eventually;
import static com.quaddan.iot.loxmq.miniserver.session.OneConnectionIT.running;
import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * The program closes a connection on which the Miniserver no longer answers
 * — a disconnect or a forced reconnection asked by the operator while the
 * Miniserver is stuck or gone, before anything found it out.
 *
 * <p>A closing handshake that is never answered must not leave the
 * connection open: the closing message is written without an error (the
 * system accepts it), and nothing would ever end the connection afterwards.
 *
 * <p>The line is NOT watched in this class
 * ({@code lost-after-silence = PT0S}): the watch would find the silence out
 * and drop the connection by itself, and hide what the close does.
 */
@QuarkusIntegrationTest
@QuarkusTestResource( value = FakeMiniserverBehindARelayResource.class, restrictToAnnotatedClass = true,
                      initArgs = @ResourceArg( name = "loxone.miniserver.connection.ws.lost-after-silence", value = "PT0S" ) )
@DisplayName( "StuckMiniserverCloseIT — closing a connection the Miniserver no longer answers on leaves nothing open" )
class StuckMiniserverCloseIT
{
    @AfterEach
    void miniserverIsBack()
    {
        FakeMiniserverBehindARelayResource.restoreTheLine();
    }

    @Test
    @DisplayName( "disconnect while the Miniserver is stuck ⇒ the connection is let go of, and one connection after the next connect" )
    void disconnect_onAStuckMiniserver_leavesNoConnection() throws InterruptedException
    {
        running();
        assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 1, Duration.ofSeconds( 10 ) ) ).isEqualTo( 1 );

        // From here the Miniserver answers nothing and closes nothing.
        FakeMiniserverBehindARelayResource.cutTheLine();
        given().when().post( "/api/v1/disconnect" ).then().statusCode( 200 ).body( "state", equalTo( "CLOSED" ) );

        assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 0, Duration.ofSeconds( 15 ) ) )
                .as( "WebSocket connections the program still holds after its disconnect" ).isZero();

        FakeMiniserverBehindARelayResource.restoreTheLine();
        given().when().post( "/api/v1/connect" ).then().statusCode( 200 ).body( "state", equalTo( "RUNNING" ) );
        assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 1, Duration.ofSeconds( 10 ) ) )
                .as( "WebSocket connections held once connected again" ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "three forced reconnections while the Miniserver is stuck ⇒ nothing is left open; one connection once it is back" )
    void forcedReconnections_onAStuckMiniserver_leaveNoConnection() throws InterruptedException
    {
        running();
        FakeMiniserverBehindARelayResource.cutTheLine();
        for ( int i = 1; i <= 3; i++ )
        {
            // The connect that follows the close cannot succeed: the answer
            // is not the subject here.
            given().when().post( "/api/v1/reconnect" );
        }
        assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 0, Duration.ofSeconds( 15 ) ) )
                .as( "WebSocket connections the program still holds after three reconnections on a stuck Miniserver" ).isZero();

        FakeMiniserverBehindARelayResource.restoreTheLine();
        if ( !"RUNNING".equals( awaitState( "RUNNING", Duration.ofSeconds( 5 ) ) ) )
        {
            given().when().post( "/api/v1/connect" ).then().statusCode( 200 ).body( "state", equalTo( "RUNNING" ) );
        }
        assertThat( eventually( FakeMiniserverBehindARelayResource::openWebSockets, 1, Duration.ofSeconds( 10 ) ) )
                .as( "WebSocket connections held once the Miniserver is back" ).isEqualTo( 1 );
    }
}
