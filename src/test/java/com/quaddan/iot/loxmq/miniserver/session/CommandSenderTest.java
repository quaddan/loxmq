/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverApiConnectorSetCommand;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverApiConnectorSetCommandEvent;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommand;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommandEvent;
import com.quaddan.iot.loxmq.miniserver.crypto.LoxoneCryptoService;
import com.quaddan.iot.loxmq.testresources.LogCapture;
import com.quaddan.iot.loxmq.transport.MqttMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Sending commands to the Miniserver — the class on its own, without a
 * session: the state, the encryption and the WebSocket are given by the test.
 * Pure POJO test. The same path through a real handshake is in
 * {@code SessionOrchestratorTest}.
 */
@DisplayName( "CommandSender — what happens to a command, and what is recorded of it" )
class CommandSenderTest
{
    private CommandSender sender;

    @BeforeEach
    void build()
    {
        sender           = new CommandSender();
        sender.config    = Mockito.mock( LoxoneConfig.class, Mockito.RETURNS_DEEP_STUBS );
        sender.tracker   = Mockito.mock( SessionTracker.class );
        sender.crypto    = Mockito.mock( LoxoneCryptoService.class );
        sender.webSocket = Mockito.mock( MiniserverWebSocket.class );
        sender.metrics   = Mockito.mock( MqttMetrics.class );

        when( sender.config.transport().security().inboundQueueCapacity() ).thenReturn( 1 );
        when( sender.config.miniserver().cmd().prefix().root() ).thenReturn( "jdev/sps/io/" );
        when( sender.tracker.state() ).thenReturn( SessionState.RUNNING );
        // "Encryption" that can be read back in the assertions.
        when( sender.crypto.encryptCommand( anyString() ) ).thenAnswer( call -> "enc(" + call.getArgument( 0 ) + ")" );

        sender.init();
    }

    @AfterEach
    void stop()
    {
        sender.stop();
    }

    private static MiniserverCommandEvent command( String uuid, String command )
    {
        return new MiniserverCommandEvent( new MiniserverCommand( uuid, command ) );
    }

    /** What reaches the {@code commands} audit log while {@code action} runs: the caller's own lines. */
    private static List< String > audit( Runnable action )
    {
        return LogCapture.linesOf( "commands", action );
    }

    /** The same when the worker writes the lines: waits for {@code expected} of them. */
    private static List< String > audit( int expected, Runnable action )
    {
        return LogCapture.awaitLinesOf( "commands", expected, action );
    }

    // ---------------------------------------------------------------- commands received on MQTT

    @Test
    @DisplayName( "a command received while RUNNING is built, encrypted and sent — and recorded as SENT" )
    void commandIsSent()
    {
        List< String > written = audit( 1, () ->
                sender.onMiniserverCommand( command( "1072755d-024f-4540-ffff112233445566/AI1", "on" ) ) );

        verify( sender.webSocket ).sendText( "enc(jdev/sps/io/1072755d-024f-4540-ffff112233445566/AI1/on)" );

        assertThat( written ).containsExactly( "command|SENT|1072755d-024f-4540-ffff112233445566/AI1/on" );
        verify( sender.metrics, never() ).recordDrop( anyString() );
    }

    @Test
    @DisplayName( "an API-connector command is sent as SET(block;input;value) on its virtual input" )
    void apiConnectorCommandIsSent()
    {
        List< String > written = audit( 1, () ->
                sender.onMiniserverApiSet( new MiniserverApiConnectorSetCommandEvent(
                        new MiniserverApiConnectorSetCommand( "VTI-LumiereBureau", "Lico", "Lc1", "Pulse" ) ) ) );

        verify( sender.webSocket ).sendText( "enc(jdev/sps/io/VTI-LumiereBureau/SET(Lico;Lc1;Pulse))" );

        assertThat( written ).containsExactly( "api-set|SENT|VTI-LumiereBureau/SET(Lico;Lc1;Pulse)" );
    }

    @Test
    @DisplayName( "a command that cannot be used (a part missing) is dropped before the queue: nothing sent, nothing recorded" )
    void unusableCommandIsDropped()
    {
        // A usable command last: one worker, in order — when its line is
        // there, the three before it have been dealt with.
        List< String > written = audit( 1, () ->
        {
            sender.onMiniserverCommand( new MiniserverCommandEvent( null ) );
            sender.onMiniserverCommand( command( "", "on" ) );
            sender.onMiniserverApiSet( new MiniserverApiConnectorSetCommandEvent( null ) );
            sender.onMiniserverCommand( command( "uuid-9", "on" ) );
        } );

        // The MQTT subscriber already refused the three and wrote their audit line (DROP-MALFORMED).
        assertThat( written ).containsExactly( "command|SENT|uuid-9/on" );
        verify( sender.webSocket ).sendText( "enc(jdev/sps/io/uuid-9/on)" );
    }

    @Test
    @DisplayName( "session not RUNNING when the command is about to be sent ⇒ DROP-NOT-RUNNING, counted, nothing sent" )
    void notRunningIsDroppedAndCounted()
    {
        when( sender.tracker.state() ).thenReturn( SessionState.DISCONNECTED );

        List< String > written = audit( 1, () -> sender.onMiniserverCommand( command( "uuid-1", "on" ) ) );

        assertThat( written ).containsExactly( "command|DROP-NOT-RUNNING|uuid-1/on" );
        verify( sender.metrics, timeout( 2_000 ) ).recordDrop( MqttMetrics.REASON_NOT_RUNNING );
        verify( sender.webSocket, never() ).sendText( anyString() );
    }

    @Test
    @DisplayName( "the connection does not take the command ⇒ SEND-FAILED, counted" )
    void sendFailureIsCounted()
    {
        doThrow( new IllegalStateException( "socket closed" ) ).when( sender.webSocket ).sendText( anyString() );

        List< String > written = audit( 1, () -> sender.onMiniserverCommand( command( "uuid-1", "on" ) ) );

        assertThat( written ).containsExactly( "command|SEND-FAILED|uuid-1/on" );
        verify( sender.metrics, timeout( 2_000 ) ).recordDrop( MqttMetrics.REASON_SEND_FAILED );
    }

    @Test
    @DisplayName( "a command that cannot be encrypted is not sent ⇒ SEND-FAILED" )
    void encryptionFailureIsCounted()
    {
        when( sender.crypto.encryptCommand( anyString() ) ).thenReturn( null );

        List< String > written = audit( 1, () -> sender.onMiniserverCommand( command( "uuid-1", "on" ) ) );

        assertThat( written ).containsExactly( "command|SEND-FAILED|uuid-1/on" );
        verify( sender.metrics, timeout( 2_000 ) ).recordDrop( MqttMetrics.REASON_SEND_FAILED );
        verify( sender.webSocket, never() ).sendText( anyString() );
    }

    // ---------------------------------------------------------------- the queue

    @Test
    @DisplayName( "more commands than the queue holds ⇒ the extra one is DROP-QUEUE-FULL, counted; the others are sent in order" )
    void queueFullIsDroppedAndCounted() throws InterruptedException
    {
        // Capacity 1 (see build): one command being sent, one waiting, the third has no room.
        CountDownLatch sending = new CountDownLatch( 1 );
        CountDownLatch release = new CountDownLatch( 1 );
        List< String > sent    = new ArrayList<>();
        Mockito.doAnswer( call ->
        {
            sending.countDown();
            release.await( 5, TimeUnit.SECONDS );
            synchronized ( sent )
            {
                sent.add( call.getArgument( 0 ) );
            }
            return null;
        } ).when( sender.webSocket ).sendText( anyString() );

        List< String > written = audit( 3, () ->
        {
            sender.onMiniserverCommand( command( "uuid-1", "on" ) );
            awaitQuietly( sending );                                   // the worker is busy with the first one
            sender.onMiniserverCommand( command( "uuid-2", "on" ) );   // waits in the queue
            sender.onMiniserverCommand( command( "uuid-3", "on" ) );   // no room
            release.countDown();
        } );

        assertThat( written ).containsExactlyInAnyOrder( "command|SENT|uuid-1/on", "command|SENT|uuid-2/on",
                                                         "command|DROP-QUEUE-FULL|uuid-3/on" );
        synchronized ( sent )
        {
            assertThat( sent ).containsExactly( "enc(jdev/sps/io/uuid-1/on)", "enc(jdev/sps/io/uuid-2/on)" );
        }
        verify( sender.metrics ).recordDrop( MqttMetrics.REASON_QUEUE_FULL );
        verify( sender.metrics, never() ).recordDrop( MqttMetrics.REASON_NOT_RUNNING );
    }

    @Test
    @DisplayName( "a command that arrives while loxmq is stopping is DROP-NOT-RUNNING — not a full queue" )
    void commandDuringShutdownIsNotAFullQueue()
    {
        sender.stop();

        List< String > program = new ArrayList<>();
        List< String > written = audit( () -> program.addAll( LogCapture.linesOf(
                CommandSender.class.getName(), () -> sender.onMiniserverCommand( command( "uuid-1", "on" ) ) ) ) );

        assertThat( written ).containsExactly( "command|DROP-NOT-RUNNING|uuid-1/on" );
        assertThat( program ).containsExactly( "Dropping command uuid-1/on — loxmq is shutting down" );
        verify( sender.metrics ).recordDrop( MqttMetrics.REASON_NOT_RUNNING );
        verify( sender.metrics, never() ).recordDrop( MqttMetrics.REASON_QUEUE_FULL );
        verify( sender.webSocket, never() ).sendText( anyString() );
    }

    // ---------------------------------------------------------------- commands of the REST API

    @Test
    @DisplayName( "REST: sent while RUNNING ⇒ SENT, recorded with the label \"rest\"" )
    void restCommandIsSent()
    {
        List< String > written = audit( () ->
                assertThat( sender.sendCommand( "uuid-1", "off" ) ).isEqualTo( CommandSender.SendResult.SENT ) );

        assertThat( written ).containsExactly( "rest|SENT|uuid-1/off" );
        verify( sender.webSocket ).sendText( "enc(jdev/sps/io/uuid-1/off)" );
    }

    @Test
    @DisplayName( "REST: session not RUNNING ⇒ NOT_RUNNING, nothing sent" )
    void restCommandNeedsARunningSession()
    {
        when( sender.tracker.state() ).thenReturn( SessionState.FAILED );

        List< String > written = audit( () ->
                assertThat( sender.sendCommand( "uuid-1", "off" ) ).isEqualTo( CommandSender.SendResult.NOT_RUNNING ) );

        assertThat( written ).containsExactly( "rest|DROP-NOT-RUNNING|uuid-1/off" );
        verify( sender.webSocket, never() ).sendText( anyString() );
    }

    @Test
    @DisplayName( "REST: the connection does not take the command ⇒ SEND_FAILED" )
    void restSendFailure()
    {
        doThrow( new IllegalStateException( "socket closed" ) ).when( sender.webSocket ).sendText( anyString() );

        List< String > written = audit( () ->
                assertThat( sender.sendCommand( "uuid-1", "off" ) ).isEqualTo( CommandSender.SendResult.SEND_FAILED ) );

        assertThat( written ).containsExactly( "rest|SEND-FAILED|uuid-1/off" );
    }

    @Test
    @DisplayName( "REST: a command that cannot be used is not sent (second check, after the one of the endpoint)" )
    void restUnusableCommand()
    {
        assertThat( sender.sendCommand( "uuid\u0001", "on" ) ).isEqualTo( CommandSender.SendResult.SEND_FAILED );
        assertThat( sender.sendCommand( "uuid-1", "o\u0000n" ) ).isEqualTo( CommandSender.SendResult.SEND_FAILED );

        verify( sender.webSocket, never() ).sendText( anyString() );
    }

    // ---------------------------------------------------------------- helpers

    private static void awaitQuietly( CountDownLatch latch )
    {
        try
        {
            latch.await( 5, TimeUnit.SECONDS );
        }
        catch ( InterruptedException e )
        {
            Thread.currentThread().interrupt();
        }
    }
}
