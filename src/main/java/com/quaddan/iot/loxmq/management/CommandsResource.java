/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommand;
import com.quaddan.iot.loxmq.miniserver.session.CommandSender;
import com.quaddan.iot.loxmq.miniserver.session.SessionTracker;
import com.quaddan.iot.loxmq.transport.subscribe.InboundCommandGate;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Commands for the Loxone controls: sending one over REST, and the switch
 * that lets the commands received on MQTT through, or not.
 *
 * <p>Part of the operational API presented in {@link ManagementResource}:
 * same {@code /api/v1} mount point, same "Management" tag, same security note.
 *
 * <ul>
 *   <li>{@code POST /api/v1/commands} — send a command to a control</li>
 *   <li>{@code GET} and {@code PUT /api/v1/commands/inbound} — the switch of
 *       the commands received on MQTT</li>
 * </ul>
 */
@Path( "/api/v1" )
@Produces( MediaType.APPLICATION_JSON )
@Tag( name = ManagementResource.TAG, description = ManagementResource.TAG_DESCRIPTION )
public class CommandsResource
{
    @Inject
    LoxoneConfig config;

    @Inject
    CommandSender commandSender;

    @Inject
    SessionTracker sessionTracker;

    @Inject
    InboundCommandGate inboundGate;

    /**
     * {@code POST /api/v1/commands} — send a command to a Loxone control.
     * <p>
     * Encrypts and forwards {@code uuid/command} over the active WS session via
     * {@code commandSender.sendCommand(...)} — actuates a real device. Validates the body first.
     *
     * @param req JSON body ({@link CommandRequest}); {@code uuid} and {@code command} are both required/non-blank.
     *
     * Responses: HTTP 400 ({@code BAD_REQUEST}) when uuid/command is missing, blank, cannot be
     * sent (control character in the uuid, NUL in the command) or is longer than the MQTT size limit; 200 on
     * {@code SENT} (echoes uuid+command); 409 ({@code CONFLICT}) on {@code NOT_RUNNING} (with
     * current state); 502 ({@code BAD_GATEWAY}) on {@code SEND_FAILED}.
     */
    @POST
    @Path( "/commands" )
    @Consumes( MediaType.APPLICATION_JSON )
    @Operation( summary = "Send a command to a Loxone control",
                description = "Encrypts and forwards {uuid}/{command} to the Miniserver over the active " +
                              "WebSocket session (synchronous — returns the send outcome). Backs the " +
                              "Commands page. NOTE: this actuates a real device." )
    public Response sendCommand( CommandRequest req )
    {
        if ( req == null || req.uuid() == null || req.uuid().isBlank()
             || req.command() == null || req.command().isBlank() )
        {
            return Response.status( Response.Status.BAD_REQUEST )
                           .entity( Map.of( "status", "error", "reason", "uuid and command are required" ) )
                           .build();
        }
        String uuid    = req.uuid().trim();
        String command = req.command().trim();
        // The same rules as for a command received over MQTT: nothing that
        // can never be a valid command, and no more than the MQTT size limit.
        String problem = new MiniserverCommand( uuid, command ).problem();
        int    limit   = config.transport().security().maxInboundPayloadBytes();
        if ( problem == null && limit > 0
             && uuid.getBytes( StandardCharsets.UTF_8 ).length + command.getBytes( StandardCharsets.UTF_8 ).length > limit )
        {
            problem = "uuid and command are longer than " + limit + " bytes "
                      + "(loxone.transport.security.max-inbound-payload-bytes)";
        }
        if ( problem != null )
        {
            return Response.status( Response.Status.BAD_REQUEST )
                           .entity( Map.of( "status", "error", "reason", problem ) )
                           .build();
        }
        CommandSender.SendResult result = commandSender.sendCommand( uuid, command );
        return switch ( result )
        {
            case SENT        -> Response.ok( Map.of( "status", "ok",
                                                     "uuid", uuid,
                                                     "command", command ) ).build();
            case NOT_RUNNING -> Response.status( Response.Status.CONFLICT )
                                        .entity( Map.of( "status", "error",
                                                         "reason", "session not RUNNING",
                                                         "state", sessionTracker.state().name() ) ).build();
            case SEND_FAILED -> Response.status( Response.Status.BAD_GATEWAY )
                                        .entity( Map.of( "status", "error",
                                                         "reason", "send failed (see commands.log)" ) ).build();
        };
    }

    /** Request body for {@code POST /api/v1/commands}. */
    public record CommandRequest( String uuid, String command )
    {
    }

    /**
     * {@code GET /api/v1/commands/inbound} — report whether inbound MQTT command processing is enabled.
     * <p>
     * Read-only; reads the in-memory {@link InboundCommandGate}. Always HTTP 200 with
     * {@code {"enabled": <bool>}}.
     */
    @GET
    @Path( "/commands/inbound" )
    @Operation( summary = "Whether inbound (MQTT) command processing is enabled" )
    public Response inboundStatus()
    {
        return Response.ok( Map.of( "enabled", inboundGate.isEnabled() ) ).build();
    }

    /**
     * {@code PUT /api/v1/commands/inbound} — toggle inbound MQTT command processing.
     * <p>
     * Sets the in-memory {@link InboundCommandGate} (resets to enabled on restart). When disabled,
     * commands on the inbound topics are dropped instead of forwarded; does not affect this
     * resource's own {@code POST /commands}.
     *
     * @param req JSON body ({@link InboundRequest}); {@code enabled} (Boolean) is required.
     *
     * Responses: HTTP 400 ({@code BAD_REQUEST}) when body/enabled missing; 200 echoing the new
     * {@code {"enabled": <bool>}} state.
     */
    @PUT
    @Path( "/commands/inbound" )
    @Consumes( MediaType.APPLICATION_JSON )
    @Operation( summary = "Enable/disable inbound (MQTT) command processing",
                description = "When disabled, commands received on …/command and …/api are dropped " +
                              "(DROP-DISABLED) instead of being forwarded to the Miniserver. In-memory — " +
                              "resets to enabled on restart. Does NOT affect the Commands page's own sends." )
    public Response setInbound( InboundRequest req )
    {
        if ( req == null || req.enabled() == null )
        {
            return Response.status( Response.Status.BAD_REQUEST )
                           .entity( Map.of( "status", "error", "reason", "enabled (boolean) is required" ) )
                           .build();
        }
        inboundGate.setEnabled( req.enabled() );
        return Response.ok( Map.of( "enabled", inboundGate.isEnabled() ) ).build();
    }

    /** Request body for {@code PUT /api/v1/commands/inbound}. */
    public record InboundRequest( Boolean enabled )
    {
    }
}
