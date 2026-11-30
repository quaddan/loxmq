/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import com.quaddan.iot.loxmq.miniserver.message.MiniserverKeepAliveResponseEvent;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.inject.Vetoed;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a keepalive tick does besides sending:
 * <ol>
 *   <li>a <b>keepalive that cannot be written</b> (the transport is broken)
 *       hands the connection back to the orchestrator via
 *       {@link SessionOrchestrator#onConnectionDead(String)}, so that it
 *       tears the session down and schedules a reconnect;</li>
 *   <li>a <b>keepalive left unanswered</b> changes nothing: the keepalive
 *       only tells the Miniserver that this client is there. A Miniserver
 *       that went silent is found out by the transport, which watches the
 *       line ({@link JdkMiniserverWebSocketSilenceTest}) — up to version
 *       1.2.1 this scheduler counted the unanswered keepalives instead, and
 *       needed three to four minutes;</li>
 *   <li>nothing is sent outside an established session, and a tick that
 *       fails does not stop the following ones.</li>
 * </ol>
 *
 * <p>The orchestrator is a Mockito mock installed via {@link QuarkusMock}
 * (resolved through the scheduler's {@code Instance<SessionOrchestrator>}),
 * so the interaction can be verified without a full handshake. The profile
 * pins a 50 ms interval.
 */
@QuarkusTest
@TestProfile( KeepAliveTicksTest.FastTicksProfile.class )
@DisplayName( "KeepAliveScheduler — a send that fails ends the session, an unanswered keepalive does not" )
class KeepAliveTicksTest
{
    public static class FastTicksProfile implements QuarkusTestProfile
    {
        @Override
        public Map< String, String > getConfigOverrides()
        {
            // The setting of the former watchdog is still accepted (an
            // installation that sets it must keep starting): with the
            // smallest value it would have ended the session after one
            // unanswered keepalive, 50 ms.
            return Map.of(
                    "loxone.miniserver.connection.ws.keepalive-interval", "PT0.05S",
                    "loxone.miniserver.connection.ws.keepalive-max-missed", "1" );
        }
    }

    @Inject
    KeepAliveScheduler scheduler;

    /** The keepalive only runs on an established session. */
    @Inject
    SessionTracker tracker;

    private RecordingWebSocket  ws;
    private SessionOrchestrator orchestratorMock;

    @BeforeEach
    void install()
    {
        ws = new RecordingWebSocket();
        QuarkusMock.installMockForType( ws, JdkMiniserverWebSocket.class );
        orchestratorMock = Mockito.mock( SessionOrchestrator.class );
        QuarkusMock.installMockForType( orchestratorMock, SessionOrchestrator.class );
        scheduler.resetStateForTests();
        tracker.transition( SessionState.RUNNING );
    }

    @AfterEach
    void teardown()
    {
        scheduler.resetStateForTests();
        tracker.transition( SessionState.DISCONNECTED );
    }

    @Test
    @DisplayName( "keepalives left unanswered ⇒ the session is NOT ended: the keepalives go on, the connection is not handed back" )
    @Timeout( value = 10, unit = TimeUnit.SECONDS )
    void unansweredKeepalives_doNotEndTheSession() throws InterruptedException
    {
        scheduler.onMiniserverConnected( fakeConnectedEvent() );

        // Twenty keepalives and more, none answered (the fake transport
        // answers nothing): many times what the former watchdog allowed.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos( 8 );
        while ( ws.sent.size() < 20 && System.nanoTime() < deadline )
        {
            Thread.sleep( 20 );
        }

        assertThat( ws.sent ).as( "keepalives sent" ).hasSizeGreaterThanOrEqualTo( 20 ).allMatch( "keepalive"::equals );
        Mockito.verify( orchestratorMock, Mockito.never() ).onConnectionDead( Mockito.anyString() );
        assertThat( scheduler.isScheduled() ).as( "the keepalive goes on" ).isTrue();
    }

    @Test
    @DisplayName( "sendText throws ⇒ onConnectionDead(\"…send failed…\") + schedule cancelled" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void sendFailureTriggersReconnect()
    {
        ws.failWith = new RuntimeException( "ws closed mid-send" );
        scheduler.onMiniserverConnected( fakeConnectedEvent() );

        Mockito.verify( orchestratorMock, Mockito.timeout( 3_000 ) )
               .onConnectionDead( Mockito.contains( "send failed" ) );
        assertThat( scheduler.isScheduled() ).isFalse();
    }

    @Test
    @DisplayName( "an answer of a previous session, however old, does not end the new one" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void oldAnswerOfAPreviousSession_changesNothing()
    {
        // The state that once caused a reconnect loop, when the unanswered
        // keepalives were counted: an answer recorded long ago (previous
        // session), then a new session.
        scheduler.sendOne();
        scheduler.onKeepAliveResponse(
                new MiniserverKeepAliveResponseEvent( Instant.now().minusSeconds( 600 ) ) );
        scheduler.onMiniserverConnected( fakeConnectedEvent() );
        scheduler.cancel();  // stop the live schedule so only our manual tick runs

        int sentBefore = ws.sent.size();
        scheduler.sendOne();

        Mockito.verify( orchestratorMock, Mockito.never() ).onConnectionDead( Mockito.anyString() );
        assertThat( ws.sent.size() ).isGreaterThan( sentBefore );
    }

    @Test
    @DisplayName( "tick while the session is not RUNNING (reconnection handshake in progress) ⇒ nothing sent, schedule cancelled, connection not handed back" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void tickOutsideARunningSession_sendsNothing()
    {
        scheduler.onMiniserverConnected( fakeConnectedEvent() );
        assertThat( scheduler.isScheduled() ).isTrue();

        // The session was lost and the reconnection handshake is under way: a
        // "keepalive" sent now would land in the middle of it, and the
        // Miniserver's answer would be taken for the reply to a handshake step.
        tracker.transition( SessionState.AWAITING_TOKEN_REPLY );
        int sentBefore = ws.sent.size();

        scheduler.sendOne();

        assertThat( ws.sent ).hasSize( sentBefore );
        assertThat( scheduler.isScheduled() ).isFalse();
        Mockito.verify( orchestratorMock, Mockito.never() ).onConnectionDead( Mockito.anyString() );
    }

    @Test
    @DisplayName( "a tick that fails in an unforeseen way does not stop the keepalive: the following ticks still run" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void unforeseenFailureInATick_doesNotStopTheFollowingOnes()
    {
        // Not a RuntimeException: nothing in the tick expects it. The
        // executor would drop the periodic task for good, silently.
        ws.failOnceWith = new NoClassDefFoundError( "simulated: a class could not be loaded on this thread" );

        scheduler.onMiniserverConnected( fakeConnectedEvent() );

        // Proof that later ticks ran: keepalives went out after the one
        // whose send failed.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos( 4 );
        while ( ws.sent.size() < 4 && System.nanoTime() < deadline )
        {
            try
            {
                Thread.sleep( 20 );
            }
            catch ( InterruptedException e )
            {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertThat( ws.sent ).as( "the keepalive whose send failed, and the following ones" ).hasSizeGreaterThanOrEqualTo( 4 );
        assertThat( ws.failOnceWith ).as( "the failure did happen" ).isNull();
    }

    private static MiniserverConnectedEvent fakeConnectedEvent()
    {
        return new MiniserverConnectedEvent( Instant.now(), Optional.empty() );
    }

    /** Recording WS fake — captures sends, optionally throws. Extends
     *  {@link JdkMiniserverWebSocket} so {@code QuarkusMock} can install it
     *  for the production type. */
    @Vetoed
    public static final class RecordingWebSocket extends JdkMiniserverWebSocket
    {
        final    List< String >    sent     = new CopyOnWriteArrayList<>();
        volatile RuntimeException  failWith = null;
        /** Thrown by the next send only — an {@code Error}, which the tick does not expect. */
        volatile Error             failOnceWith = null;

        @Override public void connect( URI uri, Listener listener ) { /* no-op */ }

        @Override public void close( String reason ) { /* no-op */ }

        @Override public boolean isOpen() { return true; }

        @Override
        public void sendText( String text )
        {
            sent.add( text );
            Error once = failOnceWith;
            if ( once != null )
            {
                failOnceWith = null;
                throw once;
            }
            if ( failWith != null )
            { throw failWith; }
        }
    }
}
