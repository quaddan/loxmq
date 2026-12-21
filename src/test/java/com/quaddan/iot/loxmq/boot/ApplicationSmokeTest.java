/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.boot;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;

/**
 * Boot smoke test for the JVM application.
 * <p>
 * Verifies the JVM application boots end-to-end with the dev profile:
 * <ul>
 *   <li>CDI container is up</li>
 *   <li>HTTP server is listening</li>
 *   <li>Health endpoint reports DOWN (expected — readiness checks return
 *       DOWN without a live miniserver session)</li>
 *   <li>Metrics endpoint is exposed</li>
 *   <li>OpenAPI is generated and exposes the management resource</li>
 *   <li>The dashboard renders the Qute template</li>
 *   <li>The skeleton management endpoint returns 501 with a clean message</li>
 * </ul>
 * <p>
 * No external services are touched (no miniserver, no broker). The dev profile
 * sets {@code loxone.miniserver.connection.host=192.0.2.10} but no code attempts
 * the network round-trip during this boot smoke — the session orchestrator only
 * connects on an explicit bootstrap + /connect.
 */
@QuarkusTest
@DisplayName( "Application — boot smoke" )
class ApplicationSmokeTest
{
    @Test
    @DisplayName( "the binding boots and the dashboard renders" )
    void dashboardRenders()
    {
        given().when()
               .get( "/" )
               .then()
               .statusCode( 200 )
               .contentType( containsString( "text/html" ) )
               // Assert just on the stable structural panels
               // ("Miniserver" / "MQTT Broker") + the page content-type,
               // which don't churn across releases.
               .body( containsString( "Miniserver" ) )
               .body( containsString( "MQTT Broker" ) );
    }

    @Test
    @DisplayName( "/q/health reports DOWN until the orchestrator lands (readiness checks fail)" )
    void healthReportsDown()
    {
        given().when()
               .get( "/q/health" )
               .then()
               // Two readiness checks fail in the skeleton, so the aggregate is DOWN (503).
               .statusCode( 503 )
               .body( "status", equalTo( "DOWN" ) )
               .body( "checks.find { it.name == 'miniserver-session' }.status",
                      equalTo( "DOWN" ) )
               .body( "checks.find { it.name == 'mqtt-broker' }.status",
                      equalTo( "DOWN" ) )
               .body( "checks.find { it.name == 'miniserver-session-thread' }.status",
                      equalTo( "UP" ) );
    }

    @Test
    @DisplayName( "/q/health/live reports UP — process is alive even if not ready" )
    void livenessReportsUp()
    {
        given().when()
               .get( "/q/health/live" )
               .then()
               .statusCode( 200 )
               .body( "status", equalTo( "UP" ) );
    }

    @Test
    @DisplayName( "/q/metrics exposes Prometheus output" )
    void metricsExposed()
    {
        given().when()
               .get( "/q/metrics" )
               .then()
               .statusCode( 200 )
               .body( containsString( "jvm_memory_used_bytes" ) )
               .body( containsString( "http_server_requests_seconds" ) );
    }

    @Test
    @DisplayName( "/q/metrics lists every reason a command or a message can be dropped for, as RUNBOOK.md names them" )
    void dropReasonsKeepTheirDocumentedNames()
    {
        String body = given().when()
                             .get( "/q/metrics" )
                             .then()
                             .statusCode( 200 )
                             .extract().asString();

        for ( String reason : new String[]{ "retained", "oversized", "malformed", "queue_full", "disabled", "not_running", "send_failed" } )
        {
            assertThat( body ).as( "inbound reason %s", reason )
                              .containsPattern( "binding_mqtt_inbound_dropped_messages_total\\{[^}]*reason=\"" + reason + "\"" );
        }
        for ( String reason : new String[]{ "not_connected", "failed" } )
        {
            assertThat( body ).as( "outbound reason %s", reason )
                              .containsPattern( "binding_mqtt_outbound_dropped_messages_total\\{[^}]*reason=\"" + reason + "\"" );
        }
    }

    @Test
    @DisplayName( "/q/metrics exposes the loxmq counters under the names given in RUNBOOK.md" )
    void loxmqCountersKeepTheirDocumentedNames()
    {
        String body = given().when()
                             .get( "/q/metrics" )
                             .then()
                             .statusCode( 200 )
                             .extract().asString();

        // Name of every loxmq series, without its labels and value.
        Set< String > names = body.lines()
                                  .filter( line -> line.startsWith( "binding_" ) )
                                  .map( line -> line.split( "[{ ]", 2 )[ 0 ] )
                                  .collect( Collectors.toCollection( TreeSet::new ) );

        // RUNBOOK.md tells the operator to grep for these exact names: renaming
        // a meter (or changing its unit) must show up here, not in production.
        assertThat( names ).contains( "binding_mqtt_publishes_messages_total",
                                      "binding_mqtt_inbound_dropped_messages_total",
                                      "binding_mqtt_outbound_dropped_messages_total",
                                      "binding_miniserver_decoding_failures_total",
                                      "binding_miniserver_header_checks_total",
                                      "binding_miniserver_header_mismatches_total",
                                      "binding_miniserver_keepalive_rtt_seconds_count",
                                      "binding_session_state_ordinal",
                                      "binding_broker_connected" );
    }

    @Test
    @DisplayName( "/api/v1/state returns the current config snapshot" )
    void apiStateReturnsConfig()
    {
        given().when()
               .get( "/api/v1/state" )
               .then()
               .statusCode( 200 )
               .contentType( containsString( "application/json" ) )
               .body( "version", notNullValue() )
               .body( "miniserver.uuid", notNullValue() )
               // Smoke test boots the app without driving the miniserver
               // handshake or the MQTT connect — both should report unconnected.
               .body( "miniserver.sessionEstablished", is( false ) )
               .body( "broker.connected", is( false ) )
               // No session yet: no structure file was fetched, and the answer
               // says so without reading anything.
               .body( "session.loxApp3.cached", is( false ) )
               .body( "session.loxApp3.cacheDirectory", notNullValue() );
    }

    @Test
    @DisplayName( "/api/v1/reconnect returns 502 in the skeleton (no miniserver reachable + no bootstrap)" )
    void reconnectFailsWithoutBootstrap()
    {
        // Reconnect is wired to a real handshake. In the test profile
        // there's no live miniserver, so the orchestrator refuses to connect
        // because the public key has never been loaded (bootstrap not run).
        // The endpoint surfaces this as a structured 502 rather than a
        // bare 501 stub.
        given().when()
               .post( "/api/v1/reconnect" )
               .then()
               .statusCode( 502 )
               .body( "error", equalTo( "handshake_failed" ) )
               .body( "message", containsString( "Public key not loaded" ) );
    }

    @Test
    @DisplayName( "/q/openapi advertises the management endpoints" )
    void openApiAdvertisesEndpoints()
    {
        given().when()
               .get( "/q/openapi" )
               .then()
               .statusCode( 200 )
               .body( containsString( "/api/v1/state" ) )
               .body( containsString( "/api/v1/reconnect" ) )
               .body( containsString( "/api/v1/token/kill" ) );
    }

    /**
     * Every address the program answers on — the REST API and the pages — as
     * {@code /q/openapi} lists them. The REST API is public: an address that
     * disappears or is renamed breaks whoever calls it. An address added on
     * purpose is added here too, and to the documents.
     */
    private static final String ADDRESSES = """
            GET    /
            POST   /api/v1/bootstrap
            POST   /api/v1/commands
            GET    /api/v1/commands/inbound
            PUT    /api/v1/commands/inbound
            POST   /api/v1/connect
            POST   /api/v1/connect-with-bootstrap
            POST   /api/v1/disconnect
            POST   /api/v1/firmware/check
            GET    /api/v1/groups
            POST   /api/v1/groups
            DELETE /api/v1/groups/{uuid}
            PUT    /api/v1/groups/{uuid}
            GET    /api/v1/logs
            DELETE /api/v1/logs/old
            GET    /api/v1/logs/{name}
            POST   /api/v1/nfc/discover
            POST   /api/v1/reboot
            POST   /api/v1/reconnect
            GET    /api/v1/schedules
            POST   /api/v1/schedules
            GET    /api/v1/schedules/cool-period
            GET    /api/v1/schedules/heat-period
            DELETE /api/v1/schedules/{uuid}
            PUT    /api/v1/schedules/{uuid}
            POST   /api/v1/sdcard/test
            GET    /api/v1/state
            GET    /api/v1/state/current
            GET    /api/v1/state/stream
            POST   /api/v1/system-command
            POST   /api/v1/token/kill
            POST   /api/v1/token/refresh
            POST   /api/v1/transport/connect
            POST   /api/v1/transport/disconnect
            GET    /api/v1/transport/status
            GET    /api/v1/user-metadata/check-userid/{userid}
            GET    /api/v1/user-metadata/custom-fields
            GET    /api/v1/user-metadata/property-options
            GET    /api/v1/users
            POST   /api/v1/users
            GET    /api/v1/users-snapshot
            DELETE /api/v1/users/{userUuid}/groups/{groupUuid}
            POST   /api/v1/users/{userUuid}/groups/{groupUuid}
            DELETE /api/v1/users/{uuid}
            GET    /api/v1/users/{uuid}
            PUT    /api/v1/users/{uuid}
            POST   /api/v1/users/{uuid}/auth/access-code
            POST   /api/v1/users/{uuid}/auth/password
            POST   /api/v1/users/{uuid}/auth/visu-password
            GET    /api/v1/users/{uuid}/control-permissions
            POST   /api/v1/users/{uuid}/disable
            POST   /api/v1/users/{uuid}/nfc
            DELETE /api/v1/users/{uuid}/nfc/{tagId}
            GET    /commands
            GET    /home-assistant
            GET    /api/v1/home-assistant
            PUT    /api/v1/home-assistant
            GET    /logs
            GET    /schedules
            GET    /states
            GET    /system
            GET    /users
            """;

    @Test
    @DisplayName( "/q/openapi lists exactly the known addresses — none lost, none renamed, none added unnoticed" )
    void everyAddressIsStillServed()
    {
        Map< String, Map< String, Object > > paths = given().when()
                                                            .get( "/q/openapi?format=json" )
                                                            .then()
                                                            .statusCode( 200 )
                                                            .extract().jsonPath().getMap( "paths" );
        Set< String > verbs  = Set.of( "get", "post", "put", "delete", "patch" );
        Set< String > served = new TreeSet<>();
        paths.forEach( ( path, operations ) -> operations.keySet().stream()
                                                         .filter( verbs::contains )
                                                         .forEach( verb -> served.add( verb.toUpperCase( Locale.ROOT ) + " " + path ) ) );

        Set< String > known = knownAddresses();
        assertThat( known ).as( "the list above holds no address twice" ).hasSize( ( int ) ADDRESSES.lines().count() );

        assertThat( served )
                .as( "addresses served, against the list of this test (a missing one is a breaking change)" )
                .containsExactlyInAnyOrderElementsOf( known );
    }

    @Test
    @DisplayName( "the router knows every address — asked with a method no endpoint has, which runs nothing" )
    void everyAddressIsRouted()
    {
        // /q/openapi is written from the annotations by one reader; the
        // router is built from them by another, and several classes share
        // the /api/v1 mount point (a longer path on one class can hide the
        // endpoints of the others). So the router is asked too, address by
        // address, with a method that no endpoint of the program has: it
        // can run nothing. An address the router knows answers 405 (known,
        // not with this method); one it does not know answers 404.
        String        unused    = "PATCH";
        Set< String > addresses = new TreeSet<>();
        for ( String entry : knownAddresses() )
        {
            int space = entry.indexOf( ' ' );
            assertThat( entry.substring( 0, space ) ).as( "no endpoint may use the method of this test" ).isNotEqualTo( unused );
            addresses.add( entry.substring( space + 1 ) );
        }

        // The control: without it, a router that answered 405 everywhere
        // would make this test pass whatever happens.
        assertThat( given().when().request( unused, "/api/v1/no-such-address" ).statusCode() )
                .as( "an address the router does not know" ).isEqualTo( 404 );
        assertThat( given().when().request( unused, "/api/v1/transport/no-such-address" ).statusCode() )
                .as( "an address the router does not know, next to known ones" ).isEqualTo( 404 );

        List< String > unknown = new ArrayList<>();
        for ( String address : addresses )
        {
            // Any value will do in the place of a {parameter}.
            int status = given().when().request( unused, address.replaceAll( "\\{[^}]+\\}", "x" ) ).statusCode();
            if ( status != 405 )
            {
                unknown.add( address + " (HTTP " + status + ")" );
            }
        }

        assertThat( addresses.size() ).as( "addresses asked (guard against an empty list)" ).isGreaterThanOrEqualTo( 40 );
        assertThat( unknown ).as( "addresses the router does not know (405 expected)" ).isEmpty();
    }

    /** The entries of {@link #ADDRESSES}, each as "METHOD address". */
    private static Set< String > knownAddresses()
    {
        return ADDRESSES.lines()
                        .map( line -> line.trim().replaceAll( "\\s+", " " ) )
                        .filter( line -> !line.isEmpty() )
                        .collect( Collectors.toCollection( TreeSet::new ) );
    }

    // ---------------------------------------------------------------- commands over REST

    @Test
    @DisplayName( "POST /api/v1/commands: a control character in the uuid is refused (400), like over MQTT" )
    void commandWithAControlCharacterInItsAddressIsRefused()
    {
        given().contentType( "application/json" )
               // JSON escape of U+0001 inside the uuid
               .body( "{\"uuid\":\"abc\\u0001def\",\"command\":\"on\"}" )
               .when().post( "/api/v1/commands" )
               .then()
               .statusCode( 400 )
               .body( "reason", equalTo( "uuid contains a control character" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/commands: a NUL in the command is refused (400) — it would cut the command off" )
    void commandWithANulIsRefused()
    {
        given().contentType( "application/json" )
               .body( "{\"uuid\":\"abc\",\"command\":\"on\\u0000off\"}" )
               .when().post( "/api/v1/commands" )
               .then()
               .statusCode( 400 )
               .body( "reason", equalTo( "command contains a NUL character" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/commands: longer than the MQTT size limit is refused (400)" )
    void commandLongerThanTheLimitIsRefused()
    {
        given().contentType( "application/json" )
               .body( "{\"uuid\":\"abc\",\"command\":\"" + "x".repeat( 5_000 ) + "\"}" )
               .when().post( "/api/v1/commands" )
               .then()
               .statusCode( 400 )
               .body( "reason", containsString( "longer than" ) );
    }

    // ---------------------------------------------------------------- identifiers in an address

    @Test
    @DisplayName( "users API: an identifier that would change the address of the Miniserver request is refused (400), never sent" )
    void identifierThatWouldChangeTheAddressIsRefused()
    {
        // 35 characters like a real UUID, with an encoded slash: once decoded
        // it would turn getuser/{uuid} into the address of another command.
        given().urlEncodingEnabled( false )
               .when().get( "/api/v1/users/0a5fa72f-018b-0050-19000000%2F..%2Fsys" )
               .then()
               .statusCode( 400 )
               .body( "code", equalTo( "invalid-input" ) );

        given().urlEncodingEnabled( false )
               .when().delete( "/api/v1/groups/089396d4-0207-0119-19000000%2F..%2Fsys" )
               .then()
               .statusCode( 400 )
               .body( "code", equalTo( "invalid-input" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/commands: a well-formed command passes the checks (409 here: no session in this test)" )
    void wellFormedCommandPassesTheChecks()
    {
        given().contentType( "application/json" )
               .body( "{\"uuid\":\"Lumière séjour\",\"command\":\"line 1\\nline 2\"}" )
               .when().post( "/api/v1/commands" )
               .then()
               .statusCode( 409 );
    }
}
