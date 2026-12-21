/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.quaddan.iot.loxmq.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quaddan.iot.loxmq.discovery.HomeAssistantDiscoveryCatalog.Item;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@QuarkusTest
class HomeAssistantDiscoveryPayloadTest
{
    @Inject HomeAssistantDiscoveryPayload publisher;
    @Inject ObjectMapper json;

    @Test
    void tunableWhitePublishesOnlyBrightnessAndKelvinControls() throws Exception
    {
        var picker = new com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.ColorPicker( false, 2200, 6700 );
        Item item = new Item( "action/AI2", "Light", "Kitchen", "ColorPickerV2", "light", "state-id", "",
                              null, "action/AI2", null, null, picker, null, java.util.List.of(), null, null );
        var component = json.readTree( publisher.build( item, false ) ).at( "/components/color" );
        assertThat( component.get( "state_topic" ).asText() ).endsWith( "/type_3/state-id" );
        assertThat( component.get( "color_temp_kelvin" ).asBoolean() ).isTrue();
        assertThat( component.get( "color_temp_command_topic" ) ).isEqualTo( component.get( "brightness_command_topic" ) );
        assertThat( component.has( "hs_command_topic" ) ).isFalse();
        assertThat( component.has( "hs_state_topic" ) ).isFalse();
    }

    @Test
    void switchUsesDifferentCommandAndFeedbackAddresses() throws Exception
    {
        Item lamp = new Item( "action/channel", "Lamp", "Kitchen", "Switch", "switch", "state-id", "", null );
        var config = json.readTree( publisher.build( lamp, false ) );
        var component = config.at( "/components/active" );
        assertThat( component.get( "state_topic" ).asText() ).endsWith( "/state-id" );
        assertThat( component.get( "state_on" ).asText() ).isEqualTo( "1.0" );
        assertThat( component.get( "retain" ).booleanValue() ).isFalse();
        var command = json.readTree( component.get( "payload_on" ).asText() );
        assertThat( command.get( "uuid" ).asText() ).isEqualTo( "action/channel" );
        assertThat( command.get( "command" ).asText() ).isEqualTo( "on" );
        assertThat( publisher.topic( "homeassistant", lamp.id() ).split( "/" ) ).hasSize( 4 );
    }

    @Test
    void renamingOrChangingTheWindowClassKeepsItsIdentity() throws Exception
    {
        Item contact = new Item( "contact", "Old", "Room", "InfoOnlyDigital", "binary_sensor", "state", "", null );
        Item renamed = new Item( "contact", "New", "Kitchen", "InfoOnlyDigital", "binary_sensor", "state", "", null );
        var before = json.readTree( publisher.build( contact, false ) ).at( "/components/active" );
        var after = json.readTree( publisher.build( renamed, true ) ).at( "/components/active" );
        assertThat( after.get( "unique_id" ) ).isEqualTo( before.get( "unique_id" ) );
        assertThat( before.has( "device_class" ) ).isFalse();
        assertThat( after.get( "device_class" ).asText() ).isEqualTo( "window" );
        assertThat( after.has( "command_topic" ) ).isFalse();
    }
}
