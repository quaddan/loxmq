/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.util.logging;

/**
 * Text that comes from outside (an MQTT payload, a REST body), made safe to
 * write to a log.
 *
 * <p>A log file — the commands audit log above all — holds one entry per
 * line. Text written as received could carry a line break and, after it,
 * anything that looks like another entry. {@link #oneLine(String)} writes
 * every control character and line separator as a visible escape, so an
 * entry always stays on its line and shows what was really received.
 */
public final class LogText
{
    private LogText()
    {
    }

    /**
     * {@code text} on a single line: line breaks, tabs and every other
     * control character are replaced by an escape ({@code \n}, {@code \r},
     * {@code \t}, {@code \}{@code uXXXX}). {@code null} gives {@code "null"}.
     */
    public static String oneLine( String text )
    {
        if ( text == null )
        {
            return "null";
        }
        StringBuilder out = null;
        for ( int i = 0; i < text.length(); i++ )
        {
            char   c      = text.charAt( i );
            String escape = escapeOf( c );
            if ( escape == null )
            {
                if ( out != null )
                {
                    out.append( c );
                }
                continue;
            }
            if ( out == null )
            {
                out = new StringBuilder( text.length() + 16 ).append( text, 0, i );
            }
            out.append( escape );
        }
        return out == null ? text : out.toString();
    }

    /** Longest beginning of a text that {@link #preview(String)} writes. */
    public static final int PREVIEW_CHARS = 200;

    /**
     * The beginning of {@code text} on a single line: at most
     * {@value #PREVIEW_CHARS} characters, then {@code …} and the full length
     * when it was cut. For a text of any size received from outside: one
     * line of a log is no place for a megabyte.
     */
    public static String preview( String text )
    {
        if ( text == null || text.length() <= PREVIEW_CHARS )
        {
            return oneLine( text );
        }
        // Not in the middle of a character written on two chars.
        int end = Character.isHighSurrogate( text.charAt( PREVIEW_CHARS - 1 ) ) ? PREVIEW_CHARS - 1 : PREVIEW_CHARS;
        return oneLine( text.substring( 0, end ) ) + "… (" + text.length() + " chars)";
    }

    /**
     * Why {@code failure} happened, for a log line or an error message: its
     * message, or the name of its class when it has none.
     *
     * <p>A refused connection, a timeout, a null reference often carry no
     * message at all. Written with {@code getMessage()}, the sentence then
     * ends with the word "null" — and {@code Map.of("message", null)} throws.
     * Every message built from an exception goes through here
     * ({@code ExceptionMessagesTest} reads the sources).
     */
    public static String reason( Throwable failure )
    {
        if ( failure == null )
        {
            return "unknown";
        }
        String message = failure.getMessage();
        if ( message != null && !message.isBlank() )
        {
            return message;
        }
        String name = failure.getClass().getSimpleName();
        return name.isEmpty() ? failure.getClass().getName() : name;
    }

    /** The escape that replaces {@code c}, or {@code null} when it is written as it is. */
    private static String escapeOf( char c )
    {
        return switch ( c )
        {
            case '\n' -> "\\n";
            case '\r' -> "\\r";
            case '\t' -> "\\t";
            // U+2028 / U+2029: line and paragraph separators, a line break for many viewers.
            case ' ', ' ' -> String.format( "\\u%04x", ( int ) c );
            default -> Character.isISOControl( c ) ? String.format( "\\u%04x", ( int ) c ) : null;
        };
    }
}
