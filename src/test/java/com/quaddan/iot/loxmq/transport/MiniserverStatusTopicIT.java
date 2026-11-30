/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5Client;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.quaddan.iot.loxmq.testresources.FakeMiniserverFullResource;
import com.quaddan.iot.loxmq.testresources.MosquittoTestResource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;

/**
 * The {@code miniserver_status} topic, read on a real broker from the real
 * application: what Home Assistant would be told.
 *
 * <p>End to end:
 * <ol>
 *   <li>loxmq connects to the broker, no session yet ⇒
 *       {@code connected: false};</li>
 *   <li>the session is established ⇒ {@code connected: true};</li>
 *   <li>a consumer that subscribes <b>afterwards</b> is told at once — the
 *       message is retained;</li>
 *   <li>the operator disconnects ⇒ {@code connected: false}, and why.</li>
 * </ol>
 * (That the message is a JSON object with real booleans matters here: it is
 * written from a map, and this IT also runs against the native program.)
 */
@QuarkusIntegrationTest
@QuarkusTestResource( value = MosquittoTestResource.class, restrictToAnnotatedClass = true )
@QuarkusTestResource( value = FakeMiniserverFullResource.class, restrictToAnnotatedClass = true )
@DisplayName( "MiniserverStatusTopicIT — is the Miniserver connected, as a consumer reads it on the broker" )
class MiniserverStatusTopicIT
{
    private static final String APP_ID = "7b66ce4a-c00a-453c-8da3-314e971db14d";
    private static final String TOPIC  = "iot/loxmq/" + APP_ID + "/miniserver_status";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Mqtt5BlockingClient consumer( String name )
    {
        Mqtt5BlockingClient client = Mqtt5Client.builder()
                                                .identifier( name + "-" + UUID.randomUUID() )
                                                .serverHost( MosquittoTestResource.brokerHost() )
                                                .serverPort( MosquittoTestResource.brokerPort() )
                                                .buildBlocking();
        client.connect();
        return client;
    }

    private static JsonNode next( Mqtt5BlockingClient.Mqtt5Publishes publishes, String what ) throws Exception
    {
        Optional< Mqtt5Publish > message = publishes.receive( 10, TimeUnit.SECONDS );
        assertThat( message ).as( what ).isPresent();
        return JSON.readTree( message.get().getPayloadAsBytes() );
    }

    @Test
    @DisplayName( "broker connected ⇒ false; session established ⇒ true (retained: a late consumer is told at once); disconnect ⇒ false, and why" )
    void whatAConsumerIsTold() throws Exception
    {
        Mqtt5BlockingClient early = consumer( "status-it-early" );
        try ( Mqtt5BlockingClient.Mqtt5Publishes publishes = early.publishes( MqttGlobalPublishFilter.SUBSCRIBED ) )
        {
            early.subscribeWith().topicFilter( TOPIC ).send();

            // 1. loxmq connects to the broker — no session with the Miniserver yet.
            given().when().post( "/api/v1/transport/connect" ).then().statusCode( 200 ).body( "status", equalTo( "connected" ) );

            JsonNode first = next( publishes, "message at the connection to the broker" );
            assertThat( first.path( "connected" ).isBoolean() ).as( "a real boolean, not a text" ).isTrue();
            assertThat( first.path( "connected" ).asBoolean() ).isFalse();
            assertThat( first.path( "reason" ).asText() ).isEqualTo( "not connected since loxmq started" );
            assertThat( OffsetDateTime.parse( first.path( "since" ).asText() ).toInstant() ).isBeforeOrEqualTo( Instant.now() );

            // 2. The session is established.
            Instant before = Instant.now().minusSeconds( 1 );
            given().when().post( "/api/v1/bootstrap" ).then().statusCode( 200 ).body( "status", equalTo( "success" ) );
            given().when().post( "/api/v1/connect" ).then().statusCode( 200 ).body( "state", equalTo( "RUNNING" ) );

            JsonNode up = next( publishes, "message when the session is established" );
            assertThat( up.path( "connected" ).asBoolean() ).isTrue();
            assertThat( up.has( "reason" ) ).isFalse();
            // Local time with its offset: the program runs on this machine, in its time zone.
            OffsetDateTime since = OffsetDateTime.parse( up.path( "since" ).asText() );
            assertThat( since.toInstant() ).isBetween( before, Instant.now() );
            assertThat( since.getOffset() ).isEqualTo( ZoneId.systemDefault().getRules().getOffset( since.toInstant() ) );

            // 3. A consumer that arrives now — Home Assistant restarting — is told at once.
            Mqtt5BlockingClient late = consumer( "status-it-late" );
            try ( Mqtt5BlockingClient.Mqtt5Publishes forLate = late.publishes( MqttGlobalPublishFilter.SUBSCRIBED ) )
            {
                late.subscribeWith().topicFilter( TOPIC ).send();
                Optional< Mqtt5Publish > retained = forLate.receive( 10, TimeUnit.SECONDS );
                assertThat( retained ).as( "retained message for a late consumer" ).isPresent();
                assertThat( retained.get().isRetain() ).isTrue();
                assertThat( JSON.readTree( retained.get().getPayloadAsBytes() ).path( "connected" ).asBoolean() ).isTrue();
            }
            finally
            {
                try { late.disconnect(); } catch ( Exception ignored ) { /* best-effort */ }
            }

            // 4. The operator disconnects from the Miniserver.
            given().when().post( "/api/v1/disconnect" ).then().statusCode( 200 );

            JsonNode down = next( publishes, "message after the disconnect" );
            assertThat( down.path( "connected" ).asBoolean() ).isFalse();
            assertThat( down.path( "reason" ).asText() ).isEqualTo( "disconnected on request" );
        }
        finally
        {
            try { early.disconnect(); } catch ( Exception ignored ) { /* best-effort */ }
        }
    }
}
