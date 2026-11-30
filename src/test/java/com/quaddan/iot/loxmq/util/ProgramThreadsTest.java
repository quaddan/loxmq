/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.util;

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
 * Every thread the program creates must see the program's class loader —
 * so every one of them is created through {@link AppThreads#daemon(String)}.
 *
 * <p>A thread created any other way inherits the context class loader of
 * whoever happens to start it. Started from a WebSocket callback, in the
 * packaged jar, that is the JDK's loader: the first bean created on such a
 * thread fails with "Error injecting LoxoneConfig" — in the Java version
 * only, and only in the log. This test reads the sources so that the rule
 * cannot be forgotten in a new class.
 */
@DisplayName( "Threads of the program — all created through AppThreads" )
class ProgramThreadsTest
{
    private static final Path SOURCES = Path.of( System.getProperty( "basedir", "" ), "src", "main", "java" );

    /** A thread built by hand: only {@link AppThreads} may do it. */
    private static final Pattern RAW_THREAD = Pattern.compile( "\\bnew\\s+Thread\\s*\\(" );

    /** An executor: its thread factory must be {@code AppThreads.daemon(…)}. */
    private static final Pattern EXECUTOR = Pattern.compile(
            "\\bExecutors\\s*\\.\\s*new\\w+\\s*\\(|\\bnew\\s+(?:Scheduled)?ThreadPoolExecutor\\s*\\(" );

    /** Other ways to get a thread, whose class loader the program cannot set. */
    private static final Pattern UNCONTROLLED = Pattern.compile(
            "\\bnew\\s+ForkJoinPool\\s*\\(|\\bThread\\s*\\.\\s*(?:ofPlatform|ofVirtual|startVirtualThread)\\b"
            + "|\\bnew\\s+Timer\\s*\\(|\\b(?:supplyAsync|runAsync)\\s*\\(|\\.parallelStream\\s*\\(|\\.parallel\\s*\\(\\s*\\)" );

    @Test
    @DisplayName( "no class creates a thread or an executor without AppThreads" )
    void everyThreadComesFromAppThreads() throws IOException
    {
        List< Path > files;
        try ( Stream< Path > walk = Files.walk( SOURCES ) )
        {
            files = walk.filter( p -> p.toString().endsWith( ".java" ) ).toList();
        }
        // Guard against a silently empty scan (wrong working directory, moved folders).
        assertThat( files ).as( "source files found under %s", SOURCES ).hasSizeGreaterThanOrEqualTo( 100 );
        assertThat( files ).as( "AppThreads itself is part of the scan" )
                           .anyMatch( p -> p.endsWith( Path.of( "util", "AppThreads.java" ) ) );

        List< String > offenders = new ArrayList<>();
        for ( Path file : files )
        {
            boolean isAppThreads = file.endsWith( Path.of( "util", "AppThreads.java" ) );
            for ( String problem : problemsIn( Files.readString( file, StandardCharsets.UTF_8 ), isAppThreads ) )
            {
                offenders.add( SOURCES.relativize( file ) + ": " + problem );
            }
        }

        assertThat( offenders )
                .as( "threads created without AppThreads (they may not see the program's class loader)" )
                .isEmpty();
    }

    @Test
    @DisplayName( "the detector recognises a hand-made thread, an executor without AppThreads and an uncontrolled pool" )
    void detectorRecognisesTheForbiddenForms()
    {
        assertThat( problemsIn( "Thread t = new Thread( r, \"x\" );", false ) ).hasSize( 1 );
        assertThat( problemsIn( "Thread t = new Thread( r, \"x\" );", true ) ).as( "allowed in AppThreads" ).isEmpty();

        assertThat( problemsIn( "e = Executors.newSingleThreadExecutor();", false ) ).hasSize( 1 );
        assertThat( problemsIn( "e = Executors.newSingleThreadScheduledExecutor( r -> new Worker( r ) );", false ) ).hasSize( 1 );
        assertThat( problemsIn( "e = new ScheduledThreadPoolExecutor( 1 );", false ) ).hasSize( 1 );

        assertThat( problemsIn( "e = Executors.newSingleThreadExecutor( AppThreads.daemon( \"x\" ) );", false ) ).isEmpty();
        assertThat( problemsIn( """
                                e = new ThreadPoolExecutor(
                                        1, 1, 0L, TimeUnit.MILLISECONDS,
                                        new ArrayBlockingQueue<>( cap ),
                                        AppThreads.daemon( "x" ) );
                                """, false ) ).as( "a call over several lines" ).isEmpty();

        assertThat( problemsIn( "CompletableFuture.supplyAsync( () -> 1 );", false ) ).hasSize( 1 );
        assertThat( problemsIn( "Thread.ofVirtual().start( r );", false ) ).hasSize( 1 );
        assertThat( problemsIn( "list.parallelStream().forEach( x -> { } );", false ) ).hasSize( 1 );

        assertThat( problemsIn( "// new Thread( r ) would be wrong here\n/* Executors.newCachedThreadPool() */", false ) )
                .as( "comments are not code" ).isEmpty();
    }

    /** The forbidden forms found in one source text. */
    private static List< String > problemsIn( String source, boolean isAppThreads )
    {
        String         code     = withoutComments( source );
        List< String > problems = new ArrayList<>();

        if ( !isAppThreads )
        {
            Matcher raw = RAW_THREAD.matcher( code );
            while ( raw.find() )
            {
                problems.add( "line " + lineOf( code, raw.start() ) + ": new Thread(…) — use AppThreads.daemon(name)" );
            }
        }
        Matcher executor = EXECUTOR.matcher( code );
        while ( executor.find() )
        {
            String call = callText( code, executor.end() - 1 );
            if ( !call.contains( "AppThreads.daemon(" ) )
            {
                problems.add( "line " + lineOf( code, executor.start() )
                              + ": executor without AppThreads.daemon(name) as its thread factory" );
            }
        }
        Matcher uncontrolled = UNCONTROLLED.matcher( code );
        while ( uncontrolled.find() )
        {
            problems.add( "line " + lineOf( code, uncontrolled.start() ) + ": " + uncontrolled.group().strip()
                          + "…) — threads whose class loader the program does not set" );
        }
        return problems;
    }

    /** The text of a call, from its opening parenthesis at {@code open} to the matching one. */
    private static String callText( String code, int open )
    {
        int depth = 0;
        for ( int i = open; i < code.length(); i++ )
        {
            char c = code.charAt( i );
            if ( c == '(' )
            {
                depth++;
            }
            else if ( c == ')' && --depth == 0 )
            {
                return code.substring( open, i + 1 );
            }
        }
        return code.substring( open );
    }

    /** Comments replaced by blanks of the same length, so that positions and line numbers stay right. */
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
