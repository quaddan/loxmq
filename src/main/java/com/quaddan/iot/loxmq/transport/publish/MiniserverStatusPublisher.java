/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport.publish;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.config.LoxoneConfigHolder;
import com.quaddan.iot.loxmq.miniserver.session.SessionState;
import com.quaddan.iot.loxmq.miniserver.session.SessionStateChangedEvent;
import com.quaddan.iot.loxmq.miniserver.session.SessionTracker;
import com.quaddan.iot.loxmq.transport.MqttClient;
import com.quaddan.iot.loxmq.transport.MqttConnectedEvent;
import com.quaddan.iot.loxmq.util.logging.LogText;
import io.quarkus.runtime.Shutdown;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Tells the MQTT side whether the connection to the Miniserver is
 * established: one retained JSON message on the {@code miniserver_status}
 * topic.
 *
 * <pre>{@code
 * { "connected": true,  "since": "2026-11-30T13:39:24+01:00" }
 * { "connected": false, "since": "2026-11-30T11:40:13+01:00",
 *   "reason": "nothing received from the Miniserver for 10.2 s (close code 1006)" }
 * }</pre>
 * <ul>
 *   <li>{@code connected} — {@code true} while the session is established
 *       ({@code RUNNING}: states are received, commands are accepted);
 *       {@code false} in every other case;</li>
 *   <li>{@code since} — when it became so: the local time of the machine
 *       loxmq runs on, with its offset from UTC (ISO 8601 — the time an
 *       operator reads on the dashboard and in the logs, and a text every
 *       tool parses without having to know the time zone). It does not move
 *       when the message is published again;</li>
 *   <li>{@code reason} — only when not connected: why.</li>
 * </ul>
 *
 * <h3>When it is published</h3>
 * <ul>
 *   <li>at each real change of {@code connected}. The steps of a handshake
 *       and the attempts that fail during an outage change nothing for a
 *       consumer: nothing is published for them;</li>
 *   <li>at each connection to the broker, with the value of the moment — so
 *       a value left by a previous run, or lost by a broker that restarted,
 *       never stays;</li>
 *   <li>when loxmq stops, {@code false}, before the MQTT connection is
 *       closed.</li>
 * </ul>
 *
 * <h3>What it does not say</h3>
 * Whether loxmq itself is alive: a program that is killed publishes nothing,
 * and this retained message stays as it was. That is the job of the
 * {@code status} topic ({@code online} / {@code offline}, set to
 * {@code offline} by the broker itself when loxmq vanishes). A consumer
 * needs both: {@code status} = {@code online} <b>and</b> {@code connected} =
 * {@code true}. (An MQTT client has one last will only, and it is taken.)
 *
 * <h3>Order</h3>
 * The changes of the session arrive as asynchronous events, which may be
 * delivered out of order. Each carries the instant of its transition: a
 * change older than the one already known is ignored. A status is updated
 * and published under one lock, so that two publications can never cross.
 *
 * <h3>{@link Startup}</h3>
 * Same reason as {@link AppInfoPublisher}: the first use may come from a
 * thread that delivers an asynchronous event; the bean is created at boot,
 * on the main thread — and it must exist before the first change anyway.
 */
@Singleton
@Startup
public class MiniserverStatusPublisher
{
    private static final Logger LOG = Logger.getLogger( MiniserverStatusPublisher.class );

    /** Told before any session was established since loxmq started. */
    static final String NOT_YET     = "not connected since loxmq started";
    /** Told when the session was closed on purpose: a disconnect or a
     *  reconnect asked by the operator. */
    static final String ON_REQUEST  = "disconnected on request";
    /** Told when the session was lost and nothing says why. */
    static final String LOST        = "connection lost";
    /** The last message of a run. */
    static final String STOPPING    = "loxmq is stopping";

    /** How long the last message of a run may take to reach the broker. */
    private static final Duration LAST_WORD_WAIT = Duration.ofSeconds( 2 );

    @Inject
    LoxoneConfigHolder configHolder;
    @Inject
    MqttClient         mqtt;
    @Inject
    ObjectMapper       jsonMapper;
    @Inject
    SessionTracker     sessionTracker;

    /** What is true now. */
    record LinkStatus(boolean connected, Instant since, String reason)
    {
    }

    /** The time zone of the machine loxmq runs on, asked each time. */
    private static final Supplier< ZoneId > MACHINE_ZONE = ZoneId::systemDefault;

    /** The time zone {@code since} is written in (a test gives its own). */
    Supplier< ZoneId > zone = MACHINE_ZONE;

    /** Guarded by {@code this}, like every publication. */
    private LinkStatus status;
    /** Set when loxmq stops: nothing is published after the last message. */
    private boolean    stopped;

    private LoxoneConfig config() { return configHolder.get(); }

    @PostConstruct
    void init()
    {
        synchronized ( this )
        {
            status = sessionTracker.state() == SessionState.RUNNING
                     ? new LinkStatus( true, sessionTracker.connectedAt().orElseGet( Instant::now ), null )
                     : new LinkStatus( false, Instant.now(), NOT_YET );
        }
    }

    /** The current status — for the tests. */
    synchronized LinkStatus status()
    {
        return status;
    }

    /** Test-only: back to what the bean is at start-up (it is one object for
     *  the whole test run, and a stop is final). */
    void resetForTests()
    {
        synchronized ( this )
        {
            stopped = false;
            zone    = MACHINE_ZONE;
        }
        init();
    }

    /**
     * The session changed state. Only entering or leaving {@code RUNNING}
     * changes what a consumer is told.
     */
    public void onSessionStateChanged( @ObservesAsync SessionStateChangedEvent event )
    {
        boolean was = event.previous() == SessionState.RUNNING;
        boolean is  = event.current() == SessionState.RUNNING;
        if ( was == is )
        {
            return;     // a step of a handshake, an attempt that failed: nothing new for a consumer
        }
        LinkStatus changed = is
                             ? new LinkStatus( true, event.at(), null )
                             : new LinkStatus( false, event.at(), whyNotConnected( event ) );
        synchronized ( this )
        {
            if ( stopped || !changed.since().isAfter( status.since() ) )
            {
                return;     // the last word was said, or a change older than the one known arrives late
            }
            status = changed;
            publish( changed, is ? "connected" : "lost" );
        }
    }

    private static String whyNotConnected( SessionStateChangedEvent event )
    {
        if ( event.lastError() != null && !event.lastError().isBlank() )
        {
            return event.lastError();
        }
        return event.current() == SessionState.CLOSED ? ON_REQUEST : LOST;
    }

    /**
     * Connected to the broker — the first time, or again: the retained
     * message is written anew. What a previous run left there (a program
     * that was killed leaves {@code connected: true}) is replaced at once.
     */
    public void onMqttConnected( @Observes MqttConnectedEvent event )
    {
        synchronized ( this )
        {
            if ( !stopped )
            {
                publish( status, "broker connected" );
            }
        }
    }

    /**
     * loxmq stops: {@code false}, said before the MQTT connection is closed
     * — hence a priority that puts this ahead of the other stop hooks — and
     * waited for, so that the DISCONNECT does not overtake it.
     */
    @Shutdown( Interceptor.Priority.APPLICATION )
    void onStop()
    {
        synchronized ( this )
        {
            if ( stopped )
            {
                return;
            }
            stopped = true;
            status  = new LinkStatus( false, Instant.now(), STOPPING );
            if ( !mqtt.isConnected() )
            {
                return;
            }
            var spec = config().transport().topics().publish().miniserverStatus();
            try
            {
                boolean said = mqtt.publishAndWait( spec.topic(), spec.qos(), spec.retain(), body( status ), LAST_WORD_WAIT );
                LOG.infof( "Miniserver status published (loxmq stops) ⇨ Topic ⇨ %s ⏏ connected=false%s",
                           spec.topic(), said ? "" : " — not confirmed by the broker" );
            }
            catch ( JsonProcessingException | RuntimeException e )
            {
                LOG.warnf( "Miniserver status not published at stop: %s", LogText.reason( e ) );
            }
        }
    }

    /** Caller holds the monitor. */
    private void publish( LinkStatus what, String trigger )
    {
        if ( !mqtt.isConnected() )
        {
            LOG.debugf( "MQTT not connected (trigger=%s) — Miniserver status kept for the next connection to the broker", trigger );
            return;
        }
        var spec = config().transport().topics().publish().miniserverStatus();
        try
        {
            mqtt.publish( spec.topic(), spec.qos(), spec.retain(), body( what ) );
            LOG.infof( "Miniserver status published (trigger=%s) ⇨ Topic ⇨ %s ⏏ connected=%s%s",
                       trigger, spec.topic(), ( Boolean ) what.connected(),
                       what.reason() == null ? "" : " ⏏ " + LogText.oneLine( what.reason() ) );
        }
        catch ( JsonProcessingException e )
        {
            LOG.warnf( e, "Miniserver status serialisation failed (trigger=%s) — dropping", trigger );
        }
        catch ( RuntimeException e )
        {
            LOG.errorf( e, "Miniserver status publish failed unexpectedly (trigger=%s) on %s — dropping",
                        trigger, spec.topic() );
        }
    }

    /** The message: a plain map, so that nothing has to be registered for
     *  the native program. */
    private byte[] body( LinkStatus what ) throws JsonProcessingException
    {
        Map< String, Object > payload = new LinkedHashMap<>();
        payload.put( "connected", what.connected() );
        payload.put( "since", what.since().atZone( zone.get() ).truncatedTo( ChronoUnit.SECONDS )
                                  .format( DateTimeFormatter.ISO_OFFSET_DATE_TIME ) );
        if ( !what.connected() )
        {
            payload.put( "reason", what.reason() );
        }
        return jsonMapper.writeValueAsBytes( payload );
    }
}
