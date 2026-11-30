/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.message;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * Stateful decoder for the Loxone binary protocol. Consumes the alternating
 * "header / payload" frame pairs emitted by the Miniserver WebSocket and
 * fires typed CDI events for each decoded event-table.
 *
 * <h3>Two-frame protocol</h3>
 * Every state-update broadcast arrives as two consecutive WS binary frames:
 * <ol>
 *   <li>An 8-byte {@link MessageHeader} starting with {@code 0x03} — describes
 *       the identifier and payload length of the upcoming event-table.</li>
 *   <li>The payload itself — {@code N} bytes where {@code N} is the header's
 *       {@code nextMessageLength}. Layout depends on the identifier
 *       (see {@code processXxxStates}).</li>
 * </ol>
 * The header in hand is kept by the {@link MessageGate}; the next call to
 * {@link #decode(ByteBuffer, long)} that doesn't look like a header is
 * interpreted as the payload for that header. This matches the Loxone wire
 * protocol exactly — we don't multiplex multiple in-flight types because the
 * Miniserver never interleaves.
 *
 * <h3>A payload is held against its header</h3>
 * Before a payload is decoded the {@link MessageGate} holds it against the
 * header that announced it — one payload per header, the size received equal
 * to the announced length. A payload that fails is counted and logged there;
 * with {@code loxone.miniserver.header-check=enforce} (the default) it is not
 * decoded and counts as a decoding failure here. See {@link MessageGate} for
 * the rules and for what was measured on a real Miniserver.
 *
 * <h3>Filtering</h3>
 * Payloads whose identifier isn't in
 * {@code loxone.miniserver.states-to-decode} are silently dropped. This is
 * how the operator opts out of Weather (identifier 7) without subscribing.
 *
 * <h3>Error handling</h3>
 * Malformed frames (size not a multiple of 24 for value-states, truncated
 * UUIDs, an entry count that does not fit in the frame, etc.) fire a
 * {@link DecodingFailureEvent} and abort the current payload. The session
 * itself stays up — the next frame pair has a fresh chance. This holds for
 * ANY failure: {@link #decode(ByteBuffer, long)} never throws, whatever the
 * frame contains. An undecodable frame must not tear the session down — the
 * Miniserver would send the same frame again after the reconnect, and the
 * binding would loop.
 *
 * <h3>Several events per table</h3>
 * Spec "Communicating with the Miniserver" §Event-Tables: "One actual
 * message can contain multiple events". This applies to all four table
 * types, so the DayTimer and Weather processors loop over the payload just
 * like the Value and Text ones, and fire one event per entry.
 *
 * <h3>Threading and ordering</h3>
 * The decoder is called from the WebSocket reader thread (one per session).
 * It keeps no state of its own between two frames — the header in hand is in
 * the {@link MessageGate}. The state
 * events are fired with {@code fireAsync} so the WS reader thread doesn't
 * block on subscribers, and through the {@link StateEventDispatcher} so they
 * are delivered on ONE thread in the order they were decoded — two updates
 * of the same state can never be published inverted.
 */
@ApplicationScoped
public class BinaryStatesDecoder
{
    private static final Logger LOG     = Logger.getLogger( BinaryStatesDecoder.class );
    private static final String VERSION = "1.0";

    private final HashMap< Integer, BiConsumer< ByteBuffer, Long > > availableMessageTypesFunction = HashMap.newHashMap( 4 );

    /**
     * Identifiers the operator opted into via
     * {@code loxone.miniserver.states-to-decode}, hoisted once from config into
     * an immutable {@link Set} in {@link #init()}. Lives on the hot path: a
     * payload frame arrives for every state broadcast, so we trade the per-frame
     * config-proxy resolution + linear {@code List<Integer>} scan for an O(1)
     * {@code Set} lookup. Quarkus {@code @ConfigMapping} is runtime-immutable
     * (a dev-mode config change restarts the app and re-runs {@code @PostConstruct}),
     * so this snapshot can never drift from config. The identifiers (2/3/4/7)
     * fall inside the {@link Integer} valueOf cache, so the {@code contains(int)}
     * autoboxing at the call site allocates nothing. Defaults to an empty set so
     * a frame arriving before {@link #init()} is simply dropped, never NPEs. */
    private Set< Integer > statesToDecode = Set.of();

    /** Number of binary frames that could not be decoded since start-up —
     *  read by the tests and available for the dashboard / metrics. */
    private final AtomicLong decodingFailures = new AtomicLong();

    @Inject
    LoxoneConfig                              config;
    @Inject
    MessageGate                               gate;
    @Inject
    StateEventDispatcher                      dispatcher;
    @Inject
    Event< ValueStatesEvent >                 valueStatesEvent;
    @Inject
    Event< TextStatesEvent >                  textStatesEvent;
    @Inject
    Event< DayTimerStatesEvent >              dayTimerStatesEvent;
    @Inject
    Event< WeatherStatesEvent >               weatherStatesEvent;
    @Inject
    Event< DecodingFailureEvent >             decodingFailureEvent;
    @Inject
    Event< MiniserverOutOfServiceEvent >      outOfServiceEvent;
    @Inject
    Event< MiniserverKeepAliveResponseEvent > keepAliveResponseEvent;

    @PostConstruct
    public void init()
    {
        availableMessageTypesFunction.put( MessageType.EVENT_TABLE_OF_VALUE_STATES.getValue(), this::processValueStates );
        availableMessageTypesFunction.put( MessageType.EVENT_TABLE_OF_TEXT_STATES.getValue(), this::processTextStates );
        availableMessageTypesFunction.put( MessageType.EVENT_TABLE_OF_DAYTIMER_STATES.getValue(), this::processDayTimerStates );
        availableMessageTypesFunction.put( MessageType.EVENT_TABLE_OF_WEATHER_STATES.getValue(), this::processWeatherStates );

        // Snapshot the decode whitelist once — see the statesToDecode field doc
        // for why caching the immutable @ConfigMapping value here is correct.
        statesToDecode = Set.copyOf( config.miniserver().statesToDecode() );
    }

    /**
     * Decode one WebSocket binary frame. Convenience overload that uses the
     * current wall-clock as the timestamp.
     */
    public void decode( ByteBuffer message )
    {
        decode( message, System.currentTimeMillis() );
    }

    /**
     * Decode one WebSocket binary frame.
     *
     * @param message   the raw frame bytes. The decoder forces little-endian
     *                  byte order, so the caller can pass either default
     *                  big-endian or little-endian buffers — what matters is
     *                  that {@code position()} is at the start and
     *                  {@code limit()} at the end of the frame.
     * @param timestamp wall-clock ms attached to the {@link DecodedMessages.Header}.
     *                  Exposed for testability — production code calls the
     *                  no-arg overload.
     */
    public void decode( ByteBuffer message, long timestamp )
    {
        try
        {
            doDecode( message, timestamp );
        }
        catch ( RuntimeException e )
        {
            // Contract (see class javadoc § Error handling): whatever the
            // frame contains, decoding never throws. Anything the processors
            // did not turn into a DecodingFailureEvent themselves — a buffer
            // underflow, a bad position, a failing synchronous observer —
            // ends here: the frame is dropped, the session stays up.
            LOG.warnf( e, "Binary frame could not be decoded (size=%d) — dropped",
                       ( Integer ) ( message == null ? 0 : message.limit() ) );
            reportFailure( "Undecodable binary frame: " + e, e );
        }
    }

    /** Number of frames dropped because they could not be decoded. */
    public long decodingFailures()
    {
        return decodingFailures.get();
    }

    /**
     * A message was dropped before it reached the decoder — by the transport,
     * while it was being received (it grew past the length its header
     * announced, or past the ceiling of the connection). It counts as a
     * message that could not be read.
     */
    public void messageDropped( String reason )
    {
        reportFailure( reason, null );
    }

    /** Count a decoding failure and tell the (synchronous) observers. Never
     *  throws — a failing observer must not undo the containment above. */
    private void reportFailure( String reason, Exception cause )
    {
        decodingFailures.incrementAndGet();
        try
        {
            decodingFailureEvent.fire( new DecodingFailureEvent( reason, cause ) );
        }
        catch ( RuntimeException observerFailure )
        {
            LOG.debugf( observerFailure, "A DecodingFailureEvent observer threw — ignored" );
        }
    }

    private void doDecode( ByteBuffer message, long timestamp )
    {
        message.order( ByteOrder.LITTLE_ENDIAN );

        if ( LOG.isTraceEnabled() )
        {
            LOG.tracef( "🔒 Received binary frame to decode ⏏ size=%d ⏏ buffer=%s", ( Integer ) message.capacity(), message );
        }

        // Distinguish header (8 bytes starting with 0x03) from payload by
        // peeking — never call get() blindly so we don't poison the position
        // when we end up routing to a payload processor.
        if ( ( MessageHeader.getMessageHeaderLength() == message.limit() )
             && ( message.get( 0 ) == ( byte ) MessageHeader.getDefaultBinType() ) )
        {
            MessageHeader header = new MessageHeader( message );
            gate.header( header );
            LOG.tracef( "🔒 ⇨ %s", header );

            if ( header.isKeepaliveResponse() )
            {
                LOG.trace( "🔓 ⇨ KEEP ALIVE RESPONSE message received." );
                // Fire async so the WS reader thread isn't blocked by the
                // observer (KeepAliveScheduler computes RTT + records on
                // an executor thread). Sync would also work — the observer
                // is fast — but async is the project convention for
                // post-decode events (see ValueStatesEvent etc.).
                keepAliveResponseEvent.fireAsync(
                        new MiniserverKeepAliveResponseEvent(
                                java.time.Instant.ofEpochMilli( timestamp ) ) );
            }
            if ( header.isOutOfServiceMessage() )
            {
                // Miniserver about to reboot — the connection will be closed
                // right after. The event is fired TWICE on purpose, because
                // CDI keeps the two kinds of observers apart: fire() reaches
                // only @Observes methods, fireAsync() only @ObservesAsync ones.
                //   - fire(): SessionOrchestrator arms its out-of-service
                //     reconnect cadence. It must be done BEFORE the close of
                //     this same connection is handled, hence synchronous.
                //   - fireAsync(): the MQTT publisher notifies downstream
                //     consumers without holding the WS reader thread.
                // The session itself is torn down by the WS close handler.
                LOG.info( "🔓 ⇨ OUT OF SERVICE message received." );
                MiniserverOutOfServiceEvent outOfService = new MiniserverOutOfServiceEvent( timestamp );
                outOfServiceEvent.fire( outOfService );
                outOfServiceEvent.fireAsync( outOfService );
            }
            return;
        }

        // Held against the header that announced it BEFORE anything is
        // decoded: one payload per header, the size received equal to the
        // announced length. The gate counts and logs what does not match.
        MessageHeader       header  = gate.current();
        MessageGate.Verdict verdict = gate.binary( message.limit() );
        if ( header == null )
        {
            // No header at all (start of a session): there is no type to
            // decode it with, whatever the setting.
            reportFailure( "Payload frame received without a preceding header (size=" + message.limit() + ")", null );
            return;
        }
        if ( verdict.refused() )
        {
            reportFailure( "Payload does not match its header (" + header.getNextMessageType() + "): "
                           + verdict.problem(), null );
            return;
        }

        int identifier = header.getNextMessageType().getValue();
        if ( !statesToDecode.contains( identifier ) )
        {
            LOG.tracef( "Payload for identifier %d (%s) filtered out by states-to-decode",
                        ( Integer ) identifier, header.getNextMessageType() );
            return;
        }

        BiConsumer< ByteBuffer, Long > processor = availableMessageTypesFunction.get( identifier );
        if ( processor == null )
        {
            LOG.warnf( "No processor for identifier %d (%s) — frame dropped",
                       ( Integer ) identifier, header.getNextMessageType() );
            return;
        }
        processor.accept( message, timestamp );
    }

    /**
     * One line that says what a binary frame is — the content of a header,
     * or the size of anything else. For traces only: nothing is decoded.
     */
    public static String describeFrame( byte[] frame )
    {
        if ( frame == null )
        {
            return "no frame";
        }
        if ( frame.length == MessageHeader.getMessageHeaderLength() && frame[ 0 ] == ( byte ) MessageHeader.getDefaultBinType() )
        {
            return new MessageHeader( ByteBuffer.wrap( frame ).order( ByteOrder.LITTLE_ENDIAN ) ).toString();
        }
        return frame.length + " bytes";
    }

    // ---------------------------------------------------------------------
    //  Identifier 2 — Value-States
    //  Wire layout per entry (24 bytes):
    //    16 bytes UUID + 8 bytes double value (little-endian)
    // ---------------------------------------------------------------------
    void processValueStates( final ByteBuffer message, final long timestamp )
    {
        LOG.trace( "EVENT_TABLE_OF_VALUE_STATES message received." );

        final int capacity         = message.limit();
        final int VALUE_STATE_SIZE = 24;

        if ( ( capacity % VALUE_STATE_SIZE ) != 0 )
        {
            String reason = "EVENT_TABLE_OF_VALUE_STATES size must be divisible by 24 because that is the size in bytes of one VALUE_EVENT. But current size is NOT! -> " + capacity;
            LOG.warn( reason );
            reportFailure( reason, null );
            return;
        }

        final int                          numberOfValueState = capacity / VALUE_STATE_SIZE;
        List< DecodedMessages.ValueState > values             = new ArrayList<>( numberOfValueState );

        for ( int index = 0, position = 0; index < numberOfValueState; index++, position += VALUE_STATE_SIZE )
        {
            try
            {
                values.add( new DecodedMessages.ValueState( MessageHelper.getUUID( message, position ),
                                                            message.getDouble() ) );
            }
            catch ( BinaryStatesDecodingException e )
            {
                LOG.warnf( e, "Could not decode value-state at position %d", ( Integer ) position );
                reportFailure( LogText.reason( e ), e );
                return;
            }
        }

        valueStatesEvent.fireAsync( new ValueStatesEvent(
                new DecodedMessages.ValueStates(
                        new DecodedMessages.Header( VERSION, timestamp, config.miniserver().app().id(),
                                                    MessageType.EVENT_TABLE_OF_VALUE_STATES.getValue(),
                                                    numberOfValueState ),
                        values ) ), dispatcher.options() );
    }

    // ---------------------------------------------------------------------
    //  Identifier 3 — Text-States
    //  Wire layout per entry (variable):
    //    16 bytes UUID + 16 bytes UUID-icon (skipped) + 4 bytes textLength
    //    + textLength UTF-8 bytes + zero-padding to next multiple of 4.
    // ---------------------------------------------------------------------
    void processTextStates( final ByteBuffer message, final long timestamp )
    {
        LOG.tracef( "EVENT_TABLE_OF_TEXT_STATES message received for MessageHeader %d.",
                    ( Integer ) MessageHeader.getDefaultBinType() );

        int                               nextPosition = 0;
        String                            uuid;
        String                            text;
        int                               textLength;
        int                               padding;
        int                               weight       = 0;
        List< DecodedMessages.TextState > values       = new ArrayList<>( 30 );

        while ( nextPosition < message.limit() )
        {
            message.position( nextPosition );

            try
            {
                uuid = MessageHelper.getUUID( message );
                LOG.tracef( "Text message UUID: %s", uuid );
            }
            catch ( BinaryStatesDecodingException e )
            {
                LOG.warnf( e, "Could not decode text-state UUID at position %d", ( Integer ) nextPosition );
                reportFailure( LogText.reason( e ), e );
                return;
            }

            // 16 bytes of uuidIcon + 4 bytes of textLength must follow.
            if ( message.remaining() < 16 + 4 )
            {
                String reason = "EVENT_TABLE_OF_TEXT_STATES truncated after UUID " + uuid + ": "
                                + message.remaining() + " bytes left, 20 needed";
                LOG.warn( reason );
                reportFailure( reason, null );
                return;
            }

            // Skip 16 bytes of uuidIcon — not needed downstream.
            LOG.tracef( "Text message UUID %s position before uuidIcon jump: %d", uuid, ( Integer ) message.position() );
            message.position( message.position() + 16 );
            LOG.tracef( "Text message UUID %s position after uuidIcon jump : %d", uuid, ( Integer ) message.position() );

            textLength = message.getInt();
            LOG.tracef( "Text message UUID %s text length: %d bytes.", uuid, ( Integer ) textLength );

            try
            {
                text = new String( MessageHelper.getBytes( message, textLength ), StandardCharsets.UTF_8 );
            }
            catch ( BinaryStatesDecodingException e )
            {
                LOG.warnf( e, "Could not decode text-state body of length %d", ( Integer ) textLength );
                reportFailure( LogText.reason( e ), e );
                return;
            }

            values.add( new DecodedMessages.TextState( uuid, text ) );
            weight++;
            padding      = textLength % 4;
            nextPosition = padding > 0
                           ? ( message.position() + 4 ) - padding
                           : message.position();
        }

        textStatesEvent.fireAsync( new TextStatesEvent(
                new DecodedMessages.TextStates(
                        new DecodedMessages.Header( VERSION, timestamp, config.miniserver().app().id(),
                                                    MessageType.EVENT_TABLE_OF_TEXT_STATES.getValue(),
                                                    weight ),
                        values ) ), dispatcher.options() );
    }

    // ---------------------------------------------------------------------
    //  Identifier 4 — DayTimer-States
    //  A table holds one or more daytimer events. Wire layout of ONE event:
    //    16 bytes UUID + 8 bytes defaultValue (double)
    //    + 4 bytes nrEntries
    //    + nrEntries × ( 4 mode + 4 fromTime + 4 toTime + 4 needActivate + 8 value )
    //  One DayTimerStatesEvent is fired per daytimer.
    // ---------------------------------------------------------------------
    void processDayTimerStates( final ByteBuffer message, final long timestamp )
    {
        LOG.trace( "EVENT_TABLE_OF_DAYTIMER_STATES message received." );

        final int EVENT_HEAD_SIZE = 16 + 8 + 4;
        final int ENTRY_SIZE      = 4 + 4 + 4 + 4 + 8;

        while ( message.hasRemaining() )
        {
            if ( message.remaining() < EVENT_HEAD_SIZE )
            {
                String reason = "EVENT_TABLE_OF_DAYTIMER_STATES truncated: " + message.remaining()
                                + " bytes left, a daytimer event needs at least " + EVENT_HEAD_SIZE;
                LOG.warn( reason );
                reportFailure( reason, null );
                return;
            }

            String uuid;
            try
            {
                uuid = MessageHelper.getUUID( message );
            }
            catch ( BinaryStatesDecodingException e )
            {
                LOG.warn( "Could not decode daytimer-states UUID", e );
                reportFailure( LogText.reason( e ), e );
                return;
            }

            final double defaultValue          = message.getDouble();
            final int    numberOfDayTimerState = message.getInt();

            if ( numberOfDayTimerState < 0
                 || ( long ) numberOfDayTimerState * ENTRY_SIZE > message.remaining() )
            {
                String reason = "EVENT_TABLE_OF_DAYTIMER_STATES announces " + numberOfDayTimerState
                                + " entries for daytimer " + uuid + " but only " + message.remaining()
                                + " bytes are left";
                LOG.warn( reason );
                reportFailure( reason, null );
                return;
            }

            List< DecodedMessages.DayTimerState > values = new ArrayList<>( numberOfDayTimerState );

            for ( int index = 0; index < numberOfDayTimerState; index++ )
            {
                int     mode                         = message.getInt();
                int     fromTimeMinutesSinceMidnight = message.getInt();
                int     toTimeMinutesSinceMidnight   = message.getInt();
                boolean needActivate                 = message.getInt() != 0;
                double  value                        = message.getDouble();

                values.add( new DecodedMessages.DayTimerState( mode,
                                                               fromTimeMinutesSinceMidnight,
                                                               toTimeMinutesSinceMidnight,
                                                               needActivate,
                                                               value ) );
            }

            dayTimerStatesEvent.fireAsync( new DayTimerStatesEvent(
                    new DecodedMessages.DayTimerStates(
                            new DecodedMessages.Header( VERSION, timestamp, config.miniserver().app().id(),
                                                        MessageType.EVENT_TABLE_OF_DAYTIMER_STATES.getValue(),
                                                        numberOfDayTimerState ),
                            uuid,
                            defaultValue,
                            numberOfDayTimerState,
                            values ) ), dispatcher.options() );
        }
    }

    // ---------------------------------------------------------------------
    //  Identifier 7 — Weather-States
    //  A table holds one or more weather events. Wire layout of ONE event:
    //    16 bytes UUID + 4 bytes lastUpdate + 4 bytes nrEntries
    //    + nrEntries × ( 5 × int + 6 × double )
    //  One WeatherStatesEvent is fired per weather source.
    // ---------------------------------------------------------------------
    void processWeatherStates( final ByteBuffer message, final long timestamp )
    {
        LOG.trace( "EVENT_TABLE_OF_WEATHER_STATES message received." );

        final int EVENT_HEAD_SIZE = 16 + 4 + 4;
        final int ENTRY_SIZE      = 5 * 4 + 6 * 8;

        while ( message.hasRemaining() )
        {
            if ( message.remaining() < EVENT_HEAD_SIZE )
            {
                String reason = "EVENT_TABLE_OF_WEATHER_STATES truncated: " + message.remaining()
                                + " bytes left, a weather event needs at least " + EVENT_HEAD_SIZE;
                LOG.warn( reason );
                reportFailure( reason, null );
                return;
            }

            String uuid;
            try
            {
                uuid = MessageHelper.getUUID( message );
            }
            catch ( BinaryStatesDecodingException e )
            {
                LOG.warn( "Could not decode weather-states UUID", e );
                reportFailure( LogText.reason( e ), e );
                return;
            }

            final int lastUpdate           = message.getInt();
            final int numberOfWeatherState = message.getInt();

            if ( numberOfWeatherState < 0
                 || ( long ) numberOfWeatherState * ENTRY_SIZE > message.remaining() )
            {
                String reason = "EVENT_TABLE_OF_WEATHER_STATES announces " + numberOfWeatherState
                                + " entries for " + uuid + " but only " + message.remaining()
                                + " bytes are left";
                LOG.warn( reason );
                reportFailure( reason, null );
                return;
            }

            List< DecodedMessages.WeatherState > values = new ArrayList<>( numberOfWeatherState );

            for ( int index = 0; index < numberOfWeatherState; index++ )
            {
                int    timeStamp            = message.getInt();
                int    weatherType          = message.getInt();
                int    windDirection        = message.getInt();
                int    solarRadiation       = message.getInt();
                int    relativeHumidity     = message.getInt();
                double temperature          = message.getDouble();
                double perceivedTemperature = message.getDouble();
                double dewPoint             = message.getDouble();
                double precipitation        = message.getDouble();
                double windSpeed            = message.getDouble();
                double barometricPressure   = message.getDouble();

                values.add( new DecodedMessages.WeatherState( timeStamp, weatherType, windDirection,
                                                              solarRadiation, relativeHumidity,
                                                              temperature, perceivedTemperature,
                                                              dewPoint, precipitation, windSpeed,
                                                              barometricPressure ) );
            }

            weatherStatesEvent.fireAsync( new WeatherStatesEvent(
                    new DecodedMessages.WeatherStates(
                            new DecodedMessages.Header( VERSION, timestamp, config.miniserver().app().id(),
                                                        MessageType.EVENT_TABLE_OF_WEATHER_STATES.getValue(),
                                                        numberOfWeatherState ),
                            uuid,
                            lastUpdate,
                            numberOfWeatherState,
                            values ) ), dispatcher.options() );
        }
    }

    @Override
    public String toString()
    {
        return "BinaryStatesDecoder:[version ⇨ %s]".formatted( VERSION );
    }
}
