/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.miniserver.identity.MiniserverVersion;
import com.quaddan.iot.loxmq.miniserver.state.FirmwareUpdateService;
import com.quaddan.iot.loxmq.miniserver.state.SdCardHealthService;
import com.quaddan.iot.loxmq.miniserver.state.SdCardStatus;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;

/**
 * The management endpoints that can be asked without a Miniserver and
 * without a broker: what they answer, and with which HTTP status.
 *
 * <p>Eight of them (seven addresses) were called by no test at all. The two that reach
 * outside the program — the SD-card self-test (the Miniserver) and the
 * firmware check (Loxone's update server) — have their service replaced
 * here: only the REST answer is under test, nothing is asked outside. The
 * same endpoints against a (fake) Miniserver: {@code SystemPageIT}.
 */
@QuarkusTest
@DisplayName( "Management API — answers of the endpoints that need no Miniserver" )
class ManagementEndpointsTest
{
    @InjectMock
    SdCardHealthService sdCard;

    @InjectMock
    FirmwareUpdateService firmware;

    private static final Instant AT = Instant.parse( "2026-11-29T10:15:30Z" );

    // ---------------------------------------------------------------- inbound (MQTT) commands switch

    @Test
    @DisplayName( "GET /api/v1/commands/inbound: on by default; PUT turns it off and on again" )
    void inboundSwitch()
    {
        given().when().get( "/api/v1/commands/inbound" )
               .then().statusCode( 200 ).body( "enabled", equalTo( true ) );
        try
        {
            given().contentType( "application/json" ).body( "{\"enabled\":false}" )
                   .when().put( "/api/v1/commands/inbound" )
                   .then().statusCode( 200 ).body( "enabled", equalTo( false ) );

            given().when().get( "/api/v1/commands/inbound" )
                   .then().statusCode( 200 ).body( "enabled", equalTo( false ) );
        }
        finally
        {
            // The switch belongs to the whole program: leave it as it was found.
            given().contentType( "application/json" ).body( "{\"enabled\":true}" )
                   .when().put( "/api/v1/commands/inbound" )
                   .then().statusCode( 200 ).body( "enabled", equalTo( true ) );
        }
    }

    @Test
    @DisplayName( "PUT /api/v1/commands/inbound without \"enabled\" is refused (400) and changes nothing" )
    void inboundSwitchNeedsAValue()
    {
        given().contentType( "application/json" ).body( "{}" )
               .when().put( "/api/v1/commands/inbound" )
               .then().statusCode( 400 ).body( "reason", equalTo( "enabled (boolean) is required" ) );

        given().when().get( "/api/v1/commands/inbound" )
               .then().statusCode( 200 ).body( "enabled", equalTo( true ) );
    }

    // ---------------------------------------------------------------- MQTT broker

    @Test
    @DisplayName( "GET /api/v1/transport/status: not connected, the broker and the protocol of the settings" )
    void transportStatus()
    {
        given().when().get( "/api/v1/transport/status" )
               .then()
               .statusCode( 200 )
               .body( "connected", equalTo( false ) )
               // src/test/resources/application.yaml: tcp to 127.0.0.1:1883, secure by default
               .body( "broker", equalTo( "127.0.0.1:1883" ) )
               .body( "scheme", equalTo( "ssl" ) );
    }

    // ---------------------------------------------------------------- Miniserver session

    @Test
    @DisplayName( "POST /api/v1/disconnect without a session: 200, the session is not running, and no token was cancelled — there was none" )
    void disconnectWithoutASession()
    {
        given().when().post( "/api/v1/disconnect" )
               .then()
               .statusCode( 200 )
               .body( "status", equalTo( "ok" ) )
               .body( "state", not( equalTo( "RUNNING" ) ) )
               .body( "tokenCancelled", equalTo( false ) )
               .body( "token", containsString( "no established session" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/token/kill without a token: 200, nothing asked of the Miniserver, tokenCancelled=false" )
    void killTokenWithoutAToken()
    {
        given().when().post( "/api/v1/token/kill" )
               .then()
               .statusCode( 200 )
               .body( "status", equalTo( "ok" ) )
               .body( "message", equalTo( "no token to kill" ) )
               .body( "tokenCancelled", equalTo( false ) );
    }

    @Test
    @DisplayName( "POST /api/v1/reboot without a running session is refused (409): nothing is sent" )
    void rebootNeedsARunningSession()
    {
        given().when().post( "/api/v1/reboot" )
               .then()
               .statusCode( 409 )
               .body( "status", equalTo( "refused" ) )
               .body( "error", equalTo( "not_running" ) )
               .body( "message", containsString( "Session must be RUNNING" ) );
    }

    // ---------------------------------------------------------------- commands of the System page

    @Test
    @DisplayName( "POST /api/v1/system-command: no command ⇒ 400" )
    void systemCommandNeedsACommand()
    {
        given().contentType( "application/json" ).body( "{}" )
               .when().post( "/api/v1/system-command" )
               .then().statusCode( 400 ).body( "reason", equalTo( "command is required" ) );

        given().contentType( "application/json" ).body( "{\"command\":\"   \"}" )
               .when().post( "/api/v1/system-command" )
               .then().statusCode( 400 ).body( "reason", equalTo( "command is required" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/system-command: a command that is not in the catalogue is refused (400) — users, tokens, anything else" )
    void systemCommandOutsideTheCatalogueIsRefused()
    {
        for ( String command : new String[] { "jdev/sps/getuserlist2", "jdev/sys/getkey2/admin", "jdev/sys/killtoken/x/y/z",
                                              "jdev/sys/cpu/../reboot", "jdev/sys/nosuchcommand" } )
        {
            given().contentType( "application/json" ).body( "{\"command\":\"" + command + "\"}" )
                   .when().post( "/api/v1/system-command" )
                   .then()
                   .statusCode( 400 )
                   .body( "reason", containsString( "not in the system-command catalogue" ) )
                   .body( "command", equalTo( command ) );
        }
    }

    @Test
    @DisplayName( "POST /api/v1/system-command: a command of the catalogue passes the check (409 here: no session in this test)" )
    void systemCommandOfTheCatalogueNeedsASession()
    {
        given().contentType( "application/json" ).body( "{\"command\":\"jdev/sys/cpu\"}" )
               .when().post( "/api/v1/system-command" )
               .then()
               .statusCode( 409 )
               .body( "status", equalTo( "error" ) )
               .body( "state", not( equalTo( "RUNNING" ) ) );
    }

    @Test
    @DisplayName( "POST /api/v1/system-command: a value that does not have the announced form is refused (400)" )
    void systemCommandValueIsChecked()
    {
        given().contentType( "application/json" ).body( "{\"command\":\"jdev/sys/setdatetime/tomorrow\"}" )
               .when().post( "/api/v1/system-command" )
               .then()
               .statusCode( 400 )
               .body( "reason", containsString( "does not have the expected form" ) );
    }

    // ---------------------------------------------------------------- SD-card self-test (service replaced)

    @Test
    @DisplayName( "POST /api/v1/sdcard/test: the fresh result — verdict, report, time of the check" )
    void sdCardTestAnswersTheFreshResult()
    {
        when( sdCard.runSelfTest() ).thenReturn( Optional.of(
                new SdCardStatus( true, "SD Performance: Read: 7182kB/s, Write: 6808kB/s, No error (0 0)", AT ) ) );

        given().when().post( "/api/v1/sdcard/test" )
               .then()
               .statusCode( 200 )
               .body( "status", equalTo( "ok" ) )
               .body( "healthy", equalTo( true ) )
               .body( "detail", equalTo( "SD Performance: Read: 7182kB/s, Write: 6808kB/s, No error (0 0)" ) )
               .body( "checkedAt", equalTo( "2026-11-29T10:15:30Z" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/sdcard/test: a card with a problem is a result too (200, healthy=false)" )
    void sdCardTestReportsAProblem()
    {
        when( sdCard.runSelfTest() ).thenReturn( Optional.of( new SdCardStatus( false, "Error (3 1)", AT ) ) );

        given().when().post( "/api/v1/sdcard/test" )
               .then().statusCode( 200 ).body( "healthy", equalTo( false ) ).body( "detail", equalTo( "Error (3 1)" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/sdcard/test: no result (refused, Miniserver away) ⇒ 502 with a reason" )
    void sdCardTestWithoutResult()
    {
        when( sdCard.runSelfTest() ).thenReturn( Optional.empty() );

        given().when().post( "/api/v1/sdcard/test" )
               .then()
               .statusCode( 502 )
               .body( "status", equalTo( "error" ) )
               .body( "reason", containsString( "SD-card self-test failed" ) );
    }

    // ---------------------------------------------------------------- firmware check (service replaced)

    @Test
    @DisplayName( "POST /api/v1/firmware/check: the fresh result — up to date or not, the latest release, time of the check" )
    void firmwareCheckAnswersTheFreshResult()
    {
        when( firmware.runCheck() ).thenReturn( Optional.of(
                new FirmwareUpdateService.Status( MiniserverVersion.parse( "17.3.11.23" ), false, AT ) ) );

        given().when().post( "/api/v1/firmware/check" )
               .then()
               .statusCode( 200 )
               .body( "status", equalTo( "ok" ) )
               .body( "upToDate", equalTo( false ) )
               .body( "latest", equalTo( "17.3.11.23" ) )
               .body( "checkedAt", equalTo( "2026-11-29T10:15:30Z" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/firmware/check: no result (no Miniserver known yet, server away) ⇒ 502 with a reason" )
    void firmwareCheckWithoutResult()
    {
        when( firmware.runCheck() ).thenReturn( Optional.empty() );

        given().when().post( "/api/v1/firmware/check" )
               .then()
               .statusCode( 502 )
               .body( "status", equalTo( "error" ) )
               .body( "reason", containsString( "firmware check failed" ) );
    }
}
