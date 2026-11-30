/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport.publish;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.config.LoxoneConfigHolder;
import com.quaddan.iot.loxmq.miniserver.message.DayTimerStatesEvent;
import com.quaddan.iot.loxmq.miniserver.message.DecodedMessages;
import com.quaddan.iot.loxmq.miniserver.message.StateEventDispatcher;
import com.quaddan.iot.loxmq.miniserver.message.TextStatesEvent;
import com.quaddan.iot.loxmq.miniserver.message.ValueStatesEvent;
import com.quaddan.iot.loxmq.miniserver.message.WeatherStatesEvent;
import com.quaddan.iot.loxmq.miniserver.session.SessionState;
import com.quaddan.iot.loxmq.miniserver.session.SessionTracker;
import com.quaddan.iot.loxmq.transport.MqttClient;
import com.quaddan.iot.loxmq.transport.MqttConnectedEvent;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Bridge between the binary-states decoder and the MQTT
 * transport. Subscribes asynchronously to the four state event types
 * emitted by the decoder and publishes each on the topic configured under
 * {@code loxone.transport.topics.publish.*}.
 *
 * <h3>Dispatch pattern</h3>
 * For the two state types that <i>can</i> decompose into per-UUID
 * publishes (value-states and text-states), the mode is resolved <b>once</b>
 * at {@link #init} time into a {@link Consumer} per event type:
 *
 * <pre>
 *   onValueStates  → valueConsumer.accept(event)
 *                  → onValueStatesBatch | onValueStatesSingle
 *
 *   onTextStates   → textConsumer.accept(event)
 *                  → onTextStatesBatch | onTextStatesSingle
 * </pre>
 *
 * <p>The {@code @ObservesAsync} method stays trivial (connectivity gate +
 * delegate), and the mode branch is resolved once at startup rather than
 * per-event. Cheaper, and the variant methods stay flat — easy to grep,
 * easy to test in isolation.
 *
 * <p>DayTimer (identifier 4) and Weather (identifier 7) are <b>always</b>
 * published as a single JSON payload — these event-tables don't
 * decompose into per-UUID values meaningfully (one UUID for the whole
 * timer / station, with structured per-slot data). One observer method
 * each, no dispatch needed.
 *
 * <h3>SINGLE vs BATCH payload shapes</h3>
 * <ul>
 *   <li><b>{@code SINGLE} (default)</b> — one publish per state on
 *       {@code {topic}/{uuid}}. Raw payload:
 *       <ul>
 *         <li>type_2 (value): {@code String.valueOf(value)} as UTF-8</li>
 *         <li>type_3 (text): the text bytes as UTF-8</li>
 *       </ul>
 *       Downstream consumers subscribe directly to a UUID.</li>
 *   <li><b>{@code BATCH}</b> — one publish per event-table on
 *       {@code {topic}} with the full JSON envelope
 *       ({@code {header:…, values:[…]}}).</li>
 * </ul>
 *
 * <h3>QoS / retain</h3>
 * Per-event-type config under
 * {@code loxone.transport.topics.publish.{value,text,day-timer,weather}-states.*}.
 *
 * <h3>Last known states — published again when the broker comes back</h3>
 * The Miniserver sends a state only when it changes. A change that happens
 * while the broker is unreachable cannot be published, and without further
 * action the value kept by the broker would stay wrong until that state
 * changes again. So the publisher remembers the last value of every state
 * (whether or not it could be published) and, on every
 * {@link MqttConnectedEvent}, publishes them all again. It also restores the
 * retained values after a broker that lost its storage.
 *
 * <p>The republish runs on the {@link StateEventDispatcher} thread — the one
 * that also delivers the live state events — so a republished value can
 * never be sent after a newer live one.
 *
 * <p>It only happens while the Miniserver session is RUNNING. If the broker
 * comes back while the Miniserver is away, nothing is lost: the Miniserver
 * sends the current value of ALL its states right after each connection, and
 * those are published normally.
 *
 * <h3>Out-of-service</h3>
 * Handled in {@link OutOfServiceMqttReconnector} (publishes the
 * notification; the MQTT session itself is left untouched).
 *
 * <h3>Why {@code @Singleton} + {@link LoxoneConfigHolder} indirection</h3>
 * ArC has a code-generation bug we hit on 2026-05-19: any bean that
 * combines {@code @ObservesAsync} methods AND {@code @Inject}s a
 * {@code @ConfigMapping} interface fails on every event notification
 * with
 * <pre>
 *   IllegalArgumentException: A synthetic injection point was not declared
 *   for required type [InjectionPoint]
 *     at io.quarkus.arc.runtime.ConfigMappingCreator.create:21
 * </pre>
 * Two failed workarounds before landing on this one:
 * <ul>
 *   <li>Switching scope to {@code @Singleton} → same error.
 *   <li>Programmatic lookup via {@code ConfigProvider.getConfig()
 *       .unwrap(SmallRyeConfig.class).getConfigMapping(...)} →
 *       {@code ServiceConfigurationError: SmallRyeConfigFactory:
 *       QuarkusConfigFactory not a subtype} (Quarkus replaces the
 *       MicroProfile factory and the ServiceLoader fallback breaks).
 * </ul>
 *
 * <p>The fix that works: inject {@link LoxoneConfigHolder} (a plain
 * {@code @Singleton} with no async observers) and call
 * {@link LoxoneConfigHolder#get()}. The holder's own injection of
 * {@link LoxoneConfig} goes through ArC's normal-path code generation
 * where {@code InjectionPoint} is correctly synthesised. One extra
 * field lookup per config access — negligible.
 *
 * <p>{@code @Singleton} here (rather than {@code @ApplicationScoped})
 * because we don't need normal-scope proxy semantics — the publisher
 * is a leaf bean called only from CDI event dispatch.
 */
@Singleton
public class StatesPublisher
{
    private static final Logger LOG = Logger.getLogger( StatesPublisher.class );

    @Inject
    LoxoneConfigHolder configHolder;
    @Inject
    MqttClient         mqtt;
    @Inject
    ObjectMapper       jsonMapper;
    @Inject
    StateEventDispatcher dispatcher;
    @Inject
    SessionTracker       sessionTracker;

    /** Shorthand for the cached config — see class javadoc for the
     *  indirection rationale. */
    private LoxoneConfig config() { return configHolder.get(); }

    // Last known states (see class javadoc). Filled on every state event,
    // connected or not; read when the broker (re)connects.
    private final Map< String, DecodedMessages.ValueState >     lastValues    = new ConcurrentHashMap<>();
    private final Map< String, DecodedMessages.TextState >      lastTexts     = new ConcurrentHashMap<>();
    private final Map< String, DecodedMessages.DayTimerStates > lastDayTimers = new ConcurrentHashMap<>();
    private final Map< String, DecodedMessages.WeatherStates >  lastWeathers  = new ConcurrentHashMap<>();
    /** Header of the most recent value / text table — reused, with a fresh
     *  timestamp and count, to build the republished tables. */
    private volatile DecodedMessages.Header lastValueHeader;
    private volatile DecodedMessages.Header lastTextHeader;

    private Consumer< ValueStatesEvent > valueConsumer;
    private Consumer< TextStatesEvent >  textConsumer;

    @PostConstruct
    void init()
    {
        TransportMode mode = TransportMode.parse( config().transport().mode() );
        switch ( mode )
        {
            case BATCH ->
            {
                valueConsumer = this::onValueStatesBatch;
                textConsumer  = this::onTextStatesBatch;
            }
            case SINGLE ->
            {
                valueConsumer = this::onValueStatesSingle;
                textConsumer  = this::onTextStatesSingle;
            }
        }
        LOG.infof( "StatesPublisher initialised in %s mode", mode );
    }

    /** Local enum so the switch above gets exhaustive checking + a clean
     *  parse with a sensible default. SmallRye Config's {@code mode}
     *  property is a {@code String} (with the regex constraint
     *  {@code BATCH|SINGLE}); we lift it to a typed value here. */
    private enum TransportMode
    {
        BATCH,
        SINGLE;

        static TransportMode parse( String raw )
        {
            return "BATCH".equalsIgnoreCase( raw ) ? BATCH : SINGLE;
        }
    }

    // =====================================================================
    //  Identifier 2 — Value states (SINGLE / BATCH dispatch)
    // =====================================================================

    public void onValueStates( @ObservesAsync ValueStatesEvent event )
    {
        lastValueHeader = event.valueStates().header();
        for ( DecodedMessages.ValueState state : event.valueStates().values() )
        {
            if ( state.uuid() != null )
            {
                lastValues.put( state.uuid(), state );
            }
        }
        if ( !mqtt.isConnected() )
        {
            LOG.debug( "MQTT not connected — value-states event dropped" );
            return;
        }
        valueConsumer.accept( event );
    }

    public void onValueStatesBatch( ValueStatesEvent event )
    {
        var spec = config().transport().topics().publish().valueStates();
        publishJsonBatch( "value-states[2]", event.valueStates(),
                          spec.topic(), spec.qos(), spec.retain() );
    }

    public void onValueStatesSingle( ValueStatesEvent event )
    {
        var     spec   = config().transport().topics().publish().valueStates();
        String  prefix = spec.topic();
        int     qos    = spec.qos();
        boolean ret    = spec.retain();

        int weight = event.valueStates().header().weight();
        for ( int i = 0; i < weight; i++ )
        {
            DecodedMessages.ValueState state = event.valueStates().values().get( i );
            String                     topic = prefix + "/" + state.uuid();
            mqtt.publish( topic, qos, ret,
                          String.valueOf( state.value() ).getBytes( StandardCharsets.UTF_8 ) );
            // DEBUG — 🔢 wrapper marks this as a numeric (value-state) payload.
            LOG.debugf( "🚂#%d/%d ⇨ Published ⇨ 🔢%s🔢 ⏏ Topic ⇨ %s ⏏ QoS ⇨ %d ⏏ Retained ⇨ %s",
                        ( Integer ) ( i + 1 ), ( Integer ) weight,
                        state.value(), topic, ( Integer ) qos, ( Boolean ) ret );
        }
    }

    // =====================================================================
    //  Identifier 3 — Text states (SINGLE / BATCH dispatch)
    // =====================================================================

    public void onTextStates( @ObservesAsync TextStatesEvent event )
    {
        lastTextHeader = event.textStates().header();
        for ( DecodedMessages.TextState state : event.textStates().values() )
        {
            if ( state.uuid() != null )
            {
                lastTexts.put( state.uuid(), state );
            }
        }
        if ( !mqtt.isConnected() )
        {
            LOG.debug( "MQTT not connected — text-states event dropped" );
            return;
        }
        textConsumer.accept( event );
    }

    public void onTextStatesBatch( TextStatesEvent event )
    {
        var spec = config().transport().topics().publish().textStates();
        publishJsonBatch( "text-states[3]", event.textStates(),
                          spec.topic(), spec.qos(), spec.retain() );
    }

    public void onTextStatesSingle( TextStatesEvent event )
    {
        var     spec   = config().transport().topics().publish().textStates();
        String  prefix = spec.topic();
        int     qos    = spec.qos();
        boolean ret    = spec.retain();

        int weight = event.textStates().header().weight();
        for ( int i = 0; i < weight; i++ )
        {
            DecodedMessages.TextState state = event.textStates().values().get( i );
            String                    topic = prefix + "/" + state.uuid();
            mqtt.publish( topic, qos, ret,
                          state.value().getBytes( StandardCharsets.UTF_8 ) );
            // DEBUG — 🔡 wrapper marks this as a textual (text-state) payload.
            LOG.debugf( "🚂#%d/%d ⇨ Published ⇨ 🔡%s🔡 ⏏ Topic ⇨ %s ⏏ QoS ⇨ %d ⏏ Retained ⇨ %s",
                        ( Integer ) ( i + 1 ), ( Integer ) weight,
                        state.value(), topic, ( Integer ) qos, ( Boolean ) ret );
        }
    }

    // =====================================================================
    //  Identifier 4 — DayTimer states (single observer: always JSON batch)
    //  SINGLE mode maps to the same batch implementation — the payload
    //  doesn't decompose into per-UUID values (one timer = one UUID +
    //  structured slot list).
    // =====================================================================

    public void onDayTimerStates( @ObservesAsync DayTimerStatesEvent event )
    {
        if ( event.dayTimerStates().uuid() != null )
        {
            lastDayTimers.put( event.dayTimerStates().uuid(), event.dayTimerStates() );
        }
        if ( !mqtt.isConnected() )
        {
            LOG.debug( "MQTT not connected — daytimer-states event dropped" );
            return;
        }
        var spec = config().transport().topics().publish().dayTimerStates();
        publishJsonBatch( "day-timer-states[4]", event.dayTimerStates(),
                          spec.topic(), spec.qos(), spec.retain() );
    }

    // =====================================================================
    //  Identifier 7 — Weather states (single observer: always JSON batch)
    //  Same rationale as DayTimer — one weather station = one UUID,
    //  payload is structured and doesn't split per-UUID.
    // =====================================================================

    public void onWeatherStates( @ObservesAsync WeatherStatesEvent event )
    {
        if ( event.weatherStates().uuid() != null )
        {
            lastWeathers.put( event.weatherStates().uuid(), event.weatherStates() );
        }
        if ( !mqtt.isConnected() )
        {
            LOG.debug( "MQTT not connected — weather-states event dropped" );
            return;
        }
        var spec = config().transport().topics().publish().weatherStates();
        publishJsonBatch( "weather-states[7]", event.weatherStates(),
                          spec.topic(), spec.qos(), spec.retain() );
    }

    // =====================================================================
    //  Broker (re)connected — publish the last known states again
    // =====================================================================

    /**
     * Fired on every CONNACK (first connection and each reconnection). Only
     * queues the work: it runs on the ordered state thread, behind the state
     * events already waiting there (see class javadoc). Synchronous observer
     * on the MQTT client thread — must return immediately.
     */
    public void onMqttConnected( @Observes MqttConnectedEvent event )
    {
        dispatcher.execute( this::republishLastKnownStates );
    }

    /**
     * Publish the last known value of every state. No-op when nothing was
     * decoded yet (the first broker connection at start-up comes before the
     * Miniserver session) or when the broker is gone again. Package-private
     * for the tests.
     */
    void republishLastKnownStates()
    {
        if ( lastValues.isEmpty() && lastTexts.isEmpty() && lastDayTimers.isEmpty() && lastWeathers.isEmpty() )
        {
            return;
        }
        if ( sessionTracker.state() != SessionState.RUNNING )
        {
            LOG.debug( "Last known states not republished — the Miniserver session is not RUNNING; "
                       + "it sends all its states again when it reconnects" );
            return;
        }
        if ( !mqtt.isConnected() )
        {
            LOG.debug( "Last known states not republished — MQTT is not connected any more" );
            return;
        }

        long now = System.currentTimeMillis();

        // Value and text states go through the same SINGLE / BATCH path as
        // a live table, wrapped in a table that holds every known state.
        List< DecodedMessages.ValueState > values      = new ArrayList<>( lastValues.values() );
        DecodedMessages.Header             valueHeader = lastValueHeader;
        if ( !values.isEmpty() && valueHeader != null )
        {
            valueConsumer.accept( new ValueStatesEvent( new DecodedMessages.ValueStates(
                    new DecodedMessages.Header( valueHeader.version(), now, valueHeader.source(),
                                                valueHeader.type(), values.size() ),
                    values ) ) );
        }

        List< DecodedMessages.TextState > texts      = new ArrayList<>( lastTexts.values() );
        DecodedMessages.Header            textHeader = lastTextHeader;
        if ( !texts.isEmpty() && textHeader != null )
        {
            textConsumer.accept( new TextStatesEvent( new DecodedMessages.TextStates(
                    new DecodedMessages.Header( textHeader.version(), now, textHeader.source(),
                                                textHeader.type(), texts.size() ),
                    texts ) ) );
        }

        var dayTimerSpec = config().transport().topics().publish().dayTimerStates();
        for ( DecodedMessages.DayTimerStates dayTimer : lastDayTimers.values() )
        {
            publishJsonBatch( "day-timer-states[4]", dayTimer,
                              dayTimerSpec.topic(), dayTimerSpec.qos(), dayTimerSpec.retain() );
        }

        var weatherSpec = config().transport().topics().publish().weatherStates();
        for ( DecodedMessages.WeatherStates weather : lastWeathers.values() )
        {
            publishJsonBatch( "weather-states[7]", weather,
                              weatherSpec.topic(), weatherSpec.qos(), weatherSpec.retain() );
        }

        LOG.infof( "MQTT connected — last known states published again: %d value, %d text, %d daytimer, %d weather",
                   ( Integer ) values.size(), ( Integer ) texts.size(),
                   ( Integer ) lastDayTimers.size(), ( Integer ) lastWeathers.size() );
    }

    // =====================================================================
    //  Shared JSON-batch helper
    // =====================================================================

    private void publishJsonBatch( String label, Object payload,
                                   String topic, int qos, boolean retain )
    {
        try
        {
            byte[] body = jsonMapper.writeValueAsBytes( payload );
            mqtt.publish( topic, qos, retain, body );
            // DEBUG — BATCH publishes get the generic 🚂 line; the
            // outer JSON envelope already conveys the per-state values,
            // no per-type wrapper needed at this level.
            LOG.debugf( "🚂 %s BATCH published ⇨ Topic ⇨ %s ⏏ QoS ⇨ %d ⏏ Retained ⇨ %s ⏏ %d bytes",
                        label, topic, ( Integer ) qos, ( Boolean ) retain, ( Integer ) body.length );
        }
        catch ( JsonProcessingException e )
        {
            LOG.warnf( e, "%s serialisation failed — dropping event", label );
        }
    }
}
