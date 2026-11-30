/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5Client;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.quaddan.iot.loxmq.testresources.MosquittoRestartableTestResource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * The broker is NOT reachable when the binding first tries to connect, and
 * comes up later.
 *
 * <h3>What used to happen</h3>
 * The first connect timed out and the binding considered itself "not
 * connected" for good. But the MQTT client kept retrying on its own: when the
 * broker finally answered, the client subscribed to the command topics, yet
 * the binding refused every publish — no {@code online} status, no state, no
 * {@code app_info}. A new connect request failed with "already connected or
 * connecting" and a disconnect request did nothing. Only a restart helped.
 *
 * <h3>What must happen</h3>
 * <ol>
 *   <li>The first connect request reports a failure — and says the client
 *       keeps trying.</li>
 *   <li>A second request while it is trying is answered clearly.</li>
 *   <li>As soon as the broker answers, the binding is fully connected, by
 *       itself: {@code online} is published and it reports "connected".</li>
 *   <li>It can then be disconnected normally ({@code offline} published).</li>
 * </ol>
 *
 * Reuses {@link MosquittoRestartableTestResource} (fixed host port, the
 * container can be stopped and started again).
 */
@QuarkusIntegrationTest
@QuarkusTestResource( value = MosquittoRestartableTestResource.class, restrictToAnnotatedClass = true )
@DisplayName( "BrokerLateStartIT — broker unreachable at the first connect, reachable later" )
class BrokerLateStartIT
{
    private static final String STATUS_TOPIC =
            "iot/loxmq/7b66ce4a-c00a-453c-8da3-314e971db14d/status";

    @Test
    @DisplayName( "first connect fails → broker comes up → the binding connects by itself and publishes online" )
    void connectsByItselfOnceTheBrokerAnswers() throws Exception
    {
        // 1. The broker is down before the binding ever connected.
        MosquittoRestartableTestResource.crashBroker();
        assertThat( MosquittoRestartableTestResource.isRunning() ).isFalse();

        // 2. The first connect request fails, and says the client keeps trying.
        given().when()
               .post( "/api/v1/transport/connect" )
               .then()
               .statusCode( 502 )
               .body( "status", equalTo( "failed" ) )
               .body( "message", containsString( "retrying in the background" ) );

        //    A second request while it is trying gets a clear answer.
        given().when()
               .post( "/api/v1/transport/connect" )
               .then()
               .statusCode( 502 )
               .body( "message", containsString( "already in progress" ) );

        given().when().get( "/api/v1/state" ).then().body( "broker.connected", equalTo( false ) );

        // 3. The broker comes up. No further request is sent to the binding.
        MosquittoRestartableTestResource.reviveBroker();
        assertThat( MosquittoRestartableTestResource.isRunning() ).isTrue();

        // 4. "online" appears on the status topic — retained, or live if we
        //    subscribed first. Either way the binding connected by itself.
        Mqtt5BlockingClient observer = newObserver();
        try ( Mqtt5BlockingClient.Mqtt5Publishes pubs = observer.publishes( MqttGlobalPublishFilter.ALL ) )
        {
            observer.subscribeWith().topicFilter( STATUS_TOPIC ).send();

            Optional< Mqtt5Publish > online = pubs.receive( 60, TimeUnit.SECONDS );
            assertThat( online )
                    .as( "'online' on %s within 60s of the broker coming up", STATUS_TOPIC )
                    .isPresent();
            assertThat( payload( online.get() ) ).isEqualTo( "online" );

            // 5. The binding reports the connection, and a connect request is a no-op.
            given().when().get( "/api/v1/state" ).then().body( "broker.connected", equalTo( true ) );
            given().when()
                   .post( "/api/v1/transport/connect" )
                   .then()
                   .statusCode( 200 )
                   .body( "status", equalTo( "already-connected" ) );

            // 6. A normal disconnect works: "offline" is published.
            given().when()
                   .post( "/api/v1/transport/disconnect" )
                   .then()
                   .statusCode( 200 )
                   .body( "status", equalTo( "disconnected" ) );

            Optional< Mqtt5Publish > offline = pubs.receive( 10, TimeUnit.SECONDS );
            assertThat( offline ).as( "'offline' on %s after the disconnect", STATUS_TOPIC ).isPresent();
            assertThat( payload( offline.get() ) ).isEqualTo( "offline" );
        }
        finally
        {
            disconnectQuietly( observer );
        }
    }

    @Test
    @DisplayName( "disconnect while the client is still trying to reach the broker → it stops trying; a later connect works" )
    void disconnectWhileRetrying_stopsTheAttempts() throws Exception
    {
        MosquittoRestartableTestResource.crashBroker();

        given().when()
               .post( "/api/v1/transport/connect" )
               .then()
               .statusCode( 502 );

        // Ask to stay disconnected while the client is retrying.
        given().when()
               .post( "/api/v1/transport/disconnect" )
               .then()
               .statusCode( 200 );

        // Give the client time to make its next attempt and be told to stop
        // (its retry delay grows: about 3 s, then 6 s, plus some randomness).
        Thread.sleep( 12_000 );

        // The broker comes up: the binding must NOT connect by itself now.
        MosquittoRestartableTestResource.reviveBroker();
        Thread.sleep( 8_000 );
        given().when().get( "/api/v1/state" ).then().body( "broker.connected", equalTo( false ) );

        // An explicit connect works again.
        given().when()
               .post( "/api/v1/transport/connect" )
               .then()
               .statusCode( 200 )
               .body( "status", equalTo( "connected" ) );

        given().when().post( "/api/v1/transport/disconnect" ).then().statusCode( 200 );
    }

    // ------------------------------------------------------------------------
    //  Helpers
    // ------------------------------------------------------------------------

    private static Mqtt5BlockingClient newObserver()
    {
        Mqtt5BlockingClient c = Mqtt5Client.builder()
                                           .identifier( "broker-late-start-it-observer-" + UUID.randomUUID() )
                                           .serverHost( MosquittoRestartableTestResource.brokerHost() )
                                           .serverPort( MosquittoRestartableTestResource.brokerPort() )
                                           .simpleAuth()
                                           .username( MosquittoRestartableTestResource.AUTH_USER )
                                           .password( MosquittoRestartableTestResource.AUTH_PASS.getBytes( StandardCharsets.UTF_8 ) )
                                           .applySimpleAuth()
                                           .buildBlocking();
        c.connect();
        return c;
    }

    private static String payload( Mqtt5Publish pub )
    {
        return new String( pub.getPayloadAsBytes(), StandardCharsets.UTF_8 );
    }

    private static void disconnectQuietly( Mqtt5BlockingClient client )
    {
        if ( client == null )
        { return; }
        try { client.disconnect(); } catch ( Exception ignored ) { /* best-effort */ }
    }
}
