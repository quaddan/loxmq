/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.testresources.FakeMiniserverFullResource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

/**
 * IT for the {@code /system} page, its catalogue of commands, and the
 * endpoints that ask something of the Miniserver itself — against the
 * packaged program (Java version or native).
 *
 * <h3>The gap we close</h3>
 * <ul>
 *   <li>The catalogue {@code js/system-commands.json} is two things: a file
 *       the page downloads, and the list the server reads at start-up to
 *       decide which commands may run. The second use only works if the
 *       file is inside the packaged program; with an empty list every
 *       command is refused. Nothing checked that for the native program.
 *       (Tried on 2026-11-29: Quarkus puts the static files of
 *       {@code META-INF/resources} into the native program by itself — the
 *       catalogue is loaded even without the
 *       {@code quarkus.native.resources.includes} line of
 *       {@code application.yaml}, which is a second guarantee.)</li>
 *   <li>{@code POST /api/v1/system-command}, {@code /sdcard/test},
 *       {@code /reboot} and {@code /disconnect} were called by no test.</li>
 * </ul>
 *
 * <h3>How it works</h3>
 * {@link FakeMiniserverFullResource} answers {@code jdev/sys/cpu} (one
 * read-only command of the catalogue), {@code jdev/sys/sdtest} (only with
 * HTTP Basic credentials) and {@code jdev/sps/restart} (generic OK). Every
 * test brings the session to the state it needs by itself, so the tests can
 * run alone and in any order.
 *
 * <pre>
 *   mvn verify -Pintegration        -Dit.test=SystemPageIT     # Java version
 *   mvn verify -Pnative,integration -Dit.test=SystemPageIT     # native program
 * </pre>
 */
@QuarkusIntegrationTest
@QuarkusTestResource( value = FakeMiniserverFullResource.class, restrictToAnnotatedClass = true )
@DisplayName( "SystemPageIT — /system, its catalogue, and what is asked of the Miniserver itself" )
class SystemPageIT
{
    // ==========================================================================
    //  The page and its catalogue
    // ==========================================================================

    @Test
    @DisplayName( "GET /system — the page is served and asks for its catalogue and for the command endpoint" )
    void pageRenders()
    {
        given().when()
               .get( "/system" )
               .then()
               .statusCode( 200 )
               .contentType( containsString( "text/html" ) )
               .body( containsString( "/js/system-commands.json" ) )
               .body( containsString( "/api/v1/system-command" ) );
    }

    @Test
    @DisplayName( "GET /js/system-commands.json — the catalogue is served, with its domains and its commands" )
    void catalogueIsServed()
    {
        given().when()
               .get( "/js/system-commands.json" )
               .then()
               .statusCode( 200 )
               .body( "domains.size()", greaterThan( 0 ) )
               .body( "domains.commands.cmd.flatten()", hasItem( "jdev/sys/cpu" ) )
               // One command carries a value; the page and the server both read its form here.
               .body( "domains.commands.cmd.flatten()", hasItem( "jdev/sys/setdatetime" ) );
    }

    // ==========================================================================
    //  The catalogue decides — in the packaged program too
    // ==========================================================================

    @Test
    @DisplayName( "without a session: a command outside the catalogue ⇒ 400; one of the catalogue ⇒ 409 (it passed the check)" )
    void catalogueIsReadByThePackagedProgram()
    {
        disconnect();

        // Users, tokens, keys: never in the catalogue.
        for ( String command : new String[] { "jdev/sps/getuserlist2", "jdev/sys/getkey2/admin", "jdev/sys/nosuchcommand" } )
        {
            given().contentType( "application/json" ).body( "{\"command\":\"" + command + "\"}" )
                   .when().post( "/api/v1/system-command" )
                   .then()
                   .statusCode( 400 )
                   .body( "reason", containsString( "not in the system-command catalogue" ) );
        }

        // A listed command is not refused for that reason: the list was read.
        // (An empty list — the file missing from the program — would answer 400 here.)
        given().contentType( "application/json" ).body( "{\"command\":\"jdev/sys/cpu\"}" )
               .when().post( "/api/v1/system-command" )
               .then()
               .statusCode( 409 )
               .body( "state", not( equalTo( "RUNNING" ) ) );

        // The value of the one command that takes a value is checked against its form.
        given().contentType( "application/json" ).body( "{\"command\":\"jdev/sys/setdatetime/tomorrow\"}" )
               .when().post( "/api/v1/system-command" )
               .then()
               .statusCode( 400 );
    }

    @Test
    @DisplayName( "bootstrap → RUNNING → a command of the catalogue returns the reply of the Miniserver as it is" )
    void catalogueCommandReturnsTheRawReply()
    {
        driveToRunning();

        given().contentType( "application/json" ).body( "{\"command\":\"jdev/sys/cpu\"}" )
               .when().post( "/api/v1/system-command" )
               .then()
               .statusCode( 200 )
               .body( "control", equalTo( "dev/sys/cpu" ) )
               .body( "value", equalTo( FakeMiniserverFullResource.SYS_CPU_VALUE ) )
               .body( "Code", equalTo( "200" ) );
    }

    // ==========================================================================
    //  SD-card self-test, reboot, disconnect
    // ==========================================================================

    @Test
    @DisplayName( "POST /api/v1/sdcard/test — the request reaches the Miniserver with its credentials; the report comes back, sorted" )
    void sdCardSelfTest()
    {
        driveToRunning();

        // The fake answers 401 without HTTP Basic credentials: a 200 here
        // means they were sent.
        given().when()
               .post( "/api/v1/sdcard/test" )
               .then()
               .statusCode( 200 )
               .body( "status", equalTo( "ok" ) )
               .body( "healthy", equalTo( true ) )
               .body( "detail", startsWith( "SD Performance: Read: 7182kB/s" ) )
               .body( "detail", containsString( "Used: 1%" ) )
               .body( "detail", not( containsString( "UsedForSlcArea" ) ) )
               .body( "checkedAt", containsString( "T" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/reboot — refused without a session (409); accepted when RUNNING (jdev/sps/restart)" )
    void reboot()
    {
        disconnect();
        given().when()
               .post( "/api/v1/reboot" )
               .then()
               .statusCode( 409 )
               .body( "error", equalTo( "not_running" ) );

        driveToRunning();
        given().when()
               .post( "/api/v1/reboot" )
               .then()
               .statusCode( 200 )
               .body( "status", equalTo( "ok" ) )
               .body( "message", containsString( "reboot command accepted" ) );
    }

    @Test
    @DisplayName( "POST /api/v1/disconnect — the token is cancelled on the Miniserver, the session is closed, stays closed, and commands are refused again" )
    void disconnectStaysClosed()
    {
        driveToRunning();
        long cancellationsBefore = tokenCancellationsReceived();

        // The fake does what a real Miniserver was seen to do on a killtoken:
        // no reply, the connection closed (code 1000). tokenCancelled=true
        // means the whole exchange worked in the packaged program: the hash
        // key fetched, the command encrypted and sent (the fake decrypts it),
        // the closure taken as the confirmation.
        given().when()
               .post( "/api/v1/disconnect" )
               .then()
               .statusCode( 200 )
               .body( "status", equalTo( "ok" ) )
               .body( "state", not( equalTo( "RUNNING" ) ) )
               .body( "tokenCancelled", equalTo( true ) )
               .body( "token", containsString( "cancelled on the Miniserver" ) );
        org.junit.jupiter.api.Assertions.assertEquals(
                cancellationsBefore + 1, tokenCancellationsReceived(),
                "the Miniserver received one killtoken for this disconnect" );

        // Asked for by the operator: no reconnection is planned.
        given().when()
               .get( "/api/v1/state" )
               .then()
               .statusCode( 200 )
               .body( "session.state", not( equalTo( "RUNNING" ) ) )
               .body( "session.reconnect.pending", equalTo( false ) );

        given().contentType( "application/json" ).body( "{\"command\":\"jdev/sys/cpu\"}" )
               .when().post( "/api/v1/system-command" )
               .then()
               .statusCode( 409 );
    }

    // ==========================================================================
    //  Helpers
    // ==========================================================================

    /** Bootstrap, then connect: blocks until the session is RUNNING. Does nothing new when it already is. */
    private static void driveToRunning()
    {
        given().when()
               .post( "/api/v1/bootstrap" )
               .then()
               .statusCode( 200 );

        given().when()
               .post( "/api/v1/connect" )
               .then()
               .statusCode( 200 )
               .body( "state", equalTo( "RUNNING" ) );
    }

    /** How many {@code killtoken} commands the fake Miniserver decrypted so far. */
    private static long tokenCancellationsReceived()
    {
        return FakeMiniserverFullResource.decryptedCommands().stream()
                                         .filter( command -> command.startsWith( "jdev/sys/killtoken/" ) )
                                         .count();
    }

    /** Closes the session, whatever its state. */
    private static void disconnect()
    {
        given().when()
               .post( "/api/v1/disconnect" )
               .then()
               .statusCode( 200 );
    }
}
