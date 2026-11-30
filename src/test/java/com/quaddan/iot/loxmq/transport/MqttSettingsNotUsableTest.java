/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * MQTT settings that cannot be used — here the user name left at its
 * {@code CHANGE_ME} placeholder, which is not Base64 — must not take the web
 * interface down with them.
 *
 * <p>With the default settings loxmq stops at start-up with a clear message.
 * But when it is told to stay up ({@code boot.halt-on-failure=false}, or
 * {@code boot.auto-start=false} as here), the dashboard, the state snapshot
 * and the health check all ask the MQTT client whether it is connected: they
 * used to answer 500, because the client object could not even be created.
 */
@QuarkusTest
@TestProfile( MqttSettingsNotUsableTest.PlaceholderCredentials.class )
@DisplayName( "MQTT settings not usable — the pages still answer and say why" )
class MqttSettingsNotUsableTest
{
    public static class PlaceholderCredentials implements QuarkusTestProfile
    {
        @Override
        public Map< String, String > getConfigOverrides()
        {
            return Map.of(
                    "loxone.transport.security.credentials.enable", "true",
                    "loxone.transport.security.credentials.user", "CHANGE_ME",
                    "loxone.transport.security.credentials.password", "CHANGE_ME" );
        }
    }

    @Test
    @DisplayName( "the dashboard renders" )
    void dashboardRenders()
    {
        given().when().get( "/" )
               .then()
               .statusCode( 200 )
               .body( containsString( "MQTT Broker" ) );
    }

    @Test
    @DisplayName( "the state snapshot answers: broker not connected" )
    void stateSnapshotAnswers()
    {
        given().when().get( "/api/v1/state" )
               .then()
               .statusCode( 200 )
               .body( "broker.connected", equalTo( false ) );
    }

    @Test
    @DisplayName( "the health check answers (DOWN), it does not fail" )
    void healthAnswers()
    {
        given().when().get( "/q/health/ready" )
               .then()
               .statusCode( 503 )
               .body( "status", equalTo( "DOWN" ) );
    }

    @Test
    @DisplayName( "asking for the connection gives the reason" )
    void connectSaysWhy()
    {
        given().when().post( "/api/v1/transport/connect" )
               .then()
               .statusCode( 502 )
               .body( "message", containsString( "credentials.user is not valid base64" ) );
    }

    @Test
    @DisplayName( "asking to disconnect is harmless" )
    void disconnectIsHarmless()
    {
        given().when().post( "/api/v1/transport/disconnect" )
               .then()
               .statusCode( 200 );
    }
}
