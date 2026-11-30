/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.util.logging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Text received from outside is written to the logs on one line: nothing in
 * it may start what looks like another entry.
 */
class LogTextTest
{
    @Test
    @DisplayName( "ordinary text is returned as it is (the very same object)" )
    void ordinaryTextIsUntouched()
    {
        String text = "{\"uuid\":\"1072755d-024f-4540-ffff112233445566/AI1\",\"command\":\"on\"} — éàü ☀";

        assertThat( LogText.oneLine( text ) ).isSameAs( text );
    }

    @Test
    @DisplayName( "a line break cannot start a second entry: it is written as an escape" )
    void lineBreaksAreEscaped()
    {
        String forged = "{\"uuid\":\"a\",\"command\":\"on\"}\n2026-11-29 12:00:00.000|iot/loxmq/x/command|SENT|a/unlock";

        String shown = LogText.oneLine( forged );

        assertThat( shown ).doesNotContain( "\n" ).contains( "\\n2026-11-29" );
        assertThat( LogText.oneLine( "a\r\nb\tc" ) ).isEqualTo( "a\\r\\nb\\tc" );
    }

    @Test
    @DisplayName( "every other control character and the Unicode line separators are escaped too" )
    void otherControlCharactersAreEscaped()
    {
        assertThat( LogText.oneLine( "a\u0000b" ) ).isEqualTo( "a\\u0000b" );
        assertThat( LogText.oneLine( "a\u001b[31mb" ) ).isEqualTo( "a\\u001b[31mb" );
        assertThat( LogText.oneLine( "a\u007fb\u0085c" ) ).isEqualTo( "a\\u007fb\\u0085c" );
        assertThat( LogText.oneLine( "a b c" ) ).isEqualTo( "a\\u2028b\\u2029c" );
    }

    @Test
    @DisplayName( "null is written as the word null" )
    void nullIsWritten()
    {
        assertThat( LogText.oneLine( null ) ).isEqualTo( "null" );
    }

    // --------------------------------------------------------------- preview

    @Test
    @DisplayName( "preview: a short text is written whole, on one line" )
    void previewOfAShortText()
    {
        assertThat( LogText.preview( "not json at all" ) ).isEqualTo( "not json at all" );
        assertThat( LogText.preview( "a\nb" ) ).isEqualTo( "a\\nb" );
        assertThat( LogText.preview( "x".repeat( LogText.PREVIEW_CHARS ) ) ).hasSize( LogText.PREVIEW_CHARS );
        assertThat( LogText.preview( null ) ).isEqualTo( "null" );
    }

    @Test
    @DisplayName( "preview: a long text is cut, and the line says how long it was" )
    void previewOfALongText()
    {
        String megabyte = "A".repeat( 300 ) + "\n" + "B".repeat( 1_000_000 );

        String shown = LogText.preview( megabyte );

        assertThat( shown ).startsWith( "A".repeat( LogText.PREVIEW_CHARS ) )
                           .endsWith( "… (1000301 chars)" )
                           .doesNotContain( "B" )
                           .doesNotContain( "\n" );
        assertThat( shown.length() ).isLessThan( LogText.PREVIEW_CHARS + 30 );
    }

    @Test
    @DisplayName( "preview: the cut never falls in the middle of a character written on two chars" )
    void previewDoesNotCutACharacterInTwo()
    {
        // The 200th char is the first half of 😀.
        String text = "x".repeat( LogText.PREVIEW_CHARS - 1 ) + "😀" + "y".repeat( 50 );

        String shown = LogText.preview( text );

        assertThat( shown ).startsWith( "x".repeat( LogText.PREVIEW_CHARS - 1 ) + "… (" );
        assertThat( shown.chars().noneMatch( c -> Character.isSurrogate( ( char ) c ) ) ).isTrue();
    }

    // ---------------------------------------------------------------- reason

    @Test
    @DisplayName( "reason: the message of the exception when it has one" )
    void reasonIsTheMessage()
    {
        assertThat( LogText.reason( new IllegalStateException( "session is not RUNNING" ) ) ).isEqualTo( "session is not RUNNING" );
    }

    @Test
    @DisplayName( "reason: the name of the class when there is no message — never the word null" )
    void reasonIsTheClassNameWithoutAMessage()
    {
        assertThat( LogText.reason( new java.net.ConnectException() ) ).isEqualTo( "ConnectException" );
        assertThat( LogText.reason( new NullPointerException() ) ).isEqualTo( "NullPointerException" );
        assertThat( LogText.reason( new java.util.concurrent.TimeoutException( "  " ) ) )
                .as( "a blank message says nothing either" ).isEqualTo( "TimeoutException" );
    }

    @Test
    @DisplayName( "reason: an exception of a class without a name, no exception at all — still a word" )
    void reasonAlwaysSaysSomething()
    {
        RuntimeException anonymous = new RuntimeException()
        {
        };
        assertThat( LogText.reason( anonymous ) ).isNotBlank().doesNotContain( "null" );
        assertThat( LogText.reason( null ) ).isEqualTo( "unknown" );
    }
}
