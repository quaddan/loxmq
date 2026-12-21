/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.message.DecodedMessages;
import com.quaddan.iot.loxmq.miniserver.message.TextStatesEvent;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.CommandSurface;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.ControlInfo;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.IndexedControls;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.StateRef;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.Topology;
import jakarta.enterprise.event.Event;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class HomeAssistantDiscoveryCatalogTest
{
    @Test
    @SuppressWarnings( "unchecked" )
    void scenesUseCompleteListsAndStableMoodIdsEvenWhenTextArrivesBeforeStructure()
    {
        var catalog = new HomeAssistantDiscoveryCatalog();
        catalog.updated = mock( Event.class );
        catalog.config = mock( LoxoneConfig.class, org.mockito.Mockito.RETURNS_DEEP_STUBS );
        org.mockito.Mockito.when( catalog.config.miniserver().statesToDecode() ).thenReturn( List.of( 2, 3 ) );
        catalog.json = new ObjectMapper();
        var ctrl = new ControlInfo( "Lighting", "Salon", "", "LightControllerV2", "ctrl" );
        var other = new ControlInfo( "Lighting", "Kitchen", "", "LightControllerV2", "other" );
        var surface = new CommandSurface( new Topology( List.of(), List.of(), List.of( ctrl, other ) ),
                Map.of( "ctrl", List.of( new StateRef( "moodList", "moods" ) ),
                        "other", List.of( new StateRef( "moodList", "other-moods" ) ) ) );
        sendMoods( catalog, "[{\"id\":7,\"name\":\"Reading\"}]" );
        catalog.onIndexed( new IndexedControls( surface, Map.of() ) );
        String scene = "scene:ctrl:7";
        assertThat( catalog.snapshot().items().get( scene ).action() ).isEqualTo( "ctrl" );
        assertThat( catalog.snapshot().awaitingList( "scene:other:7" ) ).isTrue();
        sendMoods( catalog, "[{\"id\":7}]" );
        assertThat( catalog.snapshot().items().get( scene ).name() ).endsWith( "Reading" );
        sendMoods( catalog, "[{\"id\":7,\"name\":\"Lecture\"}]" );
        assertThat( catalog.snapshot().items().get( scene ).name() ).endsWith( "Lecture" );
        sendMoods( catalog, "[]" );
        assertThat( catalog.snapshot().items() ).doesNotContainKey( scene );
        assertThat( catalog.snapshot().awaitingList( scene ) ).isFalse();
    }

    @Test
    @SuppressWarnings( "unchecked" )
    void coversRequirePositionAndOnlyBlindsExposeUnambiguousSlatFeedback()
    {
        var catalog = new HomeAssistantDiscoveryCatalog();
        catalog.updated = mock( Event.class );
        var controls = new java.util.ArrayList<ControlInfo>();
        var states = new java.util.HashMap<String, List<StateRef>>();
        for ( String id : List.of( "blind", "shutter", "curtain", "generic", "no-tilt", "shared", "ambiguous",
                                   "missing", "ambiguous-position", "secured", "unsafe{{address}}" ) )
        {
            int animation = switch ( id )
            {
                case "shutter" -> 1;
                case "curtain" -> 4;
                case "generic" -> -1;
                default -> 0;
            };
            controls.add( new ControlInfo( id, "Room", "", "Jalousie", id, "secured".equals( id ), null, animation, null, List.of() ) );
            var position = new StateRef( "position", "position-id" );
            var tilt = new StateRef( "shadePosition", "tilt-id" );
            states.put( id, switch ( id )
            {
                case "missing" -> List.of( tilt );
                case "no-tilt" -> List.of( position );
                case "shared" -> List.of( position, new StateRef( "shadePosition", "position-id" ) );
                case "ambiguous" -> List.of( position, tilt, new StateRef( "shadePosition", "other" ) );
                case "ambiguous-position" -> List.of( position, new StateRef( "position", "other" ) );
                default -> List.of( position, tilt );
            } );
        }
        catalog.onIndexed( new IndexedControls( new CommandSurface( new Topology( List.of(), List.of(), controls ), states ), Map.of() ) );
        var items = catalog.snapshot().items();
        assertThat( items.get( "blind" ).cover().tiltUuid() ).isEqualTo( "tilt-id" );
        assertThat( items.get( "shutter" ).cover().deviceClass() ).isEqualTo( "shutter" );
        assertThat( items.get( "curtain" ).cover().deviceClass() ).isEqualTo( "curtain" );
        for ( String id : List.of( "shutter", "curtain", "generic", "no-tilt", "ambiguous", "shared" ) )
        {
            assertThat( items.get( id ).platform() ).isEqualTo( "cover" );
            assertThat( items.get( id ).cover().tiltUuid() ).isNull();
        }
        assertThat( items.get( "secured" ).reason() ).isEqualTo( "secured-cover" );
        assertThat( items.get( "missing" ).reason() ).isEqualTo( "missing-state" );
        assertThat( items.get( "ambiguous-position" ).reason() ).isEqualTo( "ambiguous-state" );
        assertThat( items.get( "unsafe{{address}}" ).reason() ).isEqualTo( "invalid-address" );
    }

    @Test
    @SuppressWarnings( "unchecked" )
    void metersCanExposeOneReadingWhenOtherStatesAreMissingOrAmbiguous()
    {
        var catalog = new HomeAssistantDiscoveryCatalog();
        catalog.updated = mock( Event.class );
        var meter = new ControlInfo( "Meter", "Room", "", "Meter", "meter" );
        var topology = new Topology( List.of(), List.of(), List.of( meter ) );
        var states = List.of( new StateRef( "actual", "power1", "W" ), new StateRef( "actual", "power2", "W" ),
                new StateRef( "total", "ENERGY", "" ), new StateRef( "totalDay", "+", "Wh" ),
                new StateRef( "jLocked", "lock" ) );
        catalog.onIndexed( new IndexedControls( new CommandSurface( topology, Map.of( "meter", states ) ), Map.of() ) );
        assertThat( catalog.snapshot().items().get( "meter" ).readings() )
                .containsExactly( new StateRef( "total", "energy", "" ) );
        catalog.onIndexed( new IndexedControls( new CommandSurface( topology, Map.of() ), Map.of() ) );
        assertThat( catalog.snapshot().items().get( "meter" ).supported() ).isFalse();
    }

    @Test
    @SuppressWarnings( "unchecked" )
    void centralControlsExposeGroupActionsWithoutFeedbackAndExcludeSecuredControls()
    {
        var catalog = new HomeAssistantDiscoveryCatalog();
        catalog.updated = mock( Event.class );
        for ( String type : List.of( "CentralGate", "CentralJalousie", "CentralLightController" ) )
        {
            var controls = List.of( new ControlInfo( "Group", "Room", "", type, "central" ),
                    new ControlInfo( "Protected", "Room", "", type, "secured", true ),
                    new ControlInfo( "Invalid", "Room", "", type, "bad\naddress" ) );
            var surface = new CommandSurface( new Topology( List.of(), List.of(), controls ), Map.of() );
            catalog.onIndexed( new IndexedControls( surface, Map.of() ) );
            var items = catalog.snapshot().items();
            assertThat( items.get( "central" ).platform() ).isEqualTo( "button" );
            assertThat( items.get( "central" ).stateUuid() ).isEmpty();
            assertThat( items.get( "secured" ).reason() ).isEqualTo( "secured-central" );
            assertThat( items.get( "bad\naddress" ).reason() ).isEqualTo( "invalid-address" );
        }
    }

    @Test
    @SuppressWarnings( "unchecked" )
    void gatesUseTheirOwnAnimationClassesAndExcludeSecuredControls()
    {
        var catalog = new HomeAssistantDiscoveryCatalog();
        catalog.updated = mock( Event.class );
        var controls = java.util.stream.IntStream.rangeClosed( 0, 6 )
                .mapToObj( animation -> new ControlInfo( "Gate", "", "", "Gate", "g" + animation,
                        animation == 6, null, animation, null, List.of() ) ).toList();
        var states = new java.util.HashMap< String, List< StateRef > >();
        for ( var gate : controls ) { states.put( gate.uuid(), List.of( new StateRef( "position", "position" ) ) ); }
        catalog.onIndexed( new IndexedControls( new CommandSurface( new Topology( List.of(), List.of(), controls ), states ), Map.of() ) );
        var items = catalog.snapshot().items();
        assertThat( items.get( "g0" ).cover().deviceClass() ).isEqualTo( "garage" );
        assertThat( items.get( "g3" ).cover().deviceClass() ).isEqualTo( "gate" );
        assertThat( items.get( "g5" ).cover().deviceClass() ).isEqualTo( "door" );
        assertThat( items.get( "g6" ).reason() ).isEqualTo( "secured-cover" );
    }

    private static void sendMoods( HomeAssistantDiscoveryCatalog catalog, String text )
    {
        catalog.onText( new TextStatesEvent( new DecodedMessages.TextStates( null,
                List.of( new DecodedMessages.TextState( "moods", text ) ) ) ) );
    }

    @Test
    @SuppressWarnings( "unchecked" )
    void secureAndAmbiguousSwitchesAreExcludedAndAnEmptyReloadKeepsTheLastCatalogue()
    {
        var catalog = new HomeAssistantDiscoveryCatalog();
        catalog.updated = mock( Event.class );
        var controls = List.of(
                new ControlInfo( "Safe", "Room", "", "Switch", "safe" ),
                new ControlInfo( "Secure", "Room", "", "Switch", "secure", true ),
                new ControlInfo( "Ambiguous", "Room", "", "Switch", "ambiguous" ),
                new ControlInfo( "Missing", "Room", "", "InfoOnlyAnalog", "missing" ) );
        Map< String, List< StateRef > > states = Map.of(
                "safe", List.of( new StateRef( "active", "state" ) ),
                "secure", List.of( new StateRef( "active", "state" ) ),
                "ambiguous", List.of( new StateRef( "active", "one" ), new StateRef( "active", "two" ) ) );
        catalog.onIndexed( new IndexedControls( new CommandSurface( new Topology( List.of(), List.of(), controls ), states ), Map.of() ) );
        var snapshot = catalog.snapshot();
        assertThat( snapshot.items().get( "safe" ).supported() ).isTrue();
        assertThat( snapshot.items().get( "secure" ).reason() ).isEqualTo( "secured-switch" );
        assertThat( snapshot.items().get( "ambiguous" ).reason() ).isEqualTo( "ambiguous-state" );
        assertThat( snapshot.items().get( "missing" ).reason() ).isEqualTo( "missing-state" );
        catalog.onIndexed( new IndexedControls( CommandSurface.empty(), Map.of() ) );
        assertThat( catalog.snapshot() ).isSameAs( snapshot );
    }
}
