/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.bootstrap.BootstrapTracker;
import com.quaddan.iot.loxmq.miniserver.connection.ConnectionModeResolver;
import com.quaddan.iot.loxmq.miniserver.connection.EndpointResolver;
import com.quaddan.iot.loxmq.miniserver.session.KeepAliveScheduler;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3Cache;
import com.quaddan.iot.loxmq.miniserver.session.ReconnectScheduler;
import com.quaddan.iot.loxmq.miniserver.session.SessionState;
import com.quaddan.iot.loxmq.miniserver.session.SessionTracker;
import com.quaddan.iot.loxmq.miniserver.session.TokenRefreshScheduler;
import com.quaddan.iot.loxmq.miniserver.state.MiniserverState;
import com.quaddan.iot.loxmq.transport.MqttClient;
import com.quaddan.iot.loxmq.transport.connection.TransportConnectionResolver;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Operational REST API for the binding.
 * <p>
 * Mounted under {@code /api/v1/}. Endpoints return JSON. The Qute-templated
 * HTML dashboard (rendered by a separate resource) consumes a subset of these
 * for the operator UI.
 *
 * <h3>Endpoints</h3>
 * Full surface is documented via the OpenAPI annotations on each method —
 * see {@code /q/openapi} on a running binding for the canonical reference.
 * The endpoints are spread over five classes, one per subject:
 * <ul>
 *   <li>State / introspection : {@code GET /api/v1/state} — this class</li>
 *   <li>Session lifecycle     : {@link SessionResource} — {@code POST /api/v1/bootstrap},
 *       {@code /connect}, {@code /connect-with-bootstrap}, {@code /reconnect},
 *       {@code /disconnect}, {@code /token/refresh}, {@code /token/kill}</li>
 *   <li>Commands              : {@link CommandsResource} — {@code POST /api/v1/commands},
 *       {@code GET|PUT /api/v1/commands/inbound}</li>
 *   <li>Miniserver system     : {@link SystemResource} — {@code POST /api/v1/system-command},
 *       {@code /sdcard/test}, {@code /firmware/check}, {@code /reboot}</li>
 *   <li>Transport lifecycle   : {@link TransportResource} — {@code POST /api/v1/transport/connect|disconnect},
 *       {@code GET /api/v1/transport/status}</li>
 * </ul>
 *
 * <h3>One mount point</h3>
 * Each of these classes carries {@code @Path("/api/v1")} and nothing more;
 * the rest of the address is on the method. A longer path on a class
 * ({@code /api/v1/state}, say) can hide the endpoints of the other classes
 * that start the same way — they then answer 404.
 *
 * <h3>Security note</h3>
 * No authentication on these endpoints. The binding is expected to run on a
 * LAN/VPN-only host with the HTTPS endpoint exposed through a reverse proxy
 * that handles auth (basic-auth, OIDC, mTLS). If the binding is ever exposed
 * directly to the internet, plug in {@code quarkus-smallrye-jwt} or
 * {@code quarkus-oidc} before going live. The inbound MQTT topics
 * ({@code …/command}, {@code …/api}) already drop retained messages
 * and cap payload size at 4 KB — the same hardening
 * posture is expected for any HTTP auth layer added later.
 */
@Path( "/api/v1" )
@Produces( MediaType.APPLICATION_JSON )
@Tag( name = ManagementResource.TAG, description = ManagementResource.TAG_DESCRIPTION )
public class ManagementResource
{
    /** The OpenAPI tag under which the five classes of the operational API appear. */
    static final String TAG             = "Management";
    static final String TAG_DESCRIPTION = "Operational endpoints to inspect and steer the binding.";

    @Inject
    LoxoneConfig config;

    @Inject
    MiniserverState miniserverState;

    @Inject
    ConnectionModeResolver modeResolver;

    @Inject
    EndpointResolver endpointResolver;

    @Inject
    BootstrapTracker bootstrapTracker;

    @Inject
    SessionTracker sessionTracker;

    @Inject
    TransportConnectionResolver transportResolver;

    @Inject
    LoxApp3Cache loxApp3Cache;

    @Inject
    ReconnectScheduler reconnectScheduler;

    @Inject
    TokenRefreshScheduler tokenRefreshScheduler;

    @Inject
    MqttClient mqtt;

    @Inject
    KeepAliveScheduler keepAliveScheduler;

    /** loxmq's own artifact version, injected by Quarkus from the Maven build.
     *  Surfaced at the root of {@code GET /api/v1/state} so an operator can
     *  confirm which binding release produced a given snapshot. The
     *  {@code defaultValue} is defensive — same pattern as
     *  {@code AppInfoPublisher#bindingVersion}. */
    @ConfigProperty( name = "quarkus.application.version", defaultValue = "unknown" )
    String bindingVersion;

    /**
     * {@code GET /api/v1/state} — aggregated runtime snapshot of the binding.
     * <p>
     * Read-only. Assembles a JSON object with {@code timestamp}, {@code miniserver}
     * (host/port/secure preference + resolved mode + endpoints + downgrade reason +
     * app uuid/info + parsed identity + {@code sessionEstablished}), {@code bootstrap}
     * (status/timings/lastError), {@code session} (state + token + loxApp3 cache +
     * reconnect + tokenRefresh blocks), {@code broker} (config + effective scheme/uri +
     * live {@code connected}), {@code health} (keepalive RTT, last handshake duration)
     * and loxmq's own {@code version}. No side effects. Always HTTP 200.
     */
    @GET
    @Path( "/state" )
    @Operation( summary = "Snapshot of the binding state",
                description = "Returns the active configuration and runtime status: " +
                              "the connection-mode resolution (preferred vs " +
                              "effective + downgrade reason), the parsed Miniserver " +
                              "identity, the handshake step, last " +
                              "broker publish, and reconnect counters." )
    public Map< String, Object > state()
    {
        // LinkedHashMap to keep field order stable in JSON output (helps log/diff readability).
        Map< String, Object > miniserver = new LinkedHashMap<>();
        miniserver.put( "host", config.miniserver().connection().host() );
        miniserver.put( "port", config.miniserver().connection().port() );
        miniserver.put( "secure", config.miniserver().connection().secure() );    // operator preference
        miniserver.put( "effectiveMode", modeResolver.effective().name() );              // PLAIN | SECURE
        miniserver.put( "effectiveEndpoint", endpointResolver.httpEndpoint().toString() );
        miniserver.put( "wsEndpoint", endpointResolver.wsEndpoint().toString() );
        miniserver.put( "downgradeReason", modeResolver.downgradeReason().orElse( null ) );
        miniserver.put( "uuid", config.miniserver().app().id() );
        miniserver.put( "info", config.miniserver().app().info() );
        miniserver.put( "identity", identityPayload() );
        // sessionEstablished mirrors the live session state — RUNNING means the
        // miniserver handshake completed and binary state-update
        // frames are flowing into the decoder.
        miniserver.put( "sessionEstablished", sessionTracker.state() == SessionState.RUNNING );

        Map< String, Object > broker = new LinkedHashMap<>();
        broker.put( "protocol", config.transport().connection().protocol() );    // raw config value
        broker.put( "secure", config.transport().connection().secure() );      // operator preference
        broker.put( "effectiveProtocol", transportResolver.effectiveProtocol() );         // resolved (tcp/ssl/ws/wss)
        broker.put( "effectiveUri", transportResolver.effectiveUri().toString() );
        broker.put( "host", config.transport().connection().host() );
        broker.put( "port", config.transport().connection().port() );
        broker.put( "path", config.transport().connection().path().orElse( "" ) );
        broker.put( "mode", config.transport().mode() );
        // Live broker state — true between transport/connect and the next
        // disconnect (clean or broker-initiated).
        broker.put( "connected", mqtt.isConnected() );

        Map< String, Object > bootstrapBlock = new LinkedHashMap<>();
        bootstrapBlock.put( "status", bootstrapTracker.status().name() );
        bootstrapBlock.put( "startedAt", bootstrapTracker.startedAt().map( Object::toString ).orElse( null ) );
        bootstrapBlock.put( "completedAt", bootstrapTracker.completedAt().map( Object::toString ).orElse( null ) );
        bootstrapBlock.put( "durationMs", bootstrapTracker.lastDuration().map( d -> ( Object ) d.toMillis() ).orElse( null ) );
        bootstrapBlock.put( "lastError", bootstrapTracker.lastError().orElse( null ) );

        Map< String, Object > sessionBlock = new LinkedHashMap<>();
        sessionBlock.put( "state", sessionTracker.state().name() );
        sessionBlock.put( "stateChangedAt", sessionTracker.stateChangedAt().toString() );
        sessionBlock.put( "connectedAt", sessionTracker.connectedAt().map( Object::toString ).orElse( null ) );
        sessionBlock.put( "lastError", sessionTracker.lastError().orElse( null ) );
        sessionTracker.token().ifPresent( t ->
                                          {
                                              Map< String, Object > tk = new LinkedHashMap<>();
                                              tk.put( "expiresAt", t.expiresAt().toString() );
                                              tk.put( "tokenRights", t.tokenRights() );
                                              tk.put( "unsecurePass", t.unsecurePass() );
                                              tk.put( "expired", t.expired() );
                                              sessionBlock.put( "token", tk );
                                          } );

        Map< String, Object > loxApp3Block = new LinkedHashMap<>();
        loxApp3Block.put( "cacheDirectory", loxApp3Cache.directoryPath() );
        loxApp3Block.put( "cached", loxApp3Cache.isCached() );
        sessionBlock.put( "loxApp3", loxApp3Block );

        Map< String, Object > reconnectBlock = new LinkedHashMap<>();
        reconnectBlock.put( "enabled", config.miniserver().reconnect().enable() );
        reconnectBlock.put( "attemptCount", reconnectScheduler.attemptCount() );
        reconnectBlock.put( "pending", reconnectScheduler.isReconnectPending() );
        sessionBlock.put( "reconnect", reconnectBlock );

        Map< String, Object > tokenRefreshBlock = new LinkedHashMap<>();
        tokenRefreshBlock.put( "periodSec", config.miniserver().security().token().refresh().period().toSeconds() );
        tokenRefreshBlock.put( "pending", tokenRefreshScheduler.isRefreshPending() );
        sessionBlock.put( "tokenRefresh", tokenRefreshBlock );

        // Health block — observability surface mirroring the Micrometer
        // meters at /q/metrics so operators get the same view from the
        // dashboard / REST without scraping Prometheus.
        Map< String, Object > healthBlock = new LinkedHashMap<>();
        healthBlock.put( "keepaliveScheduled", keepAliveScheduler.isScheduled() );
        healthBlock.put( "lastKeepaliveRttMs",
                         keepAliveScheduler.lastRtt().map( d -> ( Object ) d.toMillis() ).orElse( null ) );
        healthBlock.put( "lastKeepaliveResponseAt",
                         keepAliveScheduler.lastResponseAt().map( Object::toString ).orElse( null ) );
        healthBlock.put( "lastHandshakeDurationMs",
                         sessionTracker.lastHandshakeDuration().map( d -> ( Object ) d.toMillis() ).orElse( null ) );

        Map< String, Object > root = new LinkedHashMap<>();
        root.put( "timestamp", Instant.now().toString() );
        root.put( "miniserver", miniserver );
        root.put( "bootstrap", bootstrapBlock );
        root.put( "session", sessionBlock );
        root.put( "broker", broker );
        root.put( "health", healthBlock );
        // loxmq's own build version — lets an operator confirm which binding
        // release produced this snapshot.
        root.put( "version", bindingVersion );
        return root;
    }

    private Map< String, Object > identityPayload()
    {
        return miniserverState.identity()
                              .< Map< String, Object > >map( id ->
                                                             {
                                                                 Map< String, Object > m = new HashMap<>();
                                                                 m.put( "serial", id.serial() );
                                                                 m.put( "version", id.version().toString() );
                                                                 m.put( "generation", id.generation().name() );
                                                                 m.put( "httpsStatus", id.httpsStatus().name() );
                                                                 m.put( "address", id.address() );
                                                                 m.put( "local", id.local() );
                                                                 m.put( "isInTrust", id.isInTrust() );
                                                                 return m;
                                                             } )
                              .orElse( null );
    }
}
