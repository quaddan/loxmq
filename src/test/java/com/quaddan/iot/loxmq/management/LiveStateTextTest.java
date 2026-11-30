/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** The text the live-state classes write by hand. Pure POJO test. */
@DisplayName( "LiveStateText — a value as the structure file shows it, a JSON string" )
class LiveStateTextTest
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ---------------------------------------------------------------- formatted

    @Test
    @DisplayName( "formatted: the printf format of the control is applied, with a dot whatever the language of the machine" )
    void formatIsApplied()
    {
        Locale before = Locale.getDefault();
        Locale.setDefault( Locale.FRANCE );            // would write 21,5
        try
        {
            assertThat( LiveStateText.formatted( 21.456, "%.1f" ) ).isEqualTo( "21.5" );
            assertThat( LiveStateText.formatted( 21.456, "%.1f°C" ) ).isEqualTo( "21.5°C" );
            assertThat( LiveStateText.formatted( 3.0, "%.0f%%" ) ).isEqualTo( "3%" );
        }
        finally
        {
            Locale.setDefault( before );
        }
    }

    @Test
    @DisplayName( "formatted: no format, or a format that does not suit the value ⇒ the value as it is, never a failure" )
    void valueAsItIsWithoutAUsableFormat()
    {
        assertThat( LiveStateText.formatted( 21.456, null ) ).isEqualTo( "21.456" );
        assertThat( LiveStateText.formatted( 21.456, "" ) ).isEqualTo( "21.456" );
        assertThat( LiveStateText.formatted( 21.456, "%d" ) ).as( "an integer format for a decimal value" ).isEqualTo( "21.456" );
        assertThat( LiveStateText.formatted( "open", "%.1f" ) ).as( "a number format for a text" ).isEqualTo( "open" );
        assertThat( LiveStateText.formatted( 5.0, "%q" ) ).as( "a format that does not exist" ).isEqualTo( "5.0" );
        assertThat( LiveStateText.formatted( null, "%.1f" ) ).isEqualTo( "null" );
    }

    // ---------------------------------------------------------------- jsonString

    @Test
    @DisplayName( "jsonString: quote, backslash and control characters are escaped" )
    void jsonStringEscapes()
    {
        assertThat( LiveStateText.jsonString( "Salon" ) ).isEqualTo( "\"Salon\"" );
        assertThat( LiveStateText.jsonString( "a\"b\\c" ) ).isEqualTo( "\"a\\\"b\\\\c\"" );
        assertThat( LiveStateText.jsonString( "l1\nl2\r\tend" ) ).isEqualTo( "\"l1\\nl2\\r\\tend\"" );
        assertThat( LiveStateText.jsonString( "bell\u0007nul\u0000" ) ).isEqualTo( "\"bell\\u0007nul\\u0000\"" );
        assertThat( LiveStateText.jsonString( "" ) ).isEqualTo( "\"\"" );
    }

    @Test
    @DisplayName( "jsonString: a missing value gives the JSON null — it does not throw" )
    void jsonStringOfNothing()
    {
        assertThat( LiveStateText.jsonString( null ) ).isEqualTo( "null" );
    }

    @Test
    @DisplayName( "jsonString: what a JSON reader gets back is the text given, for any text" )
    void jsonStringRoundTrip() throws Exception
    {
        Random   random  = new Random( 99L );
        String[] letters = { "a", "Z", " ", "\"", "\\", "\n", "\r", "\t", "\u0001", "\u001f", "é", "€", "😀", "/", "<", " ", "{", "}" };
        for ( int i = 0; i < 500; i++ )
        {
            StringBuilder text = new StringBuilder();
            for ( int c = random.nextInt( 30 ); c > 0; c-- )
            {
                text.append( letters[ random.nextInt( letters.length ) ] );
            }
            String json = LiveStateText.jsonString( text.toString() );

            assertThat( MAPPER.readValue( json, String.class ) ).as( json ).isEqualTo( text.toString() );
            assertThat( json ).as( "one line: an event of the stream is one line" ).doesNotContain( "\n" ).doesNotContain( "\r" );
        }
    }
}
