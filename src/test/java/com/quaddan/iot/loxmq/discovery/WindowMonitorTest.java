/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.MonitoredOpening;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.StateRef;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WindowMonitorTest
{
    private static final List< StateRef > STATES = List.of( new StateRef( "windowStates", "TEXT" ), new StateRef( "numOpen", "COUNT" ) );
    private static final MonitoredOpening DOOR = new MonitoredOpening( "door", "Front door", "", "" );
    private static final MonitoredOpening ROOF = new MonitoredOpening( "", "Window", "room", "Roof" );

    @Test
    void stableEntitiesFollowTheirNewOffsetsAfterReorderingAndRenaming()
    {
        var before = WindowMonitor.from( List.of( DOOR, ROOF ), STATES, true );
        var renamed = new MonitoredOpening( "DOOR", "Back door", "", "" );
        var after = WindowMonitor.from( List.of( ROOF, renamed ), STATES, true );
        assertThat( before.textUuid() ).isEqualTo( "text" );
        assertThat( after.openings() ).extracting( WindowMonitor.Opening::key )
                .containsExactly( before.openings().get( 1 ).key(), before.openings().getFirst().key() );
        assertThat( after.openings().get( 1 ).name() ).isEqualTo( "Back door" );
        assertThat( after.openings().get( 1 ).index() ).isEqualTo( 1 );
    }

    @Test
    void ambiguousOrEmptyMetadataDoesNotShiftLaterOpenings()
    {
        var unnamed = new MonitoredOpening( "", "", "", "" );
        var monitor = WindowMonitor.from( List.of( DOOR, unnamed, DOOR, ROOF ), STATES, true );
        assertThat( monitor.positions() ).isEqualTo( 4 );
        assertThat( monitor.openings() ).singleElement().satisfies( opening ->
        {
            assertThat( opening.name() ).isEqualTo( "Window · Roof" );
            assertThat( opening.index() ).isEqualTo( 3 );
        } );
    }

    @Test
    void onlyUnambiguousCountersAreExposedEvenWithoutTextDecoding()
    {
        var states = new java.util.ArrayList<>( STATES );
        for ( String name : List.of( "numClosed", "numTilted", "numOffline", "numLocked", "numUnlocked" ) )
        { states.add( new StateRef( name, name ) ); }
        states.add( new StateRef( "numClosed", "other" ) );
        states.add( new StateRef( "numOffline", "numOffline" ) );
        states.add( new StateRef( "jLocked", "lock" ) );
        var monitor = WindowMonitor.from( List.of( DOOR ), states, false );
        assertThat( monitor.textUuid() ).isEmpty();
        assertThat( monitor.openings() ).isEmpty();
        assertThat( monitor.counters() ).extracting( StateRef::name )
                .containsExactly( "numOpen", "numTilted", "numOffline", "numLocked", "numUnlocked" );
        assertThat( WindowMonitor.from( List.of( DOOR ), List.of( new StateRef( "windowStates", "invalid/#" ) ), true ).openings() ).isEmpty();
    }
}
