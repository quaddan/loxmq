/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.message;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Vector-based tests for {@link BinaryStatesDecoder}: assembles binary frames
 * byte by byte in LITTLE-ENDIAN (the Loxone wire format), feeds them to the
 * decoder, and asserts that the matching async CDI event is fired with the
 * right decoded payload.
 *
 * <h3>Two-frame protocol</h3>
 * The decoder is stateful — every state-update is a header frame (8 bytes,
 * binType {@code 0x03}, identifier, flags, length) followed by a payload
 * frame whose layout depends on the identifier. The {@link #primeHeader}
 * helper feeds the header and the test follows up with the payload.
 *
 * <h3>Async dispatch + AssertJ polling</h3>
 * State events are fired with {@code fireAsync} so subscribers don't block
 * the WS reader thread in production. The {@link #awaitEvents} helper polls
 * the recorder up to 2 s — generous for CI machines, fast on a quiet dev box
 * (< 5 ms). AssertJ's {@code .untilAsserted} would also work but a manual
 * poll keeps the dependency surface minimal.
 *
 * <h3>States to decode</h3>
 * The {@link AllStatesProfile} overrides {@code states-to-decode} to
 * {@code 2,3,4,7} so the weather processor is also exercised — the default
 * production list is {@code 2,3,4}.
 */
@QuarkusTest
@TestProfile( BinaryStatesDecoderTest.AllStatesProfile.class )
@DisplayName( "BinaryStatesDecoder — vector-based decoding" )
class BinaryStatesDecoderTest
{
    public static class AllStatesProfile implements QuarkusTestProfile
    {
        @Override
        public Map< String, String > getConfigOverrides()
        {
            return Map.of( "loxone.miniserver.states-to-decode", "2,3,4,7" );
        }
    }

    // ---------------------------------------------------------------------
    // Recorders — one per async event type. Quarkus / ArC discovers
    // @ApplicationScoped beans declared inside the test class automatically.
    // ---------------------------------------------------------------------

    static abstract class EventRecorder< E >
    {
        private final AtomicInteger count    = new AtomicInteger();
        private final List< E >     captured = new CopyOnWriteArrayList<>();

        protected void record( E event )
        {
            captured.add( event );
            count.incrementAndGet();
        }

        public int count() { return count.get(); }

        public List< E > events() { return List.copyOf( captured ); }

        public E lastEvent() { return captured.isEmpty() ? null : captured.getLast(); }

        public void clear()
        {
            captured.clear();
            count.set( 0 );
        }
    }

    @ApplicationScoped
    public static class ValueRecorder extends EventRecorder< ValueStatesEvent >
    {
        public void on( @ObservesAsync ValueStatesEvent event ) { record( event ); }
    }

    @ApplicationScoped
    public static class TextRecorder extends EventRecorder< TextStatesEvent >
    {
        public void on( @ObservesAsync TextStatesEvent event ) { record( event ); }
    }

    @ApplicationScoped
    public static class DayTimerRecorder extends EventRecorder< DayTimerStatesEvent >
    {
        public void on( @ObservesAsync DayTimerStatesEvent event ) { record( event ); }
    }

    @ApplicationScoped
    public static class WeatherRecorder extends EventRecorder< WeatherStatesEvent >
    {
        public void on( @ObservesAsync WeatherStatesEvent event ) { record( event ); }
    }

    /**
     * Synchronous recorder for {@link DecodingFailureEvent}. Synchronous
     * because the decoder fires this with the sync {@code .fire()} API, so
     * the test can assert on it immediately after the triggering call (no
     * polling needed for the failure path).
     */
    @ApplicationScoped
    public static class FailureRecorder
    {
        private final List< DecodingFailureEvent > events = new CopyOnWriteArrayList<>();

        public void on( @Observes DecodingFailureEvent event ) { events.add( event ); }

        public int size() { return events.size(); }

        public DecodingFailureEvent last() { return events.isEmpty() ? null : events.getLast(); }

        public void clear() { events.clear(); }
    }

    /**
     * SYNCHRONOUS recorder for {@link MiniserverOutOfServiceEvent}. CDI keeps
     * the two kinds of observers apart: {@code fireAsync} never reaches an
     * {@code @Observes} method. The session orchestrator arms its
     * out-of-service reconnect cadence from such a synchronous observer, so
     * the decoder must fire the event synchronously too.
     */
    @ApplicationScoped
    public static class OutOfServiceSyncRecorder
    {
        private final AtomicInteger count = new AtomicInteger();

        public void on( @Observes MiniserverOutOfServiceEvent event ) { count.incrementAndGet(); }

        public int count() { return count.get(); }

        public void clear() { count.set( 0 ); }
    }

    // ---------------------------------------------------------------------
    // Test wiring
    // ---------------------------------------------------------------------

    @Inject
    BinaryStatesDecoder decoder;
    @Inject
    MessageGate         gate;
    @Inject
    ValueRecorder       valueRecorder;
    @Inject
    TextRecorder        textRecorder;
    @Inject
    DayTimerRecorder    dayTimerRecorder;
    @Inject
    WeatherRecorder     weatherRecorder;
    @Inject
    FailureRecorder     failureRecorder;
    @Inject
    OutOfServiceSyncRecorder outOfServiceRecorder;

    @BeforeEach
    void resetAll()
    {
        gate.enforce( true );
        gate.reset();
        outOfServiceRecorder.clear();
        valueRecorder.clear();
        textRecorder.clear();
        dayTimerRecorder.clear();
        weatherRecorder.clear();
        failureRecorder.clear();
    }

    // ---------------------------------------------------------------------
    // VALUE states (identifier 2) — 24 bytes per entry
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "value-states frame with 2 entries ⇨ ValueStatesEvent with 2 values" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void valueStates_twoEntries_firesEventWithBothValues() throws Exception
    {
        // Header: identifier=2 (VALUE_STATES), length=48 (2 * 24)
        primeHeader( MessageType.EVENT_TABLE_OF_VALUE_STATES.getValue(), 48 );

        ByteBuffer payload = ByteBuffer.allocate( 48 ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0x11111111, ( short ) 0x2222, ( short ) 0x3333, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
        payload.putDouble( 42.5 );
        writeUuid( payload, 0xAAAAAAAA, ( short ) 0xBBBB, ( short ) 0xCCCC, new byte[]{ 9, 8, 7, 6, 5, 4, 3, 2 } );
        payload.putDouble( -17.25 );
        payload.flip();

        decoder.decode( payload );

        awaitEvents( valueRecorder, 1 );
        assertThat( valueRecorder.count() ).as( "exactly one value-states event must fire" ).isEqualTo( 1 );

        var states = valueRecorder.lastEvent().valueStates();
        assertThat( states.values() ).hasSize( 2 );
        assertThat( states.values().get( 0 ).uuid() ).isEqualTo( "11111111-2222-3333-0102030405060708" );
        assertThat( states.values().get( 0 ).value() ).isEqualTo( 42.5 );
        assertThat( states.values().get( 1 ).uuid() ).isEqualTo( "aaaaaaaa-bbbb-cccc-0908070605040302" );
        assertThat( states.values().get( 1 ).value() ).isEqualTo( -17.25 );

        assertThat( failureRecorder.size() ).as( "no decoding failure on a valid frame" ).isZero();
    }

    @Test
    @DisplayName( "value-states size not divisible by 24 ⇨ DecodingFailureEvent, no ValueStatesEvent" )
    void valueStates_malformedSize_firesFailureAndNoEvent() throws Exception
    {
        primeHeader( MessageType.EVENT_TABLE_OF_VALUE_STATES.getValue(), 30 );

        ByteBuffer payload = ByteBuffer.allocate( 30 ).order( ByteOrder.LITTLE_ENDIAN );
        for ( int i = 0; i < 30; i++ ) { payload.put( ( byte ) 0 ); }
        payload.flip();

        decoder.decode( payload );

        // DecodingFailureEvent is sync — check immediately.
        assertThat( failureRecorder.size() ).isEqualTo( 1 );
        assertThat( failureRecorder.last().reason() ).contains( "divisible by 24" );
        // Give the async dispatcher a moment to fail to deliver anything.
        Thread.sleep( 100 );
        assertThat( valueRecorder.count() ).isZero();
    }

    // ---------------------------------------------------------------------
    // TEXT states (identifier 3) — variable size + padding mod 4
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "text-states frame with one entry ⇨ TextStatesEvent with the right uuid and text" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void textStates_oneEntry_firesEventWithText() throws Exception
    {
        // Per entry: 16 byte uuid + 16 byte uuidIcon (skipped) + 4 byte textLength
        //          + textLength bytes + zero-padding to next 4-byte boundary.
        // "hello" = 5 bytes ⇒ padding 3 ⇒ entry size 16+16+4+5+3 = 44.
        String text      = "hello";
        int    paddedLen = ( text.length() % 4 == 0 ) ? text.length() : text.length() + ( 4 - text.length() % 4 );
        int    entrySize = 16 + 16 + 4 + paddedLen;

        primeHeader( MessageType.EVENT_TABLE_OF_TEXT_STATES.getValue(), entrySize );

        ByteBuffer payload = ByteBuffer.allocate( entrySize ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0xDEADBEEF, ( short ) 0xCAFE, ( short ) 0xBABE, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
        for ( int i = 0; i < 16; i++ ) { payload.put( ( byte ) 0 ); }      // uuidIcon — skipped
        payload.putInt( text.length() );
        payload.put( text.getBytes() );
        for ( int i = text.length(); i < paddedLen; i++ ) { payload.put( ( byte ) 0 ); }
        payload.flip();

        decoder.decode( payload );

        awaitEvents( textRecorder, 1 );
        var states = textRecorder.lastEvent().textStates();
        assertThat( states.values() ).hasSize( 1 );
        assertThat( states.values().get( 0 ).uuid() ).isEqualTo( "deadbeef-cafe-babe-0102030405060708" );
        assertThat( states.values().get( 0 ).value() ).isEqualTo( "hello" );
    }

    @Test
    @DisplayName( "text-states with 4-byte-aligned text ⇨ no padding branch exercised" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void textStates_alignedText_noPaddingPath() throws Exception
    {
        // "abcd" = 4 bytes ⇒ padding 0 ⇒ second branch of the padding compute
        // (nextPosition = message.position()).
        String text      = "abcd";
        int    entrySize = 16 + 16 + 4 + 4;

        primeHeader( MessageType.EVENT_TABLE_OF_TEXT_STATES.getValue(), entrySize );

        ByteBuffer payload = ByteBuffer.allocate( entrySize ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0x01020304, ( short ) 0x0506, ( short ) 0x0708, new byte[]{ 9, 10, 11, 12, 13, 14, 15, 16 } );
        for ( int i = 0; i < 16; i++ ) { payload.put( ( byte ) 0 ); }
        payload.putInt( 4 );
        payload.put( text.getBytes() );
        payload.flip();

        decoder.decode( payload );

        awaitEvents( textRecorder, 1 );
        assertThat( textRecorder.lastEvent().textStates().values().get( 0 ).value() ).isEqualTo( "abcd" );
    }

    // ---------------------------------------------------------------------
    // DAYTIMER states (identifier 4)
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "daytimer-states frame with one slot ⇨ DayTimerStatesEvent with the right slot" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void dayTimerStates_oneSlot_firesEventWithSlot() throws Exception
    {
        // Layout: 16 uuid + 8 defaultValue + 4 numberOfDayTimerState
        //       + N × (4 mode + 4 from + 4 to + 4 needActivate + 8 value)
        int entrySize = 16 + 8 + 4 + 24;
        primeHeader( MessageType.EVENT_TABLE_OF_DAYTIMER_STATES.getValue(), entrySize );

        ByteBuffer payload = ByteBuffer.allocate( entrySize ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0x11223344, ( short ) 0x5566, ( short ) 0x7788, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
        payload.putDouble( 19.0 );      // defaultValue
        payload.putInt( 1 );             // numberOfDayTimerState
        payload.putInt( 5 );             // mode
        payload.putInt( 360 );           // fromTime — 06:00
        payload.putInt( 1320 );          // toTime — 22:00
        payload.putInt( 1 );             // needActivate true
        payload.putDouble( 21.5 );       // value
        payload.flip();

        decoder.decode( payload );

        awaitEvents( dayTimerRecorder, 1 );
        var states = dayTimerRecorder.lastEvent().dayTimerStates();
        assertThat( states.uuid() ).isEqualTo( "11223344-5566-7788-0102030405060708" );
        assertThat( states.defaultValue() ).isEqualTo( 19.0 );
        assertThat( states.values() ).hasSize( 1 );
        var slot = states.values().get( 0 );
        assertThat( slot.mode() ).isEqualTo( 5 );
        assertThat( slot.fromTimeMinutesSinceMidnight() ).isEqualTo( 360 );
        assertThat( slot.toTimeMinutesSinceMidnight() ).isEqualTo( 1320 );
        assertThat( slot.needActivate() ).isTrue();
        assertThat( slot.value() ).isEqualTo( 21.5 );
    }

    @Test
    @DisplayName( "daytimer-states with needActivate=0 ⇨ slot.needActivate=false" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void dayTimerStates_needActivateZero_decodedAsFalse() throws Exception
    {
        int entrySize = 16 + 8 + 4 + 24;
        primeHeader( MessageType.EVENT_TABLE_OF_DAYTIMER_STATES.getValue(), entrySize );

        ByteBuffer payload = ByteBuffer.allocate( entrySize ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0, ( short ) 0, ( short ) 0, new byte[ 8 ] );
        payload.putDouble( 0.0 );
        payload.putInt( 1 );
        payload.putInt( 0 );
        payload.putInt( 0 );
        payload.putInt( 0 );
        payload.putInt( 0 );                  // needActivate = 0 ⇒ false
        payload.putDouble( 0.0 );
        payload.flip();

        decoder.decode( payload );

        awaitEvents( dayTimerRecorder, 1 );
        assertThat( dayTimerRecorder.lastEvent().dayTimerStates().values().get( 0 ).needActivate() ).isFalse();
    }

    // ---------------------------------------------------------------------
    // WEATHER states (identifier 7)
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "weather-states frame with one entry ⇨ WeatherStatesEvent with full fields" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void weatherStates_oneEntry_firesEventWithEntry() throws Exception
    {
        // Layout: 16 uuid + 4 lastUpdate + 4 numberOfWeatherState
        //       + N × (5*int + 6*double) = 5*4 + 6*8 = 68
        int entrySize = 16 + 4 + 4 + 68;
        primeHeader( MessageType.EVENT_TABLE_OF_WEATHER_STATES.getValue(), entrySize );

        ByteBuffer payload = ByteBuffer.allocate( entrySize ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0xC0FFEE00, ( short ) 0x1234, ( short ) 0x5678, new byte[]{ 11, 12, 13, 14, 15, 16, 17, 18 } );
        payload.putInt( 1_700_000_000 );      // lastUpdate
        payload.putInt( 1 );                   // numberOfWeatherState
        payload.putInt( 1_700_000_100 );      // timeStamp
        payload.putInt( 7 );                   // weatherType
        payload.putInt( 180 );                 // windDirection
        payload.putInt( 450 );                 // solarRadiation
        payload.putInt( 60 );                  // relativeHumidity
        payload.putDouble( 22.5 );             // temperature
        payload.putDouble( 21.8 );             // perceivedTemperature
        payload.putDouble( 14.0 );             // dewPoint
        payload.putDouble( 0.0 );              // precipitation
        payload.putDouble( 3.5 );              // windSpeed
        payload.putDouble( 1013.25 );          // barometricPressure
        payload.flip();

        decoder.decode( payload );

        awaitEvents( weatherRecorder, 1 );
        var states = weatherRecorder.lastEvent().weatherStates();
        assertThat( states.uuid() ).isEqualTo( "c0ffee00-1234-5678-0b0c0d0e0f101112" );
        assertThat( states.lastUpdate() ).isEqualTo( 1_700_000_000 );
        assertThat( states.values() ).hasSize( 1 );
        var entry = states.values().get( 0 );
        assertThat( entry.timeStamp() ).isEqualTo( 1_700_000_100 );
        assertThat( entry.weatherType() ).isEqualTo( 7 );
        assertThat( entry.windDirection() ).isEqualTo( 180 );
        assertThat( entry.solarRadiation() ).isEqualTo( 450 );
        assertThat( entry.relativeHumidity() ).isEqualTo( 60 );
        assertThat( entry.temperature() ).isEqualTo( 22.5 );
        assertThat( entry.perceivedTemperature() ).isEqualTo( 21.8 );
        assertThat( entry.dewPoint() ).isEqualTo( 14.0 );
        assertThat( entry.precipitation() ).isEqualTo( 0.0 );
        assertThat( entry.windSpeed() ).isEqualTo( 3.5 );
        assertThat( entry.barometricPressure() ).isEqualTo( 1013.25 );
    }

    // ---------------------------------------------------------------------
    // Header dispatching
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "keep-alive header alone ⇨ no decoded event fired" )
    void keepAliveHeader_doesNotFireAnyStateEvent() throws Exception
    {
        // Just the header — no payload. binType=0x03, type=6 (KEEP_ALIVE_RESPONSE), length=0.
        decoder.decode( makeHeader( MessageType.KEEP_ALIVE_RESPONSE.getValue(), 0 ) );

        Thread.sleep( 100 );    // give async dispatch a chance — must remain empty.
        assertThat( valueRecorder.count() ).isZero();
        assertThat( textRecorder.count() ).isZero();
        assertThat( dayTimerRecorder.count() ).isZero();
        assertThat( weatherRecorder.count() ).isZero();
        assertThat( failureRecorder.size() ).isZero();
    }

    @Test
    @DisplayName( "unknown type byte (255) ⇨ MessageType.UNKNOWN, payload silently dropped" )
    void unknownTypeByte_payloadSilentlyDropped() throws Exception
    {
        // A future firmware could ship an identifier the binding doesn't recognise.
        // The header reader maps it to UNKNOWN and statesToDecode rejects it. No
        // exception fires — the connection stays up.
        decoder.decode( makeHeader( 0xFF, 16 ) );

        ByteBuffer body = ByteBuffer.allocate( 16 ).order( ByteOrder.LITTLE_ENDIAN );
        for ( int i = 0; i < 16; i++ ) { body.put( ( byte ) 0xAA ); }
        body.flip();
        decoder.decode( body );

        Thread.sleep( 100 );
        assertThat( valueRecorder.count() ).isZero();
        assertThat( textRecorder.count() ).isZero();
        assertThat( dayTimerRecorder.count() ).isZero();
        assertThat( weatherRecorder.count() ).isZero();
        assertThat( failureRecorder.size() ).as( "unknown identifier must NOT fire a failure event — connection stays up" ).isZero();
    }

    // ---------------------------------------------------------------------
    // Several events in ONE table — spec §Event-Tables: "One actual message
    // can contain multiple events". True for all four table types.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "daytimer table with TWO daytimers ⇨ two DayTimerStatesEvent, in order" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void dayTimerStates_twoDaytimersInOneTable_firesTwoEvents() throws Exception
    {
        int first  = 16 + 8 + 4 + 2 * 24;      // a daytimer with two entries
        int second = 16 + 8 + 4;               // a daytimer with no entry (digital, "off")
        primeHeader( MessageType.EVENT_TABLE_OF_DAYTIMER_STATES.getValue(), first + second );

        ByteBuffer payload = ByteBuffer.allocate( first + second ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0xAAAA0001, ( short ) 0, ( short ) 0, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
        payload.putDouble( 18.0 );             // defaultValue
        payload.putInt( 2 );                   // nrEntries
        payload.putInt( 1 ).putInt( 0 ).putInt( 480 ).putInt( 0 ).putDouble( 20.0 );
        payload.putInt( 1 ).putInt( 1020 ).putInt( 1440 ).putInt( 0 ).putDouble( 21.0 );
        writeUuid( payload, 0xBBBB0002, ( short ) 0, ( short ) 0, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
        payload.putDouble( 0.0 );              // defaultValue
        payload.putInt( 0 );                   // nrEntries
        payload.flip();

        decoder.decode( payload );

        awaitEvents( dayTimerRecorder, 2 );
        var events = dayTimerRecorder.events();
        assertThat( events ).hasSize( 2 );
        assertThat( events.get( 0 ).dayTimerStates().uuid() ).isEqualTo( "aaaa0001-0000-0000-0102030405060708" );
        assertThat( events.get( 0 ).dayTimerStates().values() ).hasSize( 2 );
        assertThat( events.get( 0 ).dayTimerStates().values().get( 1 ).value() ).isEqualTo( 21.0 );
        assertThat( events.get( 1 ).dayTimerStates().uuid() ).isEqualTo( "bbbb0002-0000-0000-0102030405060708" );
        assertThat( events.get( 1 ).dayTimerStates().values() ).isEmpty();
        assertThat( failureRecorder.size() ).isZero();
    }

    @Test
    @DisplayName( "weather table with TWO weather events ⇨ two WeatherStatesEvent, in order" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void weatherStates_twoEventsInOneTable_firesTwoEvents() throws Exception
    {
        int one = 16 + 4 + 4 + ( 5 * 4 + 6 * 8 );      // one weather event with one entry
        primeHeader( MessageType.EVENT_TABLE_OF_WEATHER_STATES.getValue(), 2 * one );

        ByteBuffer payload = ByteBuffer.allocate( 2 * one ).order( ByteOrder.LITTLE_ENDIAN );
        for ( int i = 1; i <= 2; i++ )
        {
            writeUuid( payload, 0xCCCC0000 + i, ( short ) 0, ( short ) 0, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
            payload.putInt( 1000 * i );        // lastUpdate
            payload.putInt( 1 );               // nrEntries
            payload.putInt( i ).putInt( 7 ).putInt( 180 ).putInt( 0 ).putInt( 50 );
            payload.putDouble( 10.0 * i ).putDouble( 9.0 ).putDouble( 5.0 )
                   .putDouble( 0.0 ).putDouble( 12.0 ).putDouble( 1013.0 );
        }
        payload.flip();

        decoder.decode( payload );

        awaitEvents( weatherRecorder, 2 );
        var events = weatherRecorder.events();
        assertThat( events ).hasSize( 2 );
        assertThat( events.get( 0 ).weatherStates().uuid() ).isEqualTo( "cccc0001-0000-0000-0102030405060708" );
        assertThat( events.get( 0 ).weatherStates().values().get( 0 ).temperature() ).isEqualTo( 10.0 );
        assertThat( events.get( 1 ).weatherStates().uuid() ).isEqualTo( "cccc0002-0000-0000-0102030405060708" );
        assertThat( events.get( 1 ).weatherStates().values().get( 0 ).temperature() ).isEqualTo( 20.0 );
        assertThat( failureRecorder.size() ).isZero();
    }

    // ---------------------------------------------------------------------
    // A frame that cannot be decoded must never throw: an exception here
    // would be taken for a transport error and close the session — and the
    // Miniserver sends the same tables again after every reconnection.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "daytimer payload cut in the middle of an entry ⇨ no exception, failure counted, no event" )
    void dayTimerStates_truncatedEntry_isContained() throws Exception
    {
        long failuresBefore = decoder.decodingFailures();
        int  size           = 16 + 8 + 4 + 10;             // announces one 24-byte entry, carries 10 bytes
        primeHeader( MessageType.EVENT_TABLE_OF_DAYTIMER_STATES.getValue(), size );

        ByteBuffer payload = ByteBuffer.allocate( size ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0x11223344, ( short ) 0x5566, ( short ) 0x7788, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
        payload.putDouble( 19.0 );
        payload.putInt( 1 );
        payload.put( new byte[ 10 ] );
        payload.flip();

        assertThatCode( () -> decoder.decode( payload ) ).doesNotThrowAnyException();

        assertThat( decoder.decodingFailures() ).isEqualTo( failuresBefore + 1 );
        assertThat( failureRecorder.size() ).isEqualTo( 1 );
        Thread.sleep( 100 );
        assertThat( dayTimerRecorder.count() ).isZero();
    }

    @Test
    @DisplayName( "daytimer announcing a negative / absurd entry count ⇨ no exception, failure counted" )
    void dayTimerStates_absurdEntryCount_isContained()
    {
        for ( int announced : new int[]{ -1, Integer.MAX_VALUE } )
        {
            long failuresBefore = decoder.decodingFailures();
            int  size           = 16 + 8 + 4;
            primeHeader( MessageType.EVENT_TABLE_OF_DAYTIMER_STATES.getValue(), size );

            ByteBuffer payload = ByteBuffer.allocate( size ).order( ByteOrder.LITTLE_ENDIAN );
            writeUuid( payload, 0x11223344, ( short ) 0, ( short ) 0, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
            payload.putDouble( 19.0 );
            payload.putInt( announced );
            payload.flip();

            assertThatCode( () -> decoder.decode( payload ) ).doesNotThrowAnyException();
            assertThat( decoder.decodingFailures() ).isEqualTo( failuresBefore + 1 );
        }
    }

    @Test
    @DisplayName( "weather payload shorter than one event head ⇨ no exception, failure counted" )
    void weatherStates_tooShort_isContained()
    {
        long failuresBefore = decoder.decodingFailures();
        primeHeader( MessageType.EVENT_TABLE_OF_WEATHER_STATES.getValue(), 5 );

        ByteBuffer payload = ByteBuffer.allocate( 5 ).order( ByteOrder.LITTLE_ENDIAN );
        payload.put( new byte[ 5 ] );
        payload.flip();

        assertThatCode( () -> decoder.decode( payload ) ).doesNotThrowAnyException();
        assertThat( decoder.decodingFailures() ).isEqualTo( failuresBefore + 1 );
    }

    @Test
    @DisplayName( "text-state with a negative text length ⇨ no exception, failure counted, no event" )
    void textStates_negativeLength_isContained() throws Exception
    {
        long failuresBefore = decoder.decodingFailures();
        int  size           = 16 + 16 + 4;
        primeHeader( MessageType.EVENT_TABLE_OF_TEXT_STATES.getValue(), size );

        ByteBuffer payload = ByteBuffer.allocate( size ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0x11223344, ( short ) 0, ( short ) 0, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
        payload.put( new byte[ 16 ] );           // uuidIcon
        payload.putInt( -4 );                    // textLength — corrupted
        payload.flip();

        assertThatCode( () -> decoder.decode( payload ) ).doesNotThrowAnyException();
        assertThat( decoder.decodingFailures() ).isEqualTo( failuresBefore + 1 );
        Thread.sleep( 100 );
        assertThat( textRecorder.count() ).isZero();
    }

    @Test
    @DisplayName( "text-state cut right after its UUID ⇨ no exception, failure counted" )
    void textStates_truncatedAfterUuid_isContained()
    {
        long failuresBefore = decoder.decodingFailures();
        int  size           = 16 + 6;
        primeHeader( MessageType.EVENT_TABLE_OF_TEXT_STATES.getValue(), size );

        ByteBuffer payload = ByteBuffer.allocate( size ).order( ByteOrder.LITTLE_ENDIAN );
        writeUuid( payload, 0x11223344, ( short ) 0, ( short ) 0, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
        payload.put( new byte[ 6 ] );
        payload.flip();

        assertThatCode( () -> decoder.decode( payload ) ).doesNotThrowAnyException();
        assertThat( decoder.decodingFailures() ).isEqualTo( failuresBefore + 1 );
    }

    // ---------------------------------------------------------------------
    // Ordering — the last value published must be the last value received.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "300 successive updates of ONE state ⇨ observers receive them in the order they were decoded" )
    @Timeout( value = 10, unit = TimeUnit.SECONDS )
    void valueStates_successiveUpdates_areDeliveredInOrder() throws Exception
    {
        int frames = 300;
        for ( int i = 0; i < frames; i++ )
        {
            primeHeader( MessageType.EVENT_TABLE_OF_VALUE_STATES.getValue(), 24 );
            ByteBuffer payload = ByteBuffer.allocate( 24 ).order( ByteOrder.LITTLE_ENDIAN );
            writeUuid( payload, 0xDEADBEEF, ( short ) 0, ( short ) 0, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
            payload.putDouble( i );
            payload.flip();
            decoder.decode( payload );
        }

        awaitEvents( valueRecorder, frames );
        List< Double > received = valueRecorder.events().stream()
                                               .map( e -> e.valueStates().values().get( 0 ).value() )
                                               .toList();
        assertThat( received ).hasSize( frames );
        assertThat( received ).isSorted();
        assertThat( received.getLast() ).isEqualTo( ( double ) ( frames - 1 ) );
    }

    // ---------------------------------------------------------------------
    // A payload is held against its header
    //
    // "Communicating with the Miniserver", §Message Header: every message is
    // preceded by a header that tells how large it is going to be; a header
    // marked "estimated" is always followed by an exact one. In each test a
    // table with another value follows the one under test: the events come
    // in the order decoded, so what arrived before it is everything that was
    // decoded — no waiting for something that must not happen.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "size = announced length ⇨ decoded, and counted as checked" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void payloadOfTheAnnouncedSize_isDecoded() throws Exception
    {
        long checked    = gate.checked();
        long mismatches = gate.mismatches();

        decoder.decode( makeHeader( 2, 48 ) );
        decoder.decode( values( 1.0, 2.0 ) );

        assertThat( decodedUpToTheMarker() ).containsExactly( 1.0 );
        assertThat( gate.checked() ).as( "the table and the marker" ).isEqualTo( checked + 2 );
        assertThat( gate.mismatches() ).isEqualTo( mismatches );
        assertThat( failureRecorder.size() ).isZero();
    }

    @Test
    @DisplayName( "shorter than announced — and yet a well-formed table ⇨ not decoded, counted, reason given" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void shorterThanAnnounced_isNotDecoded() throws Exception
    {
        long mismatches = gate.mismatches();
        long failures   = decoder.decodingFailures();

        // 48 bytes announced, 24 received: on its own a perfectly valid table of one value.
        decoder.decode( makeHeader( 2, 48 ) );
        decoder.decode( values( 1.0 ) );

        assertThat( decodedUpToTheMarker() ).as( "the cut table was not decoded" ).isEmpty();
        assertThat( gate.mismatches() ).isEqualTo( mismatches + 1 );
        assertThat( decoder.decodingFailures() ).isEqualTo( failures + 1 );
        assertThat( failureRecorder.last().reason() ).contains( "announced 48 bytes, received 24" );
    }

    @Test
    @DisplayName( "longer than announced ⇨ not decoded" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void longerThanAnnounced_isNotDecoded() throws Exception
    {
        long mismatches = gate.mismatches();

        decoder.decode( makeHeader( 2, 24 ) );
        decoder.decode( values( 1.0, 2.0 ) );

        assertThat( decodedUpToTheMarker() ).isEmpty();
        assertThat( gate.mismatches() ).isEqualTo( mismatches + 1 );
        assertThat( failureRecorder.last().reason() ).contains( "announced 24 bytes, received 48" );
    }

    @Test
    @DisplayName( "a second table after the same header has no header of its own ⇨ not decoded" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void secondPayloadAfterTheSameHeader_isNotDecoded() throws Exception
    {
        long mismatches = gate.mismatches();

        decoder.decode( makeHeader( 2, 24 ) );
        decoder.decode( values( 1.0 ) );
        decoder.decode( values( 2.0 ) );          // same size, same type — but no header announced it

        assertThat( decodedUpToTheMarker() ).containsExactly( 1.0 );
        assertThat( gate.mismatches() ).isEqualTo( mismatches + 1 );
        assertThat( failureRecorder.last().reason() ).contains( "already used" );
    }

    @Test
    @DisplayName( "header-check=observe ⇨ the same tables are decoded as before, and counted all the same" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void observeMode_decodesAndCounts() throws Exception
    {
        long mismatches = gate.mismatches();
        long failures   = decoder.decodingFailures();
        gate.enforce( false );
        try
        {
            decoder.decode( makeHeader( 2, 48 ) );
            decoder.decode( values( 1.0 ) );      // another size than announced
            decoder.decode( values( 2.0 ) );      // a second table after the same header

            assertThat( decodedUpToTheMarker() ).containsExactly( 1.0, 2.0 );
            assertThat( gate.mismatches() ).isEqualTo( mismatches + 2 );
            assertThat( decoder.decodingFailures() ).as( "nothing was dropped" ).isEqualTo( failures );
        }
        finally
        {
            gate.enforce( true );
        }
    }

    @Test
    @DisplayName( "an estimated header announces no exact size ⇨ the table is decoded, nothing is compared" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void estimatedHeader_isNotHeldAgainstThePayload() throws Exception
    {
        long checked    = gate.checked();
        long mismatches = gate.mismatches();

        decoder.decode( makeHeader( 2, ( byte ) 0x01, 1_000 ) );
        decoder.decode( values( 1.0 ) );
        // The document does not say which bit is "the first": any flag is read as "estimated".
        decoder.decode( makeHeader( 2, ( byte ) 0x80, 1_000 ) );
        decoder.decode( values( 2.0 ) );

        assertThat( decodedUpToTheMarker() ).containsExactly( 1.0, 2.0 );
        assertThat( gate.checked() ).as( "only the marker was compared" ).isEqualTo( checked + 1 );
        assertThat( gate.mismatches() ).isEqualTo( mismatches );
    }

    @Test
    @DisplayName( "estimated header, then the exact one ⇨ the exact one is what the table is held against" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void estimatedThenExact_theExactOneCounts() throws Exception
    {
        long mismatches = gate.mismatches();

        decoder.decode( makeHeader( 2, ( byte ) 0x01, 1_000 ) );
        decoder.decode( makeHeader( 2, 48 ) );
        decoder.decode( values( 1.0, 2.0 ) );     // matches the exact header

        decoder.decode( makeHeader( 2, ( byte ) 0x01, 1_000 ) );
        decoder.decode( makeHeader( 2, 48 ) );
        decoder.decode( values( 3.0 ) );          // does not

        assertThat( decodedUpToTheMarker() ).containsExactly( 1.0 );
        assertThat( gate.mismatches() ).isEqualTo( mismatches + 1 );
    }

    @Test
    @DisplayName( "reset() ⇨ the header in hand is forgotten: a table that follows has no header, in observe mode too" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void reset_forgetsTheHeader() throws Exception
    {
        long mismatches = gate.mismatches();
        long failures   = decoder.decodingFailures();
        gate.enforce( false );
        try
        {
            decoder.decode( makeHeader( 2, 24 ) );
            gate.reset();                      // what a new session does
            decoder.decode( values( 1.0 ) );

            assertThat( decodedUpToTheMarker() ).as( "no type to decode it with" ).isEmpty();
            assertThat( gate.mismatches() ).isEqualTo( mismatches + 1 );
            assertThat( decoder.decodingFailures() ).isEqualTo( failures + 1 );
            assertThat( failureRecorder.last().reason() ).contains( "without a preceding header" );
        }
        finally
        {
            gate.enforce( true );
        }
    }

    @Test
    @DisplayName( "a header without payload (keepalive answer) between two tables disturbs nothing" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void headerOnlyMessage_betweenTwoTables() throws Exception
    {
        long mismatches = gate.mismatches();

        decoder.decode( makeHeader( 2, 24 ) );
        decoder.decode( values( 1.0 ) );
        decoder.decode( makeHeader( MessageType.KEEP_ALIVE_RESPONSE.getValue(), 0 ) );
        decoder.decode( makeHeader( 2, 24 ) );
        decoder.decode( values( 2.0 ) );

        assertThat( decodedUpToTheMarker() ).containsExactly( 1.0, 2.0 );
        assertThat( gate.mismatches() ).isEqualTo( mismatches );
    }

    @Test
    @DisplayName( "describeFrame: the content of a header, the size of anything else" )
    void describeFrame_saysWhatAFrameIs()
    {
        byte[] header = new byte[ 8 ];
        makeHeader( 3, 35_692 ).get( header );

        assertThat( BinaryStatesDecoder.describeFrame( header ) )
                .contains( "EVENT_TABLE_OF_TEXT_STATES" ).contains( "nextMessageLength ⇨ 35692" );
        assertThat( BinaryStatesDecoder.describeFrame( new byte[ 24 ] ) ).isEqualTo( "24 bytes" );
        assertThat( BinaryStatesDecoder.describeFrame( new byte[ 8 ] ) ).as( "8 bytes that do not start with 0x03" ).isEqualTo( "8 bytes" );
        assertThat( BinaryStatesDecoder.describeFrame( null ) ).isEqualTo( "no frame" );
    }

    // ---------------------------------------------------------------------
    // Out-of-service notice
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "out-of-service header ⇨ SYNCHRONOUS observers are notified before decode() returns" )
    void outOfServiceHeader_notifiesSynchronousObservers()
    {
        decoder.decode( makeHeader( MessageType.OUT_OF_SERVICE_INDICATOR.getValue(), 0 ) );

        // No waiting: a synchronous observer has run by the time decode() returns.
        assertThat( outOfServiceRecorder.count() ).isEqualTo( 1 );
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /** The value that ends every "held against its header" test. */
    private static final double MARKER = -4711.0;

    /**
     * Sends one more, well-formed table carrying {@link #MARKER}, waits for it,
     * and returns the first value of every table decoded before it. State
     * events are delivered in the order decoded: this list is complete.
     */
    private List< Double > decodedUpToTheMarker() throws InterruptedException
    {
        decoder.decode( makeHeader( 2, 24 ) );
        decoder.decode( values( MARKER ) );

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos( 4 );
        while ( System.nanoTime() < deadline
                && ( valueRecorder.lastEvent() == null || firstValue( valueRecorder.lastEvent() ) != MARKER ) )
        {
            Thread.sleep( 2 );
        }
        List< Double > decoded = valueRecorder.events().stream().map( BinaryStatesDecoderTest::firstValue ).toList();
        assertThat( decoded ).as( "the marker table arrived" ).endsWith( MARKER );
        return decoded.subList( 0, decoded.size() - 1 );
    }

    private static double firstValue( ValueStatesEvent event )
    {
        return event.valueStates().values().get( 0 ).value();
    }

    /** A value table with one entry per given value (24 bytes each). */
    private static ByteBuffer values( double... values )
    {
        ByteBuffer payload = ByteBuffer.allocate( 24 * values.length ).order( ByteOrder.LITTLE_ENDIAN );
        for ( int i = 0; i < values.length; i++ )
        {
            writeUuid( payload, 0x10000000 + i, ( short ) 0x2222, ( short ) 0x3333, new byte[]{ 1, 2, 3, 4, 5, 6, 7, 8 } );
            payload.putDouble( values[ i ] );
        }
        payload.flip();
        return payload;
    }

    /** A header with an info byte (flags). */
    private static ByteBuffer makeHeader( int identifier, byte info, int payloadLength )
    {
        ByteBuffer buf = makeHeader( identifier, payloadLength );
        buf.put( 2, info );
        return buf;
    }

    /** Build + feed an 8-byte header frame to prime the decoder. */
    private void primeHeader( int identifier, int payloadLength )
    {
        decoder.decode( makeHeader( identifier, payloadLength ) );
    }

    /**
     * Build an 8-byte header in LITTLE_ENDIAN:
     * <pre>
     *   byte 0:    0x03 (DEFAULT_BIN_TYPE)
     *   byte 1:    identifier (cast from int)
     *   byte 2:    flags (0)
     *   byte 3:    reserved (0)
     *   bytes 4-7: payload length, little-endian
     * </pre>
     */
    private static ByteBuffer makeHeader( int identifier, int payloadLength )
    {
        ByteBuffer buf = ByteBuffer.allocate( 8 ).order( ByteOrder.LITTLE_ENDIAN );
        buf.put( ( byte ) 0x03 );
        buf.put( ( byte ) identifier );
        buf.put( ( byte ) 0 );    // flags
        buf.put( ( byte ) 0 );    // reserved
        buf.putInt( payloadLength );
        buf.flip();
        return buf;
    }

    /**
     * Write a UUID in the Loxone wire format: 4-byte int + 2-byte short
     * + 2-byte short + 8 individual bytes. In little-endian the int
     * {@code 0xDEADBEEF} round-trips to {@code 0xDEADBEEF} on read, so the
     * UUID string surfaces with the same hex digits.
     */
    private static void writeUuid( ByteBuffer buf, int data1, short data2, short data3, byte[] data4 )
    {
        if ( data4.length != 8 )
        {
            throw new AssertionError( "UUID data4 must be 8 bytes; got " + data4.length );
        }
        buf.putInt( data1 );
        buf.putShort( data2 );
        buf.putShort( data3 );
        buf.put( data4 );
    }

    /**
     * Poll the recorder until it reaches {@code expectedCount} events, up to
     * a 2-second deadline. The async dispatcher usually delivers in under a
     * millisecond on a quiet machine — the deadline only kicks in on
     * heavily-loaded CI runners.
     */
    private static void awaitEvents( EventRecorder< ? > recorder, int expectedCount )
            throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos( 2 );
        while ( System.nanoTime() < deadline )
        {
            if ( recorder.count() >= expectedCount )
            {
                return;
            }
            Thread.sleep( 5 );
        }
    }
}
