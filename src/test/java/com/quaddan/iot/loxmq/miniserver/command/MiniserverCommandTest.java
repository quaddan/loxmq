/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.command;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What is refused in a command before it is sent to the Miniserver — and,
 * just as important, what is not: a control may be addressed by its name, and
 * a value may be free text.
 */
class MiniserverCommandTest
{
    // ------------------------------------------------------------------ command

    @Test
    @DisplayName( "usual commands are accepted: UUID, sub-control, name of a control, number, free text" )
    void usualCommandsAreAccepted()
    {
        assertThat( new MiniserverCommand( "1072755d-024f-4540-ffff112233445566", "on" ).problem() ).isNull();
        assertThat( new MiniserverCommand( "1072755d-024f-4540-ffff112233445566/AI1", "42.5" ).problem() ).isNull();
        assertThat( new MiniserverCommand( "Lumière séjour", "pulse" ).problem() ).isNull();
        assertThat( new MiniserverCommand( "VTI-Message", "Bonjour à tous ; il est 12:00 (ok)" ).problem() ).isNull();
    }

    @Test
    @DisplayName( "a value may hold a line break: only the NUL, which ends the encrypted command, is refused in it" )
    void aValueMayHoldALineBreak()
    {
        assertThat( new MiniserverCommand( "VTI-Message", "line 1\nline 2" ).problem() ).isNull();
        assertThat( new MiniserverCommand( "VTI-Message", "cut\u0000off" ).problem() )
                .isEqualTo( "command contains a NUL character" );
    }

    @Test
    @DisplayName( "missing or blank uuid / command are refused" )
    void missingPartsAreRefused()
    {
        assertThat( new MiniserverCommand( null, "on" ).problem() ).isEqualTo( "uuid is missing" );
        assertThat( new MiniserverCommand( "  ", "on" ).problem() ).isEqualTo( "uuid is missing" );
        assertThat( new MiniserverCommand( "abc", null ).problem() ).isEqualTo( "command is missing" );
        assertThat( new MiniserverCommand( "abc", " " ).problem() ).isEqualTo( "command is missing" );
    }

    @Test
    @DisplayName( "a control character in the uuid is refused — no control has such an address" )
    void controlCharacterInTheAddressIsRefused()
    {
        assertThat( new MiniserverCommand( "abc\ndef", "on" ).problem() ).isEqualTo( "uuid contains a control character" );
        assertThat( new MiniserverCommand( "abc\u0000", "on" ).problem() ).isEqualTo( "uuid contains a control character" );
        assertThat( new MiniserverCommand( "abc\u001b[2J", "on" ).problem() ).isEqualTo( "uuid contains a control character" );
    }

    // ------------------------------------------------------------------ api set

    @Test
    @DisplayName( "API SET: a complete command is accepted, an empty value too" )
    void apiSet_completeIsAccepted()
    {
        assertThat( new MiniserverApiConnectorSetCommand( "VTI-LumiereBureau", "Lico", "Lc1", "Pulse" ).problem() ).isNull();
        assertThat( new MiniserverApiConnectorSetCommand( "VTI-LumiereBureau", "Lico", "Lc1", "" ).problem() ).isNull();
    }

    @Test
    @DisplayName( "API SET: every part must be given — a missing one would be sent as the word \"null\"" )
    void apiSet_missingPartsAreRefused()
    {
        assertThat( new MiniserverApiConnectorSetCommand( null, "Lico", "Lc1", "Pulse" ).problem() )
                .isEqualTo( "virtual_input_text is missing" );
        assertThat( new MiniserverApiConnectorSetCommand( "VTI", null, "Lc1", "Pulse" ).problem() )
                .isEqualTo( "function_block is missing" );
        assertThat( new MiniserverApiConnectorSetCommand( "VTI", "Lico", " ", "Pulse" ).problem() )
                .isEqualTo( "input is missing" );
        assertThat( new MiniserverApiConnectorSetCommand( "VTI", "Lico", "Lc1", null ).problem() )
                .isEqualTo( "value is missing" );
    }

    @Test
    @DisplayName( "API SET: control character in an address part, NUL in the value ⇒ refused" )
    void apiSet_controlCharactersAreRefused()
    {
        assertThat( new MiniserverApiConnectorSetCommand( "VTI\r\n", "Lico", "Lc1", "Pulse" ).problem() )
                .isEqualTo( "virtual_input_text contains a control character" );
        assertThat( new MiniserverApiConnectorSetCommand( "VTI", "Li\tco", "Lc1", "Pulse" ).problem() )
                .isEqualTo( "function_block contains a control character" );
        assertThat( new MiniserverApiConnectorSetCommand( "VTI", "Lico", "Lc1", "a\u0000b" ).problem() )
                .isEqualTo( "value contains a NUL character" );
    }
}
