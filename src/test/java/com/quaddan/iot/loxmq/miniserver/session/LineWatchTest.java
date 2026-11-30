/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.quaddan.iot.loxmq.miniserver.session.LineWatch.Verdict.LOST;
import static com.quaddan.iot.loxmq.miniserver.session.LineWatch.Verdict.NOTHING;
import static com.quaddan.iot.loxmq.miniserver.session.LineWatch.Verdict.PING;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rules of the watch on the line, without waiting: the watch is given
 * the instant of every arrival and of every tick.
 *
 * <p>The settings of every test: a Ping after 300 ms of silence, the line
 * lost after 1 000 ms, a tick every 75 ms.
 */
@DisplayName( "LineWatch — when a silent line is probed, when it is lost" )
class LineWatchTest
{
    private static final long MS         = 1_000_000L;
    private static final long PING_AFTER = 300 * MS;
    private static final long LOST_AFTER = 1_000 * MS;
    private static final long PERIOD     = 75 * MS;
    /** Any instant will do: only differences count. */
    private static final long START      = 987_654_321_000L;

    private static LineWatch watch()
    {
        return new LineWatch( PING_AFTER, LOST_AFTER, PERIOD, START );
    }

    /** One event of a run: at {@code atMs} after the start, {@code verdict}. */
    private record At(long atMs, LineWatch.Verdict verdict)
    {
    }

    /** Ticks every {@link #PERIOD} from the start to {@code untilMs},
     *  and keeps every verdict that is not NOTHING. */
    private static List< At > run( LineWatch watch, long untilMs )
    {
        List< At > events = new ArrayList<>();
        for ( long t = PERIOD; t <= untilMs * MS; t += PERIOD )
        {
            LineWatch.Verdict verdict = watch.tick( START + t );
            if ( verdict != NOTHING )
            {
                events.add( new At( t / MS, verdict ) );
            }
            if ( verdict == LOST )
            {
                break;
            }
        }
        return events;
    }

    @Test
    @DisplayName( "a line that stays silent: a Ping at 300 ms, 600 ms, 900 ms, then lost at the first tick past 1 000 ms" )
    void silentLine_isPingedThenLost()
    {
        assertThat( run( watch(), 5_000 ) )
                .containsExactly( new At( 300, PING ), new At( 600, PING ), new At( 900, PING ), new At( 1_050, LOST ) );
    }

    @Test
    @DisplayName( "data that keeps arriving: no Ping is sent, the line is never lost" )
    void dataArriving_noPingNoLoss()
    {
        LineWatch watch = watch();
        List< At > events = new ArrayList<>();
        for ( long t = 25; t <= 20_000; t += 25 )
        {
            if ( t % 200 == 0 )
            {
                watch.arrived( START + t * MS );            // a state every 200 ms
            }
            if ( t % 75 == 0 )
            {
                LineWatch.Verdict verdict = watch.tick( START + t * MS );
                if ( verdict != NOTHING )
                {
                    events.add( new At( t, verdict ) );
                }
            }
        }
        assertThat( events ).isEmpty();
    }

    @Test
    @DisplayName( "a quiet Miniserver that answers every Ping: probed again and again, never lost" )
    void everyPingAnswered_neverLost()
    {
        LineWatch watch = watch();
        int       pings = 0;
        for ( long t = PERIOD; t <= 60_000 * MS; t += PERIOD )
        {
            LineWatch.Verdict verdict = watch.tick( START + t );
            assertThat( verdict ).as( "at %d ms", t / MS ).isNotEqualTo( LOST );
            if ( verdict == PING )
            {
                pings++;
                watch.arrived( START + t + 2 * MS );        // the Pong, 2 ms later
            }
        }
        // one Ping per span of silence: every 375 ms here (300 ms, at the next tick)
        assertThat( pings ).isBetween( 150, 170 );
    }

    @Test
    @DisplayName( "one late answer is enough: a Pong after two Pings left unanswered ends the silence" )
    void oneAnswerEndsTheSilence()
    {
        LineWatch watch = watch();
        assertThat( run( watch, 900 ) ).containsExactly( new At( 300, PING ), new At( 600, PING ), new At( 900, PING ) );

        watch.arrived( START + 950 * MS );

        // 1 050 ms after the start is only 100 ms after that answer.
        assertThat( watch.tick( START + 975 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( START + 1_050 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.silence( START + 1_050 * MS ) ).isEqualTo( 100 * MS );
    }

    @Test
    @DisplayName( "a Ping is not repeated before its span is over" )
    void pingNotRepeatedTooSoon()
    {
        LineWatch watch = watch();
        assertThat( watch.tick( START + 225 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( START + 300 * MS ) ).isEqualTo( PING );
        assertThat( watch.tick( START + 375 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( START + 450 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( START + 525 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( START + 600 * MS ) ).isEqualTo( PING );
    }

    @Test
    @DisplayName( "exactly at the limits: 300 ms of silence is a Ping, 1 000 ms is a loss" )
    void theLimitsThemselvesCount()
    {
        LineWatch probe = new LineWatch( PING_AFTER, LOST_AFTER, 100 * MS, START );
        assertThat( probe.tick( START + 100 * MS ) ).isEqualTo( NOTHING );
        assertThat( probe.tick( START + 200 * MS ) ).isEqualTo( NOTHING );
        assertThat( probe.tick( START + 300 * MS ) ).as( "300 ms of silence" ).isEqualTo( PING );

        LineWatch loss = new LineWatch( PING_AFTER, LOST_AFTER, 100 * MS, START );
        for ( long t = 100; t <= 900; t += 100 )
        {
            assertThat( loss.tick( START + t * MS ) ).as( "at %d ms", t ).isNotEqualTo( LOST );
        }
        assertThat( loss.tick( START + 1_000 * MS ) ).as( "1 000 ms of silence" ).isEqualTo( LOST );
    }

    @Test
    @DisplayName( "the program itself was held up (a tick 5 s late): no loss on the spot — the count starts over, with its Pings" )
    void ownHoldUp_startsTheCountOver()
    {
        LineWatch watch = watch();
        assertThat( watch.tick( START + 75 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( START + 150 * MS ) ).isEqualTo( NOTHING );

        // The process was suspended: this tick comes 5 s after the previous
        // one. Nothing "arrived" meanwhile — nobody was there to see it.
        long back = START + 5_150 * MS;
        assertThat( watch.tick( back ) ).as( "first tick after the hold-up" ).isEqualTo( NOTHING );

        // From there: a whole new span. A Ping after 300 ms…
        assertThat( watch.tick( back + 75 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( back + 150 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( back + 225 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( back + 300 * MS ) ).isEqualTo( PING );
        // …and the loss only 1 000 ms after the hold-up ended.
        for ( long t = 375; t < 1_000; t += 75 )
        {
            assertThat( watch.tick( back + t * MS ) ).as( "%d ms after the hold-up", t ).isNotEqualTo( LOST );
        }
        assertThat( watch.tick( back + 1_050 * MS ) ).isEqualTo( LOST );
    }

    @Test
    @DisplayName( "while this end is not listening (a message is being handed over) the silence is not counted; it is, from the moment it listens again" )
    void notListening_isNotSilence()
    {
        LineWatch watch = watch();
        // Three seconds during which nothing can be received: no Ping, no loss.
        long t = PERIOD;
        for ( ; t <= 3_000 * MS; t += PERIOD )
        {
            assertThat( watch.tick( START + t, true ) ).as( "at %d ms, not listening", t / MS ).isEqualTo( NOTHING );
        }
        long listeningAgain = START + t - PERIOD;

        // Listening again, and the peer is really gone: a Ping after 300 ms,
        // the loss 1 000 ms after — counted from here, not from the start.
        assertThat( watch.tick( listeningAgain + 225 * MS ) ).isEqualTo( NOTHING );
        assertThat( watch.tick( listeningAgain + 300 * MS ) ).isEqualTo( PING );
        assertThat( watch.tick( listeningAgain + 375 * MS ) ).isEqualTo( NOTHING );
        for ( long after = 450; after < 1_000; after += 75 )
        {
            assertThat( watch.tick( listeningAgain + after * MS ) ).as( "%d ms after", after ).isNotEqualTo( LOST );
        }
        assertThat( watch.tick( listeningAgain + 1_050 * MS ) ).isEqualTo( LOST );
    }

    @Test
    @DisplayName( "an ordinary delay of a tick (200 ms late) is not a hold-up: the loss is declared" )
    void ordinaryDelay_isNotAHoldUp()
    {
        LineWatch watch = watch();
        for ( long t = 75; t <= 975; t += 75 )
        {
            assertThat( watch.tick( START + t * MS ) ).as( "at %d ms", t ).isNotEqualTo( LOST );
        }
        // planned at 1 050 ms, runs at 1 250 ms
        assertThat( watch.tick( START + 1_250 * MS ) ).isEqualTo( LOST );
    }

    @Test
    @DisplayName( "the tick period follows the Ping span: a quarter of it, between 10 ms and 1 s" )
    void periodForAPingSpan()
    {
        assertThat( LineWatch.periodFor( Duration.ofSeconds( 3 ).toNanos() ) ).isEqualTo( Duration.ofMillis( 750 ).toNanos() );
        assertThat( LineWatch.periodFor( Duration.ofSeconds( 40 ).toNanos() ) ).isEqualTo( Duration.ofSeconds( 1 ).toNanos() );
        assertThat( LineWatch.periodFor( Duration.ofMillis( 20 ).toNanos() ) ).isEqualTo( Duration.ofMillis( 10 ).toNanos() );
    }

    @Test
    @DisplayName( "with the settings of the program (3 s, 10 s): three Pings, lost between 10 s and 10.75 s" )
    void withTheDefaultsOfTheProgram()
    {
        long      pingAfter = Duration.ofSeconds( 3 ).toNanos();
        long      lostAfter = Duration.ofSeconds( 10 ).toNanos();
        long      period    = LineWatch.periodFor( pingAfter );
        LineWatch watch     = new LineWatch( pingAfter, lostAfter, period, START );

        int  pings  = 0;
        long lostAt = -1;
        for ( long t = period; t <= Duration.ofSeconds( 60 ).toNanos(); t += period )
        {
            LineWatch.Verdict verdict = watch.tick( START + t );
            if ( verdict == PING )
            {
                pings++;
            }
            if ( verdict == LOST )
            {
                lostAt = t;
                break;
            }
        }
        assertThat( pings ).isEqualTo( 3 );
        assertThat( Duration.ofNanos( lostAt ) ).isBetween( Duration.ofSeconds( 10 ), Duration.ofMillis( 10_750 ) );
    }
}
