/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.testresources;

import org.jboss.logmanager.ExtFormatter;
import org.jboss.logmanager.ExtLogRecord;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * What a logger writes while an action runs — for the tests that check a
 * log line (an audit entry, a message that must not hold a secret).
 */
public final class LogCapture
{
    /** Gives the message of a record with its arguments put in, and nothing else. */
    private static final ExtFormatter MESSAGE_ONLY = new ExtFormatter()
    {
        @Override
        public String format( ExtLogRecord record )
        {
            return formatMessage( record );
        }
    };

    /** How long {@link #awaitLinesOf} waits for the lines of another thread. */
    private static final Duration WAIT = Duration.ofSeconds( 5 );

    private LogCapture()
    {
    }

    /**
     * The messages the logger named {@code loggerName} writes while
     * {@code action} runs, at the levels the logger is set to.
     */
    public static List< String > linesOf( String loggerName, Runnable action )
    {
        return capture( loggerName, false, 0, action );
    }

    /**
     * Like {@link #linesOf(String, Runnable)}, for lines that another thread
     * writes: once {@code action} has returned, waits until {@code expected}
     * lines have arrived — at most {@link #WAIT} — before the capture ends.
     * A line that never comes shows as a shorter list, not as a blocked test.
     */
    public static List< String > awaitLinesOf( String loggerName, int expected, Runnable action )
    {
        return capture( loggerName, false, expected, action );
    }

    /**
     * Every message the logger named {@code loggerName} writes while
     * {@code action} runs — debug and trace included — each followed by the
     * exception logged along and its causes ({@code " | " + exception}).
     */
    public static List< String > everyLineOf( String loggerName, Runnable action )
    {
        return capture( loggerName, true, 0, action );
    }

    private static List< String > capture( String loggerName, boolean everything, int expected, Runnable action )
    {
        List< String > lines   = new CopyOnWriteArrayList<>();
        CountDownLatch arrived = new CountDownLatch( expected );
        Logger         logger = Logger.getLogger( loggerName );
        Level          before = logger.getLevel();
        Handler        handler = new Handler()
        {
            @Override
            public void publish( LogRecord record )
            {
                StringBuilder line = new StringBuilder( MESSAGE_ONLY.format( record ) );
                if ( everything )
                {
                    for ( Throwable t = record.getThrown(); t != null; t = t.getCause() )
                    {
                        line.append( " | " ).append( t );
                    }
                }
                lines.add( line.toString() );
                arrived.countDown();
            }

            @Override
            public void flush()
            {
            }

            @Override
            public void close()
            {
            }
        };
        handler.setLevel( Level.ALL );
        if ( everything )
        {
            logger.setLevel( Level.ALL );
        }
        logger.addHandler( handler );
        try
        {
            action.run();
            arrived.await( WAIT.toMillis(), TimeUnit.MILLISECONDS );
        }
        catch ( InterruptedException e )
        {
            Thread.currentThread().interrupt();
        }
        finally
        {
            logger.removeHandler( handler );
            if ( everything )
            {
                logger.setLevel( before );
            }
        }
        return lines;
    }
}
