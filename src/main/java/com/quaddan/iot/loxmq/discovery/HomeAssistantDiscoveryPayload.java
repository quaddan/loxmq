/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.discovery.HomeAssistantDiscoveryCatalog.Item;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;

/** Home Assistant device discovery messages. State and command traffic use the existing LoxMQ topics. */
@ApplicationScoped
public class HomeAssistantDiscoveryPayload
{
    @Inject
    LoxoneConfig config;

    public String topic( String prefix, String id )
    {
        return prefix + topicSuffix( config.miniserver().app().id(), id );
    }

    static String topicSuffix( String installation, String id )
    {
        return "/device/" + identifier( installation, id ) + "/config";
    }

    private static String identifier( String installation, String id )
    {
        // uuidAction may contain a slash (sub-control channel). URL-safe Base64 preserves
        // the complete address and produces a single legal MQTT discovery object_id.
        String control = Base64.getUrlEncoder().withoutPadding().encodeToString( id.getBytes( StandardCharsets.UTF_8 ) );
        return "loxmq_" + installation + "_" + control;
    }

    public String stateTopic( Item item )
    {
        if ( item.stateUuid().isEmpty() ) { return null; }
        var topics = config.transport().topics().publish();
        return ( item.picker() == null && item.monitor() == null ? topics.valueStates() : topics.textStates() ).topic() + "/" + item.stateUuid();
    }

    String textTopic( String uuid )
    {
        return config.transport().topics().publish().textStates().topic() + "/" + uuid;
    }

    String valueTopic( String uuid )
    {
        return config.transport().topics().publish().valueStates().topic() + "/" + uuid;
    }

    public String tiltTopic( Item item )
    {
        return item.cover() != null && item.cover().tiltUuid() != null
                ? config.transport().topics().publish().valueStates().topic() + "/" + item.cover().tiltUuid() : null;
    }

    public String commandTopic()
    {
        return config.transport().topics().subscribe().command().topic();
    }

    public String build( Item item, boolean window )
    {
        return build( item, window, Set.of() );
    }

    String build( Item item, boolean window, Set< String > knownComponents )
    {
        ObjectNode root = device( item, window );
        var components = (ObjectNode) root.required( "components" );
        // A platform-only declaration removes an entity while keeping the rest of the device.
        knownComponents.stream().sorted().filter( key -> !components.has( key ) ).forEach( key ->
        {
            String platform = key.startsWith( "button_" ) ? "button" : key.startsWith( "number_" ) ? "number"
                    : key.startsWith( "binary_sensor_" ) ? "binary_sensor" : "sensor";
            components.putObject( key ).put( "platform", platform );
        } );
        return root.toString();
    }

    private ObjectNode device( Item item, boolean window )
    {
        if ( !item.supported() )
        { throw new IllegalArgumentException( "Unsupported control: " + item.id() ); }
        String id = identifier( config.miniserver().app().id(), item.id() );
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ObjectNode device = root.putObject( "device" );
        device.putArray( "identifiers" ).add( id );
        device.put( "name", item.name() );
        if ( !item.room().isBlank() && !"UNKNOWN".equals( item.room() ) )
        { device.put( "suggested_area", item.room() ); }
        root.putObject( "origin" ).put( "name", "LoxMQ" );

        if ( item.entities() != null )
        {
            var components = item.entities().deepCopy();
            components.properties().forEach( entry -> ( (ObjectNode) entry.getValue() ).put( "unique_id", id + "_" + entry.getKey() ) );
            root.set( "components", components );
            availability( root );
            return root;
        }

        if ( "button".equals( item.platform() ) )
        {
            var components = root.putObject( "components" );
            for ( CentralButton button : CentralButton.forType( item.type() ) )
            {
                String role = "button_" + button.command().toLowerCase( Locale.ROOT );
                components.putObject( role ).put( "platform", "button" ).put( "name", button.name() )
                        .put( "unique_id", id + "_" + role ).put( "command_topic", commandTopic() )
                        .put( "payload_press", command( item.action(), button.command() ) ).put( "retain", false );
            }
            availability( root );
            return root;
        }

        if ( item.monitor() != null )
        {
            var components = root.putObject( "components" );
            for ( var counter : item.monitor().counters() )
            {
                String role = counter.name();
                components.putObject( role ).put( "platform", "sensor" ).put( "unique_id", id + "_" + role )
                        .put( "name", role.substring( 3 ) ).put( "state_class", "measurement" )
                        .put( "suggested_display_precision", 0 ).put( "state_topic", valueTopic( counter.uuid() ) );
            }
            for ( var opening : item.monitor().openings() )
            {
                components.putObject( opening.key() ).put( "platform", "sensor" ).put( "name", opening.name() )
                        .put( "unique_id", id + "_" + opening.key() ).put( "state_topic", stateTopic( item ) )
                        .put( "value_template", item.monitor().stateTemplate( opening ) );
            }
            availability( root );
            return root;
        }

        if ( item.thermostat() != null )
        {
            thermostat( root.putObject( "components" ), item, id );
            availability( root );
            return root;
        }

        if ( !item.readings().isEmpty() )
        {
            var components = root.putObject( "components" );
            for ( var reading : item.readings() )
            {
                String role = reading.name();
                String unit = reading.meterUnit();
                var sensor = components.putObject( role ).put( "platform", "sensor" )
                        .put( "unique_id", id + "_" + role ).put( "state_topic", valueTopic( reading.uuid() ) )
                        .put( "name", meterName( role ) )
                        .put( "state_class", role.startsWith( "total" ) ? "total_increasing" : "measurement" );
                if ( !unit.isEmpty() ) { sensor.put( "unit_of_measurement", unit ); }
                if ( role.equals( "actual" ) && Set.of( "W", "kW", "MW" ).contains( unit ) )
                { sensor.put( "device_class", "power" ); }
                if ( role.startsWith( "total" ) && Set.of( "Wh", "kWh", "MWh" ).contains( unit ) )
                { sensor.put( "device_class", "energy" ); }
            }
            availability( root );
            return root;
        }

        String role = switch ( item.platform() )
        {
            case "cover" -> "position";
            case "sensor" -> "value";
            case "light" -> item.picker() == null ? "position" : "color";
            case "scene" -> "scene";
            default -> "active";
        };
        ObjectNode component = root.putObject( "components" ).putObject( role );
        component.put( "platform", item.platform() );
        component.put( "unique_id", id + "_" + role );
        component.putNull( "name" ); // The main entity inherits its device's name.
        if ( !item.stateUuid().isEmpty() && item.cover() == null ) { component.put( "state_topic", stateTopic( item ) ); }
        switch ( item.platform() )
        {
            case "cover" -> cover( component, item );
            case "sensor" ->
            {
                if ( !item.unit().isEmpty() )
                { component.put( "unit_of_measurement", item.unit() ); }
            }
            case "binary_sensor" ->
            {
                component.put( "payload_on", "1.0" );
                component.put( "payload_off", "0.0" );
                if ( window )
                { component.put( "device_class", "window" ); }
            }
            case "scene" ->
            {
                component.put( "command_topic", commandTopic() );
                component.put( "payload_on", command( item.action(), "changeTo/" + item.mood() ) );
                component.put( "retain", false );
            }
            case "light" ->
            {
                if ( item.picker() != null )
                {
                    colorLight( component, item );
                    break;
                }
                component.put( "schema", "template" );
                component.put( "command_topic", commandTopic() );
                component.put( "command_off_template", command( item.action(), "off" ) );
                // A plain ON restores the last brightness. A slider value sets a percentage.
                String position = "{{ [1, (brightness * 100 / 255) | round | int] | max if brightness is defined else 'on' }}";
                component.put( "command_on_template", command( item.action(), position ) );
                component.put( "state_template", "{{ 'on' if value | float(0) > 0 else 'off' }}" );
                component.put( "brightness_template", "{{ (value | float(0) * 255 / 100) | round | int }}" );
                component.put( "retain", false );
            }
            case "switch" ->
            {
                component.put( "state_on", "1.0" );
                component.put( "state_off", "0.0" );
                component.put( "command_topic", commandTopic() );
                component.put( "payload_on", command( item.id(), "on" ) );
                component.put( "payload_off", command( item.id(), "off" ) );
                component.put( "retain", false );
            }
            default -> throw new IllegalArgumentException( "Unsupported platform: " + item.platform() );
        }

        availability( component );
        return root;
    }

    private void thermostat( ObjectNode components, Item item, String id )
    {
        var thermostat = item.thermostat();
        var settings = thermostat.settings();
        String mode = settings.heating() ? "heat" : "cool";
        int automatic = settings.heating() ? 1 : 2;
        String modeTemplate = "{% set m = value | float(none) %}"
                + "{{ '" + mode + "' if m in [0,3," + automatic + "," + ( automatic + 3 ) + "] "
                + "else 'off' if m in [-1,1,2,4,5] else '' }}";
        var climate = components.putObject( "thermostat" ).put( "platform", "climate" )
                .put( "unique_id", id + "_thermostat" ).putNull( "name" ).put( "retain", false )
                .put( "temperature_unit", settings.unit() ).put( "temp_step", 0.5 )
                .put( "current_temperature_topic", stateTopic( item ) )
                .put( "temperature_state_topic", valueTopic( thermostat.comfort() ) )
                .put( "mode_state_topic", valueTopic( thermostat.operatingMode() ) ).put( "mode_state_template", modeTemplate );
        climate.putArray( "modes" ).add( "off" ).add( mode );
        if ( settings.comfortWritable() )
        {
            climate.put( "temperature_command_topic", commandTopic() )
                   .put( "temperature_command_template", command( item.action(), settings.comfortCommand() + "/{{ value }}" ) );
        }
        if ( settings.modeWritable() )
        {
            climate.put( "mode_command_topic", commandTopic() )
                   .put( "mode_command_template", command( item.action(), "setOperatingMode/{{ -1 if value == 'off' else " + automatic + " }}" ) );
        }
        components.putObject( "effective_target" ).put( "platform", "sensor" )
                .put( "unique_id", id + "_effective_target" ).put( "name", "Effective target temperature" )
                .put( "device_class", "temperature" ).put( "unit_of_measurement", item.unit() )
                .put( "state_topic", valueTopic( thermostat.effectiveTarget() ) );
    }

    private static String meterName( String role )
    {
        if ( role.equals( "actual" ) ) { return "Current reading"; }
        if ( role.equals( "storage" ) ) { return "Storage level"; }
        String base = role.startsWith( "totalNeg" ) ? "Reverse total" : "Total";
        String period = role.substring( role.startsWith( "totalNeg" ) ? 8 : 5 );
        return period.isEmpty() ? base : base + " (" + period.toLowerCase( Locale.ROOT ) + ")";
    }

    private void availability( ObjectNode component )
    {
        var topics = config.transport().topics();
        var will = topics.will();
        component.put( "availability_mode", "all" );
        ArrayNode availability = component.putArray( "availability" );
        availability.addObject().put( "topic", will.topic() )
                .put( "payload_available", will.messageOnline() ).put( "payload_not_available", will.messageOffline() );
        availability.addObject().put( "topic", topics.publish().miniserverStatus().topic() )
                .put( "value_template", "{{ 'online' if value_json.connected else 'offline' }}" );
    }

    private void cover( ObjectNode component, Item item )
    {
        if ( item.cover().deviceClass() != null ) { component.put( "device_class", item.cover().deviceClass() ); }
        if ( "Gate".equals( item.type() ) )
        {
            // Gate feedback is the fraction open. Reserve 0% for a fully closed gate.
            String position = "{% set p = value | float(-1) %}{{ 0 if p == 0 else [1, (100 * p) | round | int] | max if 0 < p <= 1 else '' }}";
            component.put( "command_topic", commandTopic() ).put( "retain", false )
                     .put( "payload_open", command( item.action(), "open" ) )
                     .put( "payload_close", command( item.action(), "close" ) )
                     .put( "payload_stop", command( item.action(), "stop" ) )
                     .put( "position_topic", stateTopic( item ) ).put( "position_template", position );
            return;
        }
        // Loxone reports the fraction closed. HA expresses both sliders as percent open.
        String percentOpen = "{% set p = value | float(-1) %}{{ ((1 - p) * 100) | round | int if 0 <= p <= 1 else '' }}";
        String command = commandTopic();
        component.put( "command_topic", command ).put( "retain", false )
                 .put( "payload_open", command( item.action(), "FullUp" ) )
                 .put( "payload_close", command( item.action(), "FullDown" ) )
                 .put( "payload_stop", command( item.action(), "stop" ) )
                 .put( "position_topic", stateTopic( item ) ).put( "position_template", percentOpen )
                 .put( "set_position_topic", command )
                 .put( "set_position_template", command( item.action(), "manualPosition/{{ 100 - position | int }}" ) );
        String tilt = tiltTopic( item );
        if ( tilt != null )
        {
            component.put( "tilt_status_topic", tilt ).put( "tilt_status_template", percentOpen )
                     .put( "tilt_command_topic", command )
                     .put( "tilt_command_template", command( item.action(), "manualLamelle/{{ 100 - tilt_position | int }}" ) )
                     .put( "payload_stop_tilt", command( item.action(), "stop" ) );
        }
    }

    private void colorLight( ObjectNode light, Item item )
    {
        String state = stateTopic( item );
        String command = commandTopic();
        String on = colorCommand( item, "on" );
        String off = colorCommand( item, "off" );
        // Each attribute reads the same raw type-3 feedback. Empty output tells HA
        // to ignore a field that belongs to the other color mode.
        String parse = "{% set v = value | trim | replace(' ', '') %}"
                + "{% set hsv = v.startswith('hsv(') and v.endswith(')') %}"
                + "{% set white = v.startswith('temp(') and v.endswith(')') %}"
                + "{% set parts = v[v.find('(')+1:-1].split(',') %}"
                + "{% set level = parts[2] if hsv and parts|length == 3 else parts[0] if white and parts|length == 2 else none %}";
        light.put( "command_topic", command ).put( "retain", false )
             .put( "payload_on", on ).put( "payload_off", off )
             .put( "state_value_template", parse + "{% if is_number(level) %}{% if level|float > 0 %}" + on + "{% else %}" + off + "{% endif %}{% endif %}" )
             .put( "brightness_scale", 100 ).put( "brightness_state_topic", state )
             .put( "brightness_value_template", parse + "{{ level if is_number(level) else '' }}" )
             .put( "brightness_command_topic", command ).put( "brightness_command_template", colorCommand( item, "brightness/{{ value }}" ) )
             .put( "color_mode_state_topic", state ).put( "color_mode_value_template", parse + "{{ 'hs' if hsv else 'color_temp' if white else '' }}" )
             .put( "min_kelvin", item.picker().minKelvin() ).put( "max_kelvin", item.picker().maxKelvin() )
             .put( "color_temp_kelvin", true ).put( "color_temp_command_topic", command )
             .put( "color_temp_command_template", colorCommand( item, "kelvin/{{ value }}" ) )
             .put( "color_temp_state_topic", state ).put( "color_temp_value_template", parse + "{{ parts[1] if white and is_number(level) else '' }}" );
        if ( item.picker().supportsHs() )
        {
            light.put( "hs_command_topic", command ).put( "hs_command_template", colorCommand( item, "hs/{{ hue }},{{ sat }}" ) )
                 .put( "hs_state_topic", state ).put( "hs_value_template", parse + "{{ parts[:2]|join(',') if hsv and is_number(level) else '' }}" );
        }
    }

    private static String colorCommand( Item item, String change )
    {
        return JsonNodeFactory.instance.objectNode().put( "uuid", item.action() ).put( "ha_light", change ).toString();
    }

    static String command( String action, String value )
    {
        return JsonNodeFactory.instance.objectNode().put( "uuid", action ).put( "command", value ).toString();
    }
}
