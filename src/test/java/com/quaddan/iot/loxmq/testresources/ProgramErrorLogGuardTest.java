/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.testresources;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.ServiceLoader;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The guard that fails an integration test class on an unexpected line of
 * the program's {@code error.log} — checked here on its own, with files
 * written by the test. (Its effect on the real integration tests is proved
 * by removing a fix and watching them fail.)
 */
class ProgramErrorLogGuardTest
{
    private static final String WS_CLOSED =
            "2026-11-29 13:16:52.010|HttpClient-4-Worker-1|ERROR|com.quaddan.iot.loxmq.miniserver.session.SessionOrchestrator|"
            + "WS closed: code=1000 reason= lcc=STANDARD_OR_UNKNOWN policy=NORMAL";
    private static final String MQTT_LOST =
            "2026-11-29 13:16:53.120|com.hivemq.client.mqtt-1-1|ERROR|com.quaddan.iot.loxmq.transport.HiveMqClient|"
            + "MQTT disconnected (source=SERVER, reconnect=true): Server closed connection without DISCONNECT.";
    private static final String OBSERVER_FAILED =
            "2026-11-29 13:16:51.807|executor-thread-2|ERROR|io.quarkus.arc.impl.DefaultAsyncObserverExceptionHandler|"
            + "Failure occurred while notifying an async Observer [method=…AppInfoPublisher#onMiniserverConnected]";
    private static final String STACK =
            "java.lang.RuntimeException: Error injecting com.quaddan.iot.loxmq.config.LoxoneConfig\n"
            + "\tat com.quaddan.iot.loxmq.transport.HiveMqClient_Bean.create(Unknown Source)\n"
            + "Caused by: java.lang.ClassNotFoundException: jakarta.enterprise.inject.spi.InjectionPoint";

    @TempDir
    Path directory;

    // ---------------------------------------------------------------- what is unexpected

    @Test
    @DisplayName( "the lines the program logs for a lost connection are expected" )
    void lostConnectionsAreExpected()
    {
        assertThat( ProgramErrorLogGuard.unexpectedRecords( WS_CLOSED + "\n" + MQTT_LOST + "\n" ) ).isEmpty();
    }

    @Test
    @DisplayName( "any other line is reported, with the first lines of its stack trace" )
    void anythingElseIsReported()
    {
        List< String > unexpected = ProgramErrorLogGuard.unexpectedRecords(
                WS_CLOSED + "\n" + OBSERVER_FAILED + "\n" + STACK + "\n" + MQTT_LOST + "\n" );

        assertThat( unexpected ).hasSize( 1 );
        assertThat( unexpected.get( 0 ) )
                .startsWith( OBSERVER_FAILED )
                .contains( "Error injecting" )
                .contains( "ClassNotFoundException" )
                .doesNotContain( "MQTT disconnected" );
    }

    @Test
    @DisplayName( "an expected message under another logger is not expected" )
    void expectationIsBoundToTheLogger()
    {
        String sameWordsElsewhere = WS_CLOSED.replace( "miniserver.session.SessionOrchestrator", "some.other.Component" );

        assertThat( ProgramErrorLogGuard.unexpectedRecords( sameWordsElsewhere + "\n" ) ).hasSize( 1 );
    }

    @Test
    @DisplayName( "an empty log, or one that ends without a line break, is handled" )
    void edgesOfTheText()
    {
        assertThat( ProgramErrorLogGuard.unexpectedRecords( "" ) ).isEmpty();
        assertThat( ProgramErrorLogGuard.unexpectedRecords( OBSERVER_FAILED ) ).hasSize( 1 );
    }

    // ---------------------------------------------------------------- what was added

    @Test
    @DisplayName( "same file: only what was appended after the mark is read" )
    void appendedToTheSameFile() throws IOException
    {
        Path log = write( "error.log", WS_CLOSED + "\n" );
        ProgramErrorLogGuard.Mark mark = ProgramErrorLogGuard.markOf( directory );

        append( log, OBSERVER_FAILED + "\n" );

        assertThat( ProgramErrorLogGuard.readAddedSince( directory, mark ) ).isEqualTo( OBSERVER_FAILED + "\n" );
    }

    @Test
    @DisplayName( "file renamed at the next start: the rest of the old file AND the new file are read" )
    void renamedAtTheNextStart() throws IOException
    {
        Path log = write( "error.log", WS_CLOSED + "\n" );
        ProgramErrorLogGuard.Mark mark = ProgramErrorLogGuard.markOf( directory );

        // The program logs while it stops, then the next one starts: the file
        // is renamed and a new one begins.
        append( log, OBSERVER_FAILED + "\n" );
        Files.move( log, directory.resolve( "error.log.1" ) );
        write( "error.log", MQTT_LOST + "\n" );

        String added = ProgramErrorLogGuard.readAddedSince( directory, mark );

        assertThat( added ).contains( OBSERVER_FAILED ).contains( MQTT_LOST ).doesNotContain( WS_CLOSED );
        assertThat( added.indexOf( OBSERVER_FAILED ) ).as( "the oldest file first" ).isLessThan( added.indexOf( MQTT_LOST ) );
    }

    @Test
    @DisplayName( "files renamed by earlier starts are not read again when they move one place further" )
    void earlierFilesAreNotReadAgain() throws IOException
    {
        write( "error.log.1", OBSERVER_FAILED + "\n" );
        Path log = write( "error.log", WS_CLOSED + "\n" );
        ProgramErrorLogGuard.Mark mark = ProgramErrorLogGuard.markOf( directory );

        Files.move( directory.resolve( "error.log.1" ), directory.resolve( "error.log.2" ) );
        Files.move( log, directory.resolve( "error.log.1" ) );
        write( "error.log", MQTT_LOST + "\n" );

        assertThat( ProgramErrorLogGuard.readAddedSince( directory, mark ) ).isEqualTo( MQTT_LOST + "\n" );
    }

    @Test
    @DisplayName( "a file still empty before the class, renamed afterwards: all it received is read" )
    void emptyFileRenamedAfterwards() throws IOException
    {
        write( "error.log.1", WS_CLOSED + "\n" );
        Path log = write( "error.log", "" );
        ProgramErrorLogGuard.Mark mark = ProgramErrorLogGuard.markOf( directory );

        append( log, OBSERVER_FAILED + "\n" );
        Files.move( directory.resolve( "error.log.1" ), directory.resolve( "error.log.2" ) );
        Files.move( log, directory.resolve( "error.log.1" ) );
        write( "error.log", MQTT_LOST + "\n" );

        assertThat( ProgramErrorLogGuard.readAddedSince( directory, mark ) )
                .isEqualTo( OBSERVER_FAILED + "\n" + MQTT_LOST + "\n" );
    }

    @Test
    @DisplayName( "no file before the class started: the whole file is read; no file at all: nothing" )
    void noMark() throws IOException
    {
        assertThat( ProgramErrorLogGuard.readAddedSince( directory, null ) ).isEmpty();

        write( "error.log", OBSERVER_FAILED + "\n" );

        assertThat( ProgramErrorLogGuard.readAddedSince( directory, null ) ).isEqualTo( OBSERVER_FAILED + "\n" );
    }

    // ---------------------------------------------------------------- registration

    @Test
    @DisplayName( "the guard is registered for automatic detection — nobody has to remember it on a new test class" )
    void isRegistered()
    {
        // Class<?> given explicitly: javac accepts the inferred wildcard type,
        // the Eclipse compiler (VS Code) refuses contains( … ) on it.
        assertThat( ServiceLoader.load( org.junit.jupiter.api.extension.Extension.class ).stream()
                                 .<Class<?>>map( ServiceLoader.Provider::type ) )
                .contains( ProgramErrorLogGuard.class );
    }

    // ---------------------------------------------------------------- helpers

    private Path write( String name, String text ) throws IOException
    {
        return Files.writeString( directory.resolve( name ), text, StandardCharsets.UTF_8 );
    }

    private static void append( Path file, String text ) throws IOException
    {
        Files.writeString( file, text, StandardCharsets.UTF_8, StandardOpenOption.APPEND );
    }
}
