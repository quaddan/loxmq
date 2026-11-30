/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.admin;

import com.quaddan.iot.loxmq.util.logging.LogText;
import org.jboss.logging.Logger;

import java.time.Instant;

/**
 * The audit log of the changes made to users and groups ({@code audit.log},
 * log category {@code "audit"}).
 *
 * <p>An audit entry holds names that come from the request or from the
 * Miniserver. Every text argument is written on one line
 * ({@link LogText#oneLine(String)}): a name with a line break in it cannot
 * add what would look like another entry.
 */
final class AuditLog
{
    private static final Logger AUDIT = Logger.getLogger( "audit" );

    private AuditLog()
    {
    }

    /** The time written at the start of an entry (UTC, ISO-8601). */
    static String now()
    {
        return Instant.now().toString();
    }

    static void info( String format, Object... args )
    {
        AUDIT.infof( format, oneLine( args ) );
    }

    static void warn( String format, Object... args )
    {
        AUDIT.warnf( format, oneLine( args ) );
    }

    private static Object[] oneLine( Object[] args )
    {
        Object[] safe = new Object[ args.length ];
        for ( int i = 0; i < args.length; i++ )
        {
            safe[ i ] = args[ i ] instanceof String text ? LogText.oneLine( text ) : args[ i ];
        }
        return safe;
    }
}
