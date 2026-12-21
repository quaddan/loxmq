/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.ControlInfo;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.StateRef;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Device discovery for controls whose available entities depend on their structure-file states and details. */
final class EquipmentDiscovery
{
    static final Set< String > TYPES = Set.of( "Daytimer", "IRCV2Daytimer", "AlarmClock", "Tracker",
            "NfcCodeTouch", "EFM", "Slider", "Pushbutton" );

    private final ControlInfo control;
    private final List< StateRef > states;
    private final HomeAssistantDiscoveryPayload payload;
    private final JsonNode details;
    private final boolean writable;
    private final ObjectNode entities = JsonNodeFactory.instance.objectNode();

    EquipmentDiscovery( ControlInfo control, List< StateRef > states, HomeAssistantDiscoveryPayload payload )
    {
        this.control = control;
        this.states = states;
        this.payload = payload;
        details = control.details();
        writable = !control.secured() && control.uuid().matches( "[A-Za-z0-9_/-]+" );
    }

    ObjectNode components()
    {
        switch ( control.type() )
        {
            case "Daytimer", "IRCV2Daytimer" -> schedule();
            case "AlarmClock" -> alarmClock();
            case "Tracker" -> tracker();
            case "NfcCodeTouch" -> keypad();
            case "EFM" -> energy();
            case "Slider" -> slider();
            case "Pushbutton" ->
            {
                button( "press", "Press", "pulse" );
                binary( "active", "Active" );
            }
            default -> throw new IllegalArgumentException( control.type() );
        }
        return entities;
    }

    private String uuid( String state )
    {
        var ids = HomeAssistantDiscoveryCatalog.stateIds( states, state );
        return ids.size() == 1 && HomeAssistantDiscoveryCatalog.validStateId( ids.getFirst() )
                ? ids.getFirst().toLowerCase( Locale.ROOT ) : "";
    }

    private ObjectNode entity( String platform, String role, String name )
    {
        return entities.putObject( platform + "_" + role ).put( "name", name ).put( "platform", platform );
    }

    // Only attach a feedback entity when its topic resolves. Callers can then fill in its HA options.
    private ObjectNode feedback( String platform, String role, String name, String state )
    {
        String uuid = uuid( state );
        if ( uuid.isEmpty() ) { return JsonNodeFactory.instance.objectNode(); }
        return entity( platform, role, name ).put( "state_topic", payload.valueTopic( uuid ) );
    }

    private ObjectNode sensor( String state, String name )
    {
        return feedback( "sensor", state, name, state );
    }

    private void binary( String state, String name )
    {
        feedback( "binary_sensor", state, name, state ).put( "payload_on", "1.0" ).put( "payload_off", "0.0" );
    }

    private void button( String role, String name, String action )
    {
        if ( writable )
        {
            entity( "button", role, name ).put( "command_topic", payload.commandTopic() ).put( "retain", false )
                    .put( "payload_press", HomeAssistantDiscoveryPayload.command( control.uuid(), action ) );
        }
    }

    private String unit( String format )
    {
        return LoxApp3MetadataResolver.extractUnit( details.path( format ).asText( "" ) ).strip();
    }

    private static void withUnit( ObjectNode sensor, String unit )
    {
        if ( !unit.isEmpty() ) { sensor.put( "unit_of_measurement", unit ); }
    }

    private void slider()
    {
        if ( uuid( "value" ).isEmpty() ) { return; }
        JsonNode min = details.path( "min" ), max = details.path( "max" ), step = details.path( "step" );
        boolean bounded = min.isNumber() && max.isNumber() && step.isNumber() && Double.isFinite( min.doubleValue() )
                && Double.isFinite( max.doubleValue() ) && Double.isFinite( step.doubleValue() )
                && min.doubleValue() < max.doubleValue() && step.doubleValue() > 0;
        ObjectNode value;
        if ( writable && bounded )
        {
            value = feedback( "number", "value", "Value", "value" ).put( "command_topic", payload.commandTopic() )
                    .put( "command_template", HomeAssistantDiscoveryPayload.command( control.uuid(), "{{ value }}" ) )
                    .put( "mode", "slider" ).put( "retain", false );
            value.set( "min", min );
            value.set( "max", max );
            value.set( "step", step );
        }
        else { value = sensor( "value", "Value" ); }
        withUnit( value, unit( "format" ) );
        binary( "error", "Invalid value" );
    }

    private String scheduleTemperatureUnit()
    {
        String unit = unit( "format" );
        if ( !unit.isEmpty() && !"°".equals( unit ) ) { return unit; }
        return switch ( control.siteTemperatureUnit() )
        {
            case 0 -> "°C";
            case 1 -> "°F";
            default -> unit;
        };
    }

    private void schedule()
    {
        sensor( "mode", "Operating mode ID" );
        binary( "needsActivation", "Activation needed" );
        if ( "IRCV2Daytimer".equals( control.type() ) )
        {
            // The low byte selects a preset or, for a custom temperature, the allowed heating/cooling modes.
            String parse = "{% set v = value | float(none) %}"
                    + "{% set n = v|int if v is not none and -2147483648 <= v <= 4294967295 and v == v|int else none %}"
                    + "{% set mode = {48:1,80:2,112:3}.get(n % 256, 0) if n is not none else 0 %}";
            sensor( "value", "Temperature profile" ).put( "value_template", parse
                    + "{{ {1:'custom_heat',2:'custom_cool',3:'custom_heat_cool'}.get(mode, "
                    + "{0:'economy',1:'comfort',2:'building_protection'}.get(n, 'unknown')) }}" );
            var custom = feedback( "sensor", "customTemperature", "Custom scheduled temperature", "value" );
            String temperatureUnit = scheduleTemperatureUnit();
            withUnit( custom, temperatureUnit );
            custom.put( "state_class", "measurement" );
            if ( Set.of( "°C", "°F" ).contains( temperatureUnit ) ) { custom.put( "device_class", "temperature" ); }
            // Structure File p. 64: mode in the low byte, signed temperature in the next two bytes.
            custom.put( "value_template", parse + "{% if mode %}"
                    + "{% set t = n // 256 % 65536 %}{{ (t - 65536 if t >= 32768 else t) / 10 }}"
                    + "{% else %}{{ none }}{% endif %}" );
            return;
        }
        JsonNode analog = details.path( "analog" );
        if ( analog.isBoolean() && !analog.booleanValue() ) { binary( "value", "Schedule output" ); }
        else { withUnit( sensor( "value", "Schedule output" ), unit( "format" ) ); }
        binary( "resetActive", "Reset active" );
        sensor( "override", "Remaining override" );
        if ( !uuid( "needsActivation" ).isEmpty() ) { button( "activate", "Activate pending entry", "pulse" ); }
        if ( !uuid( "override" ).isEmpty() ) { button( "stopOverride", "Stop override", "stopOverride" ); }
    }

    private void alarmClock()
    {
        binary( "isEnabled", "Alarm enabled" );
        binary( "isAlarmActive", "Ringing" );
        binary( "confirmationNeeded", "Confirmation needed" );
        sensor( "ringingTime", "Ringing countdown" ).put( "device_class", "duration" ).put( "unit_of_measurement", "s" );
        sensor( "snoozeTime", "Snooze countdown" ).put( "device_class", "duration" ).put( "unit_of_measurement", "s" );
        // Preserve the clock's date as delivered. Its specification gives an epoch but no time zone.
        sensor( "nextEntryTime", "Next alarm (Miniserver clock)" ).put( "value_template",
                "{% set s = value | float(0) %}{{ (s + 1230768000) | timestamp_custom('%Y-%m-%d %H:%M:%S', false) if s > 0 else 'unknown' }}" );
        button( "snooze", "Snooze", "snooze" );
        button( "dismiss", "Dismiss alarm", "dismiss" );
    }

    private void tracker()
    {
        String uuid = uuid( "entries" );
        if ( uuid.isEmpty() ) { return; }
        String topic = payload.textTopic( uuid );
        // Keep the full log in attributes: a Home Assistant sensor state is limited to 255 characters.
        String parse = "{% set rows = value.replace('\\x14', '\\n').split('|') | reject('equalto', '') | list %}";
        entity( "sensor", "entries", "Log entries" ).put( "state_topic", topic )
                .put( "value_template", parse + "{{ rows | length }}" )
                .put( "json_attributes_topic", topic ).put( "json_attributes_template", parse + "{{ {'entries': rows} | to_json }}" );
    }

    private void keypad()
    {
        feedback( "binary_sensor", "offline", "Reader offline", "deviceState" )
                .put( "payload_on", "ON" ).put( "payload_off", "OFF" ).put( "device_class", "problem" )
                .put( "value_template", "{% set n = value | float(none) %}{{ ('ON' if n|int % 2 else 'OFF') "
                        + "if n is not none and n >= 0 and n == n|int else none }}" );
        sensor( "keyPadAuthType", "Authentication mode" ).put( "value_template",
                "{% set modes = {0:'two_factor',1:'code_or_nfc',2:'nfc',3:'code',4:'ocpp'} %}"
                        + "{{ modes.get(value|float(none), 'unknown') }}" );
        sensor( "historyDate", "Last access history entry" ).put( "device_class", "timestamp" )
                .put( "value_template", "{% set ms = value | float(0) %}{{ as_datetime(ms / 1000).isoformat() if ms > 0 else none }}" );
        JsonNode outputs = details.path( "accessOutputs" );
        for ( int i = 1; i <= 6; i++ )
        {
            String name = outputs.path( "q" + i ).textValue();
            if ( name != null && !name.isBlank() ) { button( "q" + i, name, "output/" + i ); }
        }
    }

    private void energy()
    {
        String unit = unit( "actualFormat" );
        power( sensor( "Ppwr", "Production power" ), unit );
        power( sensor( "Gpwr", "Grid power" ), unit );
        power( sensor( "Spwr", "Storage power" ), unit );
        sensor( "Pre", "Export price per kWh" );
        sensor( "Pri", "Import price per kWh" );
        sensor( "CO2", "Carbon intensity" ).put( "unit_of_measurement", "kg/kWh" );
        JsonNode nodes = details.path( "nodes" );
        if ( !nodes.isArray() ) { return; }
        Set< String > seen = new HashSet<>();
        for ( JsonNode node : nodes )
        {
            String id = node.path( "uuid" ).asText( "" ).strip().toLowerCase( Locale.ROOT );
            String title = node.path( "title" ).asText( "" ).strip();
            String ref = node.path( "actualEfmState" ).asText( "" );
            if ( id.isEmpty() || title.isEmpty() || ref.isBlank() ) { continue; }
            String role = "node_" + UUID.nameUUIDFromBytes( id.getBytes( StandardCharsets.UTF_8 ) );
            if ( !seen.add( role ) ) { entities.remove( "sensor_" + role ); continue; }
            // The specification describes a state name. Miniservers also supply the state UUID directly.
            var matches = states.stream().filter( s -> s.name().matches( "actual[0-9]+" )
                    && ( ref.equals( s.name() ) || ref.equalsIgnoreCase( s.uuid() ) ) ).map( StateRef::name ).distinct().toList();
            if ( matches.size() == 1 ) { power( feedback( "sensor", role, title, matches.getFirst() ), unit ); }
        }
    }

    private static void power( ObjectNode sensor, String unit )
    {
        withUnit( sensor, unit );
        if ( Set.of( "W", "kW", "MW" ).contains( unit ) )
        { sensor.put( "device_class", "power" ).put( "state_class", "measurement" ); }
    }
}
