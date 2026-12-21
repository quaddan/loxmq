/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.quaddan.iot.loxmq.discovery;

import com.quaddan.iot.loxmq.miniserver.message.DecodedMessages;
import com.quaddan.iot.loxmq.miniserver.message.TextStatesEvent;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.ColorPicker;
import com.quaddan.iot.loxmq.miniserver.session.SessionState;
import com.quaddan.iot.loxmq.miniserver.session.SessionStateChangedEvent;
import com.quaddan.iot.loxmq.miniserver.session.SessionTracker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ColorLightCommandsTest
{
    private final ColorLightCommands lights = new ColorLightCommands();

    @BeforeEach
    void init()
    {
        lights.discovery = mock( HomeAssistantDiscoveryService.class );
        lights.session = mock( SessionTracker.class );
        when( lights.session.state() ).thenReturn( SessionState.RUNNING );
        select( true );
    }

    private void select( boolean hs )
    {
        when( lights.discovery.selectedPicker( "ctrl/AI2" ) ).thenReturn( new HomeAssistantDiscoveryCatalog.Item(
                "ctrl/AI2", "Strip", "Kitchen", "ColorPickerV2", "light", "state", "", null, "ctrl/AI2",
                null, null, new ColorPicker( hs, 2200, 7000 ), null, List.of(), null, null ) );
    }

    private void feedback( long time, String value )
    {
        lights.onText( new TextStatesEvent( new DecodedMessages.TextStates(
                new DecodedMessages.Header( "", time, "", 3, 1 ), List.of( new DecodedMessages.TextState( "state", value ) ) ) ) );
    }

    private String adjust( String op ) { return lights.resolve( "ctrl/AI2", op ).command(); }

    @Test
    void wallChangesAndRapidHomeAssistantAdjustmentsPreserveTheOtherComponents()
    {
        feedback( 1, "temp(70, 4000)" );
        assertThat( adjust( "hs/192.5,75" ) ).isEqualTo( "hsv(192.5,75,70)" );
        assertThat( adjust( "brightness/38" ) ).isEqualTo( "hsv(192.5,75,38)" );
        feedback( 2, "hsv(192.5,75,70)" );
        assertThat( adjust( "on" ) ).isEqualTo( "hsv(192.5,75,38)" );
        feedback( 3, "hsv(30, 55, 80)" );
        assertThat( adjust( "brightness/25" ) ).isEqualTo( "hsv(30,55,25)" );
        feedback( 4, "temp(60,3000)" );
        assertThat( adjust( "brightness/40" ) ).isEqualTo( "temp(40,3000)" );
        feedback( 5, "temp(40,3000)" );
        assertThat( adjust( "off" ) ).isEqualTo( "temp(0,3000)" );
        feedback( 6, "temp(0,3000)" );
        assertThat( adjust( "on" ) ).isEqualTo( "temp(40,3000)" );
    }

    @Test
    void whiteOnlyBoundsSelectionAndSessionAreEnforced()
    {
        select( false );
        assertThatIllegalArgumentException().isThrownBy( () -> adjust( "brightness/25" ) );
        feedback( 10, "temp(45,3000)" );
        for ( String op : List.of( "hs/1,30", "kelvin/2100", "kelvin/7001", "brightness/NaN", "brightness/101" ) )
        { assertThatIllegalArgumentException().isThrownBy( () -> adjust( op ) ); }
        assertThat( adjust( "kelvin/2700" ) ).isEqualTo( "temp(45,2700)" );
        assertThatIllegalArgumentException().isThrownBy( () -> lights.resolve( "unselected", "on" ) );
        lights.onSession( new SessionStateChangedEvent( SessionState.DISCONNECTED, SessionState.CONNECTING, Instant.ofEpochMilli( 20 ), null ) );
        feedback( 15, "temp(60,5000)" );
        assertThatIllegalArgumentException().isThrownBy( () -> adjust( "on" ) );
        feedback( 25, "temp(70,6500)" );
        feedback( 30, "invalid" );
        assertThatIllegalArgumentException().isThrownBy( () -> adjust( "brightness/50" ) );
    }
}
