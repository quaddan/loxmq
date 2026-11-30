/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import com.quaddan.iot.loxmq.miniserver.message.BinaryStatesDecoder;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link MqttMetrics} — verifies meters are registered with
 * the right names + tags, and that the push entry points
 * ({@code recordPublish / recordDrop / recordRtt}) increment / record
 * on the right meter.
 *
 * <h3>Gauges aren't asserted here</h3>
 * The three gauges (session state, broker connected, keepalive armed)
 * are pull-style — their values are reflected via the real underlying
 * beans ({@code SessionTracker}, {@code MqttClient},
 * {@code KeepAliveScheduler}). Validating them in isolation requires
 * mocking those beans, which adds noise for little extra coverage —
 * the gauge registration itself is verified via the assertion that
 * the meters are present in the registry. Behaviour is exercised
 * via {@code SessionTrackerTest} + {@code KeepAliveSchedulerTest}.
 */
@QuarkusTest
@DisplayName( "MqttMetrics — counters + timers registration & push behaviour" )
class MqttMetricsTest
{
    @Inject
    MqttMetrics   metrics;
    @Inject
    MeterRegistry registry;
    @Inject
    BinaryStatesDecoder decoder;
    @Inject
    com.quaddan.iot.loxmq.miniserver.message.MessageGate gate;
    @Inject
    HiveMqClient  client;

    @Test
    @DisplayName( "All meters are registered at @PostConstruct with the expected names" )
    void allMetersRegistered()
    {
        assertThat( registry.find( MqttMetrics.M_PUBLISHES ).counter() ).isNotNull();
        // Three drop counters — one per reason. Each is registered with a
        // distinct `reason` tag so Prometheus can split them.
        assertThat( registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_RETAINED ).counter() ).isNotNull();
        assertThat( registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_OVERSIZED ).counter() ).isNotNull();
        assertThat( registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_MALFORMED ).counter() ).isNotNull();
        assertThat( registry.find( MqttMetrics.M_HANDSHAKE_TIMER ).timer() ).isNotNull();
        assertThat( registry.find( MqttMetrics.M_RTT_TIMER ).timer() ).isNotNull();
        // Gauges — assert presence; the supplier is exercised via the
        // pull path on a real Prometheus scrape.
        assertThat( registry.find( MqttMetrics.M_SESSION_STATE ).gauge() ).isNotNull();
        assertThat( registry.find( MqttMetrics.M_BROKER_CONNECTED ).gauge() ).isNotNull();
        assertThat( registry.find( MqttMetrics.M_KEEPALIVE_ARMED ).gauge() ).isNotNull();
    }

    @Test
    @DisplayName( "what is dropped is counted: every reason of an inbound command, a message not published, an undecodable frame" )
    void dropMetersRegistered()
    {
        for ( String reason : new String[]{ MqttMetrics.REASON_RETAINED, MqttMetrics.REASON_OVERSIZED, MqttMetrics.REASON_MALFORMED,
                                            MqttMetrics.REASON_QUEUE_FULL, MqttMetrics.REASON_DISABLED, MqttMetrics.REASON_NOT_RUNNING,
                                            MqttMetrics.REASON_SEND_FAILED } )
        {
            assertThat( registry.find( MqttMetrics.M_DROPPED ).tag( "reason", reason ).counter() ).as( reason ).isNotNull();
        }
        assertThat( registry.find( MqttMetrics.M_OUTBOUND_DROPPED ).tag( "reason", MqttMetrics.OUTBOUND_NOT_CONNECTED ).counter() ).isNotNull();
        assertThat( registry.find( MqttMetrics.M_OUTBOUND_DROPPED ).tag( "reason", MqttMetrics.OUTBOUND_FAILED ).counter() ).isNotNull();
        assertThat( registry.find( MqttMetrics.M_DECODING_FAILED ).functionCounter() ).isNotNull();
    }

    @Test
    @DisplayName( "a command dropped because the session is not RUNNING has its own reason" )
    void recordDrop_NotRunning()
    {
        Counter notRunning = registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_NOT_RUNNING ).counter();
        Counter queueFull  = registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_QUEUE_FULL ).counter();
        double  n0         = notRunning.count();
        double  q0         = queueFull.count();

        metrics.recordDrop( MqttMetrics.REASON_NOT_RUNNING );

        assertThat( notRunning.count() - n0 ).isEqualTo( 1d );
        assertThat( queueFull.count() - q0 ).isEqualTo( 0d );
    }

    @Test
    @DisplayName( "a command that could not be sent has its own reason too" )
    void recordDrop_SendFailed()
    {
        Counter sendFailed = registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_SEND_FAILED ).counter();
        Counter notRunning = registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_NOT_RUNNING ).counter();
        double  s0         = sendFailed.count();
        double  n0         = notRunning.count();

        metrics.recordDrop( MqttMetrics.REASON_SEND_FAILED );

        assertThat( sendFailed.count() - s0 ).isEqualTo( 1d );
        assertThat( notRunning.count() - n0 ).isEqualTo( 0d );
    }

    @Test
    @DisplayName( "recordOutboundDrop routes to the right reason; an unknown reason counts nothing" )
    void recordOutboundDrop_RoutesByReason()
    {
        Counter notConnected = registry.find( MqttMetrics.M_OUTBOUND_DROPPED ).tag( "reason", MqttMetrics.OUTBOUND_NOT_CONNECTED ).counter();
        Counter failed       = registry.find( MqttMetrics.M_OUTBOUND_DROPPED ).tag( "reason", MqttMetrics.OUTBOUND_FAILED ).counter();
        double  n0           = notConnected.count();
        double  f0           = failed.count();

        metrics.recordOutboundDrop( MqttMetrics.OUTBOUND_NOT_CONNECTED );
        metrics.recordOutboundDrop( MqttMetrics.OUTBOUND_NOT_CONNECTED );
        metrics.recordOutboundDrop( MqttMetrics.OUTBOUND_FAILED );
        metrics.recordOutboundDrop( "typo-in-reason" );

        assertThat( notConnected.count() - n0 ).isEqualTo( 2d );
        assertThat( failed.count() - f0 ).isEqualTo( 1d );
    }

    @Test
    @DisplayName( "a message published while the broker is away is counted as not published — and not as published" )
    void publishWhileTheBrokerIsAway_isCounted()
    {
        Counter notConnected = registry.find( MqttMetrics.M_OUTBOUND_DROPPED ).tag( "reason", MqttMetrics.OUTBOUND_NOT_CONNECTED ).counter();
        Counter published    = registry.find( MqttMetrics.M_PUBLISHES ).counter();
        double  n0           = notConnected.count();
        double  p0           = published.count();
        assertThat( client.isConnected() ).as( "no broker in this test" ).isFalse();

        client.publish( "loxmq/test/states/x", 0, false, new byte[]{ 1 } );

        assertThat( notConnected.count() - n0 ).isEqualTo( 1d );
        assertThat( published.count() - p0 ).isEqualTo( 0d );
    }

    @Test
    @DisplayName( "a last word that cannot be said — the broker is away — is counted too, and the caller is told" )
    void lastWordWhileTheBrokerIsAway_isCounted()
    {
        Counter notConnected = registry.find( MqttMetrics.M_OUTBOUND_DROPPED ).tag( "reason", MqttMetrics.OUTBOUND_NOT_CONNECTED ).counter();
        Counter published    = registry.find( MqttMetrics.M_PUBLISHES ).counter();
        double  n0           = notConnected.count();
        double  p0           = published.count();
        assertThat( client.isConnected() ).as( "no broker in this test" ).isFalse();

        boolean said = client.publishAndWait( "loxmq/test/miniserver_status", 2, true, new byte[]{ 1 },
                                              java.time.Duration.ofSeconds( 2 ) );

        assertThat( said ).isFalse();
        assertThat( notConnected.count() - n0 ).isEqualTo( 1d );
        assertThat( published.count() - p0 ).isEqualTo( 0d );
    }

    @Test
    @DisplayName( "the counter of undecodable frames is the decoder's own count" )
    void decodingFailures_FollowTheDecoder()
    {
        FunctionCounter failures = registry.find( MqttMetrics.M_DECODING_FAILED ).functionCounter();
        long            before   = decoder.decodingFailures();
        assertThat( failures.count() ).isEqualTo( ( double ) before );

        decoder.decode( null );     // not a frame: contained, counted, never thrown

        assertThat( decoder.decodingFailures() ).isEqualTo( before + 1 );
        assertThat( failures.count() ).isEqualTo( ( double ) ( before + 1 ) );
    }

    @Test
    @DisplayName( "the two counters of the header check are the gate's own counts" )
    void headerCheckCounters_FollowTheDecoder()
    {
        FunctionCounter checks     = registry.find( MqttMetrics.M_HEADER_CHECKS ).functionCounter();
        FunctionCounter mismatches = registry.find( MqttMetrics.M_HEADER_MISMATCH ).functionCounter();
        assertThat( checks ).isNotNull();
        assertThat( mismatches ).isNotNull();
        long checkedBefore    = gate.checked();
        long mismatchedBefore = gate.mismatches();

        // A header that announces 24 bytes, a table of 24 bytes; then the same header and 48 bytes.
        decoder.decode( frame( 0x03, 2, 0, 0, 24, 0, 0, 0 ) );
        decoder.decode( java.nio.ByteBuffer.allocate( 24 ) );
        decoder.decode( frame( 0x03, 2, 0, 0, 24, 0, 0, 0 ) );
        decoder.decode( java.nio.ByteBuffer.allocate( 48 ) );

        assertThat( gate.checked() ).isEqualTo( checkedBefore + 2 );
        assertThat( gate.mismatches() ).isEqualTo( mismatchedBefore + 1 );
        assertThat( checks.count() ).isEqualTo( ( double ) gate.checked() );
        assertThat( mismatches.count() ).isEqualTo( ( double ) gate.mismatches() );
    }

    private static java.nio.ByteBuffer frame( int... bytes )
    {
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate( bytes.length );
        for ( int b : bytes )
        {
            buffer.put( ( byte ) b );
        }
        buffer.flip();
        return buffer;
    }

    @Test
    @DisplayName( "recordPublish increments the publish counter" )
    void recordPublish_Increments()
    {
        Counter c      = registry.find( MqttMetrics.M_PUBLISHES ).counter();
        double  before = c.count();
        metrics.recordPublish();
        metrics.recordPublish();
        assertThat( c.count() - before ).isEqualTo( 2d );
    }

    @Test
    @DisplayName( "recordDrop routes to the right tagged counter per reason" )
    void recordDrop_RoutesByReason()
    {
        Counter retained  = registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_RETAINED ).counter();
        Counter oversized = registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_OVERSIZED ).counter();
        Counter malformed = registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_MALFORMED ).counter();

        double r0 = retained.count();
        double o0 = oversized.count();
        double m0 = malformed.count();

        metrics.recordDrop( MqttMetrics.REASON_RETAINED );
        metrics.recordDrop( MqttMetrics.REASON_RETAINED );
        metrics.recordDrop( MqttMetrics.REASON_OVERSIZED );
        metrics.recordDrop( MqttMetrics.REASON_MALFORMED );

        assertThat( retained.count() - r0 ).isEqualTo( 2d );
        assertThat( oversized.count() - o0 ).isEqualTo( 1d );
        assertThat( malformed.count() - m0 ).isEqualTo( 1d );
    }

    @Test
    @DisplayName( "recordDrop with unknown reason: no counter incremented, no exception" )
    void recordDrop_UnknownReason_NoOp()
    {
        Counter retained = registry.find( MqttMetrics.M_DROPPED ).tag( "reason", MqttMetrics.REASON_RETAINED ).counter();
        double  before   = retained.count();

        metrics.recordDrop( "typo-in-reason" );

        // No counter side-effect; just a WARN log.
        assertThat( retained.count() - before ).isEqualTo( 0d );
    }

    @Test
    @DisplayName( "recordRtt records the duration in the keepalive RTT timer" )
    void recordRtt_RecordsObservation()
    {
        Timer t           = registry.find( MqttMetrics.M_RTT_TIMER ).timer();
        long  countBefore = t.count();

        metrics.recordRtt( Duration.ofMillis( 42 ) );
        metrics.recordRtt( Duration.ofMillis( 84 ) );

        assertThat( t.count() - countBefore ).isEqualTo( 2L );
        // Sum is at least 126 ms; Micrometer may add bucket granularity on
        // top so we use a lower-bound check.
        assertThat( t.totalTime( java.util.concurrent.TimeUnit.MILLISECONDS ) ).isGreaterThanOrEqualTo( 126d );
    }
}
