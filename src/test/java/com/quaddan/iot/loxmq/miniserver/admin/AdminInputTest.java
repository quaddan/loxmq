/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.admin;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What every admin service checks before a value becomes part of a command
 * to the Miniserver. Pure POJO test.
 */
class AdminInputTest
{
    // ---------------------------------------------------------------- UUID

    @Test
    @DisplayName( "the UUIDs of the Loxone documents are accepted, in either case" )
    void documentedUuidsAreAccepted()
    {
        for ( String uuid : List.of( "0a5fa72f-018b-0050-1900000000000000",
                                     "089396d4-0207-0119-1900000000000000",
                                     "0A5FA72F-018B-0050-1900000000000000" ) )
        {
            assertThatCode( () -> AdminInput.requireUuid( uuid ) ).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName( "a UUID is put into the address of the request as it is: nothing that changes an address is accepted" )
    void whatWouldChangeTheAddressIsRefused()
    {
        for ( String uuid : List.of(
                "0a5fa72f-018b-0050-190000000000/../x",         // another address
                "0a5fa72f-018b-0050-19000000000000?a=b",         // a query string
                "0a5fa72f-018b-0050-1900000000000000#",          // a fragment
                "0a5fa72f-018b-0050-190000000000%2F..",          // an encoded slash
                "0a5fa72f-018b-0050-19\",\"userState\":0,\"x\":\"",  // a way out of a JSON string
                "0a5fa72f-018b-0050-1900000000 00000",           // a space
                "0a5fa72f-018b-0050-19000000000000\n00" ) )      // a line break
        {
            assertThatThrownBy( () -> AdminInput.requireUuid( uuid ) )
                    .as( uuid )
                    .isInstanceOf( IllegalArgumentException.class )
                    .hasMessageStartingWith( "UUID looks malformed" )
                    .hasMessageNotContaining( "\n" );
        }
    }

    @Test
    @DisplayName( "too short, too long, not hexadecimal, missing ⇒ refused" )
    void wrongShapeIsRefused()
    {
        assertThatThrownBy( () -> AdminInput.requireUuid( null ) ).isInstanceOf( IllegalArgumentException.class );
        assertThatThrownBy( () -> AdminInput.requireUuid( "short" ) ).isInstanceOf( IllegalArgumentException.class );
        assertThatThrownBy( () -> AdminInput.requireUuid( "0".repeat( 51 ) ) ).isInstanceOf( IllegalArgumentException.class );
        assertThatThrownBy( () -> AdminInput.requireUuid( "some-fake-uuid-that-is-long-enough-12345" ) )
                .isInstanceOf( IllegalArgumentException.class );
    }

    // ---------------------------------------------------------------- loxmq's own user

    @Test
    @DisplayName( "loxmq's own user is recognised whatever the case; another user, a blank name are not" )
    void ownUser()
    {
        LoxoneConfig config = Mockito.mock( LoxoneConfig.class, Mockito.RETURNS_DEEP_STUBS );
        Mockito.when( config.miniserver().security().credentials().user() )
               .thenReturn( Base64.getEncoder().encodeToString( "LoxMQ".getBytes( StandardCharsets.UTF_8 ) ) );

        assertThat( AdminInput.isOwnUser( config, "LoxMQ" ) ).isTrue();
        assertThat( AdminInput.isOwnUser( config, "loxmq" ) ).isTrue();
        assertThat( AdminInput.isOwnUser( config, "LOXMQ" ) ).isTrue();
        assertThat( AdminInput.isOwnUser( config, "loxmq2" ) ).isFalse();
        assertThat( AdminInput.isOwnUser( config, " " ) ).isFalse();
        assertThat( AdminInput.isOwnUser( config, null ) ).isFalse();
    }
}
