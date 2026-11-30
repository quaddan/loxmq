/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.miniserver.admin.AdminCommandException;
import com.quaddan.iot.loxmq.miniserver.admin.AdminCommandTimeoutException;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.ws.rs.core.Response;

import java.util.Map;
import java.util.function.Supplier;

/**
 * How a call to an admin service of the Miniserver (users, groups,
 * schedules) becomes a REST answer — one mapping for every endpoint.
 *
 * <table>
 *   <tr><th>Failure</th><th>Status</th><th>{@code code}</th></tr>
 *   <tr><td>{@link IllegalArgumentException} — what was sent cannot be used</td>
 *       <td>400</td><td>{@code invalid-input}</td></tr>
 *   <tr><td>{@link IllegalStateException} — the session is not RUNNING</td>
 *       <td>503</td><td>{@code session-not-running}</td></tr>
 *   <tr><td>{@link AdminCommandTimeoutException} — the Miniserver did not answer in time</td>
 *       <td>504</td><td>{@code miniserver-timeout}</td></tr>
 *   <tr><td>{@link AdminCommandException} — the Miniserver refused, or could not be reached</td>
 *       <td>502</td><td>{@code miniserver-error}</td></tr>
 * </table>
 */
final class AdminCalls
{
    private AdminCalls()
    {
    }

    /** The answer of {@code call}, or the error answer of the failure it ended with. */
    static Response answer( Supplier< Response > call )
    {
        try
        {
            return call.get();
        }
        catch ( IllegalArgumentException e )
        {
            return error( Response.Status.BAD_REQUEST, "invalid-input", LogText.reason( e ) );
        }
        catch ( IllegalStateException e )
        {
            return error( Response.Status.SERVICE_UNAVAILABLE, "session-not-running", LogText.reason( e ) );
        }
        catch ( AdminCommandTimeoutException e )
        {
            return error( Response.Status.GATEWAY_TIMEOUT, "miniserver-timeout", LogText.reason( e ) );
        }
        catch ( AdminCommandException e )
        {
            return error( Response.Status.BAD_GATEWAY, "miniserver-error", LogText.reason( e ) );
        }
    }

    /** {@code {"status":"error","code":…,"message":…}} with the given HTTP status. */
    static Response error( Response.Status status, String code, String message )
    {
        return Response.status( status )
                       .entity( Map.of( "status", "error",
                                        "code", code,
                                        "message", message == null ? "" : message ) )
                       .build();
    }
}
