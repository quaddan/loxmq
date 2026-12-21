/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quaddan.iot.loxmq.discovery.HomeAssistantDiscoveryService;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.ConcurrentModificationException;
import java.util.LinkedHashMap;
import java.util.Map;

@Path( "/api/v1/home-assistant" )
@Produces( MediaType.APPLICATION_JSON )
@Tag( name = ManagementResource.TAG, description = ManagementResource.TAG_DESCRIPTION )
public class HomeAssistantResource
{
    @Inject
    HomeAssistantDiscoveryService discovery;

    @GET
    @Operation( summary = "List discovery candidates, saved selections and MQTT publication status" )
    public ObjectNode get()
    {
        return discovery.snapshot();
    }

    @PUT
    @Consumes( MediaType.APPLICATION_JSON )
    @Operation( summary = "Save a Home Assistant discovery selection",
                description = "Send revision, enabled and the complete selection object. Each key is a control ID. "
                              + "Its boolean value selects the window class for a binary sensor. "
                              + "An obsolete revision or a mismatched environment returns HTTP 409. Synchronization with MQTT runs in the background." )
    public Response update( JsonNode request )
    {
        if ( request == null || !request.path( "enabled" ).isBoolean()
             || !request.path( "revision" ).isIntegralNumber() || !request.path( "revision" ).canConvertToLong()
             || request.path( "revision" ).longValue() < 0 || !request.path( "selection" ).isObject() )
        {
            return error( 400, "Expected revision, enabled and selection." );
        }

        if ( request.has( "environment" ) && !discovery.environment().equals( request.path( "environment" ).textValue() ) )
        {
            return error( 409, "Discovery environment has changed." );
        }
        Map< String, Boolean > selection = new LinkedHashMap<>();
        for ( var entry : request.path( "selection" ).properties() )
        {
            if ( entry.getKey().isBlank() || !entry.getValue().isBoolean() )
            {
                return error( 400, "Each selected control ID must map to a boolean." );
            }
            selection.put( entry.getKey(), entry.getValue().booleanValue() );
        }
        if ( request.hasNonNull( "prefixOverride" ) && !request.get( "prefixOverride" ).isTextual() )
        {
            return error( 400, "Expected a discovery prefix string or null." );
        }
        try
        {
            long revision = request.path( "revision" ).longValue();
            boolean enabled = request.path( "enabled" ).booleanValue();
            ObjectNode saved = request.has( "prefixOverride" )
                    ? discovery.apply( revision, enabled, selection, request.get( "prefixOverride" ).textValue() )
                    : discovery.apply( revision, enabled, selection );
            return Response.ok( saved ).build();
        }
        catch ( ConcurrentModificationException e )
        {
            return error( 409, LogText.reason( e ) );
        }
        catch ( IllegalArgumentException e )
        {
            return error( 400, LogText.reason( e ) );
        }
        catch ( IllegalStateException e )
        {
            return error( 503, LogText.reason( e ) );
        }
    }

    private static Response error( int status, String message )
    {
        return Response.status( status ).entity( JsonNodeFactory.instance.objectNode().put( "error", message ) ).build();
    }
}
