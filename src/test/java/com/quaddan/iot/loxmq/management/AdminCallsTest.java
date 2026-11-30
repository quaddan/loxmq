/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.miniserver.admin.AdminCommandException;
import com.quaddan.iot.loxmq.miniserver.admin.AdminCommandTimeoutException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * One mapping from the failures of the admin services to REST answers, for
 * the users and the schedules API. Pure POJO test.
 */
@DisplayName( "Admin calls — every failure has its HTTP status, its code and a message" )
class AdminCallsTest
{
    @Test
    @DisplayName( "an answer is passed through as it is" )
    void successIsPassedThrough()
    {
        Response answer = AdminCalls.answer( () -> Response.ok( Map.of( "status", "success" ) ).build() );

        assertThat( answer.getStatus() ).isEqualTo( 200 );
        assertThat( answer.getEntity() ).isEqualTo( Map.of( "status", "success" ) );
    }

    @Test
    @DisplayName( "what was sent cannot be used ⇒ 400 invalid-input" )
    void badInput()
    {
        assertAnswer( failingWith( new IllegalArgumentException( "UUID looks malformed: x" ) ),
                      400, "invalid-input", "UUID looks malformed: x" );
    }

    @Test
    @DisplayName( "the session is not RUNNING ⇒ 503 session-not-running" )
    void sessionNotRunning()
    {
        assertAnswer( failingWith( new IllegalStateException( "session is DISCONNECTED" ) ),
                      503, "session-not-running", "session is DISCONNECTED" );
    }

    @Test
    @DisplayName( "the Miniserver did not answer in time ⇒ 504 miniserver-timeout — not the general 502" )
    void timeout()
    {
        assertAnswer( failingWith( new AdminCommandTimeoutException( "no reply within 8 s", null ) ),
                      504, "miniserver-timeout", "no reply within 8 s" );
    }

    @Test
    @DisplayName( "the Miniserver refused, or could not be reached ⇒ 502 miniserver-error" )
    void miniserverError()
    {
        assertAnswer( failingWith( new AdminCommandException( "Miniserver rejected deleteuser : Code=403" ) ),
                      502, "miniserver-error", "Miniserver rejected deleteuser : Code=403" );
    }

    @Test
    @DisplayName( "a failure without a message still gives an answer with a reason — never the word null" )
    void failureWithoutMessage()
    {
        assertAnswer( failingWith( new IllegalStateException() ), 503, "session-not-running", "IllegalStateException" );
    }

    @Test
    @DisplayName( "any other exception is not turned into an answer here" )
    void otherExceptionsAreNotSwallowed()
    {
        assertThatThrownBy( () -> AdminCalls.answer( failingWith( new UnsupportedOperationException( "bug" ) ) ) )
                .isInstanceOf( UnsupportedOperationException.class );
    }

    // ---------------------------------------------------------------- helpers

    private static Supplier< Response > failingWith( RuntimeException failure )
    {
        return () ->
        {
            throw failure;
        };
    }

    private static void assertAnswer( Supplier< Response > call, int status, String code, String message )
    {
        Response answer = AdminCalls.answer( call );

        assertThat( answer.getStatus() ).isEqualTo( status );
        assertThat( answer.getEntity() ).isEqualTo( Map.of( "status", "error", "code", code, "message", message ) );
    }
}
