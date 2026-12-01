/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5Client;
import com.quaddan.iot.loxmq.testresources.MosquittoDynamicSecurityTestResource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * The broker accepts the connection of loxmq and refuses its subscription to
 * the command topics — an access rule that does not let this user subscribe.
 *
 * <h3>What used to happen</h3>
 * The refusal was written once to the log as a WARN, and nothing else: the
 * broker was "connected" everywhere — readiness, dashboard, REST — the states
 * went out, and every command published was lost. Correcting the rule on the
 * broker changed nothing either: the subscription was asked for again only
 * at the next connection.
 *
 * <h3>What must happen</h3>
 * <ol>
 *   <li>The readiness check {@code mqtt-commands} and the transport status
 *       say that commands cannot arrive, and why (the broker's code).</li>
 *   <li>loxmq asks again by itself, on the same connection.</li>
 *   <li>Once the rule is corrected, the subscription comes about without a new
 *       connection, and a message published on the command topic reaches the
 *       program.</li>
 * </ol>
 *
 * <p>A message reaches the program when it is counted: a text that is not a
 * command is dropped as {@code malformed}
 * ({@code binding_mqtt_inbound_dropped_messages_total}) — no Miniserver
 * needed.
 */
@QuarkusIntegrationTest
@QuarkusTestResource( value = MosquittoDynamicSecurityTestResource.class, restrictToAnnotatedClass = true )
@DisplayName( "CommandSubscriptionRefusedIT — the broker refuses the subscription to the command topics and keeps the connection" )
class CommandSubscriptionRefusedIT
{
    private static final String APP_ID        = "7b66ce4a-c00a-453c-8da3-314e971db14d";
    private static final String COMMAND_TOPIC = "iot/loxmq/" + APP_ID + "/command";
    /** The MQTT client identifier of the program: its app id. */
    private static final String PROGRAM       = APP_ID;

    @Test
    @DisplayName( "refused: said and asked for again, a command does not arrive → rule corrected: subscribed by itself on the same connection, a command arrives" )
    void refusedThenAllowed() throws Exception
    {
        given().when().post( "/api/v1/transport/connect" ).then().statusCode( 200 );
        Mqtt5BlockingClient publisher = newPublisher();
        try
        {
            // 1. The broker answers the subscription with a refusal and keeps the connection.
            await( "the refusal of the broker is known",
                   () -> transportStatus().getString( "commandsProblem" ) != null, Duration.ofSeconds( 15 ) );
            JsonPath refused = transportStatus();
            assertThat( refused.getBoolean( "connected" ) ).isTrue();
            assertThat( refused.getBoolean( "commandsSubscribed" ) ).isFalse();
            assertThat( refused.getString( "commandsProblem" ) ).contains( COMMAND_TOPIC ).contains( "NOT_AUTHORIZED" );

            given().when().get( "/q/health/ready" )
                   .then().statusCode( 503 )
                   .body( "checks.find { it.name == 'mqtt-broker' }.status", equalTo( "UP" ) )
                   .body( "checks.find { it.name == 'mqtt-commands' }.status", equalTo( "DOWN" ) )
                   .body( "checks.find { it.name == 'mqtt-commands' }.data.reason", containsString( "NOT_AUTHORIZED" ) )
                   .body( "checks.find { it.name == 'mqtt-commands' }.data.reason", containsString( COMMAND_TOPIC ) );

            // 2. A message published on the command topic does not reach the program.
            double before = malformedDrops();
            publish( publisher, "not a command" );
            Thread.sleep( 2_000 );
            assertThat( malformedDrops() ).as( "nothing arrives while the subscription is refused" ).isEqualTo( before );

            // 3. …and loxmq keeps asking, on the same connection.
            assertThat( MosquittoDynamicSecurityTestResource.subscribeRequestsOf( PROGRAM ) )
                    .as( "the subscription asked for again (two topics at the connection, then every %s)",
                         MosquittoDynamicSecurityTestResource.RETRY_INTERVAL )
                    .isGreaterThanOrEqualTo( 4 );

            // 4. The rule is corrected on the broker — nothing is asked of loxmq.
            MosquittoDynamicSecurityTestResource.allowSubscriptions();
            await( "subscribed again by itself",
                   () -> transportStatus().getBoolean( "commandsSubscribed" ), Duration.ofSeconds( 15 ) );
            JsonPath subscribed = transportStatus();
            assertThat( subscribed.getString( "commandsProblem" ) ).isNull();
            given().when().get( "/q/health/ready" )
                   .then().body( "checks.find { it.name == 'mqtt-commands' }.status", equalTo( "UP" ) );

            // 5. A message published now reaches the program.
            publish( publisher, "not a command" );
            await( "the message reaches the program", () -> malformedDrops() == before + 1, Duration.ofSeconds( 10 ) );

            // 6. All of it on one connection: the subscription came about without a reconnection.
            assertThat( MosquittoDynamicSecurityTestResource.connectionsOf( PROGRAM ) ).isEqualTo( 1 );
        }
        finally
        {
            try { publisher.disconnect(); }
            catch ( RuntimeException ignored ) { /* the test result is what counts */ }
            given().when().post( "/api/v1/transport/disconnect" );
        }
    }

    private static JsonPath transportStatus()
    {
        return given().when().get( "/api/v1/transport/status" ).then().statusCode( 200 ).extract().jsonPath();
    }

    /** The messages the program received and dropped as not being a command. */
    private static double malformedDrops()
    {
        String metrics = given().when().get( "/q/metrics" ).then().statusCode( 200 ).extract().asString();
        return metrics.lines()
                      .filter( line -> line.startsWith( "binding_mqtt_inbound_dropped_messages_total{" )
                                       && line.contains( "reason=\"malformed\"" ) )
                      .mapToDouble( line -> Double.parseDouble( line.substring( line.lastIndexOf( ' ' ) + 1 ) ) )
                      .sum();
    }

    private static Mqtt5BlockingClient newPublisher()
    {
        Mqtt5BlockingClient client = Mqtt5Client.builder()
                                                .identifier( "refused-subscription-it-" + UUID.randomUUID() )
                                                .serverHost( MosquittoDynamicSecurityTestResource.brokerHost() )
                                                .serverPort( MosquittoDynamicSecurityTestResource.brokerPort() )
                                                .simpleAuth()
                                                .username( MosquittoDynamicSecurityTestResource.AUTH_USER )
                                                .password( MosquittoDynamicSecurityTestResource.AUTH_PASS.getBytes( StandardCharsets.UTF_8 ) )
                                                .applySimpleAuth()
                                                .buildBlocking();
        client.connect();
        return client;
    }

    private static void publish( Mqtt5BlockingClient client, String text )
    {
        client.publishWith()
              .topic( COMMAND_TOPIC )
              .qos( MqttQos.AT_LEAST_ONCE )
              .payload( text.getBytes( StandardCharsets.UTF_8 ) )
              .send();
    }

    private static void await( String what, BooleanSupplier condition, Duration timeout ) throws InterruptedException
    {
        long deadline = System.nanoTime() + timeout.toNanos();
        while ( System.nanoTime() < deadline && !condition.getAsBoolean() )
        {
            Thread.sleep( 100 );
        }
        assertThat( condition.getAsBoolean() ).as( what ).isTrue();
    }
}
