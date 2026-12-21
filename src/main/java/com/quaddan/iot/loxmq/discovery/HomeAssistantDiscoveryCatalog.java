/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.quaddan.iot.loxmq.miniserver.session.ControlMetadata;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.ColorPicker;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.ControlInfo;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.IndexedControls;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.StateRef;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.RoomClimate;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.message.TextStatesEvent;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;

/** Projects the indexed structure into one potential Home Assistant device per Loxone control. */
@ApplicationScoped
public class HomeAssistantDiscoveryCatalog
{
    public record Cover(String deviceClass, String tiltUuid) {}

    public record Thermostat(RoomClimate settings, String comfort, String effectiveTarget, String operatingMode) {}

    public record Item(String id, String name, String room, String type, String platform,
                       String stateUuid, String unit, String reason, String action, Integer mood, String controllerName, ColorPicker picker, Cover cover, List< StateRef > readings, Thermostat thermostat, WindowMonitor monitor,
                       ObjectNode entities)
    {
        public Item( String id, String name, String room, String type, String platform, String stateUuid, String unit,
                     String reason, String action, Integer mood, String controllerName, ColorPicker picker, Cover cover,
                     List< StateRef > readings, Thermostat thermostat, WindowMonitor monitor )
        {
            this( id, name, room, type, platform, stateUuid, unit, reason, action, mood, controllerName, picker, cover,
                    readings, thermostat, monitor, null );
        }

        public Item( String id, String name, String room, String type, String platform, String stateUuid,
                     String unit, String reason )
        {
            this( id, name, room, type, platform, stateUuid, unit, reason, id, null, null, null, null, List.of(), null, null );
        }

        public boolean supported() { return !platform.isEmpty(); }
    }

    public record Snapshot(boolean available, Map< String, Item > items, Set< String > waitingControllers)
    {
        public Snapshot( boolean available, Map< String, Item > items )
        {
            this( available, items, Set.of() );
        }

        boolean awaitingList( String id )
        {
            int split = id.lastIndexOf( ':' );
            return id.startsWith( "scene:" ) && split > 6 && waitingControllers.contains( id.substring( 6, split ) );
        }
    }
    public record Updated() {}

    @Inject
    Event< Updated > updated;

    @Inject
    LoxoneConfig config;
    @Inject
    ObjectMapper json;

    @Inject
    HomeAssistantDiscoveryPayload payload;

    private Map< String, Item > controls = Map.of();
    // Text tables and the indexed structure arrive independently at startup.
    private final Map< String, Map< Integer, String > > moods = new LinkedHashMap<>();
    private Set< String > moodStates = Set.of();

    private volatile Snapshot current = new Snapshot( false, Map.of() );

    public Snapshot snapshot()
    {
        return current;
    }

    synchronized void onIndexed( @Observes IndexedControls indexed )
    {
        Map< String, Item > items = new LinkedHashMap<>();
        for ( ControlInfo control : indexed.surface().topology().controls() )
        {
            if ( control.uuid().isBlank() )
            { continue; }
            List< StateRef > states = indexed.surface().controlStates().getOrDefault( control.uuid(), List.of() );
            Item item = toItem( control, states, indexed.metadata() );
            items.putIfAbsent( item.id(), item );
        }
        if ( items.isEmpty() )
        { return; }
        controls = Map.copyOf( items );
        Set< String > states = new HashSet<>();
        controls.values().stream().filter( item -> "mood-list".equals( item.platform() ) )
                .forEach( item -> states.add( item.stateUuid() ) );
        moodStates = Set.copyOf( states );
        moods.keySet().retainAll( moodStates );
        rebuild();
    }

    synchronized void onText( @ObservesAsync TextStatesEvent event )
    {
        boolean changed = false;
        for ( var state : event.textStates().values() )
        {
            String uuid = state.uuid().toLowerCase( Locale.ROOT );
            boolean known = moodStates.contains( uuid );
            // On reconnect a new controller can send its list before the new structure arrives.
            String text = state.value();
            if ( text == null || !text.stripLeading().startsWith( "[" ) ) { continue; }
            Map< Integer, String > next = parseMoods( text );
            if ( next != null && !next.equals( moods.put( uuid, next ) ) && known ) { changed = true; }
        }
        if ( changed && !controls.isEmpty() ) { rebuild(); }
    }

    private Map< Integer, String > parseMoods( String text )
    {
        try
        {
            JsonNode array = json.reader().with( DeserializationFeature.FAIL_ON_TRAILING_TOKENS ).readTree( text );
            if ( array == null || !array.isArray() ) { return null; }
            Map< Integer, String > result = new LinkedHashMap<>();
            for ( var entry : array )
            {
                JsonNode id = entry.path( "id" );
                String name = entry.path( "name" ).textValue();
                if ( !id.isIntegralNumber() || !id.canConvertToInt() || id.intValue() < 0 ||
                     name == null || name.isBlank() || result.put( id.intValue(), name ) != null )
                { return null; }
            }
            return Map.copyOf( result );
        }
        catch ( JsonProcessingException invalid )
        {
            // A partial or invalid list cannot authorize the withdrawal of retained scenes.
            return null;
        }
    }

    private void rebuild()
    {
        Map< String, Item > items = new LinkedHashMap<>();
        Set< String > waiting = new HashSet<>();
        for ( Item item : controls.values() )
        {
            if ( !"mood-list".equals( item.platform() ) )
            {
                if ( "LightControllerV2".equals( item.type() ) && !"secured-light".equals( item.reason() ) )
                { waiting.add( item.id() ); }
                items.put( item.id(), item );
                continue;
            }
            var list = moods.get( item.stateUuid() );
            if ( list == null || list.isEmpty() )
            {
                String reason = "empty-moods";
                if ( list == null )
                {
                    waiting.add( item.id() );
                    reason = config.miniserver().statesToDecode().contains( 3 ) ? "waiting-moods" : "type3-disabled";
                }
                items.put( item.id(), new Item( item.id(), item.name(), item.room(), item.type(), "", "", "", reason ) );
                continue;
            }
            for ( var mood : list.entrySet() )
            {
                String id = "scene:" + item.id() + ":" + mood.getKey();
                items.put( id, new Item( id, item.name() + " › " + mood.getValue(), item.room(), item.type(),
                                         "scene", "", "", null, item.id(), mood.getKey(), item.name(), null, null, List.of(), null, null ) );
            }
        }
        current = new Snapshot( true, Map.copyOf( items ), Set.copyOf( waiting ) );
        updated.fire( new Updated() );
    }

    private Item toItem( ControlInfo control, List< StateRef > states, Map< String, ControlMetadata > metadata )
    {
        if ( EquipmentDiscovery.TYPES.contains( control.type() ) )
        {
            if ( "Tracker".equals( control.type() ) && !config.miniserver().statesToDecode().contains( 3 ) )
            { return unsupported( control, "tracker-type3-disabled" ); }
            ObjectNode entities = new EquipmentDiscovery( control, states, payload ).components();
            if ( entities.isEmpty() ) { return unsupported( control, "missing-state" ); }
            return new Item( control.uuid(), control.controlName(), control.roomName(), control.type(), "device",
                    "", "", null, control.uuid(), null, null, null, null, List.of(), null, null, entities );
        }
        if ( !CentralButton.forType( control.type() ).isEmpty() )
        {
            if ( control.secured() ) { return unsupported( control, "secured-central" ); }
            if ( !control.uuid().matches( "[A-Za-z0-9_/-]+" ) ) { return unsupported( control, "invalid-address" ); }
            return new Item( control.uuid(), control.controlName(), control.roomName(), control.type(), "button", "", "", null );
        }
        if ( "WindowMonitor".equals( control.type() ) )
        {
            var monitor = WindowMonitor.from( control.windows(), states, config.miniserver().statesToDecode().contains( 3 ) );
            if ( monitor.counters().isEmpty() && monitor.openings().isEmpty() ) { return unsupported( control, "missing-state" ); }
            return new Item( control.uuid(), control.controlName(), control.roomName(), control.type(), "sensor",
                    monitor.textUuid(), "", null, control.uuid(), null, null, null, null, List.of(), null, monitor );
        }
        if ( "Meter".equals( control.type() ) ) { return meter( control, states ); }
        if ( "IRoomControllerV2".equals( control.type() ) ) { return thermostat( control, states ); }
        String platform = switch ( control.type() )
        {
            case "InfoOnlyAnalog" -> "sensor";
            case "InfoOnlyDigital" -> "binary_sensor";
            case "Switch" -> "switch";
            case "Jalousie", "Gate" -> "cover";
            case "Dimmer", "ColorPickerV2" -> "light";
            case "LightControllerV2" -> "mood-list";
            default -> "";
        };
        if ( platform.isEmpty() )
        { return unsupported( control, "unsupported-type" ); }
        if ( control.secured() && "switch".equals( platform ) )
        { return unsupported( control, "secured-switch" ); }

        if ( control.secured() && ( "light".equals( platform ) || "mood-list".equals( platform ) ) )
        { return unsupported( control, "secured-light" ); }
        boolean cover = "cover".equals( platform );
        if ( cover && control.secured() ) { return unsupported( control, "secured-cover" ); }
        boolean color = "ColorPickerV2".equals( control.type() );
        if ( color && control.picker() == null ) { return unsupported( control, "invalid-picker" ); }
        if ( color && !config.miniserver().statesToDecode().contains( 3 ) )
        { return unsupported( control, "color-type3-disabled" ); }
        // These action addresses are embedded in HA command templates.
        if ( ( cover || "light".equals( platform ) ) && !control.uuid().matches( "[A-Za-z0-9_/-]+" ) )
        { return unsupported( control, "invalid-address" ); }
        String stateName = switch ( platform )
        {
            case "cover" -> "position";
            case "sensor" -> "value";
            case "light" -> color ? "color" : "position";
            case "mood-list" -> "moodList";
            default -> "active";
        };
        List< String > matches = stateIds( states, stateName );
        if ( matches.size() != 1 )
        { return unsupported( control, matches.isEmpty() ? "missing-state" : "ambiguous-state" ); }
        String uuid = matches.getFirst();
        if ( !validStateId( uuid ) ) { return unsupported( control, "missing-state" ); }
        String unit = cover ? "" : metadata.getOrDefault( uuid, ControlMetadata.unknown() ).unit().strip();
        return new Item( control.uuid(), control.controlName(), control.roomName(), control.type(), platform,
                         uuid.toLowerCase( Locale.ROOT ), unit, null, control.uuid(), null, null, control.picker(),
                         cover ? coverCapabilities( control, states, uuid ) : null, List.of(), null, null );
    }

    private static Item thermostat( ControlInfo control, List< StateRef > states )
    {
        if ( control.secured() ) { return unsupported( control, "secured-climate" ); }
        if ( !control.uuid().matches( "[A-Za-z0-9_/-]+" ) ) { return unsupported( control, "invalid-address" ); }
        RoomClimate settings = control.roomClimate();
        if ( settings == null ) { return unsupported( control, "climate-capabilities" ); }
        Map< String, String > topics = new LinkedHashMap<>();
        for ( String name : List.of( "tempActual", settings.comfortState(), "tempTarget", "operatingMode" ) )
        {
            var ids = stateIds( states, name );
            if ( ids.size() > 1 ) { return unsupported( control, "ambiguous-state" ); }
            if ( ids.isEmpty() || !validStateId( ids.getFirst() ) ) { return unsupported( control, "missing-state" ); }
            topics.put( name, ids.getFirst().toLowerCase( Locale.ROOT ) );
        }
        var climate = new Thermostat( settings, topics.get( settings.comfortState() ), topics.get( "tempTarget" ),
                                       topics.get( "operatingMode" ) );
        return new Item( control.uuid(), control.controlName(), control.roomName(), control.type(), "climate",
                topics.get( "tempActual" ), "°" + settings.unit(), null, control.uuid(), null, null, null, null, List.of(), climate, null );
    }

    private static Item meter( ControlInfo control, List< StateRef > states )
    {
        Map< String, StateRef > readings = new LinkedHashMap<>();
        Set< String > ambiguous = new HashSet<>();
        for ( StateRef state : states )
        {
            if ( state.meterUnit() == null || state.uuid().isBlank() ) { continue; }
            StateRef reading = new StateRef( state.name(), state.uuid().toLowerCase( Locale.ROOT ), state.meterUnit() );
            StateRef previous = readings.putIfAbsent( state.name(), reading );
            if ( previous != null && !previous.equals( reading ) ) { ambiguous.add( state.name() ); }
        }
        readings.keySet().removeAll( ambiguous );
        readings.values().removeIf( reading -> !validStateId( reading.uuid() ) );
        if ( readings.isEmpty() ) { return unsupported( control, ambiguous.isEmpty() ? "missing-state" : "ambiguous-state" ); }
        return new Item( control.uuid(), control.controlName(), control.roomName(), control.type(), "sensor",
                         "", "", null, control.uuid(), null, null, null, null, List.copyOf( readings.values() ), null, null );
    }

    static List< String > stateIds( List< StateRef > states, String name )
    {
        return states.stream().filter( s -> name.equals( s.name() ) ).map( StateRef::uuid )
                .filter( id -> !id.isBlank() ).distinct().toList();
    }

    static boolean validStateId( String uuid )
    {
        return uuid.indexOf( '#' ) < 0 && uuid.indexOf( '+' ) < 0 && uuid.indexOf( '/' ) < 0
                && uuid.chars().noneMatch( Character::isISOControl );
    }

    private static Cover coverCapabilities( ControlInfo control, List< StateRef > states, String position )
    {
        int animation = control.shadingAnimation();
        if ( "Gate".equals( control.type() ) )
        {
            String deviceClass = switch ( animation )
            {
                case 0 -> "garage";
                case 1, 2, 3 -> "gate";
                case 4, 5 -> "door";
                default -> null;
            };
            return new Cover( deviceClass, null );
        }
        return switch ( animation )
        {
            case 0 ->
            {
                var ids = stateIds( states, "shadePosition" );
                String tilt = ids.size() == 1 ? ids.getFirst() : null;
                yield new Cover( "blind", tilt != null && validStateId( tilt ) && !tilt.equalsIgnoreCase( position )
                        ? tilt.toLowerCase( Locale.ROOT ) : null );
            }
            case 1 -> new Cover( "shutter", null );
            case 2, 4, 5 -> new Cover( "curtain", null );
            default -> new Cover( null, null );
        };
    }

    private static Item unsupported( ControlInfo control, String reason )
    {
        return new Item( control.uuid(), control.controlName(), control.roomName(), control.type(), "", "", "", reason );
    }
}
