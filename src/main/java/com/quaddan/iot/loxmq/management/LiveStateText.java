/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import org.jboss.logging.Logger;

import java.util.Locale;

/**
 * The two pieces of text the live-state classes write by hand: a value as
 * the structure file says to show it, and a JSON string.
 *
 * <p>The events of the state stream are built as text on a path that runs
 * for every state the Miniserver sends, without going through an object
 * mapper. These helpers were copied in each class that needed them, and the
 * copies had drifted apart (one accepted a missing value, the other threw).
 */
final class LiveStateText
{
    private static final Logger LOG = Logger.getLogger( LiveStateText.class );

    private LiveStateText()
    {
    }

    /**
     * {@code rawValue} shown with the printf-style {@code format} of its
     * control in the structure file (for example {@code %.1f°C}).
     *
     * <p>Without a format, or when the format does not suit the value, the
     * value is shown as it is: a state is never lost for a matter of
     * presentation. Numbers use a dot, whatever the language of the machine.
     */
    static String formatted( Object rawValue, String format )
    {
        if ( format == null || format.isEmpty() || rawValue == null )
        {
            return String.valueOf( rawValue );
        }
        try
        {
            return String.format( Locale.ROOT, format, rawValue );
        }
        catch ( RuntimeException e )
        {
            LOG.tracef( "format mismatch on %s with format=%s — fallback to raw",
                        rawValue.getClass().getSimpleName(), format );
            return String.valueOf( rawValue );
        }
    }

    /**
     * {@code raw} as a JSON string, quotes included: the quote, the
     * backslash and the control characters are escaped. A missing value
     * gives the JSON {@code null}.
     */
    static String jsonString( String raw )
    {
        if ( raw == null )
        {
            return "null";
        }
        StringBuilder sb = new StringBuilder( raw.length() + 8 );
        sb.append( '"' );
        for ( int i = 0; i < raw.length(); i++ )
        {
            char c = raw.charAt( i );
            switch ( c )
            {
                case '"' -> sb.append( "\\\"" );
                case '\\' -> sb.append( "\\\\" );
                case '\n' -> sb.append( "\\n" );
                case '\r' -> sb.append( "\\r" );
                case '\t' -> sb.append( "\\t" );
                default ->
                {
                    if ( c < 0x20 )
                    {
                        sb.append( String.format( "\\u%04x", ( int ) c ) );
                    }
                    else
                    {
                        sb.append( c );
                    }
                }
            }
        }
        sb.append( '"' );
        return sb.toString();
    }
}
