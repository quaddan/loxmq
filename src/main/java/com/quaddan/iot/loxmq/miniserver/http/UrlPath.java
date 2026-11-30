/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.http;

import com.quaddan.iot.loxmq.util.logging.LogText;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Text that becomes part of the address of a request to the Miniserver —
 * a user name in {@code jdev/sys/getkey2/{user}}, the value of a command, a
 * name or a JSON document in a command of the admin API.
 *
 * <p>A URL cannot carry a space, an accented letter or a quote as they are,
 * and a {@code /}, {@code ?} or {@code #} inside the text would be read as
 * the structure of the address. Two forms, for two situations:
 *
 * <ul>
 *   <li>{@link #segment(String)} — for text that used to be sent as it is.
 *       It encodes exactly what an address cannot carry and leaves every
 *       other character alone, so an address that worked without encoding
 *       stays the very same address;</li>
 *   <li>{@link #component(String)} — for text placed in a command of the
 *       admin API. It encodes everything but letters, digits and
 *       {@code - _ . *}, as those commands always were.</li>
 * </ul>
 *
 * <p>Both write a space as {@code %20} — the form of the only example in
 * Loxone's document ({@code Thomas%20iPhone%20X}, "Communicating with the
 * Miniserver"). A {@code +} means a space only to a decoder of HTML forms;
 * in the path of an address it is a plus sign.
 *
 * <p>{@link #forLog(String)} is the other direction: what may be written of
 * a command path to a log or an error message.
 */
public final class UrlPath
{
    /** {@code jdev}, the area ({@code sps}, {@code sys}, {@code cfg}…) and the command. */
    private static final int COMMAND_PARTS = 3;

    /**
     * A Loxone UUID in the exact form of the official documents
     * ({@code 0a5fa72f-018b-0050-1900000000000000}). Deliberately strict:
     * the hash of a password is hexadecimal too, and must not pass for one.
     */
    private static final Pattern DOCUMENTED_UUID =
            Pattern.compile( "[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{16}" );

    private static final String HIDDEN = "…";

    private UrlPath()
    {
    }

    /**
     * {@code commandPath} as it may be written to a log or to an error
     * message: the command and the UUIDs that follow it. Every other
     * argument is replaced by {@code …}, and so is a query string.
     *
     * <p>The arguments of a command can be an access code, the hash of a
     * password, a name, the JSON of a user; the query string of an admin
     * request carries what authenticates it. None of it belongs in a log
     * file — which the {@code /logs} page shows — or in the answer of the
     * REST API. What is hidden is decided here, not command by command, so
     * that a command added later is covered without anyone thinking of it.
     */
    public static String forLog( String commandPath )
    {
        if ( commandPath == null )
        {
            return "null";
        }
        int           query = commandPath.indexOf( '?' );
        String[]      parts = ( query < 0 ? commandPath : commandPath.substring( 0, query ) ).split( "/", -1 );
        StringBuilder shown = new StringBuilder( commandPath.length() );
        for ( int i = 0; i < parts.length; i++ )
        {
            if ( i > 0 )
            {
                shown.append( '/' );
            }
            boolean harmless = i < COMMAND_PARTS || DOCUMENTED_UUID.matcher( parts[ i ] ).matches();
            shown.append( harmless ? LogText.oneLine( parts[ i ] ) : HIDDEN );
        }
        if ( query >= 0 )
        {
            shown.append( '?' ).append( HIDDEN );
        }
        return shown.toString();
    }

    /**
     * {@code text} as one path segment: what a path cannot hold, and what
     * would be read as structure, is percent-encoded (UTF-8).
     *
     * @throws IllegalArgumentException if {@code text} is null or empty —
     *                                  an empty segment changes the address
     */
    public static String segment( String text )
    {
        if ( text == null || text.isEmpty() )
        {
            throw new IllegalArgumentException( "A path segment must not be empty" );
        }
        try
        {
            // The multi-argument constructor quotes what is illegal in a path
            // ('%', '?', '#', space, controls, quotes…) and leaves the rest.
            // toASCIIString() then encodes the non-ASCII letters it left in place.
            String raw = new URI( null, null, "/" + text, null ).toASCIIString().substring( 1 );
            return raw.replace( "/", "%2F" );
        }
        catch ( URISyntaxException e )
        {
            throw new IllegalArgumentException( "Not usable in an address: " + LogText.reason( e ), e );
        }
    }

    /**
     * {@code text} as one path segment or one query value, in the strict
     * form: everything but letters, digits and {@code - _ . *} is
     * percent-encoded (UTF-8), a space as {@code %20}.
     *
     * <p>Whatever the decoder on the other side, the result reads the same:
     * {@code %20} is a space and {@code %2B} a plus sign for every one of
     * them, which is not true of a bare {@code +}.
     */
    public static String component( String text )
    {
        // URLEncoder writes a space as '+' and a real plus sign as "%2B":
        // every '+' left in its output is a space.
        return URLEncoder.encode( text, StandardCharsets.UTF_8 ).replace( "+", "%20" );
    }
}
