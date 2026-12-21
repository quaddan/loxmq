/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.quaddan.iot.loxmq.discovery;

import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommand;
import com.quaddan.iot.loxmq.miniserver.message.TextStatesEvent;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.ColorPicker;
import com.quaddan.iot.loxmq.miniserver.session.SessionState;
import com.quaddan.iot.loxmq.miniserver.session.SessionStateChangedEvent;
import com.quaddan.iot.loxmq.miniserver.session.SessionTracker;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.inject.Inject;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Composes HA's individual light adjustments into absolute Miniserver commands. */
@ApplicationScoped
public class ColorLightCommands
{
    @Inject HomeAssistantDiscoveryService discovery;
    @Inject SessionTracker session;

    private static final Pattern NUMBER = Pattern.compile( "[0-9]{1,6}(?:[.][0-9]{1,18})?" );
    private static final Pattern COLOR = Pattern.compile( "(hsv|temp)\\(([^()]++)\\)" );
    private final Map< String, Channel > channels = new HashMap<>();
    private long sessionStart;

    private record Color(String hs, int kelvin, BigDecimal level)
    {
        String command()
        {
            return hs == null ? "temp(" + level.toPlainString() + "," + kelvin + ")"
                              : "hsv(" + hs + "," + level.toPlainString() + ")";
        }

        Color brightness( BigDecimal next ) { return new Color( hs, kelvin, next ); }

        static Color parse( String text )
        {
            if ( text == null || text.length() > 100 ) { return null; }
            var match = COLOR.matcher( text.replace( " ", "" ) );
            if ( !match.matches() ) { return null; }
            String[] parts = match.group( 2 ).split( ",", -1 );
            try
            {
                if ( "hsv".equals( match.group( 1 ) ) && parts.length == 3 )
                { return new Color( ColorLightCommands.hs( parts[0], parts[1] ), 0, number( parts[2], 100 ) ); }
                if ( "temp".equals( match.group( 1 ) ) && parts.length == 2 )
                { return new Color( null, ColorLightCommands.kelvin( parts[1] ), number( parts[0], 100 ) ); }
            }
            catch ( IllegalArgumentException invalid ) { return null; }
            return null;
        }
    }

    private static BigDecimal number( String value, int max )
    {
        if ( !NUMBER.matcher( value ).matches() ) { throw new IllegalArgumentException( "Invalid light value" ); }
        var result = new BigDecimal( value ).stripTrailingZeros();
        if ( result.compareTo( BigDecimal.valueOf( max ) ) > 0 ) { throw new IllegalArgumentException( "Light value outside range" ); }
        return result;
    }

    private static String hs( String hue, String sat )
    {
        return number( hue, 360 ).toPlainString() + "," + number( sat, 100 ).toPlainString();
    }

    private static int kelvin( String value )
    {
        var result = number( value, 999999 );
        if ( result.scale() > 0 || result.signum() == 0 ) { throw new IllegalArgumentException( "Invalid Kelvin value" ); }
        return result.intValue();
    }

    private static final class Channel
    {
        Color feedback;
        long timestamp;
        BigDecimal lastLit = BigDecimal.valueOf( 100 );
        // HA may send HS, brightness and ON before the first Miniserver echo.
        final ArrayDeque< Color > pending = new ArrayDeque<>();
        long sentAt;

        void observe( Color next, long time )
        {
            timestamp = time;
            feedback = next;
            if ( next.level().signum() > 0 ) { lastLit = next.level(); }
            if ( pending.contains( next ) )
            {
                while ( !next.equals( pending.removeFirst() ) ) { /* consume earlier echoes */ }
            }
            else { pending.clear(); } // Another controller changed the light.
        }

        Color current()
        {
            if ( System.nanoTime() - sentAt > TimeUnit.SECONDS.toNanos( 2 ) ) { pending.clear(); }
            return pending.isEmpty() ? feedback : pending.getLast();
        }
    }

    synchronized void onSession( @ObservesAsync SessionStateChangedEvent change )
    {
        if ( change.current() != SessionState.CONNECTING ) { return; }
        sessionStart = Math.max( sessionStart, change.at().toEpochMilli() );
        channels.values().removeIf( channel -> channel.timestamp < sessionStart );
    }

    synchronized void onText( @ObservesAsync TextStatesEvent event )
    {
        long time = event.textStates().header().timestamp();
        if ( time < sessionStart ) { return; }
        for ( var state : event.textStates().values() )
        {
            String id = state.uuid().toLowerCase( Locale.ROOT );
            Channel channel = channels.get( id );
            if ( channel != null && time < channel.timestamp ) { continue; }
            Color color = Color.parse( state.value() );
            if ( color != null ) { channels.computeIfAbsent( id, unused -> new Channel() ).observe( color, time ); }
            else if ( channel != null ) { channels.remove( id ); }
        }
    }

    public synchronized MiniserverCommand resolve( String uuid, String operation )
    {
        var item = discovery.selectedPicker( uuid );
        if ( item == null || session.state() != SessionState.RUNNING )
        { throw new IllegalArgumentException( "Color light is unavailable" ); }
        Channel channel = channels.get( item.stateUuid() );
        if ( channel == null ) { throw new IllegalArgumentException( "Waiting for Miniserver color feedback" ); }
        Color current = channel.current();
        ColorPicker picker = item.picker();
        BigDecimal lit = current.level().signum() > 0 ? current.level() : channel.lastLit;
        Color next;
        if ( operation.equals( "off" ) ) { next = current.brightness( BigDecimal.ZERO ); }
        else if ( operation.equals( "on" ) ) { next = current.brightness( lit ); }
        else if ( operation.startsWith( "brightness/" ) )
        { next = current.brightness( number( operation.substring( 11 ), 100 ) ); }
        else if ( operation.startsWith( "kelvin/" ) )
        { next = new Color( null, kelvin( operation.substring( 7 ) ), lit ); }
        else if ( operation.startsWith( "hs/" ) && picker.supportsHs() )
        {
            String[] parts = operation.substring( 3 ).split( ",", -1 );
            if ( parts.length != 2 ) { throw new IllegalArgumentException( "Expected hue and saturation" ); }
            next = new Color( hs( parts[0], parts[1] ), 0, lit );
        }
        else { throw new IllegalArgumentException( "Unsupported light adjustment" ); }

        if ( next.hs() == null ? next.kelvin() < picker.minKelvin() || next.kelvin() > picker.maxKelvin() : !picker.supportsHs() )
        { throw new IllegalArgumentException( "Color outside this light's capabilities" ); }
        if ( channel.pending.size() >= 32 ) { channel.pending.removeFirst(); }
        channel.pending.addLast( next );
        channel.sentAt = System.nanoTime();
        return new MiniserverCommand( uuid, next.command() );
    }
}
