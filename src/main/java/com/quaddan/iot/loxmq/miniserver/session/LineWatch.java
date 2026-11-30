/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import java.time.Duration;

/**
 * Decides when a silent line is to be probed and when it is lost.
 *
 * <p>A connection whose other end vanishes — power cut, cable pulled, a
 * machine that froze — ends with no Close frame and no error: what is written
 * to it is still accepted, and nothing ever comes back. Only the silence
 * tells. This class is told each time something arrives and is asked at
 * regular intervals what to do:
 * <ul>
 *   <li>nothing received for {@code pingAfter}: send a Ping, and again every
 *       {@code pingAfter} for as long as the silence lasts — a peer that is
 *       alive answers at once, which ends the silence;</li>
 *   <li>nothing received for {@code lostAfter}: the line is lost.</li>
 * </ul>
 * While data flows, nothing is sent.
 *
 * <p>Only the silence of the peer counts — not the time during which this
 * end was not listening:
 * <ul>
 *   <li>a tick that runs much later than planned means the program itself
 *       was held up (process suspended, machine asleep);</li>
 *   <li>while a message is being handed to the session, nothing more can be
 *       received on the connection, whatever arrives.</li>
 * </ul>
 * In both cases what nobody looked at proves nothing: the count starts over
 * instead of a loss declared on the spot.
 *
 * <p>No clock and no thread of its own: every method is given the current
 * instant ({@code System.nanoTime()}), so the rules are tested without
 * waiting. {@link #arrived} may be called from any thread; {@link #tick}
 * from one thread only.
 */
final class LineWatch
{
    /** What a tick asks for. */
    enum Verdict
    {
        /** The line is alive, or not silent for long enough yet. */
        NOTHING,
        /** Silent for a while: ask the peer for a sign of life. */
        PING,
        /** Silent for too long: the connection is lost. */
        LOST
    }

    /** A tick is never asked for more often than this… */
    private static final long SHORTEST_PERIOD = Duration.ofMillis( 10 ).toNanos();
    /** …nor less often than this. */
    private static final long LONGEST_PERIOD  = Duration.ofSeconds( 1 ).toNanos();

    private final long pingAfter;
    private final long lostAfter;
    private final long period;
    private final long lateTolerance;

    /** When something last arrived. Written by the thread that receives. */
    private volatile long lastArrival;

    // ---- the thread that ticks, only ----
    /** The silence is counted from here at the earliest. */
    private long countedFrom;
    private long lastTick;
    private long lastPing;

    /**
     * @param pingAfter silence after which a Ping is asked for, in nanoseconds
     * @param lostAfter silence after which the line is lost, in nanoseconds
     * @param period    time planned between two ticks, in nanoseconds
     * @param now       the current instant
     */
    LineWatch( long pingAfter, long lostAfter, long period, long now )
    {
        this.pingAfter     = pingAfter;
        this.lostAfter     = lostAfter;
        this.period        = period;
        // How late a tick may be before it means "this end was held up".
        // With a peer that is there, the silence seen at a tick is at most
        // pingAfter + period (the Ping goes out, the Pong comes back at
        // once). A hold-up of this end adds its own length to it: it can
        // only be mistaken for a loss if it is longer than what is left
        // before the limit — lostAfter - pingAfter - period. Half of that is
        // the tolerance: a shorter delay cannot hurt, a longer one starts the
        // count over. Never under two periods, so that the ordinary
        // unevenness of a timer is not taken for a hold-up.
        this.lateTolerance = Math.max( 2 * period, ( lostAfter - pingAfter - period ) / 2 );
        startOver( now );
        this.lastArrival   = now;
        this.lastTick      = now;
    }

    /**
     * How often to tick for a given {@code pingAfter}: four times in that
     * span, so that a Ping never goes out much later than asked — between
     * 10 ms and one second.
     */
    static long periodFor( long pingAfter )
    {
        return Math.max( SHORTEST_PERIOD, Math.min( LONGEST_PERIOD, pingAfter / 4 ) );
    }

    /** Something arrived from the peer — data, a Pong, anything. */
    void arrived( long now )
    {
        lastArrival = now;
    }

    /** For how long nothing has arrived, in nanoseconds. */
    long silence( long now )
    {
        return now - Math.max( lastArrival, countedFrom );
    }

    /** Called every {@code period}, this end listening: what is to be done now. */
    Verdict tick( long now )
    {
        return tick( now, false );
    }

    /**
     * Called every {@code period}: what is to be done now.
     *
     * @param notListening this end is busy handing a message over and can
     *                     receive nothing at the moment
     */
    Verdict tick( long now, boolean notListening )
    {
        long late = ( now - lastTick ) - period;
        lastTick = now;
        if ( late > lateTolerance || notListening )
        {
            // This end was away, or is not listening. Data may be waiting to
            // be read: the peer gets a whole new span to show that it is there.
            startOver( now );
            return Verdict.NOTHING;
        }

        long silence = silence( now );
        if ( silence >= lostAfter )
        {
            return Verdict.LOST;
        }
        if ( silence >= pingAfter && now - lastPing >= pingAfter )
        {
            lastPing = now;
            return Verdict.PING;
        }
        return Verdict.NOTHING;
    }

    private void startOver( long now )
    {
        countedFrom = now;
        lastPing    = now - pingAfter;      // the first Ping may go as soon as the silence is long enough
    }
}
