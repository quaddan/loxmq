/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.miniserver.admin.CalendarMode;
import com.quaddan.iot.loxmq.miniserver.admin.ScheduleEntry;
import com.quaddan.iot.loxmq.miniserver.admin.ScheduleService;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

/**
 * REST surface for operating-mode schedule entries.
 * Sits at {@code /api/v1/schedules}.
 *
 * <p>Each handler delegates to {@link ScheduleService} which builds and
 * dispatches the corresponding {@code jdev/sps/calendar*} command via
 * the synchronous admin-command client. A failure becomes an HTTP status
 * the same way for every endpoint: see {@link AdminCalls} (400 bad input,
 * 503 session not RUNNING, 504 no reply in time, 502 everything else).
 *
 * <p>Spec : {@code docs/loxone/OperatingModeSchedule.pdf} V14.4.
 */
@Path( "/api/v1/schedules" )
@ApplicationScoped
@Produces( MediaType.APPLICATION_JSON )
@Consumes( MediaType.APPLICATION_JSON )
@Tag( name = "Schedules",
      description = "CRUD for operating-mode calendar entries (Miniserver V14.4+)." )
public class SchedulesResource
{
    private static final Logger LOG = Logger.getLogger( SchedulesResource.class );

    @Inject
    ScheduleService schedules;

    /**
     * {@code GET /api/v1/schedules} — list all operating-mode calendar
     * entries via {@link ScheduleService#list()}.
     *
     * @return 200 with a JSON array of {@link ScheduleEntry}; 503
     *         {@code session-not-running}; 504 {@code miniserver-timeout};
     *         502 {@code miniserver-error}.
     */
    @GET
    public Response list()
    {
        return AdminCalls.answer( () ->
        {
            List< ScheduleEntry > entries = schedules.list();
            return Response.ok( entries ).build();
        } );
    }

    /**
     * {@code POST /api/v1/schedules} — create a calendar entry. Resolves
     * {@code calMode} to a {@link CalendarMode} then delegates to
     * {@link ScheduleService#create}.
     *
     * @param body {@link ScheduleCreateRequest} ({@code name},
     *             {@code operatingMode}, {@code calMode}, {@code calModeAttr})
     * @return 201 {@code {status:success}}; 400 {@code missing-body} /
     *         {@code invalid-input}; 503 {@code session-not-running};
     *         504 {@code miniserver-timeout}; 502 {@code miniserver-error}.
     */
    @POST
    public Response create( ScheduleCreateRequest body )
    {
        if ( body == null )
        {
            return AdminCalls.error( Response.Status.BAD_REQUEST, "missing-body",
                                     "JSON body required: { name, operatingMode, calMode, calModeAttr }" );
        }
        return AdminCalls.answer( () ->
        {
            CalendarMode mode = CalendarMode.fromCode( body.calMode() );
            schedules.create( body.name(), body.operatingMode(), mode, body.calModeAttr() );
            LOG.infof( "Schedule created: name=%s opMode=%d calMode=%s attr=%s",
                       LogText.oneLine( body.name() ), ( Integer ) body.operatingMode(), mode,
                       LogText.oneLine( body.calModeAttr() ) );
            return Response.status( Response.Status.CREATED )
                           .entity( Map.of( "status", "success" ) )
                           .build();
        } );
    }

    /**
     * {@code PUT /api/v1/schedules/{uuid}} — update an existing calendar
     * entry via {@link ScheduleService#update}.
     *
     * @param uuid path param — the entry UUID to update
     * @param body {@link ScheduleCreateRequest} ({@code name},
     *             {@code operatingMode}, {@code calMode}, {@code calModeAttr})
     * @return 200 {@code {status:success}}; 400 {@code missing-body} /
     *         {@code invalid-input}; 503 {@code session-not-running};
     *         504 {@code miniserver-timeout}; 502 {@code miniserver-error}.
     */
    @PUT
    @Path( "/{uuid}" )
    public Response update( @PathParam( "uuid" ) String uuid, ScheduleCreateRequest body )
    {
        if ( body == null )
        {
            return AdminCalls.error( Response.Status.BAD_REQUEST, "missing-body",
                                     "JSON body required: { name, operatingMode, calMode, calModeAttr }" );
        }
        return AdminCalls.answer( () ->
        {
            CalendarMode mode = CalendarMode.fromCode( body.calMode() );
            schedules.update( uuid, body.name(), body.operatingMode(), mode, body.calModeAttr() );
            LOG.infof( "Schedule updated: uuid=%s name=%s opMode=%d calMode=%s attr=%s",
                       uuid, LogText.oneLine( body.name() ), ( Integer ) body.operatingMode(), mode,
                       LogText.oneLine( body.calModeAttr() ) );
            return Response.ok( Map.of( "status", "success" ) ).build();
        } );
    }

    /**
     * {@code DELETE /api/v1/schedules/{uuid}} — remove a calendar entry
     * via {@link ScheduleService#delete}.
     *
     * @param uuid path param — the entry UUID to delete
     * @return 200 {@code {status:success}}; 400 {@code invalid-input};
     *         503 {@code session-not-running}; 504 {@code miniserver-timeout};
     *         502 {@code miniserver-error}.
     */
    @DELETE
    @Path( "/{uuid}" )
    public Response delete( @PathParam( "uuid" ) String uuid )
    {
        return AdminCalls.answer( () ->
        {
            schedules.delete( uuid );
            LOG.infof( "Schedule deleted: uuid=%s", uuid );
            return Response.ok( Map.of( "status", "success" ) ).build();
        } );
    }

    /**
     * {@code GET /api/v1/schedules/heat-period} — current heating-period
     * value via {@link ScheduleService#getHeatPeriod()}.
     *
     * @return 200 {@code {period:<value>}}; 503 {@code session-not-running};
     *         502 {@code miniserver-error}.
     */
    @GET
    @Path( "/heat-period" )
    public Response heatPeriod()
    {
        return AdminCalls.answer( () ->
        {
            return Response.ok( Map.of( "period", schedules.getHeatPeriod() ) ).build();
        } );
    }

    /**
     * {@code GET /api/v1/schedules/cool-period} — current cooling-period
     * value via {@link ScheduleService#getCoolPeriod()}.
     *
     * @return 200 {@code {period:<value>}}; 503 {@code session-not-running};
     *         502 {@code miniserver-error}.
     */
    @GET
    @Path( "/cool-period" )
    public Response coolPeriod()
    {
        return AdminCalls.answer( () ->
        {
            return Response.ok( Map.of( "period", schedules.getCoolPeriod() ) ).build();
        } );
    }

    // ============================================================
    //  Helpers
    // ============================================================

    /** Request body for create + update. Wrapped in a separate record so
     *  the same payload schema applies to both, and JAX-RS/Jackson
     *  doesn't have to deal with @QueryParam combinatorics. */
    public record ScheduleCreateRequest(
            String name,
            int operatingMode,
            int calMode,
            String calModeAttr)
    {
    }
}
