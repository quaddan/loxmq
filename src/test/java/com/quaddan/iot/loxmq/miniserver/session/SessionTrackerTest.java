/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link SessionTracker}. Pure JVM — the bean has no
 * CDI dependencies (only {@code @ApplicationScoped} for production
 * wiring), so we can {@code new SessionTracker()} directly.
 *
 * <p>Focus is on the handshake-duration tracking — the rest of the
 * state-machine invariants are exercised via
 * {@code SessionOrchestratorTest} and the various integration tests.
 */
@DisplayName( "SessionTracker — state transitions + handshake duration" )
class SessionTrackerTest
{
    @Test
    @DisplayName( "fresh tracker: state=DISCONNECTED, no handshake duration measured yet" )
    void freshTracker()
    {
        SessionTracker t = new SessionTracker();
        assertThat( t.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( t.lastHandshakeDuration() ).isEmpty();
        assertThat( t.connectedAt() ).isEmpty();
    }

    @Test
    @DisplayName( "CONNECTING → RUNNING: lastHandshakeDuration captured" )
    void handshakeDurationCaptured() throws InterruptedException
    {
        SessionTracker t = new SessionTracker();
        t.transition( SessionState.CONNECTING );
        // Sleep a tiny window to make the duration strictly > zero and
        // give us a meaningful assertion. 10 ms is enough on any CI box.
        Thread.sleep( 10 );
        t.transition( SessionState.RUNNING );

        assertThat( t.lastHandshakeDuration() ).isPresent();
        Duration d = t.lastHandshakeDuration().orElseThrow();
        assertThat( d ).isGreaterThanOrEqualTo( Duration.ofMillis( 5 ) );
        assertThat( d ).isLessThan( Duration.ofSeconds( 5 ) );  // hard sanity cap
    }

    @Test
    @DisplayName( "CONNECTING → FAILED: no handshake duration recorded (mid-handshake failure)" )
    void failedMidHandshake_NoDurationRecorded() throws InterruptedException
    {
        SessionTracker t = new SessionTracker();
        t.transition( SessionState.CONNECTING );
        Thread.sleep( 5 );
        t.fail( "timeout waiting for keyexchange" );

        // The start instant is discarded — the next attempt starts a fresh
        // measurement window. lastHandshakeDuration stays empty because no
        // successful CONNECTING → RUNNING has happened yet.
        assertThat( t.lastHandshakeDuration() ).isEmpty();
        assertThat( t.state() ).isEqualTo( SessionState.FAILED );
        assertThat( t.lastError() ).contains( "timeout waiting for keyexchange" );
    }

    @Test
    @DisplayName( "second handshake overwrites the first duration (most-recent wins)" )
    void secondHandshakeOverwrites() throws InterruptedException
    {
        SessionTracker t = new SessionTracker();

        // Warm-up. The very first transition of a JVM pays for the logger and
        // the classes it loads: tens of milliseconds that are no part of a
        // handshake, and that made the "quick" one below the longer of the
        // two the day this test happened to run first.
        t.transition( SessionState.CONNECTING );
        t.transition( SessionState.RUNNING );
        t.transition( SessionState.DISCONNECTED );

        // First handshake — quick.
        t.transition( SessionState.CONNECTING );
        Thread.sleep( 5 );
        t.transition( SessionState.RUNNING );
        Duration first = t.lastHandshakeDuration().orElseThrow();

        // Disconnect + second handshake — clearly longer.
        t.transition( SessionState.DISCONNECTED );
        t.transition( SessionState.CONNECTING );
        Thread.sleep( 120 );
        t.transition( SessionState.RUNNING );
        Duration second = t.lastHandshakeDuration().orElseThrow();

        // The second duration should be the one exposed now.
        assertThat( second ).isGreaterThan( first );
    }

    @Test
    @DisplayName( "RUNNING without a prior CONNECTING: handshake duration NOT set (defensive)" )
    void runningWithoutConnecting_NoDuration()
    {
        SessionTracker t = new SessionTracker();
        // Skip CONNECTING and jump straight to RUNNING — this would be a
        // bug in calling code, but the tracker must not emit a garbage
        // duration (Instant.now() - null = NPE; the guard returns empty).
        t.transition( SessionState.RUNNING );
        assertThat( t.lastHandshakeDuration() ).isEmpty();
        assertThat( t.state() ).isEqualTo( SessionState.RUNNING );
    }

    @Test
    @DisplayName( "CLOSED clears connectedAt + token but PRESERVES the last handshake duration" )
    void closedKeepsHandshakeDuration() throws InterruptedException
    {
        SessionTracker t = new SessionTracker();
        t.transition( SessionState.CONNECTING );
        Thread.sleep( 5 );
        t.transition( SessionState.RUNNING );
        assertThat( t.lastHandshakeDuration() ).isPresent();

        t.transition( SessionState.CLOSED );

        // connectedAt should reset, but the historical handshake duration
        // is intentionally preserved — the operator can still see
        // "last successful handshake took X ms" after a clean close.
        assertThat( t.connectedAt() ).isEmpty();
        assertThat( t.lastHandshakeDuration() ).isPresent();
    }

    @Test
    @DisplayName( "lost(reason): DISCONNECTED, with why — kept until the next attempt starts" )
    void lost_keepsTheReasonUntilTheNextAttempt()
    {
        SessionTracker t = new SessionTracker();
        t.transition( SessionState.CONNECTING );
        t.transition( SessionState.RUNNING );
        assertThat( t.lastError() ).isEmpty();

        t.lost( "nothing received from the Miniserver for 10.2 s (close code 1006)" );

        assertThat( t.state() ).isEqualTo( SessionState.DISCONNECTED );
        assertThat( t.lastError() ).hasValue( "nothing received from the Miniserver for 10.2 s (close code 1006)" );
        assertThat( t.connectedAt() ).as( "no longer connected" ).isEmpty();

        t.transition( SessionState.CONNECTING );
        assertThat( t.lastError() ).as( "a new attempt starts with a clean slate" ).isEmpty();
    }

    @Test
    @DisplayName( "two threads changing the state at the same time ⇒ the tracker never ends up with a mix of both transitions" )
    void concurrentTransitions_neverLeaveAMix() throws Exception
    {
        // One thread establishes the session, the other loses it, at the very
        // same moment — thousands of times. After each round the tracker must
        // be entirely in one state or the other: RUNNING with its "connected
        // at" and its token, or DISCONNECTED with neither. A "DISCONNECTED but
        // connected since…" would be the two transitions interleaved.
        Logger trackerLog    = Logger.getLogger( SessionTracker.class.getName() );
        Level  previousLevel = trackerLog.getLevel();
        trackerLog.setLevel( Level.WARNING );       // 2 lines per round otherwise
        try
        {
            SessionTracker              t       = new SessionTracker();
            MiniserverToken             token   = new MiniserverToken( "jwt", "key", 1L, 4, false );
            int                         rounds  = 20_000;
            CyclicBarrier               start   = new CyclicBarrier( 3 );
            CyclicBarrier               done    = new CyclicBarrier( 3 );
            AtomicReference< Throwable > failure = new AtomicReference<>();

            Thread up = new Thread( () -> repeat( rounds, start, done, failure, () ->
            {
                t.setToken( token );
                t.transition( SessionState.RUNNING );
            } ), "tracker-up" );
            Thread down = new Thread( () -> repeat( rounds, start, done, failure,
                                                    () -> t.transition( SessionState.DISCONNECTED ) ), "tracker-down" );
            up.setDaemon( true );
            down.setDaemon( true );
            up.start();
            down.start();

            for ( int round = 0; round < rounds; round++ )
            {
                start.await( 10, TimeUnit.SECONDS );
                done.await( 10, TimeUnit.SECONDS );

                SessionState state = t.state();
                if ( state == SessionState.DISCONNECTED )
                {
                    assertThat( t.connectedAt() ).as( "round %d: DISCONNECTED must not be 'connected since'", round ).isEmpty();
                }
                else
                {
                    assertThat( state ).isEqualTo( SessionState.RUNNING );
                    assertThat( t.connectedAt() ).as( "round %d: RUNNING must know since when", round ).isPresent();
                }
                // Back to a known starting point for the next round.
                t.transition( SessionState.DISCONNECTED );
            }
            up.join( 5_000 );
            down.join( 5_000 );
            assertThat( failure.get() ).isNull();
        }
        finally
        {
            trackerLog.setLevel( previousLevel );
        }
    }

    private static void repeat( int rounds, CyclicBarrier start, CyclicBarrier done,
                                AtomicReference< Throwable > failure, Runnable action )
    {
        try
        {
            for ( int i = 0; i < rounds; i++ )
            {
                start.await( 10, TimeUnit.SECONDS );
                action.run();
                done.await( 10, TimeUnit.SECONDS );
            }
        }
        catch ( Throwable e )
        {
            failure.compareAndSet( null, e );
        }
    }
}
