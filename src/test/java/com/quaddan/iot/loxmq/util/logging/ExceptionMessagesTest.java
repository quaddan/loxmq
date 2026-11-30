/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.util.logging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The message of an exception may be {@code null}: the program asks
 * {@link LogText#reason(Throwable)} instead of {@code getMessage()}.
 *
 * <p>A refused connection or a timeout often has no message. Used as it is,
 * it gave "WS connect failed: null" in the log and on the dashboard, and
 * {@code Map.of("message", e.getMessage())} would have turned an intended
 * 502 answer into a 500. This test reads the sources so that the rule holds
 * in a new class too. Pure POJO test.
 */
@DisplayName( "Exception messages — always through LogText.reason" )
class ExceptionMessagesTest
{
    private static final Path SOURCES = Path.of( System.getProperty( "basedir", "" ), "src", "main", "java" );

    private static final Pattern GET_MESSAGE = Pattern.compile( "\\.\\s*getMessage\\s*\\(\\s*\\)" );

    @Test
    @DisplayName( "no class of the program calls getMessage() on an exception, except LogText" )
    void noDirectGetMessage() throws IOException
    {
        List< Path > files;
        try ( Stream< Path > walk = Files.walk( SOURCES ) )
        {
            files = walk.filter( p -> p.toString().endsWith( ".java" ) ).toList();
        }
        // Guard against a silently empty scan (wrong working directory, moved folders).
        assertThat( files ).as( "source files found under %s", SOURCES ).hasSizeGreaterThanOrEqualTo( 100 );

        List< String > offenders = new ArrayList<>();
        for ( Path file : files )
        {
            if ( file.endsWith( Path.of( "util", "logging", "LogText.java" ) ) )
            {
                continue;
            }
            offenders.addAll( callsIn( Files.readString( file, StandardCharsets.UTF_8 ), SOURCES.relativize( file ).toString() ) );
        }

        assertThat( offenders )
                .as( "getMessage() may return null — use LogText.reason( e )" )
                .isEmpty();
    }

    @Test
    @DisplayName( "the detector sees a call in code, on one line or two, and ignores comments" )
    void detectorRecognisesTheForms()
    {
        assertThat( callsIn( "LOG.warnf( \"failed: %s\", e.getMessage() );", "X" ) ).hasSize( 1 );
        assertThat( callsIn( "String m = cause\n        .getMessage();", "X" ) ).hasSize( 1 );
        assertThat( callsIn( "// e.getMessage() would be null here\n/* x.getMessage() */", "X" ) ).isEmpty();
        assertThat( callsIn( "LOG.warnf( \"failed: %s\", LogText.reason( e ) );", "X" ) ).isEmpty();
    }

    private static List< String > callsIn( String source, String where )
    {
        String         code  = withoutComments( source );
        List< String > found = new ArrayList<>();
        Matcher        call  = GET_MESSAGE.matcher( code );
        while ( call.find() )
        {
            found.add( where + ": line " + lineOf( code, call.start() ) );
        }
        return found;
    }

    /** Comments replaced by blanks of the same length, so that line numbers stay right. */
    private static String withoutComments( String source )
    {
        StringBuilder out     = new StringBuilder( source );
        Matcher       comment = Pattern.compile( "//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL ).matcher( source );
        while ( comment.find() )
        {
            for ( int i = comment.start(); i < comment.end(); i++ )
            {
                if ( source.charAt( i ) != '\n' )
                {
                    out.setCharAt( i, ' ' );
                }
            }
        }
        return out.toString();
    }

    private static int lineOf( String text, int position )
    {
        int line = 1;
        for ( int i = 0; i < position; i++ )
        {
            if ( text.charAt( i ) == '\n' )
            {
                line++;
            }
        }
        return line;
    }
}
