/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.discovery.HomeAssistantDiscoveryCatalog.Item;
import com.quaddan.iot.loxmq.discovery.HomeAssistantDiscoveryCatalog.Snapshot;
import com.quaddan.iot.loxmq.transport.MqttClient;
import com.quaddan.iot.loxmq.transport.MqttConnectedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HomeAssistantDiscoveryServiceTest
{
    @TempDir
    Path directory;

    private final ObjectMapper json = new ObjectMapper();
    private final LoxoneConfig config = mock( LoxoneConfig.class, RETURNS_DEEP_STUBS );
    private final HomeAssistantDiscoveryCatalog catalog = mock( HomeAssistantDiscoveryCatalog.class );
    private final MqttClient mqtt = mock( MqttClient.class );
    private HomeAssistantDiscoveryPayload payload;
    private HomeAssistantDiscoveryService service;
    private DiscoveryStore store;
    private String topic;

    @BeforeEach
    void setUp()
    {
        when( config.discovery().prefix() ).thenReturn( "homeassistant" );
        when( config.discovery().dataDirectory() ).thenReturn( directory.toString() );
        when( config.miniserver().app().id() ).thenReturn( "site" );
        when( config.miniserver().statesToDecode() ).thenReturn( List.of( 2 ) );
        when( config.transport().mode() ).thenReturn( "SINGLE" );
        var topics = config.transport().topics();
        when( topics.will().enable() ).thenReturn( true );
        when( topics.will().topic() ).thenReturn( "site/bridge" );
        when( topics.will().messageOnline() ).thenReturn( "online" );
        when( topics.will().messageOffline() ).thenReturn( "offline" );
        when( topics.publish().valueStates().topic() ).thenReturn( "site/states" );
        when( topics.publish().miniserverStatus().topic() ).thenReturn( "site/miniserver" );
        when( catalog.snapshot() ).thenReturn( new Snapshot( true, Map.of( "probe",
                new Item( "probe", "Temperature", "Living room", "InfoOnlyAnalog", "sensor", "state", "°C", null ) ) ) );
        payload = new HomeAssistantDiscoveryPayload();
        payload.config = config;
        topic = payload.topic( "homeassistant", "probe" );
        when( mqtt.isConnected() ).thenReturn( true );
        when( mqtt.publishAndWait( eq( topic ), eq( 1 ), eq( true ), any( byte[].class ), any( Duration.class ) ) ).thenReturn( true );
        store = new DiscoveryStore( directory, "site", "prod", json );
        service = restarted();
    }

    private HomeAssistantDiscoveryService restarted()
    {
        return restarted( "prod" );
    }

    private HomeAssistantDiscoveryService restarted( String profile )
    {
        var next = new HomeAssistantDiscoveryService();
        next.activeProfile = profile;
        next.catalog = catalog;
        next.payload = payload;
        next.config = config;
        next.json = json;
        next.mqtt = mqtt;
        next.init();
        // Drive each reconciliation explicitly. The native IT exercises the scheduled worker.
        next.stop();
        return next;
    }

    @Test
    void removedWindowComponentsAreWithdrawnAfterRestartWithoutRemovingTheDevice() throws Exception
    {
        var counter = new com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.StateRef( "numOpen", "count" );
        var opening = new WindowMonitor.Opening( "opening_example", "Window", 0 );
        var full = new WindowMonitor( List.of( counter ), "text", 1, List.of( opening ) );
        var countsOnly = new WindowMonitor( List.of( counter ), "", 0, List.of() );
        service.apply( 0, true, Map.of( "probe", false ) );
        for ( var monitor : List.of( full, countsOnly ) )
        {
            Item item = new Item( "probe", "Monitor", "Room", "WindowMonitor", "sensor", monitor.textUuid(), "", null,
                    "probe", null, null, null, null, List.of(), null, monitor );
            when( catalog.snapshot() ).thenReturn( new Snapshot( true, Map.of( "probe", item ) ) );
            service = restarted();
            service.synchronize();
        }
        var declarations = ArgumentCaptor.forClass( byte[].class );
        verify( mqtt, times( 2 ) ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), declarations.capture(), any() );
        var components = json.readTree( declarations.getValue() ).path( "components" );
        assertThat( components.at( "/numOpen/state_topic" ).asText() ).isEqualTo( "site/states/count" );
        assertThat( components.get( "opening_example" ) ).isEqualTo( json.createObjectNode().put( "platform", "sensor" ) );
        service.apply( 1, true, Map.of() );
        service.synchronize();
        assertThat( store.load().componentHistory() ).isEmpty();
    }

    @Test
    void missingEntitiesRetainThePlatformHomeAssistantNeedsToRemoveThem() throws Exception
    {
        var entities = json.createObjectNode();
        entities.putObject( "sensor_value" ).put( "platform", "sensor" ).put( "state_topic", "state" );
        var item = new Item( "action", "Device", "Room", "Slider", "device", "", "", null, "action", null,
                null, null, null, List.of(), null, null, entities );
        var missing = java.util.Set.of( "button_press", "number_value", "binary_sensor_active", "sensor_value" );
        var components = json.readTree( payload.build( item, false, missing ) ).required( "components" );
        assertThat( components.required( "button_press" ) ).isEqualTo( json.createObjectNode().put( "platform", "button" ) );
        assertThat( components.required( "binary_sensor_active" ) ).isEqualTo( json.createObjectNode().put( "platform", "binary_sensor" ) );
        assertThat( components.required( "number_value" ) ).isEqualTo( json.createObjectNode().put( "platform", "number" ) );
        assertThat( components.at( "/sensor_value/state_topic" ).asText() ).isEqualTo( "state" );
    }

    @Test
    void profilesUsingTheSameInstallationKeepSeparatePrefixesAndOwnership() throws Exception
    {
        // A legacy production selection and an unacknowledged withdrawal.
        store.save( new DiscoveryStore.State( 9, true, Map.of( "probe", false ), "iot/prod", Map.of( "probe", topic ) ) );
        var dev = restarted( "dev,local" );
        var staging = restarted( "staging" );
        assertThat( dev.snapshot().get( "environment" ).asText() ).isEqualTo( "dev" );
        assertThat( dev.snapshot().get( "enabled" ).booleanValue() ).isFalse();
        assertThat( staging.snapshot().get( "prefix" ).asText() ).isEqualTo( "homeassistant" );
        when( mqtt.publishAndWait( any(), eq( 1 ), eq( true ), any(), any() ) ).thenReturn( true );
        dev.apply( 0, true, Map.of( "probe", false ), "iot/dev" );
        staging.apply( 0, true, Map.of( "probe", false ), "iot/staging" );
        dev.synchronize();
        staging.synchronize();
        dev.apply( 1, true, Map.of( "probe", false ), null );
        dev.synchronize();
        assertThat( restarted( "dev" ).snapshot().get( "prefix" ).asText() ).isEqualTo( "homeassistant" );
        assertThat( restarted( "staging" ).snapshot().at( "/items/0/ownedTopic" ).asText() )
                .isEqualTo( payload.topic( "iot/staging", "probe" ) );
        assertThat( restarted( "prod,site" ).snapshot().get( "prefix" ).asText() ).isEqualTo( "iot/prod" );
        assertThat( store.load().revision() ).isEqualTo( 9 );
        assertThat( store.load().owned() ).containsEntry( "probe", topic );
        verify( mqtt, never() ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), any(), any() );
    }

    @Test
    void configuredPrefixAndDashboardOverrideMigrateLegacyOwnership() throws Exception
    {
        Path site = Files.createDirectories( directory.resolve( "site" ) );
        Files.writeString( site.resolve( "home-assistant.json" ), """
                {"version":1,"revision":7,"enabled":true,"selection":{"probe":false},"owned":["probe"]}
                """ );
        when( config.discovery().prefix() ).thenReturn( "iot/homeassistant" );
        service = restarted();
        assertThat( service.snapshot().at( "/items/0/ownedTopic" ).asText() ).isEqualTo( topic );
        assertThat( service.snapshot().at( "/items/0/discoveryTopic" ).asText() ).isEqualTo( "iot/" + topic );
        doReturn( false ).when( mqtt ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), any(), any() );
        service.synchronize();
        assertThat( store.load().owned() ).containsEntry( "probe", topic );
        verify( mqtt, never() ).publishAndWait( eq( "iot/" + topic ), eq( 1 ), eq( true ), any(), any() );
        assertThatThrownBy( () -> service.apply( 7, true, Map.of( "probe", false ), "iot/#" ) )
                .isInstanceOf( IllegalArgumentException.class );
        service.apply( 7, true, Map.of( "probe", false ), "test/homeassistant" );
        service = restarted();
        assertThat( service.snapshot().path( "prefix" ).asText() ).isEqualTo( "test/homeassistant" );
        service.apply( 8, true, Map.of( "probe", false ), null );
        assertThat( restarted().snapshot().path( "prefix" ).asText() ).isEqualTo( "iot/homeassistant" );
    }

    @Test
    void unacknowledgedDeclarationIsJournaledAndCanBeWithdrawnAfterRestart() throws Exception
    {
        service.apply( 0, true, Map.of( "probe", false ) );
        when( mqtt.publishAndWait( eq( topic ), eq( 1 ), eq( true ), any( byte[].class ), any( Duration.class ) ) )
                .thenAnswer( call ->
                {
                    assertThat( store.load().owned() ).containsEntry( "probe", topic );
                    return false;
                } );
        service.synchronize();
        assertThat( service.snapshot().path( "error" ).isTextual() ).isTrue();

        service = restarted();
        when( catalog.snapshot() ).thenReturn( new Snapshot( false, Map.of() ) );
        service.synchronize();
        verify( mqtt, times( 1 ) ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), any(), any() );
        assertThat( store.load().selection() ).containsEntry( "probe", false );

        service.apply( 1, false, Map.of( "probe", false ) );
        doReturn( true ).when( mqtt ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), any(), any() );
        service.synchronize();
        var sent = ArgumentCaptor.forClass( byte[].class );
        verify( mqtt, times( 2 ) ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), sent.capture(), any() );
        assertThat( sent.getAllValues().getFirst() ).isNotEmpty();
        assertThat( sent.getAllValues().getLast() ).isEmpty();
        assertThat( store.load().owned() ).isEmpty();
    }

    @Test
    void offlineSelectionAndOptimisticRevisionArePreserved() throws Exception
    {
        when( mqtt.isConnected() ).thenReturn( false );
        service.apply( 0, true, Map.of( "probe", false ) );
        service.synchronize();
        verify( mqtt, never() ).publishAndWait( any(), eq( 1 ), eq( true ), any(), any() );
        assertThatThrownBy( () -> service.apply( 0, false, Map.of() ) ).isInstanceOf( ConcurrentModificationException.class );
        service = restarted();
        assertThat( service.snapshot().path( "selection" ).has( "probe" ) ).isTrue();
        when( mqtt.isConnected() ).thenReturn( true );
        service.synchronize();
        assertThat( service.snapshot().at( "/items/0/status" ).asText() ).isEqualTo( "published" );
    }

    @Test
    void editingWhileTheBrokerAcknowledgesIsNonBlockingAndReconcilesTheLatestIntent() throws Exception
    {
        service.apply( 0, true, Map.of( "probe", false ) );
        when( mqtt.publishAndWait( eq( topic ), eq( 1 ), eq( true ), any(), any() ) ).thenAnswer( call ->
        {
            CompletableFuture.runAsync( () -> service.apply( 1, true, Map.of() ) ).get( 2, TimeUnit.SECONDS );
            return true;
        } );
        service.synchronize();
        assertThat( service.snapshot().path( "error" ).isNull() ).isTrue();
        assertThat( store.load().selection() ).isEmpty();
        doReturn( true ).when( mqtt ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), any(), any() );
        service.synchronize();
        var sent = ArgumentCaptor.forClass( byte[].class );
        verify( mqtt, times( 2 ) ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), sent.capture(), any() );
        assertThat( sent.getAllValues().getLast() ).isEmpty();
        assertThat( store.load().owned() ).isEmpty();
    }

    @Test
    void reconnectDiscardsAnAcknowledgementFromThePreviousConnection()
    {
        service.apply( 0, true, Map.of( "probe", false ) );
        when( mqtt.publishAndWait( eq( topic ), eq( 1 ), eq( true ), any(), any() ) ).thenAnswer( call ->
        {
            service.connected( new MqttConnectedEvent() );
            return true;
        } );
        service.synchronize();
        assertThat( service.snapshot().at( "/items/0/status" ).asText() ).isEqualTo( "pending" );
        doReturn( true ).when( mqtt ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), any(), any() );
        service.synchronize();
        service.synchronize();
        verify( mqtt, times( 2 ) ).publishAndWait( eq( topic ), eq( 1 ), eq( true ), any(), any() );
        assertThat( service.snapshot().at( "/items/0/status" ).asText() ).isEqualTo( "published" );
    }

    @ParameterizedTest
    @ValueSource( strings = { "batchMode", "type2Disabled", "willDisabled" } )
    void incompatibleRuntimeSettingsPreserveDeclarationsUntilExplicitDisable( String issue ) throws Exception
    {
        store.save( new DiscoveryStore.State( 4, true, Map.of( "probe", false ), null, Map.of( "probe", topic ) ) );
        service = restarted();
        switch ( issue )
        {
            case "batchMode" -> when( config.transport().mode() ).thenReturn( "BATCH" );
            case "type2Disabled" -> when( config.miniserver().statesToDecode() ).thenReturn( List.of( 3 ) );
            case "willDisabled" -> when( config.transport().topics().will().enable() ).thenReturn( false );
            default -> throw new AssertionError( issue );
        }
        service.synchronize();
        verify( mqtt, never() ).publishAndWait( any(), eq( 1 ), eq( true ), any(), any() );
        assertThat( service.snapshot().path( "issue" ).asText() ).isEqualTo( issue );
        assertThat( store.load().owned() ).containsEntry( "probe", topic );
        service.apply( 4, false, Map.of( "probe", false ) );
        service.synchronize();
        assertThat( store.load().owned() ).isEmpty();
    }

    @Test
    void corruptJournalCannotBeOverwrittenWithAnEmptySelection() throws Exception
    {
        Files.createDirectories( directory.resolve( "site" ) );
        Files.writeString( directory.resolve( "site/home-assistant.json" ), "{}" );
        service = restarted();
        assertThat( service.snapshot().path( "issue" ).asText() ).isEqualTo( "storageError" );
        assertThatThrownBy( () -> service.apply( 0, false, Map.of() ) ).isInstanceOf( IllegalStateException.class );
        assertThat( Files.readString( directory.resolve( "site/home-assistant.json" ) ) ).isEqualTo( "{}" );
    }

    @Test
    void selectionThatCannotBeWrittenSaysWhereAndWhy_andChangesNothing() throws Exception
    {
        // A file where the folder of the installation should be: loxmq started (nothing to read
        // yet), then cannot write — what an upgrade without the new service file gives.
        Path folder = directory.resolve( "site" );
        Files.writeString( folder, "in the way" );

        assertThatThrownBy( () -> service.apply( 0, true, Map.of( "probe", false ) ) )
                .isInstanceOf( IllegalStateException.class )
                .hasMessageStartingWith( "The Home Assistant data cannot be written to " + folder.toAbsolutePath() + " (" )
                .hasMessageContaining( "LOXMQ_DATA_DIR" );

        var after = service.snapshot();
        assertThat( after.path( "revision" ).asLong() ).as( "the selection in memory is the one on disk: none" ).isZero();
        assertThat( after.path( "enabled" ).asBoolean() ).isFalse();
        assertThat( after.path( "selection" ).isEmpty() ).isTrue();
        service.synchronize();
        verify( mqtt, never() ).publishAndWait( any(), eq( 1 ), eq( true ), any(), any() );
    }
}
