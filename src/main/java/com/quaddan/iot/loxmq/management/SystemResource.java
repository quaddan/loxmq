/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.fasterxml.jackson.databind.JsonNode;
import com.quaddan.iot.loxmq.miniserver.admin.AdminCommandException;
import com.quaddan.iot.loxmq.miniserver.admin.AdminCommandResponses;
import com.quaddan.iot.loxmq.miniserver.admin.MiniserverAdminCommandClient;
import com.quaddan.iot.loxmq.miniserver.session.SessionState;
import com.quaddan.iot.loxmq.miniserver.session.SessionTracker;
import com.quaddan.iot.loxmq.miniserver.state.FirmwareUpdateService;
import com.quaddan.iot.loxmq.miniserver.state.SdCardHealthService;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * What is asked of the Miniserver itself: the commands of the {@code /system}
 * page, the checks run on demand from the dashboard, and the reboot.
 *
 * <p>Part of the operational API presented in {@link ManagementResource}:
 * same {@code /api/v1} mount point, same "Management" tag, same security note.
 *
 * <ul>
 *   <li>{@code POST /api/v1/system-command} — run a command of the fixed menu
 *       ({@link SystemCommandRegistry})</li>
 *   <li>{@code POST /api/v1/sdcard/test}, {@code /firmware/check} — run a
 *       check now</li>
 *   <li>{@code POST /api/v1/reboot} — reboot the Miniserver</li>
 * </ul>
 */
@Path( "/api/v1" )
@Produces( MediaType.APPLICATION_JSON )
@Tag( name = ManagementResource.TAG, description = ManagementResource.TAG_DESCRIPTION )
public class SystemResource
{
    private static final Logger LOG = Logger.getLogger( SystemResource.class );

    @Inject
    SessionTracker sessionTracker;

    @Inject
    SdCardHealthService sdCardHealth;

    @Inject
    FirmwareUpdateService firmwareUpdateService;

    @Inject
    MiniserverAdminCommandClient adminClient;

    @Inject
    SystemCommandRegistry systemCommands;

    /**
     * {@code POST /api/v1/system-command} — run a Miniserver SYSTEM / PLC /
     * CONFIG / CAN-bus diagnostic command and return the Miniserver's raw
     * {@code LL} JSON reply verbatim.
     * <p>
     * The command must appear in the curated catalogue
     * ({@code system-commands.json}) — the backend {@link SystemCommandRegistry}
     * is the single allow-list, so user-management, token and crypto commands
     * can never be routed here even though they share the {@code jdev/sys/}
     * namespace. Sent via
     * {@link MiniserverAdminCommandClient#sendResolvedPath} (authenticated HTTPS
     * GET on the session token). 400 on a blank / unlisted command, 409 when the
     * session is not RUNNING, 502 on a Miniserver / transport error.
     */
    @POST
    @Path( "/system-command" )
    @Consumes( MediaType.APPLICATION_JSON )
    @Operation( summary = "Run a catalogued jdev diagnostic command; return the raw LL reply" )
    public Response systemCommand( SystemCommandRequest req )
    {
        String cmd = req != null && req.command() != null ? req.command().trim() : "";
        if ( cmd.isBlank() )
        {
            return Response.status( Response.Status.BAD_REQUEST )
                           .entity( Map.of( "status", "error", "reason", "command is required" ) ).build();
        }
        // The curated catalogue is the authority: only commands listed in
        // system-commands.json (exact, or the <cmd>/<value> form of a
        // parameterised one) may run — nothing else, by construction.
        // The catalogue decides, and gives back the path to request: for a
        // command with a value, that value checked and encoded for the URL.
        Optional< String > path = systemCommands.resolve( cmd );
        if ( path.isEmpty() )
        {
            return Response.status( Response.Status.BAD_REQUEST )
                           .entity( Map.of( "status", "error",
                                            "reason", "command is not in the system-command catalogue, "
                                                      + "or its value does not have the expected form",
                                            "command", cmd ) ).build();
        }
        try
        {
            JsonNode ll = adminClient.sendResolvedPath( path.get(), Duration.ofSeconds( 8 ) );
            return Response.ok( ll ).build();
        }
        catch ( IllegalStateException e )
        {
            return Response.status( Response.Status.CONFLICT )
                           .entity( Map.of( "status", "error", "reason", LogText.reason( e ),
                                            "state", sessionTracker.state().name() ) ).build();
        }
        catch ( AdminCommandException e )
        {
            return Response.status( Response.Status.BAD_GATEWAY )
                           .entity( Map.of( "status", "error", "reason", LogText.reason( e ),
                                            "command", cmd ) ).build();
        }
    }

    /** Request body for {@code POST /api/v1/system-command}. */
    public record SystemCommandRequest( String command )
    {
    }

    /**
     * {@code POST /api/v1/sdcard/test} — run the SD-card self-test on demand.
     * <p>
     * Calls {@code sdCardHealth.runSelfTest()} (triggers the Miniserver self-test). On empty
     * result: HTTP 502 ({@code BAD_GATEWAY}) with a failure reason. On success: HTTP 200 with
     * {@code healthy}, {@code detail} and {@code checkedAt}.
     */
    @POST
    @Path( "/sdcard/test" )
    @Operation( summary = "Run the SD-card self-test now (jdev/sys/sdtest)",
                description = "Triggers an on-demand SD-card self-test on the Miniserver and returns the " +
                              "fresh result. Lets the operator re-run it any time without restarting LoxMQ " +
                              "(it otherwise runs once automatically on each RUNNING transition)." )
    public Response runSdCardTest()
    {
        var result = sdCardHealth.runSelfTest();
        if ( result.isEmpty() )
        {
            return Response.status( Response.Status.BAD_GATEWAY )
                           .entity( Map.of( "status", "error",
                                            "reason", "SD-card self-test failed or was rejected (see logs)" ) )
                           .build();
        }
        var status = result.get();
        return Response.ok( Map.of( "status", "ok",
                                    "healthy", status.healthy(),
                                    "detail", status.detail(),
                                    "checkedAt", status.checkedAt().toString() ) ).build();
    }

    /**
     * {@code POST /api/v1/firmware/check} — run the firmware-version check on demand.
     * <p>
     * Calls {@code firmwareUpdateService.runCheck()} (fetches Loxone's public {@code updatecheck.xml}).
     * On empty result (check failed or no Miniserver identity yet): HTTP 502 ({@code BAD_GATEWAY})
     * with a reason. On success: HTTP 200 with {@code upToDate}, {@code latest} and {@code checkedAt}.
     */
    @POST
    @Path( "/firmware/check" )
    @Operation( summary = "Check the latest available Miniserver firmware now (updatecheck.xml)",
                description = "Triggers an on-demand firmware-version check against Loxone's public " +
                              "updatecheck.xml and returns the fresh result. Lets the operator re-run it " +
                              "any time without restarting LoxMQ (it otherwise runs once per RUNNING transition)." )
    public Response runFirmwareCheck()
    {
        var result = firmwareUpdateService.runCheck();
        if ( result.isEmpty() )
        {
            return Response.status( Response.Status.BAD_GATEWAY )
                           .entity( Map.of( "status", "error",
                                            "reason", "firmware check failed or no Miniserver identity yet (see logs)" ) )
                           .build();
        }
        var status = result.get();
        return Response.ok( Map.of( "status", "ok",
                                    "upToDate", status.upToDate(),
                                    "latest", status.latest().toString(),
                                    "checkedAt", status.checkedAt().toString() ) ).build();
    }

    /**
     * {@code POST /api/v1/reboot} — reboot the Miniserver.
     * <p>
     * Sends {@code jdev/sps/restart} over the HTTPS + autht admin channel via
     * {@code adminClient.sendAndAwait("restart", 8s)} + {@code requireOk}. Gated on
     * {@code SessionState.RUNNING} (a valid JWT is needed to sign the autht). Restarts the device
     * (~30–60 s downtime); the session auto-reconnects afterwards. Logs INFO on acceptance.
     *
     * Responses: HTTP 409 ({@code CONFLICT}) when state != RUNNING; 200 on acceptance; 502
     * ({@code BAD_GATEWAY}) on {@link AdminCommandException} (e.g. user lacks Sys-WS rights, logged WARN).
     */
    @POST
    @Path( "/reboot" )
    @Operation( summary = "Reboot the Miniserver",
                description = "Sends jdev/sps/restart over the HTTPS + autht admin channel " +
                              "(the same path used by /schedules and /users). The Miniserver " +
                              "restarts — expect ~30–60 s of downtime: the WebSocket session " +
                              "drops and ReconnectScheduler re-establishes it automatically " +
                              "once the Miniserver is back. Requires the configured user to " +
                              "hold the Sys-WS permission (bit 0x00000100) in Loxone Config. " +
                              "Refuses with 409 if the session is not RUNNING (no valid JWT to " +
                              "sign the autht), and 502 if the Miniserver rejects the command " +
                              "(e.g. the user lacks Sys-WS rights)." )
    public Response reboot()
    {
        // The admin client needs a valid JWT (held only in RUNNING) to compute
        // the autht HMAC. Gate explicitly so the operator gets a clear 409
        // instead of a cryptic autht failure from deep in sendAndAwait.
        if ( sessionTracker.state() != SessionState.RUNNING )
        {
            return Response.status( Response.Status.CONFLICT )
                           .entity( Map.of(
                                   "status", "refused",
                                   "error", "not_running",
                                   "message", "Session must be RUNNING to reboot — current state: "
                                              + sessionTracker.state().name(),
                                   "state", sessionTracker.state().name() ) )
                           .build();
        }
        try
        {
            // jdev/sps/restart — restarts the Miniserver. The reply normally
            // lands before the restart actually kicks in; requireOk surfaces a
            // non-200 Code (e.g. 403 when the user lacks Sys-WS) as an
            // AdminCommandException, caught below.
            JsonNode ll = adminClient.sendAndAwait( "restart", Duration.ofSeconds( 8 ) );
            AdminCommandResponses.requireOk( ll, "restart" );
            LOG.info( "POST /api/v1/reboot → jdev/sps/restart accepted; Miniserver restarting" );
            return Response.ok( Map.of(
                    "status", "ok",
                    "message", "reboot command accepted — Miniserver restarting; "
                               + "the session will auto-reconnect once it is back",
                    "state", sessionTracker.state().name() ) ).build();
        }
        catch ( AdminCommandException e )
        {
            LOG.warnf( "POST /api/v1/reboot → 502: %s", LogText.reason( e ) );
            return Response.status( Response.Status.BAD_GATEWAY )
                           .entity( Map.of(
                                   "status", "failed",
                                   "error", "miniserver-error",
                                   "message", LogText.reason( e ),
                                   "state", sessionTracker.state().name() ) )
                           .build();
        }
    }
}
