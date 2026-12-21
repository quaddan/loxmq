/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.testresources;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Fails an integration test class when the program under test wrote an
 * <b>unexpected</b> line to its {@code error.log} while the class ran.
 *
 * <h3>Why</h3>
 * An integration test checks what it asks for (an HTTP answer, an MQTT
 * message). A failure inside the program that the test does not look at — an
 * observer that throws, a bean that cannot be created, a request answered
 * with a 500 — goes to the log and the test stays green. This guard turns
 * such a line into a test failure.
 *
 * <h3>How</h3>
 * Registered for every test class through
 * {@code META-INF/services/org.junit.jupiter.api.extension.Extension} (Quarkus
 * switches JUnit's automatic detection on), it only acts on integration
 * tests — classes named {@code …IT}. It remembers where {@code error.log}
 * ends before the class starts and reads what was added once the class is
 * over. Being registered before the Quarkus extension, it looks at the file
 * before the program starts and after the tests of the class have run.
 *
 * <p>The program starts a new {@code error.log} at each start and renames the
 * previous one ({@code error.log.1}, {@code .2}…); the guard follows the files
 * it saw through those renames, so the lines a program wrote while stopping
 * are checked too. Only the very last stop of the run is not covered.
 *
 * <p>A file is recognised by its first bytes, not by
 * {@link BasicFileAttributes#fileKey()}: that key is always {@code null} on
 * Windows, where the guard then read the whole current file again (the lines
 * of the classes before) and missed what was added to a renamed one. The
 * first line of a log starts with its date and time to the millisecond, so
 * two files of two runs do not begin alike.
 *
 * <h3>Expected lines</h3>
 * The program logs a lost connection at ERROR level on purpose, and several
 * tests cut connections. Those lines are listed in {@link #EXPECTED}. A new
 * line that is legitimate belongs there, with its reason.
 */
public class ProgramErrorLogGuard implements BeforeAllCallback, AfterAllCallback
{
    private static final String FILE_NAME = "error.log";

    /** A record of {@code error.log} starts with {@code date time|thread|level|logger|message}. */
    private static final Pattern RECORD_START =
            Pattern.compile( "^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\|.*" );

    /**
     * What the program may log at ERROR level during an integration test,
     * as {@code logger|message} patterns.
     */
    static final List< Pattern > EXPECTED = List.of(
            // The session reports every closed or broken Miniserver connection;
            // tests end sessions and stop their fake Miniserver.
            Pattern.compile( ".*\\.SessionOrchestrator\\|WS closed: code=.*" ),
            Pattern.compile( ".*\\.SessionOrchestrator\\|WS transport error on RUNNING session: .*" ),
            // The MQTT client reports every lost broker connection; tests stop
            // and crash their broker.
            Pattern.compile( ".*\\.HiveMqClient\\|MQTT disconnected \\(.*" ) );

    private static final ExtensionContext.Namespace NAMESPACE =
            ExtensionContext.Namespace.create( ProgramErrorLogGuard.class );

    /** How much of a file is kept to recognise it later. */
    private static final int HEAD_BYTES = 256;

    /** The {@code error.log*} files there were before the class started. */
    record Mark(List< Seen > files)
    {
        Mark
        {
            files = List.copyOf( files );
        }
    }

    /** One file as it was then: its first bytes (at most {@link #HEAD_BYTES}) and its size. */
    record Seen(byte[] head, long size)
    {
        /** Whether {@code file} is this file, perhaps renamed and grown since. */
        boolean isTheSameAs( Path file ) throws IOException
        {
            return size > 0 && Files.size( file ) >= size && Arrays.equals( head, firstBytes( file, head.length ) );
        }
    }

    @Override
    public void beforeAll( ExtensionContext context ) throws IOException
    {
        if ( !isIntegrationTest( context ) )
        {
            return;
        }
        context.getStore( NAMESPACE ).put( Mark.class, markOf( logDirectory() ) );
    }

    @Override
    public void afterAll( ExtensionContext context ) throws IOException
    {
        if ( !isIntegrationTest( context ) )
        {
            return;
        }
        Mark           mark       = context.getStore( NAMESPACE ).remove( Mark.class, Mark.class );
        List< String > unexpected = unexpectedRecords( readAddedSince( logDirectory(), mark ) );
        if ( !unexpected.isEmpty() )
        {
            throw new AssertionError(
                    "The program wrote " + unexpected.size() + " unexpected line(s) to " + FILE_NAME + " while "
                    + context.getRequiredTestClass().getSimpleName() + " ran. A failure inside the program went "
                    + "unnoticed by the tests. (A line that is legitimate belongs in ProgramErrorLogGuard.EXPECTED.)\n"
                    + String.join( "\n", unexpected.subList( 0, Math.min( 10, unexpected.size() ) ) ) );
        }
    }

    private static boolean isIntegrationTest( ExtensionContext context )
    {
        return context.getTestClass().map( c -> c.getSimpleName().endsWith( "IT" ) ).orElse( false );
    }

    /** The program resolves its log directory the same way ({@code ${LOG_DIR:logs}}), from the same working directory. */
    private static Path logDirectory()
    {
        String configured = System.getenv( "LOG_DIR" );
        return Path.of( configured == null || configured.isBlank() ? "logs" : configured );
    }

    /** Notes the {@code error.log*} files of {@code directory}: how they begin and how long they are. */
    static Mark markOf( Path directory ) throws IOException
    {
        List< Seen > seen = new ArrayList<>();
        for ( Path file : logFiles( directory ) )
        {
            seen.add( new Seen( firstBytes( file, HEAD_BYTES ), Files.size( file ) ) );
        }
        return new Mark( seen );
    }

    /**
     * Everything written to the error log since {@code mark}, oldest file
     * first: the rest of each file seen then, whatever its name now, and the
     * whole of each file that was not there (or was empty). Without a mark,
     * the whole current file.
     */
    static String readAddedSince( Path directory, Mark mark ) throws IOException
    {
        StringBuilder added = new StringBuilder();
        if ( mark == null )
        {
            Path current = directory.resolve( FILE_NAME );
            return Files.isRegularFile( current ) ? readFrom( current, 0 ) : "";
        }
        for ( Path file : logFiles( directory ) )
        {
            long known = 0;
            for ( Seen seen : mark.files() )
            {
                if ( seen.size() > known && seen.isTheSameAs( file ) )
                {
                    known = seen.size();
                }
            }
            added.append( readFrom( file, known ) );
        }
        return added.toString();
    }

    /** {@code error.log} and its renamed predecessors, the oldest first ({@code error.log} last). */
    private static List< Path > logFiles( Path directory ) throws IOException
    {
        List< Path > files = new ArrayList<>();
        if ( !Files.isDirectory( directory ) )
        {
            return files;
        }
        try ( DirectoryStream< Path > candidates = Files.newDirectoryStream( directory, FILE_NAME + "*" ) )
        {
            for ( Path candidate : candidates )
            {
                if ( Files.isRegularFile( candidate ) && age( candidate ) >= 0 )
                {
                    files.add( candidate );
                }
            }
        }
        files.sort( Comparator.comparingInt( ProgramErrorLogGuard::age ).reversed() );
        return files;
    }

    /** 0 for {@code error.log}, N for {@code error.log.N}, -1 for any other name. */
    private static int age( Path file )
    {
        String name = file.getFileName().toString();
        if ( name.equals( FILE_NAME ) )
        {
            return 0;
        }
        String suffix = name.startsWith( FILE_NAME + "." ) ? name.substring( FILE_NAME.length() + 1 ) : "";
        return suffix.matches( "[1-9]\\d{0,8}" ) ? Integer.parseInt( suffix ) : -1;
    }

    private static byte[] firstBytes( Path file, int count ) throws IOException
    {
        try ( InputStream in = Files.newInputStream( file ) )
        {
            return in.readNBytes( count );
        }
    }

    private static String readFrom( Path file, long offset ) throws IOException
    {
        try ( InputStream in = Files.newInputStream( file ) )
        {
            in.skipNBytes( Math.min( offset, Files.size( file ) ) );
            return new String( in.readAllBytes(), StandardCharsets.UTF_8 );
        }
    }

    /**
     * Splits the text into records (a first line, then the lines of its stack
     * trace) and keeps those that match none of the {@link #EXPECTED}
     * patterns. A record is returned with the first lines of its stack trace.
     */
    static List< String > unexpectedRecords( String text )
    {
        List< String > unexpected = new ArrayList<>();
        StringBuilder  record     = null;
        int            extraLines = 0;
        boolean        keep       = false;
        for ( String line : text.split( "\n", -1 ) )
        {
            if ( RECORD_START.matcher( line ).matches() )
            {
                if ( keep )
                {
                    unexpected.add( record.toString() );
                }
                record     = new StringBuilder( line );
                extraLines = 0;
                keep       = !isExpected( line );
            }
            else if ( record != null && keep && !line.isBlank() && extraLines < 6 )
            {
                record.append( '\n' ).append( "    " ).append( line.strip() );
                extraLines++;
            }
        }
        if ( keep )
        {
            unexpected.add( record.toString() );
        }
        return unexpected;
    }

    private static boolean isExpected( String firstLine )
    {
        // date time|thread|level|logger|message
        String[] fields = firstLine.split( "\\|", 5 );
        if ( fields.length < 5 )
        {
            return false;
        }
        String loggerAndMessage = fields[ 3 ] + "|" + fields[ 4 ];
        return EXPECTED.stream().anyMatch( p -> p.matcher( loggerAndMessage ).matches() );
    }
}
