/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** JSON written into a script element of a page. Pure POJO test. */
class PageJsonTest
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName( "nothing in the JSON can end the script element or open an HTML comment in it" )
    void noAngleBracketIsLeft() throws Exception
    {
        String json = MAPPER.writeValueAsString( Map.of(
                "rooms", List.of( "</script><img src=x onerror=alert(1)>", "<!-- <script>", "</SCRIPT >", "a < b" ) ) );

        String safe = PageJson.forScript( json );

        assertThat( safe ).doesNotContain( "<" );
        assertThat( safe ).contains( "\\u003c/script>", "\\u003c!--" );
    }

    @Test
    @DisplayName( "the data is unchanged for whoever reads the JSON" )
    void theDataIsTheSame() throws Exception
    {
        Map< String, Object > data = Map.of(
                "rooms", List.of( "</script><img src=x onerror=alert(1)>", "Salon", "a < b && c > d", "back\\slash \"quote\"" ),
                "modes", Map.of( "1", "<b>Présent</b>" ) );

        String safe = PageJson.forScript( MAPPER.writeValueAsString( data ) );

        assertThat( MAPPER.readValue( safe, new TypeReference< Map< String, Object > >() { } ) ).isEqualTo( data );
    }

    @Test
    @DisplayName( "JSON without any angle bracket is left as it is" )
    void ordinaryJsonIsUntouched()
    {
        String json = "{\"rooms\":[\"Salon\",\"Cuisine\"],\"categories\":[]}";

        assertThat( PageJson.forScript( json ) ).isEqualTo( json );
    }
}
