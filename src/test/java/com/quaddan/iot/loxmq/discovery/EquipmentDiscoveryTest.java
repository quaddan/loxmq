/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.ControlInfo;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.StateRef;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EquipmentDiscoveryTest
{
    private final ObjectMapper json = new ObjectMapper();
    private final HomeAssistantDiscoveryPayload topics = mock( HomeAssistantDiscoveryPayload.class );

    private ObjectNode components( String type, boolean secured, ObjectNode details, StateRef... states )
    {
        when( topics.valueTopic( anyString() ) ).thenAnswer( call -> "values/" + call.getArgument( 0 ) );
        when( topics.commandTopic() ).thenReturn( "command" );
        var control = new ControlInfo( "Control", "Room", "", type, "action", secured, null, -1, null, List.of(), details, 1 );
        return new EquipmentDiscovery( control, List.of( states ), topics ).components();
    }

    @Test
    void protectedAndUnboundedSlidersPreserveFeedbackAndNeverAdvertiseWrites()
    {
        var details = json.createObjectNode().put( "min", 5 ).put( "max", 25 ).put( "step", 0.1 ).put( "format", "%.0f %%" );
        var value = new StateRef( "value", "state" );
        assertThat( components( "Slider", true, details, value ).required( "sensor_value" ).has( "command_topic" ) ).isFalse();
        details.remove( "min" );
        assertThat( components( "Slider", false, details, value ).at( "/sensor_value/unit_of_measurement" ).asText() ).isEqualTo( "%" );
        assertThat( components( "Slider", false, details, value, new StateRef( "value", "second" ) ).isEmpty() ).isTrue();
    }

    @Test
    void onlyConfiguredNfcOutputsAndDiagnosticStatesEnterDiscovery()
    {
        var details = json.createObjectNode();
        details.putObject( "accessOutputs" ).put( "q1", "" ).put( "q3", "Door" ).put( "q7", "Invalid" );
        var offline = new StateRef( "deviceState", "connection" );
        var code = new StateRef( "lastcode", "private" );
        assertThat( components( "NfcCodeTouch", false, details, offline, code ).propertyStream().map( java.util.Map.Entry::getKey ) )
                .containsExactlyInAnyOrder( "binary_sensor_offline", "button_q3" );
        assertThat( components( "NfcCodeTouch", true, details, offline, code ).size() ).isEqualTo( 1 );
        assertThat( components( "Pushbutton", true, details, new StateRef( "active", "a" ) ).size() ).isEqualTo( 1 );
    }

    @Test
    void energyNodeIdentitySurvivesReorderingRenamingAndBothStateReferenceFormats()
    {
        var details = json.createObjectNode().put( "actualFormat", "%.3f kW" );
        var nodes = details.putArray( "nodes" );
        var node = nodes.addObject().put( "uuid", "node-id" ).put( "title", "PV" ).put( "actualEfmState", "actual0" );
        var first = components( "EFM", false, details, new StateRef( "actual0", "uuid-0" ) );
        String key = first.properties().iterator().next().getKey();
        node.put( "title", "Roof" ).put( "actualEfmState", "uuid-2" );
        nodes.insertObject( 0 ).put( "title", "Group without live feedback" );
        var restored = components( "EFM", false, details, new StateRef( "actual1", "UUID-2" ) ).required( key );
        assertThat( restored.required( "name" ).asText() ).isEqualTo( "Roof" );
        assertThat( restored.required( "state_topic" ).asText() ).isEqualTo( "values/uuid-2" );
        nodes.add( node.deepCopy() );
        assertThat( components( "EFM", false, details, new StateRef( "actual1", "uuid-2" ) ).isEmpty() ).isTrue();
    }

    @Test
    void analogSchedulesAndRoomSchedulesKeepDistinctOutputSemantics()
    {
        var details = json.createObjectNode().put( "analog", true ).put( "format", "%.1f °" );
        var value = new StateRef( "value", "feedback" );
        var active = new StateRef( "needsActivation", "confirm" );
        var analog = components( "Daytimer", false, details, value, active );
        assertThat( analog.has( "sensor_value" ) && analog.has( "button_activate" ) ).isTrue();
        var room = components( "IRCV2Daytimer", false, details, value, active );
        assertThat( room.has( "button_activate" ) ).isFalse();
        assertThat( room.at( "/sensor_customTemperature/unit_of_measurement" ).asText() ).isEqualTo( "°F" );
    }
}
