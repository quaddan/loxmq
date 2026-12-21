/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.quaddan.iot.loxmq.management;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.mqtt5.Mqtt5Client;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.quaddan.iot.loxmq.testresources.FakeMiniserverFullResource;
import com.quaddan.iot.loxmq.testresources.MosquittoTestResource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusIntegrationTest
@QuarkusTestResource( value = MosquittoTestResource.class, restrictToAnnotatedClass = true )
@QuarkusTestResource( value = FakeMiniserverFullResource.class,
                      initArgs = @io.quarkus.test.common.ResourceArg( name = "lightingFixture", value = "true" ),
                      restrictToAnnotatedClass = true )
@QuarkusTestResource( value = HomeAssistantDiscoveryIT.TestData.class, restrictToAnnotatedClass = true )
class HomeAssistantDiscoveryIT
{
    private static final String API = "/api/v1/home-assistant";
    private static final String SENSOR = "0a000003-0000-0001-aaaaaaaaaaaaaaaa";
    private static final String INSTALLATION = "00000000-0000-0000-0000-0000000000aa";
    private static final ObjectMapper JSON = new ObjectMapper();

    public static class TestData implements QuarkusTestResourceLifecycleManager
    {
        @Override
        public Map< String, String > start()
        {
            try
            {
                Path data = Files.createTempDirectory( Path.of( "target" ).toAbsolutePath(), "discovery-it-" );
                Path site = Files.createDirectories( data.resolve( INSTALLATION ) );
                Files.writeString( site.resolve( "home-assistant-dev.json" ),
                                   "{\"version\":1,\"revision\":7,\"enabled\":false,\"selection\":{},\"owned\":[]}" );
                return Map.of( "loxone.discovery.data-directory", data.toString(),
                               "loxone.discovery.prefix", "homeassistant",
                               "loxone.miniserver.app.id", INSTALLATION,
                               "loxone.miniserver.cache.directory", data.resolve( "cache" ).toString(),
                               "loxone.transport.mode", "SINGLE" );
            }
            catch ( IOException e ) { throw new UncheckedIOException( e ); }
        }
        @Override
        public void stop() {}
    }

    @Test
    void queuedSelectionIsDiscoveredAndWithdrawn() throws Exception
    {
        given().get( "/" ).then().statusCode( 200 ).body( containsString( "href=\"/home-assistant\"" ) );
        given().get( "/home-assistant" ).then().statusCode( 200 ).body( containsString( "/js/home-assistant.js" ) )
                .body( containsString( "id=\"status-filter\"" ) ).body( containsString( "id=\"checked-only\"" ) );
        given().post( "/api/v1/bootstrap" ).then().statusCode( 200 );
        given().post( "/api/v1/connect" ).then().statusCode( 200 );
        JsonNode snapshot = null;
        for ( int i = 0; i < 50; i++ )
        {
            snapshot = JSON.readTree( given().get( API ).then().statusCode( 200 ).extract().asString() );
            if ( snapshot.path( "catalogAvailable" ).asBoolean() ) { break; }
            Thread.sleep( 100 );
        }
        assertThat( snapshot.path( "catalogAvailable" ).asBoolean() ).isTrue();
        assertThat( snapshot.path( "revision" ).asLong() ).isEqualTo( 7 );
        given().contentType( "application/json" ).body( "{\"enabled\":true}" ).put( API ).then().statusCode( 400 );
        var request = JSON.createObjectNode().put( "enabled", true ).put( "revision", snapshot.get( "revision" ).asLong() );
        assertThat( snapshot.path( "environment" ).asText() ).isEqualTo( "dev" );
        request.putObject( "selection" ).put( SENSOR, false );
        request.put( "environment", "prod" );
        given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 409 );
        request.put( "environment", "dev" );
        given().contentType( "application/json" ).body( request.toString() ).put( API ).then()
                .statusCode( 200 ).body( "enabled", equalTo( true ), "brokerConnected", equalTo( false ) );
        given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 409 );
        given().post( "/api/v1/transport/connect" ).then().statusCode( 200 );

        var client = Mqtt5Client.builder().identifier( "discovery-it-" + UUID.randomUUID() )
                .serverHost( MosquittoTestResource.brokerHost() ).serverPort( MosquittoTestResource.brokerPort() ).buildBlocking();
        client.connect();
        try ( var messages = client.publishes( MqttGlobalPublishFilter.SUBSCRIBED ) )
        {
            client.subscribeWith().topicFilter( "homeassistant/device/+/config" ).send();
            var first = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
            var declaration = JSON.readTree( first.getPayloadAsBytes() );
            assertThat( declaration.at( "/device/name" ).asText() ).isEqualTo( "Sonde Salon" );
            assertThat( declaration.at( "/components/value/platform" ).asText() ).isEqualTo( "sensor" );
            assertThat( declaration.at( "/components/value/availability" ).size() ).isEqualTo( 2 );
            client.unsubscribeWith().topicFilter( "homeassistant/device/+/config" ).send();
            client.subscribeWith().topicFilter( first.getTopic().toString() ).send();
            assertThat( messages.receive( 5, TimeUnit.SECONDS ).orElseThrow().isRetain() ).isTrue();
            given().post( "/api/v1/transport/disconnect" ).then().statusCode( 200 );
            given().post( "/api/v1/transport/connect" ).then().statusCode( 200 );
            assertThat( JSON.readTree( messages.receive( 10, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() ) )
                    .isEqualTo( declaration );
            request.put( "revision", request.get( "revision" ).asLong() + 1 );
            String movedTopic = "iot/" + first.getTopic();
            client.subscribeWith().topicFilter( movedTopic ).send();
            given().post( "/api/v1/transport/disconnect" ).then().statusCode( 200 );
            request.put( "prefixOverride", "iot/homeassistant" );
            given().contentType( "application/json" ).body( request.toString() ).put( API ).then()
                    .statusCode( 200 ).body( "prefix", equalTo( "iot/homeassistant" ) );
            given().post( "/api/v1/transport/connect" ).then().statusCode( 200 );
            var withdrawal = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
            assertThat( withdrawal.getTopic() ).isEqualTo( first.getTopic() );
            assertThat( withdrawal.getPayloadAsBytes() ).isEmpty();
            var moved = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
            assertThat( moved.getTopic().toString() ).isEqualTo( movedTopic );
            assertThat( JSON.readTree( moved.getPayloadAsBytes() ) ).isEqualTo( declaration );
            client.unsubscribeWith().topicFilter( movedTopic ).send();
            client.subscribeWith().topicFilter( movedTopic ).send();
            assertThat( messages.receive( 5, TimeUnit.SECONDS ).orElseThrow().isRetain() ).isTrue();
            request.put( "revision", request.get( "revision" ).asLong() + 1 );
            request.putObject( "selection" );
            given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 200 );
            assertThat( messages.receive( 10, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() ).isEmpty();
            client.unsubscribeWith().topicFilter( first.getTopic().toString() ).send();
            client.subscribeWith().topicFilter( first.getTopic().toString() ).send();
            assertThat( messages.receive( 1, TimeUnit.SECONDS ) ).isEmpty();
            client.subscribeWith().topicFilter( "iot/homeassistant/device/+/config" ).send();
            String controller = "1a000002-0000-0001-aaaaaaaaaaaaaaaa";
            String dimmer = "1a000001-0000-0001-aaaaaaaaaaaaaaaa";
            request.put( "revision", request.get( "revision" ).asLong() + 1 );
            request.putObject( "selection" ).put( dimmer, false ).put( FakeMiniserverFullResource.COLOR_ACTION, false ).put( "scene:" + controller + ":7", false );
            given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 200 );
            var platforms = new java.util.HashSet< String >();
            for ( int i = 0; i < 3; i++ )
            {
                var config = JSON.readTree( messages.receive( 10, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() );
                var component = config.path( "components" ).elements().next();
                String platform = component.path( "platform" ).asText();
                platforms.add( platform );
                if ( platform.equals( "scene" ) )
                {
                    assertThat( config.at( "/device/name" ).asText() ).contains( "Cinéma" );
                    assertThat( component.has( "state_topic" ) ).isFalse();
                    client.publishWith().topic( component.path( "command_topic" ).asText() )
                            .payload( component.path( "payload_on" ).asText().getBytes( java.nio.charset.StandardCharsets.UTF_8 ) ).send();
                }
                else if ( component.has( "hs_command_template" ) )
                {
                    assertThat( component.get( "state_topic" ).asText() ).endsWith( "/type_3/" + FakeMiniserverFullResource.COLOR_STATE );
                    assertThat( component.get( "min_kelvin" ).asInt() ).isEqualTo( 2200 );
                    assertThat( component.get( "max_kelvin" ).asInt() ).isEqualTo( 7200 );
                    String adjustment = component.get( "brightness_command_template" ).asText().replace( "{{ value }}", "35" );
                    client.publishWith().topic( component.get( "brightness_command_topic" ).asText() )
                            .payload( adjustment.getBytes( java.nio.charset.StandardCharsets.UTF_8 ) ).send();
                }
                else
                {
                    assertThat( component.path( "state_topic" ).asText() ).endsWith( "/" + FakeMiniserverFullResource.AUTO_VALUE_STATE_UUID );
                    assertThat( component.path( "command_on_template" ).asText() ).contains( dimmer, "brightness" );
                    client.publishWith().topic( component.path( "command_topic" ).asText() )
                            .payload( component.path( "command_off_template" ).asText().getBytes( java.nio.charset.StandardCharsets.UTF_8 ) ).send();
                }
            }
            assertThat( platforms ).containsExactlyInAnyOrder( "light", "scene" );
            for ( int i = 0; i < 50; i++ )
            {
                var sent = FakeMiniserverFullResource.decryptedCommands();
                if ( sent.contains( "jdev/sps/io/" + controller + "/changeTo/7" ) && sent.contains( "jdev/sps/io/" + dimmer + "/off" )
                     && sent.contains( "jdev/sps/io/" + FakeMiniserverFullResource.COLOR_ACTION + "/temp(35,3200)" ) ) { break; }
                Thread.sleep( 100 );
            }
            assertThat( FakeMiniserverFullResource.decryptedCommands() ).contains(
                    "jdev/sps/io/" + controller + "/changeTo/7", "jdev/sps/io/" + dimmer + "/off",
                    "jdev/sps/io/" + FakeMiniserverFullResource.COLOR_ACTION + "/temp(35,3200)" );
            verifyEquipment( request, client, messages );
            verifyCentralControls( request, client, messages );
            verifyWindowMonitor( request, client, messages );
            verifyMeter( request, client, messages );
            verifyGate( request, client, messages );
            verifyClimate( request, client, messages );
            verifyBlind( request, client, messages );
        }
        finally { client.disconnect(); }
    }

    private void verifyEquipment( ObjectNode request, Mqtt5BlockingClient client, Mqtt5BlockingClient.Mqtt5Publishes messages ) throws Exception
    {
        record Check(int base, String type, String role, String value, Map< String, String > commands) {}
        var controls = List.of(
                new Check( 100, "Daytimer", "binary_sensor_value", "1.0", Map.of( "button_activate", "pulse", "button_stopOverride", "stopOverride" ) ),
                new Check( 200, "IRCV2Daytimer", "sensor_customTemperature", "57648.0", Map.of() ),
                new Check( 300, "AlarmClock", "binary_sensor_isAlarmActive", "1.0", Map.of( "button_snooze", "snooze", "button_dismiss", "dismiss" ) ),
                new Check( 400, "Tracker", "sensor_entries", "First\u0014line|Second", Map.of() ),
                new Check( 500, "EFM", "sensor_Gpwr", "-120.0", Map.of() ),
                new Check( 600, "NfcCodeTouch", "binary_sensor_offline", "0.0", Map.of( "button_q2", "output/2" ) ),
                new Check( 700, "Slider", "number_value", "18.5", Map.of( "number_value", "20.5" ) ),
                new Check( 800, "Pushbutton", "binary_sensor_active", "0.0", Map.of( "button_press", "pulse" ) ) );
        for ( var check : controls )
        {
            String id = FakeMiniserverFullResource.equipmentUuid( check.base() );
            request.put( "revision", request.required( "revision" ).asLong() + 1 );
            request.withObject( "/selection" ).put( id, false );
            String result = given().contentType( "application/json" ).body( request.toString() ).put( API )
                    .then().statusCode( 200 ).extract().asString();
            var row = JSON.readTree( result ).required( "items" ).valueStream().filter( item -> id.equals( item.path( "id" ).asText() ) ).findFirst().orElseThrow();
            assertThat( row.required( "type" ).asText() ).isEqualTo( check.type() );
            var announcement = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
            assertThat( announcement.getTopic().toString() ).isEqualTo( row.required( "discoveryTopic" ).asText() );
            var config = JSON.readTree( announcement.getPayloadAsBytes() );
            var entities = config.required( "components" );
            assertThat( row.required( "entities" ).size() ).isEqualTo( entities.size() );
            assertThat( config.required( "availability" ).size() ).isEqualTo( 2 );
            var primary = entities.required( check.role() );
            String stateTopic = primary.required( "state_topic" ).asText();
            String wireType = check.type().equals( "Tracker" ) ? "type_3" : "type_2";
            assertThat( stateTopic ).endsWith( "/" + wireType + "/" + FakeMiniserverFullResource.equipmentUuid( check.base() + 1 ) );
            client.subscribeWith().topicFilter( stateTopic ).send();
            var retained = messages.receive( 5, TimeUnit.SECONDS ).orElseThrow();
            assertThat( retained.isRetain() ).isTrue();
            assertThat( new String( retained.getPayloadAsBytes(), StandardCharsets.UTF_8 ) ).isEqualTo( check.value() );
            client.unsubscribeWith().topicFilter( stateTopic ).send();

            if ( check.type().equals( "EFM" ) )
            {
                var node = entities.valueStream().filter( e -> "Grid node".equals( e.path( "name" ).asText() ) ).findFirst().orElseThrow();
                assertThat( node.required( "state_topic" ).asText() ).endsWith( "/" + FakeMiniserverFullResource.equipmentUuid( 503 ) );
                assertThat( node.required( "unit_of_measurement" ).asText() ).isEqualTo( "W" );
            }
            if ( check.type().equals( "NfcCodeTouch" ) )
            {
                assertThat( entities.size() ).isEqualTo( 4 );
                assertThat( entities.required( "sensor_historyDate" ).required( "device_class" ).asText() ).isEqualTo( "timestamp" );
                assertThat( entities.required( "button_q2" ).required( "name" ).asText() ).isEqualTo( "Test output" );
            }
            if ( check.type().equals( "IRCV2Daytimer" ) )
            {
                assertThat( primary.required( "unit_of_measurement" ).asText() ).isEqualTo( "°C" );
                assertThat( entities.required( "sensor_value" ).required( "value_template" ).asText() ).contains( "custom_cool" );
            }
            if ( check.type().equals( "Tracker" ) ) { assertThat( primary.required( "json_attributes_topic" ).asText() ).isEqualTo( stateTopic ); }
            if ( check.type().equals( "Slider" ) )
            {
                assertThat( primary.required( "min" ).asDouble() ).isEqualTo( -5 );
                assertThat( primary.required( "max" ).asDouble() ).isEqualTo( 25 );
                assertThat( primary.required( "step" ).asDouble() ).isEqualTo( 0.5 );
                assertThat( primary.required( "unit_of_measurement" ).asText() ).isEqualTo( "°C" );
            }
            for ( var action : check.commands().entrySet() )
            {
                var entity = entities.required( action.getKey() );
                assertThat( entity.required( "retain" ).booleanValue() ).isFalse();
                String message = entity.has( "payload_press" ) ? entity.required( "payload_press" ).asText()
                        : entity.required( "command_template" ).asText().replace( "{{ value }}", action.getValue() );
                assertThat( JSON.readTree( message ) ).isEqualTo( JSON.createObjectNode().put( "uuid", id ).put( "command", action.getValue() ) );
                client.publishWith().topic( entity.required( "command_topic" ).asText() ).payload( message.getBytes( StandardCharsets.UTF_8 ) ).send();
            }
            var expected = check.commands().values().stream().map( cmd -> "jdev/sps/io/" + id + "/" + cmd ).toList();
            for ( int i = 0; i < 50 && !FakeMiniserverFullResource.decryptedCommands().containsAll( expected ); i++ ) { Thread.sleep( 100 ); }
            assertThat( FakeMiniserverFullResource.decryptedCommands() ).containsAll( expected );
            request.withObject( "/selection" ).remove( id );
            request.put( "revision", request.required( "revision" ).asLong() + 1 );
            given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 200 );
            var withdrawal = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
            assertThat( withdrawal.getTopic() ).isEqualTo( announcement.getTopic() );
            assertThat( withdrawal.getPayloadAsBytes() ).isEmpty();
        }
    }

    private void verifyCentralControls( ObjectNode request, Mqtt5BlockingClient client, Mqtt5BlockingClient.Mqtt5Publishes messages ) throws Exception
    {
        JsonNode registry;
        try ( var stream = getClass().getResourceAsStream( "/META-INF/resources/js/control-commands.json" ) )
        {
            registry = JSON.readTree( stream );
        }
        Map< String, String > controls = Map.of( FakeMiniserverFullResource.CENTRAL_GATE, "CentralGate",
                FakeMiniserverFullResource.CENTRAL_BLINDS, "CentralJalousie", FakeMiniserverFullResource.CENTRAL_LIGHTS, "CentralLightController" );
        for ( var entry : controls.entrySet() )
        {
            String id = entry.getKey();
            var actions = registry.required( entry.getValue() ).valueStream().map( command -> command.required( "cmd" ).asText() ).toList();
            request.put( "revision", request.get( "revision" ).asLong() + 1 );
            request.withObject( "/selection" ).put( id, false );
            String snapshot = given().contentType( "application/json" ).body( request.toString() ).put( API )
                    .then().statusCode( 200 ).extract().asString();
            var row = JSON.readTree( snapshot ).path( "items" ).valueStream().filter( item -> id.equals( item.path( "id" ).asText() ) ).findFirst().orElseThrow();
            assertThat( row.path( "buttons" ).valueStream().map( JsonNode::asText ) ).containsExactlyInAnyOrderElementsOf( actions );
            assertThat( row.path( "stateTopic" ).isNull() ).isTrue();

            var announcement = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
            assertThat( announcement.getTopic().toString() ).isEqualTo( row.path( "discoveryTopic" ).asText() );
            var config = JSON.readTree( announcement.getPayloadAsBytes() );
            assertThat( config.path( "availability" ).size() ).isEqualTo( 2 );
            var buttons = config.path( "components" );
            assertThat( buttons.size() ).isEqualTo( actions.size() );
            for ( String action : actions )
            {
                String role = "button_" + action.toLowerCase( java.util.Locale.ROOT );
                var button = buttons.required( role );
                assertThat( button.required( "platform" ).asText() ).isEqualTo( "button" );
                assertThat( button.required( "unique_id" ).asText() ).isEqualTo( config.at( "/device/identifiers/0" ).asText() + "_" + role );
                assertThat( button.required( "retain" ).booleanValue() ).isFalse();
                assertThat( button.has( "state_topic" ) ).isFalse();
                assertThat( button.required( "command_topic" ).asText() ).isEqualTo( row.required( "commandTopic" ).asText() );
                String press = button.required( "payload_press" ).asText();
                assertThat( JSON.readTree( press ) ).isEqualTo( JSON.createObjectNode().put( "uuid", id ).put( "command", action ) );
                client.publishWith().topic( button.get( "command_topic" ).asText() ).payload( press.getBytes( StandardCharsets.UTF_8 ) ).send();
            }
            var expected = actions.stream().map( action -> "jdev/sps/io/" + id + "/" + action ).toList();
            for ( int i = 0; i < 50 && !FakeMiniserverFullResource.decryptedCommands().containsAll( expected ); i++ )
            { Thread.sleep( 100 ); }
            assertThat( FakeMiniserverFullResource.decryptedCommands() ).containsAll( expected );

            request.withObject( "/selection" ).remove( id );
            request.put( "revision", request.get( "revision" ).asLong() + 1 );
            given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 200 );
            var withdrawal = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
            assertThat( withdrawal.getTopic() ).isEqualTo( announcement.getTopic() );
            assertThat( withdrawal.getPayloadAsBytes() ).isEmpty();
        }
    }

    private void verifyWindowMonitor( ObjectNode request, Mqtt5BlockingClient client, Mqtt5BlockingClient.Mqtt5Publishes messages ) throws Exception
    {
        String monitor = FakeMiniserverFullResource.WINDOW_MONITOR;
        request.put( "revision", request.get( "revision" ).asLong() + 1 );
        request.withObject( "/selection" ).put( monitor, false );
        String snapshot = given().contentType( "application/json" ).body( request.toString() ).put( API )
                .then().statusCode( 200 ).extract().asString();
        var row = JSON.readTree( snapshot ).path( "items" ).valueStream()
                .filter( item -> monitor.equals( item.path( "id" ).asText() ) ).findFirst().orElseThrow();
        assertThat( row.path( "openings" ).valueStream().map( JsonNode::asText ) ).containsExactly( "Front door", "Skylight · Roof" );
        var announcement = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
        assertThat( announcement.getTopic().toString() ).isEqualTo( row.path( "discoveryTopic" ).asText() );
        var config = JSON.readTree( announcement.getPayloadAsBytes() );
        var sensors = config.path( "components" );
        assertThat( sensors.size() ).isEqualTo( 3 );
        assertThat( config.path( "availability" ).size() ).isEqualTo( 2 );
        String countTopic = row.at( "/windowCounters/0/stateTopic" ).asText();
        String textTopic = row.path( "stateTopic" ).asText();
        assertThat( countTopic ).endsWith( "/type_2/" + FakeMiniserverFullResource.WINDOW_OPEN );
        assertThat( textTopic ).endsWith( "/type_3/" + FakeMiniserverFullResource.WINDOW_STATES );
        assertThat( sensors.at( "/numOpen/state_topic" ).asText() ).isEqualTo( countTopic );
        for ( var sensor : sensors )
        {
            assertThat( sensor.path( "platform" ).asText() ).isEqualTo( "sensor" );
            assertThat( sensor.has( "command_topic" ) ).isFalse();
            if ( sensor.has( "value_template" ) )
            {
                assertThat( sensor.path( "state_topic" ).asText() ).isEqualTo( textTopic );
                int index = sensor.path( "name" ).asText().equals( "Front door" ) ? 0 : 1;
                assertThat( sensor.path( "value_template" ).asText() ).contains( "fields[" + index + "]" );
            }
        }
        for ( String topic : List.of( countTopic, textTopic ) )
        {
            client.subscribeWith().topicFilter( topic ).send();
            var feedback = messages.receive( 5, TimeUnit.SECONDS ).orElseThrow();
            assertThat( feedback.isRetain() ).isTrue();
            assertThat( new String( feedback.getPayloadAsBytes(), StandardCharsets.UTF_8 ) ).isEqualTo( topic.equals( countTopic ) ? "1.0" : "17,4" );
            client.unsubscribeWith().topicFilter( topic ).send();
        }
        request.withObject( "/selection" ).remove( monitor );
        request.put( "revision", request.get( "revision" ).asLong() + 1 );
        given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 200 );
        var withdrawal = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
        assertThat( withdrawal.getTopic() ).isEqualTo( announcement.getTopic() );
        assertThat( withdrawal.getPayloadAsBytes() ).isEmpty();
    }

    private void verifyMeter( ObjectNode request, Mqtt5BlockingClient client, Mqtt5BlockingClient.Mqtt5Publishes messages ) throws Exception
    {
        String meter = FakeMiniserverFullResource.METER_ACTION;
        request.put( "revision", request.get( "revision" ).asLong() + 1 );
        request.withObject( "/selection" ).put( meter, false );
        String snapshot = given().contentType( "application/json" ).body( request.toString() ).put( API )
                .then().statusCode( 200 ).extract().asString();
        var rows = JSON.readTree( snapshot ).path( "items" ).valueStream()
                .filter( row -> meter.equals( row.path( "id" ).asText() ) ).toList();
        assertThat( rows ).hasSize( 1 );
        assertThat( rows.getFirst().path( "readings" ).size() ).isEqualTo( 4 );
        var published = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
        var config = JSON.readTree( published.getPayloadAsBytes() );
        assertThat( published.getTopic().toString() ).isEqualTo( rows.getFirst().path( "discoveryTopic" ).asText() );
        var sensors = config.path( "components" );
        assertThat( sensors.size() ).isEqualTo( 4 );
        assertThat( config.path( "availability" ).size() ).isEqualTo( 2 );
        for ( String role : List.of( "actual", "total", "totalNeg", "totalDay" ) )
        {
            var sensor = sensors.get( role );
            boolean actual = role.equals( "actual" );
            assertThat( sensor.path( "platform" ).asText() ).isEqualTo( "sensor" );
            assertThat( sensor.get( "unique_id" ).asText() ).endsWith( "_" + role );
            assertThat( sensor.path( "unit_of_measurement" ).asText() ).isEqualTo( actual ? "W" : "kWh" );
            assertThat( sensor.path( "device_class" ).asText() ).isEqualTo( actual ? "power" : "energy" );
            assertThat( sensor.path( "state_class" ).asText() ).isEqualTo( actual ? "measurement" : "total_increasing" );
            assertThat( sensor.has( "command_topic" ) ).isFalse();
        }
        String topic = sensors.at( "/actual/state_topic" ).asText();
        assertThat( topic ).endsWith( "/type_2/" + FakeMiniserverFullResource.METER_ACTUAL );
        client.subscribeWith().topicFilter( topic ).send();
        assertThat( messages.receive( 5, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() )
                .isEqualTo( "441.5".getBytes( StandardCharsets.UTF_8 ) );
        client.unsubscribeWith().topicFilter( topic ).send();
        request.withObject( "/selection" ).remove( meter );
        request.put( "revision", request.get( "revision" ).asLong() + 1 );
        given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 200 );
        var withdrawal = messages.receive( 10, TimeUnit.SECONDS ).orElseThrow();
        assertThat( withdrawal.getTopic() ).isEqualTo( published.getTopic() );
        assertThat( withdrawal.getPayloadAsBytes() ).isEmpty();
    }

    private void verifyGate( ObjectNode request, Mqtt5BlockingClient client, Mqtt5BlockingClient.Mqtt5Publishes messages ) throws Exception
    {
        String id = FakeMiniserverFullResource.GATE_ACTION;
        request.put( "revision", request.get( "revision" ).asLong() + 1 );
        request.withObject( "/selection" ).put( id, false );
        given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 200 );
        var cover = JSON.readTree( messages.receive( 10, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() ).at( "/components/position" );
        assertThat( cover.get( "device_class" ).asText() ).isEqualTo( "garage" );
        assertThat( cover.has( "set_position_topic" ) ).isFalse();
        String position = cover.get( "position_topic" ).asText();
        assertThat( position ).endsWith( "/" + FakeMiniserverFullResource.GATE_POSITION );
        client.subscribeWith().topicFilter( position ).send();
        assertThat( messages.receive( 5, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() )
                .isEqualTo( "0.25".getBytes( StandardCharsets.UTF_8 ) );
        client.unsubscribeWith().topicFilter( position ).send();
        for ( String action : List.of( "open", "stop", "close" ) )
        {
            client.publishWith().topic( cover.get( "command_topic" ).asText() )
                    .payload( cover.get( "payload_" + action ).asText().getBytes( StandardCharsets.UTF_8 ) ).send();
        }
        var expected = List.of( "open", "stop", "close" ).stream().map( action -> "jdev/sps/io/" + id + "/" + action ).toList();
        for ( int i = 0; i < 50 && !FakeMiniserverFullResource.decryptedCommands().containsAll( expected ); i++ )
        { Thread.sleep( 100 ); }
        assertThat( FakeMiniserverFullResource.decryptedCommands() ).containsAll( expected );
    }

    private void verifyClimate( ObjectNode request, Mqtt5BlockingClient client, Mqtt5BlockingClient.Mqtt5Publishes messages ) throws Exception
    {
        String id = FakeMiniserverFullResource.CLIMATE_ACTION;
        request.put( "revision", request.get( "revision" ).asLong() + 1 );
        request.withObject( "/selection" ).put( id, false );
        given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 200 );
        var config = JSON.readTree( messages.receive( 10, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() );
        var climate = config.at( "/components/thermostat" );
        assertThat( climate.get( "platform" ).asText() ).isEqualTo( "climate" );
        assertThat( climate.get( "temperature_unit" ).asText() ).isEqualTo( "C" );
        assertThat( config.at( "/components/effective_target/state_topic" ).asText() )
                .isNotEqualTo( climate.get( "temperature_state_topic" ).asText() );
        String actual = climate.get( "current_temperature_topic" ).asText();
        assertThat( actual ).endsWith( "/" + FakeMiniserverFullResource.CLIMATE_ACTUAL );
        client.subscribeWith().topicFilter( actual ).send();
        assertThat( messages.receive( 5, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() )
                .isEqualTo( "21.5".getBytes( StandardCharsets.UTF_8 ) );
        client.unsubscribeWith().topicFilter( actual ).send();
        String setComfort = climate.get( "temperature_command_template" ).asText().replace( "{{ value }}", "20.5" );
        client.publishWith().topic( climate.get( "temperature_command_topic" ).asText() )
                .payload( setComfort.getBytes( StandardCharsets.UTF_8 ) ).send();
        String expected = "jdev/sps/io/" + id + "/setComfortTemperature/20.5";
        for ( int i = 0; i < 50 && !FakeMiniserverFullResource.decryptedCommands().contains( expected ); i++ )
        { Thread.sleep( 100 ); }
        assertThat( FakeMiniserverFullResource.decryptedCommands() ).contains( expected );
    }

    private void verifyBlind( ObjectNode request, Mqtt5BlockingClient client, Mqtt5BlockingClient.Mqtt5Publishes messages ) throws Exception
    {
        String blind = FakeMiniserverFullResource.BLIND_ACTION;
        request.put( "revision", request.get( "revision" ).asLong() + 1 );
        request.withObject( "/selection" ).put( blind, false );
        given().contentType( "application/json" ).body( request.toString() ).put( API ).then().statusCode( 200 );
        JsonNode config = JSON.readTree( messages.receive( 10, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() );
        JsonNode cover = config.at( "/components/position" );
        assertThat( cover.path( "platform" ).asText() ).isEqualTo( "cover" );
        assertThat( cover.path( "device_class" ).asText() ).isEqualTo( "blind" );
        assertThat( cover.has( "state_topic" ) ).isFalse();
        String positionTopic = cover.get( "position_topic" ).asText();
        String tiltTopic = cover.get( "tilt_status_topic" ).asText();
        assertThat( positionTopic ).endsWith( "/type_2/" + FakeMiniserverFullResource.BLIND_POSITION );
        assertThat( tiltTopic ).endsWith( "/type_2/" + FakeMiniserverFullResource.BLIND_TILT );
        client.subscribeWith().topicFilter( positionTopic ).send();
        assertThat( messages.receive( 5, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() )
                .isEqualTo( "0.75".getBytes( StandardCharsets.UTF_8 ) );
        client.subscribeWith().topicFilter( tiltTopic ).send();
        assertThat( messages.receive( 5, TimeUnit.SECONDS ).orElseThrow().getPayloadAsBytes() )
                .isEqualTo( "0.2".getBytes( StandardCharsets.UTF_8 ) );

        String topic = cover.get( "command_topic" ).asText();
        assertThat( cover.get( "set_position_topic" ).asText() ).isEqualTo( topic );
        assertThat( cover.get( "tilt_command_topic" ).asText() ).isEqualTo( topic );
        for ( String body : List.of( cover.get( "payload_open" ).asText(), cover.get( "payload_close" ).asText(),
                cover.get( "payload_stop" ).asText(), cover.get( "set_position_template" ).asText().replace( "{{ 100 - position | int }}", "75" ),
                cover.get( "tilt_command_template" ).asText().replace( "{{ 100 - tilt_position | int }}", "20" ) ) )
        {
            client.publishWith().topic( topic ).payload( body.getBytes( StandardCharsets.UTF_8 ) ).send();
        }
        var expected = List.of( "FullUp", "FullDown", "stop", "manualPosition/75", "manualLamelle/20" ).stream()
                .map( action -> "jdev/sps/io/" + blind + "/" + action ).toList();
        for ( int i = 0; i < 50 && !FakeMiniserverFullResource.decryptedCommands().containsAll( expected ); i++ )
        { Thread.sleep( 100 ); }
        assertThat( FakeMiniserverFullResource.decryptedCommands() ).containsAll( expected );
    }
}
