/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.discovery.HomeAssistantDiscoveryCatalog.Item;
import com.quaddan.iot.loxmq.transport.MqttClient;
import com.quaddan.iot.loxmq.transport.MqttConnectedEvent;
import com.quaddan.iot.loxmq.util.AppThreads;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
public class HomeAssistantDiscoveryService
{
    private static final Logger LOG = Logger.getLogger( HomeAssistantDiscoveryService.class );

    @Inject
    HomeAssistantDiscoveryCatalog catalog;
    @Inject
    HomeAssistantDiscoveryPayload payload;
    @Inject
    LoxoneConfig config;
    @Inject
    ObjectMapper json;
    @Inject
    MqttClient mqtt;

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            AppThreads.daemon( "home-assistant-discovery" ) );
    private final Map< String, String > confirmed = new HashMap<>();
    @ConfigProperty( name = "quarkus.profile" )
    String activeProfile;
    private String environment;
    private DiscoveryStore store;
    private DiscoveryStore.State state = DiscoveryStore.State.empty();
    private boolean storageUnavailable;
    private boolean queued;
    private long connection;
    private String error;
    private Instant lastSync;

    @PostConstruct
    void init()
    {
        if ( !DiscoveryStore.validPrefix( config.discovery().prefix() ) )
        {
            throw new IllegalArgumentException( "Invalid loxone.discovery.prefix" );
        }
        environment = activeProfile;
        // A site overlay (e.g. prod,site) still belongs to the underlying deployment.
        // When several deployment profiles are active, Quarkus gives the last one precedence.
        for ( String profile : activeProfile.split( "," ) )
        {
            String name = profile.strip();
            if ( Set.of( "prod", "staging", "dev", "test" ).contains( name ) ) { environment = name; }
        }
        store = new DiscoveryStore( Path.of( config.discovery().dataDirectory() ), config.miniserver().app().id(), environment, json );
        try
        {
            state = store.load();
        }
        catch ( IOException e )
        {
            storageUnavailable = true;
            error = LogText.reason( e );
            // Said once, when this service is first used — the first connection to the broker, or
            // the first visit of the page: without this line only the page and the REST answer tell.
            LOG.warnf( "Home Assistant discovery cannot be used: %s", LogText.oneLine( error ) );
        }
    }

    @PreDestroy
    void stop()
    {
        worker.shutdownNow();
    }

    synchronized void connected( @Observes MqttConnectedEvent event )
    {
        connection++;
        confirmed.clear();
        schedule( 0 );
    }

    synchronized void indexed( @Observes HomeAssistantDiscoveryCatalog.Updated event )
    {
        schedule( 0 );
    }

    private String issue()
    {
        if ( storageUnavailable ) { return "storageError"; }
        if ( !"SINGLE".equalsIgnoreCase( config.transport().mode() ) ) { return "batchMode"; }
        if ( !config.miniserver().statesToDecode().contains( 2 ) ) { return "type2Disabled"; }
        if ( !config.transport().topics().will().enable() ) { return "willDisabled"; }
        return null;
    }

    public synchronized ObjectNode apply( long revision, boolean enabled, Map< String, Boolean > selection )
    {
        return apply( revision, enabled, selection, state.prefixOverride() );
    }

    public String environment()
    {
        return environment;
    }

    private String prefix()
    {
        return state.prefixOverride() == null ? config.discovery().prefix() : state.prefixOverride();
    }

    public synchronized ObjectNode apply( long revision, boolean enabled, Map< String, Boolean > selection, String prefixOverride )
    {
        if ( prefixOverride != null && !DiscoveryStore.validPrefix( prefixOverride ) )
        {
            throw new IllegalArgumentException( "Invalid discovery prefix" );
        }
        if ( storageUnavailable ) { throw new IllegalStateException( error ); }
        if ( revision != state.revision() ) { throw new ConcurrentModificationException( "Selection has changed" ); }
        if ( enabled && issue() != null ) { throw new IllegalArgumentException( issue() ); }
        var snapshot = catalog.snapshot();
        for ( var entry : selection.entrySet() )
        {
            if ( Objects.equals( state.selection().get( entry.getKey() ), entry.getValue() ) ) { continue; }
            Item item = snapshot.items().get( entry.getKey() );
            if ( item == null || !item.supported() || ( entry.getValue() && !"binary_sensor".equals( item.platform() ) ) )
            { throw new IllegalArgumentException( "Invalid discovery selection" ); }
        }
        try
        {
            persist( new DiscoveryStore.State( revision + 1, enabled, selection, prefixOverride, state.owned(), state.componentHistory() ) );
        }
        catch ( IOException e )
        {
            String reason = LogText.reason( e );
            LOG.warnf( "Home Assistant selection not saved: %s", LogText.oneLine( reason ) );
            throw new IllegalStateException( reason, e );
        }
        schedule( 0 );
        return snapshot();
    }

    private void persist( DiscoveryStore.State next ) throws IOException
    {
        store.save( next );
        state = next;
    }

    public synchronized ObjectNode snapshot()
    {
        var index = catalog.snapshot();
        ObjectNode result = json.createObjectNode();
        result.put( "environment", environment ).put( "revision", state.revision() ).put( "enabled", state.enabled() )
              .put( "prefix", prefix() ).put( "configuredPrefix", config.discovery().prefix() ).put( "prefixOverride", state.prefixOverride() )
              .put( "brokerConnected", mqtt.isConnected() ).put( "catalogAvailable", index.available() )
              .put( "issue", issue() ).put( "error", error ).put( "lastSync", lastSync == null ? null : lastSync.toString() );
        state.selection().forEach( result.putObject( "selection" )::put );
        var rows = result.putArray( "items" );
        Set< String > ids = new TreeSet<>( index.items().keySet() );
        ids.addAll( state.selection().keySet() );
        ids.addAll( state.owned().keySet() );
        for ( String id : ids )
        {
            Item item = index.items().get( id );
            String topic = payload.topic( prefix(), id );
            var row = rows.addObject().put( "id", id ).put( "discoveryTopic", topic ).put( "ownedTopic", state.owned().get( id ) );
            if ( item == null )
            {
                row.put( "name", id ).put( "room", "" ).put( "type", "" ).put( "platform", "" ).put( "status", index.awaitingList( id ) ? "pending" : "missing" );
                continue;
            }
            row.put( "controllerName", item.controllerName() ).put( "action", item.action() ).put( "name", item.name() ).put( "room", item.room() ).put( "type", item.type() )
               .put( "platform", item.platform() ).put( "unit", item.unit() ).put( "stateUuid", item.stateUuid() )
               .put( "reason", item.reason() ).put( "stateTopic", item.supported() ? payload.stateTopic( item ) : null )
               .put( "commandTopic", Set.of( "switch", "light", "scene", "cover", "button" ).contains( item.platform() ) ? payload.commandTopic() : null );
            if ( item.thermostat() != null )
            {
                var climate = item.thermostat();
                row.put( "comfortTopic", payload.valueTopic( climate.comfort() ) )
                   .put( "effectiveTargetTopic", payload.valueTopic( climate.effectiveTarget() ) )
                   .put( "operatingModeTopic", payload.valueTopic( climate.operatingMode() ) );
                if ( climate.settings().comfortWritable() || climate.settings().modeWritable() )
                { row.put( "commandTopic", payload.commandTopic() ); }
            }
            if ( item.entities() != null )
            {
                var entities = row.putArray( "entities" );
                item.entities().properties().forEach( entry ->
                {
                    var entity = entry.getValue();
                    entities.addObject().put( "key", entry.getKey() ).put( "name", entity.path( "name" ).asText() )
                            .put( "platform", entity.path( "platform" ).asText() ).put( "stateTopic", entity.path( "state_topic" ).textValue() );
                    if ( entity.has( "command_topic" ) ) { row.put( "commandTopic", payload.commandTopic() ); }
                } );
            }
            if ( "button".equals( item.platform() ) )
            {
                var buttons = row.putArray( "buttons" );
                CentralButton.forType( item.type() ).forEach( button -> buttons.add( button.command() ) );
            }
            if ( item.monitor() != null )
            {
                var counters = row.putArray( "windowCounters" );
                for ( var counter : item.monitor().counters() )
                {
                    counters.addObject().put( "role", counter.name() ).put( "stateTopic", payload.valueTopic( counter.uuid() ) );
                }
                var openings = row.putArray( "openings" );
                item.monitor().openings().forEach( opening -> openings.add( opening.name() ) );
            }
            if ( !item.readings().isEmpty() )
            {
                var readings = row.putArray( "readings" );
                for ( var reading : item.readings() )
                {
                    readings.addObject().put( "role", reading.name() ).put( "unit", reading.meterUnit() )
                            .put( "stateTopic", payload.valueTopic( reading.uuid() ) );
                }
            }
            if ( item.cover() != null ) { row.put( "tiltTopic", payload.tiltTopic( item ) ); }
            if ( item.picker() != null )
            {
                row.put( "supportsHs", item.picker().supportsHs() ).put( "minKelvin", item.picker().minKelvin() )
                   .put( "maxKelvin", item.picker().maxKelvin() );
            }
            String desired = desired( item );
            String status = item.supported() ? "available" : "unsupported";
            if ( state.enabled() && state.selection().containsKey( id ) && issue() != null ) { status = "pending"; }
            else if ( desired != null ) { status = desired.equals( confirmed.get( topic ) ) ? "published" : "pending"; }
            else if ( state.owned().containsKey( id ) ) { status = "pending"; }
            row.put( "status", status );
        }
        return result;
    }

    /** Resolve only lights currently exposed by this installation. */
    public synchronized Item selectedPicker( String uuid )
    {
        Item item = catalog.snapshot().items().get( uuid );
        return state.enabled() && state.selection().containsKey( uuid ) && issue() == null
                && item != null && item.picker() != null ? item : null;
    }

    private String desired( Item item )
    {
        Boolean window = state.selection().get( item.id() );
        return state.enabled() && window != null && item.supported() && issue() == null
                ? payload.build( item, window, state.componentHistory().getOrDefault( item.id(), Set.of() ) ) : null;
    }

    private synchronized void schedule( int delay )
    {
        if ( queued || worker.isShutdown() || storageUnavailable || ( !state.enabled() && state.owned().isEmpty() ) ) { return; }
        queued = true;
        worker.schedule( this::synchronize, delay, TimeUnit.SECONDS );
    }

    void synchronize()
    {
        Set< String > ids;
        synchronized ( this )
        {
            queued = false;
            ids = new LinkedHashSet<>( state.owned().keySet() );
            ids.addAll( state.selection().keySet() );
        }
        try
        {
            for ( String id : ids )
            {
                if ( !mqtt.isConnected() ) { return; }
                syncOne( id );
            }
            synchronized ( this ) { error = null; }
        }
        catch ( Exception e )
        {
            synchronized ( this )
            {
                String reason = LogText.reason( e );
                // A journal that cannot be written holds everything up, and the attempt comes back
                // every five seconds: said when it starts, not at each attempt.
                if ( e instanceof DiscoveryStore.StorageException && !reason.equals( error ) )
                {
                    LOG.warnf( "Home Assistant discovery is held up: %s — trying again every 5 seconds", LogText.oneLine( reason ) );
                }
                error = reason;
                schedule( 5 );
            }
        }
    }

    private void syncOne( String id ) throws IOException
    {
        String declaration;
        String topic;
        long epoch;
        synchronized ( this )
        {
            var index = catalog.snapshot();
            Item item = index.items().get( id );
            // Retain the last declaration while the source or runtime settings are unavailable.
            // Explicit deselection and disable still allow a pending withdrawal.
            if ( state.enabled() && state.selection().containsKey( id )
                 && ( !index.available() || index.awaitingList( id ) || issue() != null
                      || ( item != null && ( "color-type3-disabled".equals( item.reason() ) || "tracker-type3-disabled".equals( item.reason() ) ) ) ) )
            { return; }
            declaration = item == null ? null : desired( item );
            String target = payload.topic( prefix(), id );
            String previous = state.owned().get( id );
            if ( previous != null && ( declaration == null || !target.equals( previous ) ) )
            {
                // Withdraw the old declaration before advertising the same identity elsewhere.
                topic = previous;
                declaration = null;
            }
            else
            {
                if ( declaration == null || declaration.equals( confirmed.get( target ) ) ) { return; }
                topic = target;
                Set< String > current = item.entities() != null ? item.entities().propertyStream().map( Map.Entry::getKey ).collect( java.util.stream.Collectors.toSet() )
                        : item.monitor() == null ? Set.of() : item.monitor().componentKeys();
                Set< String > known = state.componentHistory().getOrDefault( id, Set.of() );
                if ( previous == null || !known.containsAll( current ) )
                {
                    Map< String, String > owned = new HashMap<>( state.owned() );
                    owned.put( id, topic );
                    var history = new HashMap<>( state.componentHistory() );
                    if ( !current.isEmpty() )
                    {
                        var keys = new TreeSet<>( known );
                        keys.addAll( current );
                        history.put( id, keys );
                    }
                    persist( new DiscoveryStore.State( state.revision(), state.enabled(), state.selection(), state.prefixOverride(), owned, history ) );
                }
            }
            epoch = connection;
        }
        byte[] bytes = declaration == null ? new byte[0] : declaration.getBytes( StandardCharsets.UTF_8 );
        if ( !mqtt.publishAndWait( topic, 1, true, bytes, Duration.ofSeconds( 5 ) ) )
        { throw new IOException( "MQTT publication not acknowledged: " + id ); }
        synchronized ( this )
        {
            if ( epoch != connection ) { return; }
            if ( declaration == null )
            {
                Map< String, String > owned = new HashMap<>( state.owned() );
                owned.remove( id );
                persist( state.withOwned( owned ) );
                confirmed.remove( topic );
                if ( state.enabled() && state.selection().containsKey( id ) ) { schedule( 0 ); }
            }
            else { confirmed.put( topic, declaration ); }
            lastSync = Instant.now();
        }
    }
}
