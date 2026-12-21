/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.MonitoredOpening;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.StateRef;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Read-only components of a Loxone window and door monitor (Structure File, pp. 157–158). */
record WindowMonitor(List< StateRef > counters, String textUuid, int positions, List< Opening > openings)
{
    record Opening(String key, String name, int index) {}

    static WindowMonitor from( List< MonitoredOpening > windows, List< StateRef > states, boolean decodeText )
    {
        List< StateRef > counters = new ArrayList<>();
        for ( String name : List.of( "numOpen", "numClosed", "numTilted", "numOffline", "numLocked", "numUnlocked" ) )
        {
            String uuid = stateUuid( states, name );
            if ( !uuid.isEmpty() ) { counters.add( new StateRef( name, uuid ) ); }
        }
        String text = decodeText ? stateUuid( states, "windowStates" ) : "";
        List< Opening > openings = text.isEmpty() ? List.of() : identify( windows );
        return new WindowMonitor( List.copyOf( counters ), openings.isEmpty() ? "" : text, windows.size(), openings );
    }

    private static String stateUuid( List< StateRef > states, String name )
    {
        var ids = HomeAssistantDiscoveryCatalog.stateIds( states, name );
        return ids.size() == 1 && HomeAssistantDiscoveryCatalog.validStateId( ids.getFirst() )
                ? ids.getFirst().toLowerCase( Locale.ROOT ) : "";
    }

    private static List< Opening > identify( List< MonitoredOpening > windows )
    {
        List< Opening > openings = new ArrayList<>();
        Set< String > seen = new HashSet<>();
        Set< String > ambiguous = new HashSet<>();
        for ( int i = 0; i < windows.size(); i++ )
        {
            var window = windows.get( i );
            String name = window.name().strip();
            String place = window.installPlace().strip();
            if ( !place.isEmpty() && !place.equals( name ) ) { name = name.isEmpty() ? place : name + " · " + place; }
            String uuid = window.uuid().strip().toLowerCase( Locale.ROOT );
            if ( name.isEmpty() && uuid.isEmpty() ) { continue; }
            // The UUID is optional. For an opening without a control reference, use its descriptive tuple,
            // never its offset: reordering the list must not transfer an entity to another opening.
            String identity = uuid.isEmpty() ? "details:" + String.join( "\0", window.room(), window.name(), window.installPlace() )
                    : "uuid:" + uuid;
            String key = "opening_" + UUID.nameUUIDFromBytes( identity.getBytes( StandardCharsets.UTF_8 ) );
            if ( !seen.add( key ) ) { ambiguous.add( key ); }
            openings.add( new Opening( key, name.isEmpty() ? uuid : name, i ) );
        }
        return openings.stream().filter( opening -> !ambiguous.contains( opening.key() ) ).toList();
    }

    Set< String > componentKeys()
    {
        Set< String > keys = new TreeSet<>();
        counters.forEach( counter -> keys.add( counter.name() ) );
        openings.forEach( opening -> keys.add( opening.key() ) );
        return keys;
    }

    String stateTemplate( Opening opening )
    {
        // CSV offsets are defined by the structure. Reject malformed or incomplete feedback.
        return "{% set fields = value.split(',') %}"
                + "{% set field = fields[" + opening.index() + "] | trim if fields | length == " + positions + " else '' %}"
                + "{% set mask = field | int if field is match('^[0-9]+$') else -1 %}"
                + "{% if mask == 0 %}offline{% elif 0 < mask < 32 %}"
                + "{{ ((['closed'] if mask % 2 else [])"
                + " + (['tilted'] if mask // 2 % 2 else [])"
                + " + (['open'] if mask // 4 % 2 else [])"
                + " + (['locked'] if mask // 8 % 2 else [])"
                + " + (['unlocked'] if mask // 16 % 2 else [])"
                + ") | join(' + ') }}{% else %}unknown{% endif %}";
    }
}
