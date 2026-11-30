/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.message;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rules a message is held to before it is decoded or processed
 * ("Communicating with the Miniserver", §Message Header). Plain object: the
 * gate is built here as the program builds it, in {@code enforce} mode.
 *
 * <p>The decoding of the state tables that pass is in
 * {@code BinaryStatesDecoderTest}; what the session does with a text that is
 * refused, in {@code SessionOrchestratorTest}.
 */
@DisplayName( "MessageGate — every message is held against the header that announced it" )
class MessageGateTest
{
    private static final int TEXT       = 0;
    private static final int FILE       = 1;
    private static final int VALUES     = 2;
    private static final int KEEPALIVE  = 6;
    private static final int EXACT      = 0;
    private static final int ESTIMATED  = 1;

    private final MessageGate gate = new MessageGate();

    private static byte[] header( int identifier, int info, int length )
    {
        return ByteBuffer.allocate( 8 ).order( ByteOrder.LITTLE_ENDIAN )
                         .put( ( byte ) 0x03 ).put( ( byte ) identifier ).put( ( byte ) info ).put( ( byte ) 0 )
                         .putInt( length ).array();
    }

    // ---------------------------------------------------------------------
    // Text messages
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "text of the announced size ⇨ passes, and is counted as checked" )
    void textOfTheAnnouncedSize_passes()
    {
        gate.header( header( TEXT, EXACT, 95 ) );

        MessageGate.Verdict verdict = gate.text( 95 );

        assertThat( verdict.problem() ).isNull();
        assertThat( verdict.refused() ).isFalse();
        assertThat( gate.checked() ).isEqualTo( 1 );
        assertThat( gate.mismatches() ).isZero();
    }

    @Test
    @DisplayName( "text shorter or longer than announced ⇨ refused, counted, the two sizes given" )
    void textOfAnotherSize_isRefused()
    {
        gate.header( header( TEXT, EXACT, 100 ) );
        MessageGate.Verdict shorter = gate.text( 95 );
        gate.header( header( TEXT, EXACT, 100 ) );
        MessageGate.Verdict longer = gate.text( 101 );

        assertThat( shorter.refused() ).isTrue();
        assertThat( shorter.problem() ).isEqualTo( "announced 100 bytes, received 95" );
        assertThat( longer.refused() ).isTrue();
        assertThat( longer.problem() ).isEqualTo( "announced 100 bytes, received 101" );
        assertThat( gate.checked() ).isEqualTo( 2 );
        assertThat( gate.mismatches() ).isEqualTo( 2 );
    }

    @Test
    @DisplayName( "the structure file arrives as a text under a BINARY_FILE header — estimated, then exact ⇨ the exact one is what it is held against" )
    void structureFile_estimatedThenExact()
    {
        // As measured: 198 867 estimated, then 198 383 exact, then a text of 198 383 bytes.
        gate.header( header( FILE, ESTIMATED, 198_867 ) );
        gate.header( header( FILE, EXACT, 198_383 ) );
        assertThat( gate.text( 198_383 ).refused() ).isFalse();

        gate.header( header( FILE, ESTIMATED, 198_867 ) );
        gate.header( header( FILE, EXACT, 198_383 ) );
        assertThat( gate.text( 198_003 ).refused() ).as( "its number of characters is not its size" ).isTrue();

        assertThat( gate.checked() ).isEqualTo( 2 );
        assertThat( gate.mismatches() ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "an estimated header announces no exact size ⇨ the text passes, nothing is compared" )
    void estimatedHeader_isNotHeldAgainstTheText()
    {
        gate.header( header( FILE, ESTIMATED, 1_000 ) );

        assertThat( gate.text( 10 ).refused() ).isFalse();
        // The document does not say which bit is "the first": any flag is read as "estimated".
        gate.header( header( TEXT, 0x80, 1_000 ) );
        assertThat( gate.text( 10 ).refused() ).isFalse();
        assertThat( gate.checked() ).isZero();
        assertThat( gate.mismatches() ).isZero();
    }

    @Test
    @DisplayName( "text without any header before it ⇨ refused" )
    void textWithoutAHeader_isRefused()
    {
        MessageGate.Verdict verdict = gate.text( 95 );

        assertThat( verdict.refused() ).isTrue();
        assertThat( verdict.problem() ).isEqualTo( "no header was received before it" );
        assertThat( gate.mismatches() ).isEqualTo( 1 );
        assertThat( gate.checked() ).isZero();
    }

    @Test
    @DisplayName( "a second text after the same header has no header of its own ⇨ refused, even with the announced size" )
    void secondTextAfterTheSameHeader_isRefused()
    {
        gate.header( header( TEXT, EXACT, 95 ) );
        assertThat( gate.text( 95 ).refused() ).isFalse();

        MessageGate.Verdict second = gate.text( 95 );

        assertThat( second.refused() ).isTrue();
        assertThat( second.problem() ).contains( "already used" );
        assertThat( gate.mismatches() ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "text after a header that announced a table of states ⇨ refused, even with the announced size" )
    void textAnnouncedAsSomethingElse_isRefused()
    {
        gate.header( header( VALUES, EXACT, 24 ) );

        MessageGate.Verdict verdict = gate.text( 24 );

        assertThat( verdict.refused() ).isTrue();
        assertThat( verdict.problem() ).contains( "something else than a text" );
    }

    @Test
    @DisplayName( "one header, one message — whatever their kinds: a table after a text's header, a text after a table's header" )
    void oneHeaderOneMessage_acrossKinds()
    {
        gate.header( header( TEXT, EXACT, 24 ) );
        assertThat( gate.text( 24 ).refused() ).isFalse();
        assertThat( gate.binary( 24 ).problem() ).as( "the header was the text's" ).contains( "already used" );

        gate.header( header( VALUES, EXACT, 24 ) );
        assertThat( gate.binary( 24 ).refused() ).isFalse();
        assertThat( gate.text( 24 ).problem() ).as( "the header was the table's" ).contains( "already used" );
    }

    @Test
    @DisplayName( "header-check=observe ⇨ the same texts are let through, and counted all the same" )
    void observeMode_letsThroughAndCounts()
    {
        gate.enforce( false );

        MessageGate.Verdict withoutHeader = gate.text( 95 );
        gate.header( header( TEXT, EXACT, 100 ) );
        MessageGate.Verdict anotherSize = gate.text( 95 );
        MessageGate.Verdict second      = gate.text( 100 );

        assertThat( withoutHeader.refused() ).isFalse();
        assertThat( anotherSize.refused() ).isFalse();
        assertThat( second.refused() ).isFalse();
        assertThat( withoutHeader.problem() ).isNotNull();
        assertThat( anotherSize.problem() ).isNotNull();
        assertThat( second.problem() ).isNotNull();
        assertThat( gate.mismatches() ).isEqualTo( 3 );
    }

    // ---------------------------------------------------------------------
    // Binary payloads (their decoding is in BinaryStatesDecoderTest)
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "binary payload: the announced size passes; another size is refused in enforce, let through in observe" )
    void binaryPayload_sizeRule()
    {
        gate.header( header( VALUES, EXACT, 48 ) );
        assertThat( gate.binary( 48 ).refused() ).isFalse();

        gate.header( header( VALUES, EXACT, 48 ) );
        MessageGate.Verdict cut = gate.binary( 24 );
        assertThat( cut.refused() ).isTrue();
        assertThat( cut.problem() ).isEqualTo( "announced 48 bytes, received 24" );

        gate.enforce( false );
        gate.header( header( VALUES, EXACT, 48 ) );
        assertThat( gate.binary( 24 ).refused() ).isFalse();
        assertThat( gate.checked() ).isEqualTo( 3 );
        assertThat( gate.mismatches() ).isEqualTo( 2 );
    }

    @Test
    @DisplayName( "binary payload without any header ⇨ refused whatever the setting: there is no type to decode it with" )
    void binaryWithoutAHeader_isAlwaysRefused()
    {
        gate.enforce( false );

        MessageGate.Verdict verdict = gate.binary( 24 );

        assertThat( verdict.refused() ).isTrue();
        assertThat( verdict.problem() ).isEqualTo( "no header was received before it" );
        assertThat( gate.current() ).isNull();
    }

    // ---------------------------------------------------------------------
    // The header in hand
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "reset() ⇨ the header in hand is forgotten: the message that follows has no header" )
    void reset_forgetsTheHeader()
    {
        gate.header( header( TEXT, EXACT, 95 ) );
        gate.reset();

        assertThat( gate.current() ).isNull();
        assertThat( gate.text( 95 ).problem() ).isEqualTo( "no header was received before it" );
    }

    @Test
    @DisplayName( "a frame that cannot be read as a header leaves no header in hand" )
    void unreadableHeaderFrame_leavesNoHeader()
    {
        gate.header( header( TEXT, EXACT, 95 ) );
        gate.header( new byte[]{ 0x02, 0, 0, 0, 95, 0, 0, 0 } );       // does not start with 0x03

        assertThat( gate.current() ).isNull();
        assertThat( gate.text( 95 ).refused() ).isTrue();
    }

    @Test
    @DisplayName( "a header alone (keepalive answer, length 0) between two messages disturbs nothing" )
    void headerOnlyMessage_betweenTwoMessages()
    {
        gate.header( header( TEXT, EXACT, 95 ) );
        assertThat( gate.text( 95 ).refused() ).isFalse();
        gate.header( header( KEEPALIVE, EXACT, 0 ) );
        gate.header( header( VALUES, EXACT, 24 ) );
        assertThat( gate.binary( 24 ).refused() ).isFalse();

        assertThat( gate.mismatches() ).isZero();
    }

    // ---------------------------------------------------------------------
    // A message dropped by the transport
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "dropped past the length its header announced ⇨ a mismatch like any other; dropped past the ceiling ⇨ not one" )
    void droppedByTheTransport()
    {
        gate.dropped( true, "a binary message grew past the 24 bytes its header announced" );
        assertThat( gate.mismatches() ).isEqualTo( 1 );

        gate.dropped( false, "a text message grew past 16777216 bytes" );
        assertThat( gate.mismatches() ).isEqualTo( 1 );
    }

    // ---------------------------------------------------------------------
    // What a frame or a text is
    // ---------------------------------------------------------------------

    @Test
    @DisplayName( "isHeader: eight bytes starting with 0x03, nothing else" )
    void isHeader_recognisesAHeader()
    {
        assertThat( MessageGate.isHeader( header( VALUES, EXACT, 24 ) ) ).isTrue();
        assertThat( MessageGate.isHeader( new byte[ 8 ] ) ).as( "eight bytes that do not start with 0x03" ).isFalse();
        assertThat( MessageGate.isHeader( new byte[]{ 0x03, 2, 0, 0, 24, 0, 0 } ) ).as( "seven bytes" ).isFalse();
        assertThat( MessageGate.isHeader( new byte[ 24 ] ) ).isFalse();
        assertThat( MessageGate.isHeader( null ) ).isFalse();
    }

    @Test
    @DisplayName( "exactLengthAnnounced: the length of an exact header, as the unsigned number it is; -1 for anything else" )
    void exactLengthAnnounced_readsTheLength()
    {
        assertThat( MessageGate.exactLengthAnnounced( header( TEXT, EXACT, 198_383 ) ) ).isEqualTo( 198_383L );
        assertThat( MessageGate.exactLengthAnnounced( header( KEEPALIVE, EXACT, 0 ) ) ).isZero();
        // 0xFFFFFFF0 on the wire: -16 as a Java int, 4 294 967 280 for the Miniserver.
        assertThat( MessageGate.exactLengthAnnounced( header( VALUES, EXACT, -16 ) ) ).isEqualTo( 4_294_967_280L );
        assertThat( MessageGate.exactLengthAnnounced( header( FILE, ESTIMATED, 198_867 ) ) ).as( "estimated" ).isEqualTo( -1 );
        assertThat( MessageGate.exactLengthAnnounced( new byte[ 24 ] ) ).as( "not a header" ).isEqualTo( -1 );
        assertThat( MessageGate.exactLengthAnnounced( null ) ).isEqualTo( -1 );
    }

    @Test
    @DisplayName( "utf8Length: the size of a text in bytes — one to four bytes per character, as the encoder says" )
    void utf8Length_isTheSizeInBytes()
    {
        assertThat( MessageGate.utf8Length( "" ) ).isZero();
        assertThat( MessageGate.utf8Length( "abc" ) ).isEqualTo( 3 );
        assertThat( MessageGate.utf8Length( "é" ) ).isEqualTo( 2 );
        assertThat( MessageGate.utf8Length( "€" ) ).isEqualTo( 3 );
        assertThat( MessageGate.utf8Length( "😀" ) ).as( "one character outside the basic plane: two Java chars, four bytes" ).isEqualTo( 4 );
        assertThat( MessageGate.utf8Length( "Séjour 21,5 °C — Küche" ) )
                .isEqualTo( "Séjour 21,5 °C — Küche".getBytes( StandardCharsets.UTF_8 ).length );

        // Thousands of well-formed texts of every width, against the encoder itself.
        Random random = new Random( 20261129 );
        int[]  samples = { 'a', 'Z', '0', ' ', '"', 0xE9, 0xDF, 0x20AC, 0x4E2D, 0x1F600, 0x10348 };
        for ( int i = 0; i < 2_000; i++ )
        {
            StringBuilder text = new StringBuilder();
            int           size = random.nextInt( 40 );
            for ( int k = 0; k < size; k++ )
            {
                text.appendCodePoint( samples[ random.nextInt( samples.length ) ] );
            }
            assertThat( MessageGate.utf8Length( text ) )
                    .as( "text %d", i )
                    .isEqualTo( text.toString().getBytes( StandardCharsets.UTF_8 ).length );
        }
    }
}
