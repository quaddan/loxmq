/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import com.quaddan.iot.loxmq.miniserver.message.BinaryStatesDecoder;
import com.quaddan.iot.loxmq.miniserver.message.MessageGate;
import com.quaddan.iot.loxmq.miniserver.session.KeepAliveScheduler;
import com.quaddan.iot.loxmq.miniserver.session.MiniserverConnectedEvent;
import com.quaddan.iot.loxmq.miniserver.session.SessionTracker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;

/**
 * Exposes the binding's runtime behaviour as Prometheus-scrapeable
 * Micrometer meters at {@code /q/metrics}.
 *
 * <h3>Meters registered</h3>
 * <table>
 *   <tr><th>Type</th><th>Name</th><th>Meaning</th></tr>
 *   <tr><td>Counter</td><td>{@code binding.mqtt.publishes}</td>
 *       <td>Total outbound MQTT publishes from the binding (any topic).
 *       Pushed by {@link HiveMqClient#publish}.</td></tr>
 *   <tr><td>Counter</td><td>{@code binding.mqtt.inbound.dropped{reason}}</td>
 *       <td>Inbound messages on {@code …/command} or {@code …/api} that
 *       the binding did not act on. {@code reason} ∈
 *       {@code retained|oversized|malformed|disabled} (pushed by
 *       {@code CommandSubscriber}) and
 *       {@code queue_full|not_running|send_failed} (pushed by
 *       {@code SessionOrchestrator}).</td></tr>
 *   <tr><td>Counter</td><td>{@code binding.mqtt.outbound.dropped{reason}}</td>
 *       <td>Messages the binding wanted to publish and could not:
 *       {@code not_connected} (the broker is away) or {@code failed}
 *       (the broker did not take it). Pushed by
 *       {@link HiveMqClient#publish}.</td></tr>
 *   <tr><td>Counter</td><td>{@code binding.miniserver.decoding.failures}</td>
 *       <td>Binary frames of the Miniserver that could not be decoded
 *       and were dropped. Read from
 *       {@link BinaryStatesDecoder#decodingFailures()} at scrape time.</td></tr>
 *   <tr><td>Gauge</td><td>{@code binding.session.state.ordinal}</td>
 *       <td>Numeric ordinal of {@code SessionTracker.state()}. Maps to
 *       {@code SessionState.values()} order — 0=DISCONNECTED, etc.
 *       Polled at scrape time.</td></tr>
 *   <tr><td>Gauge</td><td>{@code binding.broker.connected}</td>
 *       <td>1 if MQTT broker connected, 0 otherwise. Polled.</td></tr>
 *   <tr><td>Gauge</td><td>{@code binding.keepalive.scheduled}</td>
 *       <td>1 if the keepalive scheduler is armed, 0 otherwise.
 *       Polled.</td></tr>
 *   <tr><td>Timer</td><td>{@code binding.miniserver.handshake.duration}</td>
 *       <td>Duration of CONNECTING → RUNNING. Observed on every
 *       {@link MiniserverConnectedEvent}, read from
 *       {@link SessionTracker#lastHandshakeDuration()}.</td></tr>
 *   <tr><td>Timer</td><td>{@code binding.miniserver.keepalive.rtt}</td>
 *       <td>Round-trip time of the {@code keepalive} command. Pushed
 *       by {@link KeepAliveScheduler} after the response observer
 *       computes {@code arrived - sent}. Three percentiles published
 *       (50/95/99) so Grafana can show a useful latency profile.</td></tr>
 * </table>
 *
 * <h3>Why push (most) instead of observe</h3>
 * Counters and Timers are push-style: the producer (e.g. the publisher
 * code site) tells the meter to {@code increment()} / {@code record(d)}.
 * Gauges are pull-style: the {@code MeterRegistry} polls a supplier on
 * each Prometheus scrape — perfect for "current state" values
 * (session state, broker connected, keepalive armed) where the
 * authoritative source already holds the value (atomic refs in
 * {@code SessionTracker}, {@code MqttClient}, {@code KeepAliveScheduler}).
 *
 * <h3>Cardinality</h3>
 * No per-topic / per-UUID tags. A miniserver with 1200 controls would
 * blow up Prometheus storage if every state-publish carried its UUID
 * as a tag. The {@code reason} tag of the drop counters takes a
 * handful of fixed values — safe. Future per-topic-category counters can be added when the
 * dashboard / Grafana panels actually need them.
 *
 * <h3>{@link Startup} — eager initialization</h3>
 * The meters are registered in {@code @PostConstruct}, which means
 * the bean must be created at startup. Without {@code @Startup}
 * Quarkus would create it lazily on first injection — and the first
 * use is likely a publish on a non-Quarkus thread (HiveMQ worker),
 * which can race against the dev-mode classloader (same pattern as
 * {@code LoxApp3Cache}, {@code StatesPublisher}).
 */
@ApplicationScoped
@Startup
public class MqttMetrics
{
    private static final Logger LOG = Logger.getLogger( MqttMetrics.class );

    static final String M_PUBLISHES        = "binding.mqtt.publishes";
    static final String M_DROPPED          = "binding.mqtt.inbound.dropped";
    static final String M_OUTBOUND_DROPPED = "binding.mqtt.outbound.dropped";
    static final String M_DECODING_FAILED  = "binding.miniserver.decoding.failures";
    static final String M_HEADER_CHECKS    = "binding.miniserver.header.checks";
    static final String M_HEADER_MISMATCH  = "binding.miniserver.header.mismatches";
    static final String M_SESSION_STATE    = "binding.session.state.ordinal";
    static final String M_BROKER_CONNECTED = "binding.broker.connected";
    static final String M_KEEPALIVE_ARMED  = "binding.keepalive.scheduled";
    static final String M_HANDSHAKE_TIMER  = "binding.miniserver.handshake.duration";
    static final String M_RTT_TIMER        = "binding.miniserver.keepalive.rtt";

    public static final String REASON_RETAINED   = "retained";
    public static final String REASON_OVERSIZED  = "oversized";
    public static final String REASON_MALFORMED  = "malformed";
    public static final String REASON_QUEUE_FULL = "queue_full";
    public static final String REASON_DISABLED   = "disabled";
    /** The command was accepted but the session was not RUNNING when it had to be sent. */
    public static final String REASON_NOT_RUNNING = "not_running";
    /** The session was RUNNING but the command could not be handed to the connection. */
    public static final String REASON_SEND_FAILED = "send_failed";

    /** Outbound: nothing was sent, the broker is not connected. */
    public static final String OUTBOUND_NOT_CONNECTED = "not_connected";
    /** Outbound: the message was handed to the client and the broker did not take it. */
    public static final String OUTBOUND_FAILED        = "failed";

    @Inject
    MeterRegistry      registry;
    @Inject
    SessionTracker     sessionTracker;
    @Inject
    MqttClient         mqtt;
    @Inject
    KeepAliveScheduler keepAlive;
    @Inject
    BinaryStatesDecoder decoder;

    @Inject
    MessageGate gate;

    // Push-style meters held as fields for hot-path performance: the
    // builder lookup is O(meter name + tags hash) — fine on a scrape,
    // wasteful on every publish.
    private Counter publishCounter;
    private Counter dropRetainedCounter;
    private Counter dropOversizedCounter;
    private Counter dropMalformedCounter;
    private Counter dropQueueFullCounter;
    private Counter dropDisabledCounter;
    private Counter dropNotRunningCounter;
    private Counter dropSendFailedCounter;
    private Counter outboundNotConnectedCounter;
    private Counter outboundFailedCounter;
    private Timer   handshakeTimer;
    private Timer   keepaliveRttTimer;

    @PostConstruct
    void register()
    {
        publishCounter = Counter.builder( M_PUBLISHES )
                                .description( "Total outbound MQTT publishes from the binding (all topics)" )
                                .baseUnit( "messages" )
                                .register( registry );

        dropRetainedCounter  = dropCounter( REASON_RETAINED );
        dropOversizedCounter = dropCounter( REASON_OVERSIZED );
        dropMalformedCounter = dropCounter( REASON_MALFORMED );
        dropQueueFullCounter = dropCounter( REASON_QUEUE_FULL );
        dropDisabledCounter  = dropCounter( REASON_DISABLED );
        dropNotRunningCounter = dropCounter( REASON_NOT_RUNNING );
        dropSendFailedCounter = dropCounter( REASON_SEND_FAILED );

        outboundNotConnectedCounter = outboundDropCounter( OUTBOUND_NOT_CONNECTED );
        outboundFailedCounter       = outboundDropCounter( OUTBOUND_FAILED );

        // The decoder keeps the count itself: read it when the metrics are
        // scraped, so that the two can never disagree.
        FunctionCounter.builder( M_DECODING_FAILED, decoder, d -> ( double ) d.decodingFailures() )
                       .description( "Messages of the Miniserver that could not be read and were dropped" )
                       .register( registry );
        // The two together are the proof that the check runs: thousands of
        // checks and no mismatch on a healthy connection.
        FunctionCounter.builder( M_HEADER_CHECKS, gate, g -> ( double ) g.checked() )
                       .description( "Messages of the Miniserver (state tables, text messages) whose size was compared "
                                     + "with the length announced by their header" )
                       .register( registry );
        FunctionCounter.builder( M_HEADER_MISMATCH, gate, g -> ( double ) g.mismatches() )
                       .description( "Messages of the Miniserver that did not match their header: another size than "
                                     + "announced, a second message after the same header, or no header" )
                       .register( registry );

        handshakeTimer = Timer.builder( M_HANDSHAKE_TIMER )
                              .description( "Miniserver session handshake duration (CONNECTING → RUNNING)" )
                              .publishPercentiles( 0.5, 0.95, 0.99 )
                              .register( registry );

        keepaliveRttTimer = Timer.builder( M_RTT_TIMER )
                                 .description( "KeepAlive command round-trip time (link-quality indicator)" )
                                 .publishPercentiles( 0.5, 0.95, 0.99 )
                                 .register( registry );

        // Gauges via supplier — polled on each Prometheus scrape. Using
        // MeterRegistry.gauge() shortcut would mask binder failures; the
        // Gauge.builder().register() form gives us a typed reference if
        // we ever need to remove or replace at runtime.
        Gauge.builder( M_SESSION_STATE, sessionTracker, t -> ( double ) t.state().ordinal() )
             .description( "Session state ordinal (0=DISCONNECTED, …, RUNNING=7)" )
             .register( registry );

        Gauge.builder( M_BROKER_CONNECTED, mqtt, m -> m.isConnected() ? 1d : 0d )
             .description( "1 if MQTT broker connected, 0 otherwise" )
             .register( registry );

        Gauge.builder( M_KEEPALIVE_ARMED, keepAlive, ka -> ka.isScheduled() ? 1d : 0d )
             .description( "1 if the keepalive scheduler is armed, 0 otherwise" )
             .register( registry );

        LOG.infof( "MqttMetrics registered — counters=%s, timers=%s, gauges=%s",
                   "publishes/inbound-dropped/outbound-dropped/decoding-failures",
                   "handshake/keepalive-rtt",
                   "session-state/broker-connected/keepalive-armed" );
    }

    private Counter dropCounter( String reason )
    {
        return Counter.builder( M_DROPPED )
                      .description( "Inbound MQTT commands that were not passed on to the Miniserver, by reason" )
                      .tag( "reason", reason )
                      .baseUnit( "messages" )
                      .register( registry );
    }

    private Counter outboundDropCounter( String reason )
    {
        return Counter.builder( M_OUTBOUND_DROPPED )
                      .description( "Messages that could not be published on MQTT, by reason" )
                      .tag( "reason", reason )
                      .baseUnit( "messages" )
                      .register( registry );
    }

    // -------------------------------------------------------------------------
    //  Push-style entry points
    // -------------------------------------------------------------------------

    /** Called by {@link HiveMqClient#publish} on every outbound publish. */
    public void recordPublish()
    {
        publishCounter.increment();
    }

    /** Called by {@code CommandSubscriber} and {@code SessionOrchestrator}
     *  each time an inbound command is not passed on. Use the
     *  {@code REASON_*} constants — an unknown reason is logged and not
     *  counted. */
    public void recordDrop( String reason )
    {
        switch ( reason )
        {
            case REASON_RETAINED -> dropRetainedCounter.increment();
            case REASON_OVERSIZED -> dropOversizedCounter.increment();
            case REASON_MALFORMED -> dropMalformedCounter.increment();
            case REASON_QUEUE_FULL -> dropQueueFullCounter.increment();
            case REASON_DISABLED -> dropDisabledCounter.increment();
            case REASON_NOT_RUNNING -> dropNotRunningCounter.increment();
            case REASON_SEND_FAILED -> dropSendFailedCounter.increment();
            default -> LOG.warnf( "Unknown drop reason '%s' — counter NOT incremented. "
                                  + "Use one of: %s, %s, %s, %s, %s, %s, %s.",
                                  reason, REASON_RETAINED, REASON_OVERSIZED, REASON_MALFORMED, REASON_QUEUE_FULL,
                                  REASON_DISABLED, REASON_NOT_RUNNING, REASON_SEND_FAILED );
        }
    }

    /** Called by {@link HiveMqClient#publish} when a message is not
     *  published. Use the {@code OUTBOUND_*} constants — an unknown reason
     *  is logged and not counted. */
    public void recordOutboundDrop( String reason )
    {
        switch ( reason )
        {
            case OUTBOUND_NOT_CONNECTED -> outboundNotConnectedCounter.increment();
            case OUTBOUND_FAILED -> outboundFailedCounter.increment();
            default -> LOG.warnf( "Unknown outbound drop reason '%s' — counter NOT incremented. Use one of: %s, %s.",
                                  reason, OUTBOUND_NOT_CONNECTED, OUTBOUND_FAILED );
        }
    }

    /** Called by {@code KeepAliveScheduler#onKeepAliveResponse} once the
     *  RTT has been computed (negative clamping already applied). */
    public void recordRtt( Duration rtt )
    {
        keepaliveRttTimer.record( rtt );
    }

    /** Sync observer on {@code MiniserverConnectedEvent} — {@code SessionOrchestrator}
     *  fires this AFTER it transitions the tracker to RUNNING, so reading
     *  {@code sessionTracker.lastHandshakeDuration()} here always sees the
     *  fresh value. {@code @ObservesAsync} (default project convention)
     *  keeps the WS reader thread unblocked. */
    void onMiniserverConnected( @ObservesAsync MiniserverConnectedEvent event )
    {
        sessionTracker.lastHandshakeDuration().ifPresent( handshakeTimer::record );
    }
}
