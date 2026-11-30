/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * The end of a text file, read without loading the file.
 *
 * <p>The file is scanned backwards from its end, a block at a time, until
 * the wanted number of line breaks has been seen; only the bytes of those
 * last lines are then read and decoded. What is used does not depend on the
 * size of the file: at most {@code maxBytes} bytes, whatever the length of
 * the lines.
 *
 * <p>Lines end with a line feed; a carriage return before it (a file written
 * on Windows) is dropped. Bytes that are not valid UTF-8 are shown as the
 * replacement character instead of making the read fail — a log cut in the
 * middle of a character by a crash is still a log one wants to read.
 */
final class LogTail
{
    /** How much is read at a time while looking for the line breaks. */
    private static final int BLOCK = 64 * 1024;

    private LogTail()
    {
    }

    /**
     * The last {@code maxLines} lines of the first {@code end} bytes of
     * {@code file}, as one text: the lines separated by a line feed, without
     * a line break after the last one.
     *
     * <p>{@code end} is given by the caller so that the text returned and
     * the size it announces to its client are the same picture of a file
     * that is being written.
     *
     * <p>When those lines weigh more than {@code maxBytes}, the oldest ones
     * are left out: the text starts at the first line that fits whole. A
     * last line that is itself longer than {@code maxBytes} is returned by
     * its end.
     */
    static String lastLines( Path file, long end, int maxLines, long maxBytes ) throws IOException
    {
        return lastLines( file, end, maxLines, maxBytes, BLOCK );
    }

    /** {@link #lastLines(Path, long, int, long)} with the size of the blocks read — for the tests. */
    static String lastLines( Path file, long end, int maxLines, long maxBytes, int block ) throws IOException
    {
        if ( maxLines <= 0 || maxBytes <= 0 || end <= 0 )
        {
            return "";
        }
        try ( RandomAccessFile raf = new RandomAccessFile( file.toFile(), "r" ) )
        {
            long limit = Math.min( end, raf.length() );
            if ( limit <= 0 )
            {
                return "";
            }
            // The line feed that closes the last line separates nothing.
            if ( byteAt( raf, limit - 1 ) == '\n' )
            {
                limit--;
            }
            long start = startOfLastLines( raf, limit, maxLines, maxBytes, block );

            byte[] bytes = new byte[ ( int ) ( limit - start ) ];
            raf.seek( start );
            raf.readFully( bytes );

            String text = new String( bytes, StandardCharsets.UTF_8 );
            if ( text.indexOf( '\r' ) >= 0 )
            {
                text = text.replace( "\r\n", "\n" );
                if ( text.endsWith( "\r" ) )
                {
                    text = text.substring( 0, text.length() - 1 );
                }
            }
            return text;
        }
    }

    /**
     * Where the last {@code maxLines} lines of {@code [0, limit)} start,
     * without going further back than {@code maxBytes} before {@code limit}.
     */
    private static long startOfLastLines( RandomAccessFile raf, long limit, int maxLines, long maxBytes, int block )
            throws IOException
    {
        long   floor         = Math.max( 0L, limit - maxBytes );
        long   firstLineFeed = -1;                 // the earliest line feed seen at or after floor
        int    lineFeeds     = 0;
        byte[] buffer        = new byte[ block ];
        long   position      = limit;

        while ( position > floor )
        {
            int length = ( int ) Math.min( block, position - floor );
            position -= length;
            raf.seek( position );
            raf.readFully( buffer, 0, length );
            for ( int i = length - 1; i >= 0; i-- )
            {
                if ( buffer[ i ] == '\n' )
                {
                    lineFeeds++;
                    firstLineFeed = position + i;
                    if ( lineFeeds == maxLines )
                    {
                        // The line feed that ends the line before the ones wanted.
                        return firstLineFeed + 1;
                    }
                }
            }
        }

        // Fewer than maxLines line feeds between floor and limit.
        if ( floor == 0 || byteAt( raf, floor - 1 ) == '\n' )
        {
            return floor;                           // the whole file, or a window that starts on a line
        }
        if ( firstLineFeed >= 0 )
        {
            return firstLineFeed + 1;               // leave out the line that starts before the window
        }
        // One line longer than the window: its end, from a whole character.
        long start = floor;
        while ( start < limit && ( byteAt( raf, start ) & 0xC0 ) == 0x80 )
        {
            start++;
        }
        return start;
    }

    private static int byteAt( RandomAccessFile raf, long position ) throws IOException
    {
        raf.seek( position );
        return raf.read();
    }
}
