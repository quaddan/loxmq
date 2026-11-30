/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The end of a log file, read without loading the file. Pure POJO test.
 *
 * <p>The reader is compared with the obvious way — read everything, keep the
 * last lines — on many files, with blocks small enough for every boundary to
 * fall in the middle of a line, of a line break and of a character.
 */
@DisplayName( "LogTail — the last lines of a file, without reading the file" )
class LogTailTest
{
    private static final long NO_BYTE_LIMIT = 1L << 30;

    @TempDir
    Path dir;

    // ---------------------------------------------------------------- same answer as reading the whole file

    @Test
    @DisplayName( "gives the same lines as reading the whole file, whatever the size of the blocks read" )
    void sameAsReadingTheWholeFile() throws IOException
    {
        Random random   = new Random( 20261129L );
        int    compared = 0;
        for ( int file = 0; file < 60; file++ )
        {
            Path log = write( "generated-" + file + ".log", randomLog( random, random.nextInt( 40 ), random.nextBoolean() ) );
            List< String > all = Files.readAllLines( log, StandardCharsets.UTF_8 );
            for ( int lines : new int[]{ 1, 2, 3, 5, 10, 100 } )
            {
                String expected = String.join( "\n", all.subList( Math.max( 0, all.size() - lines ), all.size() ) );
                for ( int block : new int[]{ 1, 2, 3, 7, 64, 65_536 } )
                {
                    assertThat( LogTail.lastLines( log, Files.size( log ), lines, NO_BYTE_LIMIT, block ) )
                            .as( "file %d, last %d lines, blocks of %d", file, lines, block )
                            .isEqualTo( expected );
                    compared++;
                }
            }
        }
        assertThat( compared ).isEqualTo( 60 * 6 * 6 );
    }

    @Test
    @DisplayName( "a file of several blocks: exactly the lines asked for — not one fewer" )
    void fileOfSeveralBlocks() throws IOException
    {
        StringBuilder content = new StringBuilder();
        for ( int i = 0; i < 20_000; i++ )
        {
            content.append( "2026-11-29 12:00:00 INFO line-" ).append( i ).append( " ✅\n" );
        }
        Path log = write( "big.log", content.toString().getBytes( StandardCharsets.UTF_8 ) );
        assertThat( Files.size( log ) ).isGreaterThan( 5 * 65_536L );

        String tail = LogTail.lastLines( log, Files.size( log ), 5_000, NO_BYTE_LIMIT );

        List< String > lines = tail.lines().toList();
        assertThat( lines ).hasSize( 5_000 );
        assertThat( lines.get( 0 ) ).endsWith( "line-15000 ✅" );
        assertThat( lines.get( 4_999 ) ).endsWith( "line-19999 ✅" );
        assertThat( tail ).doesNotEndWith( "\n" );
    }

    // ---------------------------------------------------------------- a file that is being written

    @Test
    @DisplayName( "stops at the offset given: what was written after it is not in the answer" )
    void stopsAtTheGivenEnd() throws IOException
    {
        Path log = write( "growing.log", "one\ntwo\nthree\nfour\n".getBytes( StandardCharsets.UTF_8 ) );

        assertThat( LogTail.lastLines( log, 8, 10, NO_BYTE_LIMIT ) ).isEqualTo( "one\ntwo" );            // after "two\n"
        assertThat( LogTail.lastLines( log, 11, 10, NO_BYTE_LIMIT ) ).isEqualTo( "one\ntwo\nthr" );      // in the middle of a line
        assertThat( LogTail.lastLines( log, 11, 1, NO_BYTE_LIMIT ) ).isEqualTo( "thr" );
        assertThat( LogTail.lastLines( log, 1_000, 2, NO_BYTE_LIMIT ) ).as( "an end beyond the file is the end of the file" )
                                                                       .isEqualTo( "three\nfour" );
    }

    @Test
    @DisplayName( "empty file, nothing but a line break, nothing asked ⇒ empty text" )
    void nothingToReturn() throws IOException
    {
        Path empty = write( "empty.log", new byte[ 0 ] );
        Path blank = write( "blank.log", "\n".getBytes( StandardCharsets.UTF_8 ) );
        Path some  = write( "some.log", "a\nb\n".getBytes( StandardCharsets.UTF_8 ) );

        assertThat( LogTail.lastLines( empty, 0, 10, NO_BYTE_LIMIT ) ).isEmpty();
        assertThat( LogTail.lastLines( blank, 1, 10, NO_BYTE_LIMIT ) ).isEmpty();
        assertThat( LogTail.lastLines( some, 4, 0, NO_BYTE_LIMIT ) ).isEmpty();
        assertThat( LogTail.lastLines( some, 0, 10, NO_BYTE_LIMIT ) ).isEmpty();
        assertThat( LogTail.lastLines( some, 4, 10, 0 ) ).isEmpty();
    }

    @Test
    @DisplayName( "an empty line at the end is a line" )
    void emptyLastLine() throws IOException
    {
        Path log = write( "gap.log", "a\nb\n\n".getBytes( StandardCharsets.UTF_8 ) );

        assertThat( LogTail.lastLines( log, 5, 1, NO_BYTE_LIMIT ) ).isEmpty();
        assertThat( LogTail.lastLines( log, 5, 2, NO_BYTE_LIMIT ) ).isEqualTo( "b\n" );
        assertThat( LogTail.lastLines( log, 5, 3, NO_BYTE_LIMIT ) ).isEqualTo( "a\nb\n" );
    }

    // ---------------------------------------------------------------- line ends and bytes

    @Test
    @DisplayName( "a file written with CR LF gives the same text as one written with LF" )
    void windowsLineEnds() throws IOException
    {
        Path log     = write( "crlf.log", "a\r\nb\r\nc\r\n".getBytes( StandardCharsets.UTF_8 ) );
        Path cutLine = write( "crlf-cut.log", "a\r\nb\r".getBytes( StandardCharsets.UTF_8 ) );

        assertThat( LogTail.lastLines( log, Files.size( log ), 2, NO_BYTE_LIMIT ) ).isEqualTo( "b\nc" );
        assertThat( LogTail.lastLines( log, Files.size( log ), 10, NO_BYTE_LIMIT, 1 ) ).isEqualTo( "a\nb\nc" );
        assertThat( LogTail.lastLines( cutLine, Files.size( cutLine ), 10, NO_BYTE_LIMIT ) ).isEqualTo( "a\nb" );
    }

    @Test
    @DisplayName( "bytes that are not valid UTF-8 do not make the read fail — reading the whole file did" )
    void invalidBytesAreShown() throws IOException
    {
        byte[] head  = "first line\nsecond ".getBytes( StandardCharsets.UTF_8 );
        byte[] bad   = { ( byte ) 0xFF, ( byte ) 0xFE };
        byte[] tail  = " line\nlast line cut in a character: ".getBytes( StandardCharsets.UTF_8 );
        byte[] euro  = "€".getBytes( StandardCharsets.UTF_8 );                 // three bytes
        byte[] bytes = concat( head, bad, tail, new byte[]{ euro[ 0 ], euro[ 1 ] } );
        Path   log   = write( "damaged.log", bytes );

        assertThatThrownBy( () -> Files.readAllLines( log, StandardCharsets.UTF_8 ) )
                .as( "the former way of reading a small file" )
                .isInstanceOf( MalformedInputException.class );

        String text = LogTail.lastLines( log, bytes.length, 10, NO_BYTE_LIMIT );

        assertThat( text.lines().toList() ).hasSize( 3 );
        assertThat( text ).startsWith( "first line\nsecond �" )
                          .contains( " line\nlast line cut in a character: " )
                          .endsWith( "�" );
    }

    // ---------------------------------------------------------------- the byte limit

    @Test
    @DisplayName( "more bytes than allowed: the oldest lines are left out, no line is cut" )
    void byteLimitLeavesOutTheOldestLines() throws IOException
    {
        StringBuilder content = new StringBuilder();
        for ( int i = 0; i < 10; i++ )
        {
            content.append( String.valueOf( i ).repeat( 99 ) ).append( '\n' );      // 100 bytes a line
        }
        Path log  = write( "wide.log", content.toString().getBytes( StandardCharsets.UTF_8 ) );
        long size = Files.size( log );

        // 3 lines = 299 bytes (the last line break is not counted), 4 lines = 399.
        for ( long limit : new long[]{ 299, 300, 350, 398 } )
        {
            for ( int block : new int[]{ 1, 64, 65_536 } )
            {
                List< String > lines = LogTail.lastLines( log, size, 10, limit, block ).lines().toList();
                assertThat( lines ).as( "limit %d, blocks of %d", limit, block ).hasSize( 3 );
                assertThat( lines ).allSatisfy( line -> assertThat( line ).hasSize( 99 ) );
                assertThat( lines.get( 0 ) ).startsWith( "7" );
            }
        }
        assertThat( LogTail.lastLines( log, size, 10, 399 ).lines().toList() ).hasSize( 4 );
        assertThat( LogTail.lastLines( log, size, 2, 350 ).lines().toList() ).as( "the line limit still applies" ).hasSize( 2 );
        assertThat( LogTail.lastLines( log, size, 10, 100_000 ).lines().toList() ).hasSize( 10 );
    }

    @Test
    @DisplayName( "a last line longer than the limit is returned by its end, from a whole character" )
    void oneLineLongerThanTheLimit() throws IOException
    {
        Path log = write( "long.log", ( "short\n" + "é".repeat( 500 ) + "\n" ).getBytes( StandardCharsets.UTF_8 ) );

        String even = LogTail.lastLines( log, Files.size( log ), 10, 100 );       // 50 letters exactly
        String odd  = LogTail.lastLines( log, Files.size( log ), 10, 101 );       // starts inside a letter

        assertThat( even ).isEqualTo( "é".repeat( 50 ) );
        assertThat( odd ).isEqualTo( "é".repeat( 50 ) );
    }

    @Test
    @DisplayName( "with a byte limit too: same answer as the obvious way, on many files" )
    void sameAsTheObviousWayWithAByteLimit() throws IOException
    {
        Random random   = new Random( 4_711L );
        int    compared = 0;
        for ( int file = 0; file < 80; file++ )
        {
            byte[] content = randomLog( random, random.nextInt( 30 ), random.nextBoolean() );
            Path   log     = write( "limited-" + file + ".log", content );
            for ( int round = 0; round < 12; round++ )
            {
                int  end   = random.nextInt( content.length + 2 );
                int  lines = 1 + random.nextInt( 12 );
                long limit = 1 + random.nextInt( 400 );
                int  block = new int[]{ 1, 3, 16, 65_536 }[ random.nextInt( 4 ) ];

                assertThat( LogTail.lastLines( log, end, lines, limit, block ) )
                        .as( "file %d, end %d, %d lines, %d bytes, blocks of %d", file, end, lines, limit, block )
                        .isEqualTo( obviousWay( content, end, lines, limit ) );
                compared++;
            }
        }
        assertThat( compared ).isEqualTo( 80 * 12 );
    }

    // ---------------------------------------------------------------- helpers

    /** The same rule, written the obvious way on the whole content in memory. */
    private static String obviousWay( byte[] content, int end, int maxLines, long maxBytes )
    {
        int limit = Math.min( end, content.length );
        if ( limit > 0 && content[ limit - 1 ] == '\n' )
        {
            limit--;
        }
        if ( limit <= 0 )
        {
            return "";
        }
        List< Integer > lineStarts = new ArrayList<>();
        lineStarts.add( 0 );
        for ( int i = 0; i < limit; i++ )
        {
            if ( content[ i ] == '\n' )
            {
                lineStarts.add( i + 1 );
            }
        }
        int start = -1;
        for ( int k = Math.max( 0, lineStarts.size() - maxLines ); k < lineStarts.size() && start < 0; k++ )
        {
            if ( limit - lineStarts.get( k ) <= maxBytes )
            {
                start = lineStarts.get( k );            // the first of the wanted lines that fits whole
            }
        }
        if ( start < 0 )
        {
            start = ( int ) ( limit - maxBytes );       // not even the last line fits: its end
            while ( start < limit && ( content[ start ] & 0xC0 ) == 0x80 )
            {
                start++;
            }
        }
        String text = new String( content, start, limit - start, StandardCharsets.UTF_8 ).replace( "\r\n", "\n" );
        return text.endsWith( "\r" ) ? text.substring( 0, text.length() - 1 ) : text;
    }

    /** Lines of every length, some empty, with letters of one to four bytes. */
    private static byte[] randomLog( Random random, int lines, boolean lineBreakAtTheEnd )
    {
        String[]      letters = { "a", "b", " ", "é", "€", "😀", "|", "x" };
        StringBuilder content = new StringBuilder();
        for ( int i = 0; i < lines; i++ )
        {
            int length = random.nextInt( 5 ) == 0 ? 0 : random.nextInt( 60 );
            for ( int c = 0; c < length; c++ )
            {
                content.append( letters[ random.nextInt( letters.length ) ] );
            }
            if ( i < lines - 1 || lineBreakAtTheEnd )
            {
                content.append( '\n' );
            }
        }
        return content.toString().getBytes( StandardCharsets.UTF_8 );
    }

    private Path write( String name, byte[] content ) throws IOException
    {
        return Files.write( dir.resolve( name ), content );
    }

    private static byte[] concat( byte[]... parts )
    {
        int length = 0;
        for ( byte[] part : parts )
        {
            length += part.length;
        }
        byte[] all = new byte[ length ];
        int    at  = 0;
        for ( byte[] part : parts )
        {
            System.arraycopy( part, 0, all, at, part.length );
            at += part.length;
        }
        return all;
    }
}
