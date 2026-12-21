/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quaddan.iot.loxmq.util.logging.LogText;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** One atomic record of user intent and every device for which a retained config may exist. */
final class DiscoveryStore
{
    static boolean validPrefix( String prefix )
    {
        return prefix != null && !prefix.isBlank() && !prefix.startsWith( "/" ) && !prefix.endsWith( "/" )
                && !prefix.contains( "//" ) && prefix.indexOf( '#' ) < 0 && prefix.indexOf( '+' ) < 0
                && prefix.chars().noneMatch( ch -> ch == ' ' || Character.isISOControl( ch ) );
    }

    record State(long revision, boolean enabled, Map< String, Boolean > selection,
                 String prefixOverride, Map< String, String > owned, Map< String, Set< String > > componentHistory)
    {
        State
        {
            selection = Collections.unmodifiableMap( new LinkedHashMap<>( selection ) );
            owned = Map.copyOf( owned );
            var components = new LinkedHashMap< String, Set< String > >();
            for ( var entry : componentHistory.entrySet() )
            {
                if ( owned.containsKey( entry.getKey() ) ) { components.put( entry.getKey(), Set.copyOf( entry.getValue() ) ); }
            }
            componentHistory = Map.copyOf( components );
        }

        State( long revision, boolean enabled, Map< String, Boolean > selection, String prefixOverride, Map< String, String > owned )
        {
            this( revision, enabled, selection, prefixOverride, owned, Map.of() );
        }

        static State empty()
        {
            return new State( 0, false, Map.of(), null, Map.of() );
        }

        State withOwned( Map< String, String > topics )
        {
            return new State( revision, enabled, selection, prefixOverride, topics, componentHistory );
        }
    }

    /**
     * The data file, or its folder, cannot be read or written. The message says
     * where and why: what the file system throws often carries nothing but the
     * path — an access that is denied, for instance.
     */
    static final class StorageException extends IOException
    {
        private static final long serialVersionUID = 1L;

        StorageException( String message, IOException cause )
        {
            super( message, cause );
        }
    }

    /** Why the file system refused, in words: its own reason when it gives one. */
    private static String why( IOException refusal )
    {
        if ( refusal instanceof AccessDeniedException ) { return "access denied"; }
        if ( refusal instanceof FileSystemException fromFileSystem )
        {
            String reason = fromFileSystem.getReason();
            return reason == null || reason.isBlank() ? fromFileSystem.getClass().getSimpleName() : reason;
        }
        return LogText.reason( refusal );
    }

    private final Path file;
    private final String installation;
    private final ObjectMapper json;

    DiscoveryStore( Path directory, String installation, String environment, ObjectMapper json )
    {
        this.installation = installation;
        // The pre-profile journal has no provenance. Keep its ownership with production.
        String name = "prod".equals( environment ) ? "home-assistant.json"
                : "home-assistant-" + URLEncoder.encode( environment, StandardCharsets.UTF_8 ) + ".json";
        this.file = directory.resolve( installation ).resolve( name );
        this.json = json;
    }

    State load() throws IOException
    {
        byte[] bytes;
        try
        {
            bytes = Files.readAllBytes( file );
        }
        catch ( NoSuchFileException missing )
        {
            return State.empty();
        }
        catch ( IOException e )
        {
            throw new StorageException( "The Home Assistant data cannot be read from " + file.toAbsolutePath()
                                        + " (" + why( e ) + ")", e );
        }
        JsonNode node = json.readTree( bytes );
        int version = node == null ? -1 : node.path( "version" ).asInt( -1 );
        if ( ( version != 1 && version != 2 )
                || !node.path( "revision" ).isIntegralNumber() || !node.path( "revision" ).canConvertToLong()
                || node.path( "revision" ).longValue() < 0 || !node.path( "enabled" ).isBoolean()
                || !node.path( "selection" ).isObject() || ( version == 1 ? !node.path( "owned" ).isArray() : !node.path( "owned" ).isObject() ) )
        {
            throw new IOException( "Invalid Home Assistant discovery data file" );
        }
        Map< String, Boolean > selection = new LinkedHashMap<>();
        for ( var entry : node.path( "selection" ).properties() )
        {
            if ( entry.getKey().isBlank() || !entry.getValue().isBoolean() )
            {
                throw new IOException( "Invalid discovery selection" );
            }
            selection.put( entry.getKey(), entry.getValue().booleanValue() );
        }
        Map< String, String > owned = new LinkedHashMap<>();
        String prefix = node.path( "prefixOverride" ).textValue();
        if ( version == 1 )
        {
            for ( JsonNode id : node.path( "owned" ) )
            {
                if ( !id.isTextual() || id.textValue().isBlank() )
                {
                    throw new IOException( "Invalid discovery ownership record" );
                }
                owned.put( id.textValue(), "homeassistant" + HomeAssistantDiscoveryPayload.topicSuffix( installation, id.textValue() ) );
            }
        }
        else
        {
            if ( node.hasNonNull( "prefixOverride" ) && !validPrefix( prefix ) )
            {
                throw new IOException( "Invalid stored discovery prefix" );
            }
            for ( var entry : node.path( "owned" ).properties() )
            {
                String topic = entry.getValue().textValue();
                String suffix = HomeAssistantDiscoveryPayload.topicSuffix( installation, entry.getKey() );
                if ( entry.getKey().isBlank() || topic == null || !topic.endsWith( suffix )
                     || !validPrefix( topic.substring( 0, topic.length() - suffix.length() ) ) )
                {
                    throw new IOException( "Invalid discovery ownership record" );
                }
                owned.put( entry.getKey(), topic );
            }
        }
        Map< String, Set< String > > components = new LinkedHashMap<>();
        // Earlier files journalled only WindowMonitor sensor keys.
        JsonNode history = node.has( "componentHistory" ) ? node.path( "componentHistory" ) : node.path( "windowComponents" );
        if ( !history.isMissingNode() && !history.isObject() ) { throw new IOException( "Invalid discovery component history" ); }
        for ( var entry : history.properties() )
        {
            if ( !owned.containsKey( entry.getKey() ) || !entry.getValue().isArray() ) { throw new IOException( "Invalid discovery component history" ); }
            Set< String > keys = new TreeSet<>();
            for ( var key : entry.getValue() )
            {
                if ( !key.isTextual() || key.textValue().isBlank() ) { throw new IOException( "Invalid discovery component" ); }
                keys.add( key.textValue() );
            }
            components.put( entry.getKey(), keys );
        }
        return new State( node.path( "revision" ).longValue(), node.path( "enabled" ).booleanValue(), selection, prefix, owned, components );
    }

    void save( State state ) throws IOException
    {
        ObjectNode node = json.createObjectNode();
        node.put( "version", 2 ).put( "prefixOverride", state.prefixOverride() ).put( "revision", state.revision() ).put( "enabled", state.enabled() );
        ObjectNode selection = node.putObject( "selection" );
        state.selection().forEach( selection::put );
        state.owned().forEach( node.putObject( "owned" )::put );
        if ( !state.componentHistory().isEmpty() )
        {
            var components = node.putObject( "componentHistory" );
            state.componentHistory().forEach( ( id, keys ) -> keys.stream().sorted().forEach( components.putArray( id )::add ) );
        }
        try
        {
            Files.createDirectories( file.getParent() );
            Path next = Files.createTempFile( file.getParent(), "home-assistant-", ".tmp" );
            try
            {
                Files.write( next, json.writeValueAsBytes( node ) );
                Files.move( next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING );
            }
            finally
            {
                Files.deleteIfExists( next );
            }
        }
        catch ( IOException e )
        {
            throw new StorageException( "The Home Assistant data cannot be written to " + file.getParent().toAbsolutePath()
                                        + " (" + why( e ) + "). Check the rights on that folder, or LOXMQ_DATA_DIR.", e );
        }
    }
}
