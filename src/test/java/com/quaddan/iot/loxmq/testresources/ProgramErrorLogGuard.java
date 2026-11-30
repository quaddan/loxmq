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
 * previous one; the guard follows the file it remembered through that rename,
 * so the lines a program wrote while stopping are checked too. Only the very
 * last stop of the run is not covered.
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

    /** Where the file ended, and which file it was, before the class started. */
    record Mark(Object fileKey, long size)
    {
    }

    @Override
    public void beforeAll( ExtensionContext context ) throws IOException
    {
        if ( !isIntegrationTest( context ) )
        {
            return;
        }
        Path file = logDirectory().resolve( FILE_NAME );
        if ( Files.isRegularFile( file ) )
        {
            BasicFileAttributes attributes = Files.readAttributes( file, BasicFileAttributes.class );
            context.getStore( NAMESPACE ).put( Mark.class, new Mark( attributes.fileKey(), attributes.size() ) );
        }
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

    /**
     * Everything written to the error log since {@code mark}: the rest of
     * the file that was current then (it may have been renamed since), then
     * the whole of a file started afterwards.
     */
    static String readAddedSince( Path directory, Mark mark ) throws IOException
    {
        StringBuilder added   = new StringBuilder();
        Path          current = directory.resolve( FILE_NAME );
        boolean       currentIsTheMarkedFile = false;
        if ( mark != null && Files.isDirectory( directory ) )
        {
            try ( DirectoryStream< Path > candidates = Files.newDirectoryStream( directory, FILE_NAME + "*" ) )
            {
                for ( Path candidate : candidates )
                {
                    if ( !Files.isRegularFile( candidate ) )
                    {
                        continue;
                    }
                    BasicFileAttributes attributes = Files.readAttributes( candidate, BasicFileAttributes.class );
                    if ( mark.fileKey() != null && mark.fileKey().equals( attributes.fileKey() ) )
                    {
                        added.append( readFrom( candidate, mark.size() ) );
                        currentIsTheMarkedFile = candidate.getFileName().toString().equals( FILE_NAME );
                    }
                }
            }
        }
        if ( !currentIsTheMarkedFile && Files.isRegularFile( current ) )
        {
            added.append( readFrom( current, 0 ) );
        }
        return added.toString();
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
