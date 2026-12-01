/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.transport.MqttClient;
import com.quaddan.iot.loxmq.transport.TransportException;
import com.quaddan.iot.loxmq.transport.connection.TransportConnectionResolver;
import com.quaddan.iot.loxmq.transport.subscribe.CommandSubscriber;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

import java.util.Map;

/**
 * The connection to the MQTT broker, steered by hand.
 *
 * <p>Part of the operational API presented in {@link ManagementResource}:
 * same {@code /api/v1} mount point, same "Management" tag, same security note.
 *
 * <ul>
 *   <li>{@code POST /api/v1/transport/connect}, {@code /transport/disconnect}</li>
 *   <li>{@code GET /api/v1/transport/status} — is the broker connected</li>
 * </ul>
 */
@Path( "/api/v1" )
@Produces( MediaType.APPLICATION_JSON )
@Tag( name = ManagementResource.TAG, description = ManagementResource.TAG_DESCRIPTION )
public class TransportResource
{
    private static final Logger LOG = Logger.getLogger( TransportResource.class );

    @Inject
    LoxoneConfig config;

    @Inject
    TransportConnectionResolver transportResolver;

    @Inject
    MqttClient mqtt;

    @Inject
    CommandSubscriber commands;

    // ==========================================================================
    //  Transport (MQTT broker)
    // ==========================================================================

    /**
     * {@code POST /api/v1/transport/connect} — connect to the MQTT broker.
     * <p>
     * Idempotent: if {@code mqtt.isConnected()} returns HTTP 200 with {@code status=already-connected}
     * (no round-trip). Otherwise calls {@code mqtt.connect()} (opens the HiveMQ MQTT v5 connection,
     * subscribes input topics, publishes 'online' presence). On success: HTTP 200 with
     * {@code status=connected} + broker + scheme. On {@link TransportException}: HTTP 502
     * ({@code BAD_GATEWAY}) with the error (logged WARN).
     */
    @POST
    @Path( "/transport/connect" )
    @Operation( summary = "Connect to the MQTT broker",
                description = "Opens the broker connection (HiveMQ MQTT v5), subscribes to the " +
                              "configured input topics, publishes the 'online' presence message. " +
                              "Returns 200 with status=connected on success, 502 with the broker " +
                              "error on failure. Idempotent: if the binding is already connected, " +
                              "returns 200 with status=already-connected (no broker round-trip)." )
    public Response transportConnect()
    {
        if ( mqtt.isConnected() )
        {
            return Response.ok( Map.of( "status", "already-connected" ) ).build();
        }
        try
        {
            mqtt.connect();
            return Response.ok( Map.of(
                    "status", "connected",
                    "broker", config.transport().connection().host() + ":" + config.transport().connection().port(),
                    "scheme", transportResolver.effectiveProtocol() ) ).build();
        }
        catch ( TransportException e )
        {
            LOG.warnf( "POST /api/v1/transport/connect → 502: %s", LogText.reason( e ) );
            return Response.status( Response.Status.BAD_GATEWAY )
                           .entity( Map.of(
                                   "status", "failed",
                                   "error", "broker_connect_failed",
                                   "message", LogText.reason( e ) ) )
                           .build();
        }
    }

    /**
     * {@code POST /api/v1/transport/disconnect} — disconnect from the MQTT broker.
     * <p>
     * Idempotent: if not connected returns HTTP 200 with {@code status=already-disconnected}.
     * Otherwise calls {@code mqtt.disconnect()} (publishes 'offline' presence then closes cleanly)
     * and returns HTTP 200 with {@code status=disconnected}.
     */
    @POST
    @Path( "/transport/disconnect" )
    @Operation( summary = "Disconnect from the MQTT broker",
                description = "Publishes the 'offline' presence message then closes cleanly. " +
                              "Idempotent — returns 200 with status=already-disconnected if the " +
                              "broker connection is already down." )
    public Response transportDisconnect()
    {
        // Always forward the request: when the client is not connected but
        // still trying to reach the broker, disconnect() is what stops those
        // attempts. It is a no-op when no connection was requested at all.
        boolean wasConnected = mqtt.isConnected();
        mqtt.disconnect();
        return Response.ok( Map.of( "status", wasConnected ? "disconnected" : "already-disconnected" ) ).build();
    }

    /**
     * {@code GET /api/v1/transport/status} — lightweight broker connection probe.
     * <p>
     * Read-only; returns HTTP 200 with {@code connected} ({@code mqtt.isConnected()}),
     * {@code commandsSubscribed} (the broker accepted the subscription to the command topics;
     * {@code commandsProblem} says why when it did not), {@code broker}
     * (host:port) and the resolved {@code scheme}. Cheaper than {@code /state} — no session/cache
     * aggregation.
     */
    @GET
    @Path( "/transport/status" )
    @Operation( summary = "Broker connection status",
                description = "Lightweight probe: returns whether the binding believes the MQTT " +
                              "transport is up + the resolved scheme. Cheaper than /state because " +
                              "it doesn't aggregate session / cache / handshake info." )
    public Response transportStatus()
    {
        // commandsSubscribed: the broker accepted the subscription to the
        // command topics. A connection that is open does not say it — a
        // broker can refuse a subscription and keep the connection.
        Map< String, Object > status = new java.util.LinkedHashMap<>();
        status.put( "connected", mqtt.isConnected() );
        status.put( "commandsSubscribed", commands.subscribed() );
        commands.problem().ifPresent( problem -> status.put( "commandsProblem", problem ) );
        status.put( "broker", config.transport().connection().host() + ":" + config.transport().connection().port() );
        status.put( "scheme", transportResolver.effectiveProtocol() );
        return Response.ok( status ).build();
    }
}
