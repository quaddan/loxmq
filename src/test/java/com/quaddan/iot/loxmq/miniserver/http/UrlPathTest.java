/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.http;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Text made fit for one segment of an address. Pure POJO test. */
class UrlPathTest
{
    @Test
    @DisplayName( "what an address can carry as it is stays untouched — the address is the same as without encoding" )
    void plainTextIsUnchanged()
    {
        assertThat( UrlPath.segment( "admin" ) ).isEqualTo( "admin" );
        assertThat( UrlPath.segment( "max.mustermann@example.com" ) ).isEqualTo( "max.mustermann@example.com" );
        assertThat( UrlPath.segment( "0a5fa72f-018b-0050-1900000000000000" ) ).isEqualTo( "0a5fa72f-018b-0050-1900000000000000" );
        assertThat( UrlPath.segment( "10:00:00" ) ).isEqualTo( "10:00:00" );
    }

    @Test
    @DisplayName( "a space, an accent, a quote are percent-encoded" )
    void whatAnAddressCannotCarryIsEncoded()
    {
        assertThat( UrlPath.segment( "Jean Dupont" ) ).isEqualTo( "Jean%20Dupont" );
        assertThat( UrlPath.segment( "Zoé" ) ).isEqualTo( "Zo%C3%A9" );
        assertThat( UrlPath.segment( "2026-11-02 10:00:00" ) ).isEqualTo( "2026-11-02%2010:00:00" );
        assertThat( UrlPath.segment( "a\"b" ) ).isEqualTo( "a%22b" );
        assertThat( UrlPath.segment( "50%" ) ).isEqualTo( "50%25" );
    }

    @Test
    @DisplayName( "what would be read as the structure of the address is encoded too: it stays ONE segment" )
    void structureIsEncoded()
    {
        assertThat( UrlPath.segment( "a/b" ) ).isEqualTo( "a%2Fb" );
        assertThat( UrlPath.segment( "x/../../sps/restart" ) ).isEqualTo( "x%2F..%2F..%2Fsps%2Frestart" );
        assertThat( UrlPath.segment( "a?autht=x&user=admin" ) ).startsWith( "a%3Fautht=x" ).doesNotContain( "?" );
        assertThat( UrlPath.segment( "a#b" ) ).isEqualTo( "a%23b" );
    }

    // ---------------------------------------------------------------- component

    @Test
    @DisplayName( "component: a space is %20 and a real plus sign %2B — the same text for every decoder" )
    void componentWritesASpaceAsPercent20()
    {
        assertThat( UrlPath.component( "Bob's badge" ) ).isEqualTo( "Bob%27s%20badge" );
        assertThat( UrlPath.component( "a + b" ) ).isEqualTo( "a%20%2B%20b" );
        assertThat( UrlPath.component( "Vacances été" ) ).isEqualTo( "Vacances%20%C3%A9t%C3%A9" );
        assertThat( UrlPath.component( "a b" ) ).doesNotContain( "+" );
    }

    @Test
    @DisplayName( "component: everything but letters, digits and - _ . * is encoded — a JSON document, a slash, a colon" )
    void componentEncodesEverythingElse()
    {
        assertThat( UrlPath.component( "{\"name\":\"Jean Dupont\"}" ) )
                .isEqualTo( "%7B%22name%22%3A%22Jean%20Dupont%22%7D" );
        assertThat( UrlPath.component( "2026/07/15" ) ).isEqualTo( "2026%2F07%2F15" );
        assertThat( UrlPath.component( "a?b#c&d=e" ) ).isEqualTo( "a%3Fb%23c%26d%3De" );
        assertThat( UrlPath.component( "Abc-123_x.y*" ) ).isEqualTo( "Abc-123_x.y*" );
    }

    // ---------------------------------------------------------------- forLog

    private static final String UUID = "0a5fa72f-018b-0050-1900000000000000";

    @Test
    @DisplayName( "forLog: the command and its UUIDs are shown, every other argument is hidden" )
    void forLogHidesTheArguments()
    {
        assertThat( UrlPath.forLog( "jdev/sps/updateuseraccesscode/" + UUID + "/246813" ) )
                .isEqualTo( "jdev/sps/updateuseraccesscode/" + UUID + "/…" );
        assertThat( UrlPath.forLog( "jdev/sps/addoredituser/%7B%22name%22%3A%22Jean%20Dupont%22%7D" ) )
                .isEqualTo( "jdev/sps/addoredituser/…" );
        assertThat( UrlPath.forLog( "jdev/sps/addusernfc/" + UUID + "/AA:BB:CC:DD/Front%20door" ) )
                .isEqualTo( "jdev/sps/addusernfc/" + UUID + "/…/…" );
        assertThat( UrlPath.forLog( "jdev/sps/assignusertogroup/" + UUID + "/089396d4-0207-0119-1900000000000000" ) )
                .as( "two identifiers: nothing to hide" )
                .isEqualTo( "jdev/sps/assignusertogroup/" + UUID + "/089396d4-0207-0119-1900000000000000" );
        assertThat( UrlPath.forLog( "jdev/sys/setdatetime/2026-11-02%2010:00:00" ) ).isEqualTo( "jdev/sys/setdatetime/…" );
        assertThat( UrlPath.forLog( "jdev/sps/getuserlist2" ) ).isEqualTo( "jdev/sps/getuserlist2" );
    }

    @Test
    @DisplayName( "forLog: the hash of a password is hexadecimal like a UUID — it is hidden all the same" )
    void forLogDoesNotTakeAHashForAnIdentifier()
    {
        String sha1   = "5baa61e4c9b93f3f0682250b6cf8331b7ee68fd8";                          // 40 hex digits
        String sha256 = "5e884898da28047151d0e56f8dc6292773603d0d6aabbdd62a11ef721d1542d8";  // 64 hex digits

        assertThat( UrlPath.forLog( "jdev/sps/updateuserpwdh/" + UUID + "/" + sha1 ) )
                .isEqualTo( "jdev/sps/updateuserpwdh/" + UUID + "/…" );
        assertThat( UrlPath.forLog( "jdev/sps/updateuservisupwdh/" + UUID + "/" + sha256 ) )
                .isEqualTo( "jdev/sps/updateuservisupwdh/" + UUID + "/…" );
        // 35 hexadecimal digits without the hyphens of a UUID: not an identifier either.
        assertThat( UrlPath.forLog( "jdev/sps/updateuserpwdh/" + UUID + "/" + "a".repeat( 35 ) ) ).endsWith( "/…" );
    }

    @Test
    @DisplayName( "forLog: what authenticates the request (the query string) is hidden; null and odd text are harmless" )
    void forLogHidesTheQuery()
    {
        assertThat( UrlPath.forLog( "jdev/sps/getuser/" + UUID + "?autht=A1B2C3&user=admin" ) )
                .isEqualTo( "jdev/sps/getuser/" + UUID + "?…" );
        assertThat( UrlPath.forLog( null ) ).isEqualTo( "null" );
        assertThat( UrlPath.forLog( "" ) ).isEqualTo( "" );
        assertThat( UrlPath.forLog( "jdev/sps/x\ny" ) ).as( "one line, always" ).isEqualTo( "jdev/sps/x\\ny" );
    }

    @Test
    @DisplayName( "an empty segment is refused: it would change the address" )
    void emptyIsRefused()
    {
        assertThatThrownBy( () -> UrlPath.segment( "" ) ).isInstanceOf( IllegalArgumentException.class );
        assertThatThrownBy( () -> UrlPath.segment( null ) ).isInstanceOf( IllegalArgumentException.class );
    }
}
