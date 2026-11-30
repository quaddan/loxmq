/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.bootstrap.BootstrapException;
import com.quaddan.iot.loxmq.miniserver.bootstrap.BootstrapOrchestrator;
import com.quaddan.iot.loxmq.miniserver.bootstrap.BootstrapTracker;
import com.quaddan.iot.loxmq.miniserver.connection.ConnectionModeResolver;
import com.quaddan.iot.loxmq.miniserver.identity.MiniserverIdentity;
import com.quaddan.iot.loxmq.miniserver.session.MiniserverToken;
import com.quaddan.iot.loxmq.miniserver.session.SessionException;
import com.quaddan.iot.loxmq.miniserver.session.SessionOrchestrator;
import com.quaddan.iot.loxmq.miniserver.session.SessionState;
import com.quaddan.iot.loxmq.miniserver.session.SessionTracker;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The connection to the Miniserver, steered by hand: the HTTP bootstrap, the
 * WebSocket session and the token of that session.
 *
 * <p>Part of the operational API presented in {@link ManagementResource}:
 * same {@code /api/v1} mount point, same "Management" tag, same security note.
 *
 * <ul>
 *   <li>{@code POST /api/v1/bootstrap} — run the HTTP bootstrap</li>
 *   <li>{@code POST /api/v1/connect}, {@code /connect-with-bootstrap},
 *       {@code /reconnect}, {@code /disconnect} — open and close the session</li>
 *   <li>{@code POST /api/v1/token/refresh}, {@code /token/kill} — its token</li>
 * </ul>
 */
@Path( "/api/v1" )
@Produces( MediaType.APPLICATION_JSON )
@Tag( name = ManagementResource.TAG, description = ManagementResource.TAG_DESCRIPTION )
public class SessionResource
{
    private static final Logger LOG = Logger.getLogger( SessionResource.class );

    @Inject
    LoxoneConfig config;

    @Inject
    ConnectionModeResolver modeResolver;

    @Inject
    BootstrapOrchestrator bootstrap;

    @Inject
    BootstrapTracker bootstrapTracker;

    @Inject
    SessionOrchestrator session;

    @Inject
    SessionTracker sessionTracker;

    /**
     * {@code POST /api/v1/bootstrap} — run the Miniserver HTTP bootstrap synchronously.
     * <p>
     * Calls {@code bootstrap.run()} (hits {@code jdev/cfg/apiKey} + {@code jdev/sys/getPublicKey},
     * populates MiniserverState and loads the RSA public key). Idempotent — re-runs the full
     * sequence each time. On success: HTTP 200 with the parsed identity (serial, version,
     * generation, httpsStatus) + {@code effectiveMode} + {@code durationMs}. On
     * {@link BootstrapException}: HTTP 502 ({@code BAD_GATEWAY}) with the error message (logged WARN).
     */
    @POST
    @Path( "/bootstrap" )
    @Operation( summary = "Run the Miniserver HTTP bootstrap",
                description = "Synchronously hits jdev/cfg/apiKey + jdev/sys/getPublicKey, " +
                              "populates MiniserverState with the parsed identity (so the " +
                              "ConnectionModeResolver can re-evaluate secure vs plain), and " +
                              "loads the RSA public key into the crypto service so the " +
                              "keyexchange step can run. Returns 200 with the parsed identity on " +
                              "success, 502 with the underlying error on failure. Idempotent " +
                              "— re-runs the full sequence each time." )
    public Response runBootstrap()
    {
        try
        {
            MiniserverIdentity    identity = bootstrap.run();
            Map< String, Object > body     = new LinkedHashMap<>();
            body.put( "status", "success" );
            body.put( "durationMs", bootstrapTracker.lastDuration().map( d -> ( Object ) d.toMillis() ).orElse( -1L ) );
            body.put( "serial", identity.serial() );
            body.put( "version", identity.version().toString() );
            body.put( "generation", identity.generation().name() );
            body.put( "httpsStatus", identity.httpsStatus().name() );
            body.put( "effectiveMode", modeResolver.effective().name() );
            return Response.ok( body ).build();
        }
        catch ( BootstrapException e )
        {
            LOG.warnf( "POST /api/v1/bootstrap → 502: %s", LogText.reason( e ) );
            return Response.status( Response.Status.BAD_GATEWAY )
                           .entity( Map.of(
                                   "status", "failed",
                                   "error", "bootstrap_failed",
                                   "message", LogText.reason( e ) ) )
                           .build();
        }
    }

    /**
     * {@code POST /api/v1/connect} — open the WebSocket session and run the handshake.
     * <p>
     * Calls {@code session.connectAndWait(timeout)} (ws/wss connect + keyexchange + getkey2 +
     * getjwt). Requires a prior bootstrap (loaded public key). On success: HTTP 200 with
     * {@code state} + acquired token metadata (expiresAt, tokenRights, unsecurePass). On
     * {@link SessionException}: HTTP 502 ({@code BAD_GATEWAY}) with the error + current state
     * (logged WARN). Opens a live WS session to the Miniserver.
     */
    @POST
    @Path( "/connect" )
    @Operation( summary = "Open the WebSocket session and run the handshake",
                description = "Connects to the Miniserver over ws/wss (per the resolved " +
                              "ConnectionMode), sends the keyexchange command, then performs " +
                              "the getkey2 (HTTP) + getjwt (encrypted WS) sequence. Returns 200 " +
                              "with the acquired JWT metadata on success, 502 on handshake " +
                              "failure, 504 on timeout. Requires bootstrap (POST /api/v1/bootstrap) " +
                              "to have run first — the orchestrator refuses to connect without a " +
                              "loaded public key." )
    public Response connect()
    {
        long timeoutSec = config.miniserver().connection().http().requestTimeout().toSeconds() + 10;
        try
        {
            MiniserverToken       token = session.connectAndWait( timeoutSec );
            Map< String, Object > body  = new LinkedHashMap<>();
            body.put( "status", "success" );
            body.put( "state", sessionTracker.state().name() );
            body.put( "expiresAt", token.expiresAt().toString() );
            body.put( "tokenRights", token.tokenRights() );
            body.put( "unsecurePass", token.unsecurePass() );
            return Response.ok( body ).build();
        }
        catch ( SessionException e )
        {
            LOG.warnf( "POST /api/v1/connect → 502: %s", LogText.reason( e ) );
            return Response.status( Response.Status.BAD_GATEWAY )
                           .entity( Map.of(
                                   "status", "failed",
                                   "error", "handshake_failed",
                                   "message", LogText.reason( e ),
                                   "state", sessionTracker.state().name() ) )
                           .build();
        }
    }

    /**
     * {@code POST /api/v1/disconnect} — close the WebSocket session cleanly.
     * <p>
     * Calls {@code session.disconnectAndCancelToken(...)}: the token of the session is cancelled
     * on the Miniserver first (unless {@code loxone.miniserver.security.token.kill-on-close} is
     * {@code false}), then a normal-closure close frame drops the session. Idempotent — no-op if
     * already disconnected. Always HTTP 200 with {@code status=ok}, the current {@code state},
     * {@code tokenCancelled} (true when the Miniserver confirmed) and {@code token} (a few words
     * on what became of the token).
     */
    @POST
    @Path( "/disconnect" )
    @Operation( summary = "Close the WebSocket session cleanly",
                description = "Cancels the token of the session on the Miniserver (unless " +
                              "loxone.miniserver.security.token.kill-on-close=false), then sends a " +
                              "normal-closure close frame and drops the session. The answer says " +
                              "whether the Miniserver confirmed the cancellation (tokenCancelled). " +
                              "Idempotent; no-op if already disconnected." )
    public Response disconnect()
    {
        SessionOrchestrator.TokenCancellation token =
                session.disconnectAndCancelToken( "operator request via /api/v1/disconnect" );
        Map< String, Object > body = new LinkedHashMap<>();
        body.put( "status", "ok" );
        body.put( "state", sessionTracker.state().name() );
        body.put( "tokenCancelled", token.confirmed() );
        body.put( "token", token.description() );
        return Response.ok( body ).build();
    }

    /**
     * {@code POST /api/v1/reconnect} — force a fresh Miniserver session.
     * <p>
     * Calls {@code session.disconnect(...)} then delegates to {@link #connect()}, so the
     * response + status codes are exactly those of {@code POST /api/v1/connect} (200 on success,
     * 502 on handshake failure). Drops and re-establishes the live WS session. The token is NOT
     * cancelled here: the session is opened again at once ({@code POST /api/v1/token/kill} does
     * that).
     */
    @POST
    @Path( "/reconnect" )
    @Operation( summary = "Force a Miniserver reconnect — disconnect + connect in one call",
                description = "Convenience wrapper around POST /disconnect + POST /connect. " +
                              "Use it to force a fresh session after a config tweak or a " +
                              "Miniserver-side issue." )
    public Response reconnect()
    {
        session.disconnect( "operator-triggered reconnect" );
        return connect();
    }

    /**
     * {@code POST /api/v1/token/kill} — invalidate the current Miniserver JWT.
     * <p>
     * If no token is held locally: HTTP 200 with {@code "no token to kill"}, no network call.
     * Otherwise calls {@code session.killToken()} (sends {@code jdev/sys/killtoken/...} over the
     * encrypted WS, waits a moment for the reaction of the Miniserver, then closes the local WS)
     * and returns HTTP 200 with the current {@code state} and {@code tokenCancelled}: true when
     * the Miniserver confirmed the cancellation. The session is closed whatever the answer. The
     * next connect re-runs the full handshake.
     */
    @POST
    @Path( "/token/kill" )
    @Operation( summary = "Invalidate the current miniserver JWT",
                description = "Sends jdev/sys/killtoken/<hash>/<user> to the miniserver (encrypted " +
                              "WS frame) to invalidate the token server-side, waits a moment for " +
                              "its reaction (it closes the connection once the token is cancelled), " +
                              "then closes the local WS in any case. " +
                              "tokenCancelled says whether the Miniserver confirmed. The next " +
                              "connect re-runs the full key-exchange + token-request handshake " +
                              "from scratch. If no token is held locally, returns 200 + " +
                              "\"no token to kill\" without any network call." )
    public Response killToken()
    {
        Map< String, Object > body = new LinkedHashMap<>();
        body.put( "status", "ok" );
        if ( sessionTracker.token().isEmpty() )
        {
            body.put( "message", "no token to kill" );
            body.put( "tokenCancelled", false );
            return Response.ok( body ).build();
        }
        SessionOrchestrator.TokenCancellation token = session.killToken();
        body.put( "message", "session closed; token: " + token.description() );
        body.put( "state", sessionTracker.state().name() );
        body.put( "tokenCancelled", token.confirmed() );
        return Response.ok( body ).build();
    }

    /**
     * {@code POST /api/v1/token/refresh} — manually trigger a JWT refresh.
     * <p>
     * Gated on {@code SessionState.RUNNING} and a locally-held token. Calls
     * {@code session.refreshToken()} (sends {@code jdev/sys/refreshjwt/...} over the encrypted WS);
     * the reply lands async and updates {@code token.expiresAt}. Returns immediately after the send
     * (does not wait for the reply) — poll {@code /api/v1/state} for the new expiry.
     *
     * Responses: HTTP 409 ({@code CONFLICT}) when state != RUNNING ({@code not_running}) or no token
     * held ({@code no_token}); 200 after the WS send.
     */
    @POST
    @Path( "/token/refresh" )
    @Operation( summary = "Manually trigger a JWT refresh",
                description = "Operator-driven equivalent of the periodic refresh fired by " +
                              "TokenRefreshScheduler (24h). Sends jdev/sys/refreshjwt/" +
                              "<hash>/<user> (encrypted) over the WS ; the reply lands async via " +
                              "onTokenRefreshReply and updates token.expiresAt in the session " +
                              "tracker. Returns 200 immediately after the WS send (does NOT wait " +
                              "for the reply). Operator polls /api/v1/state to see the new " +
                              "expiresAt. Refuses with 409 if state != RUNNING or no token is " +
                              "held locally." )
    public Response refreshToken()
    {
        if ( sessionTracker.state() != SessionState.RUNNING )
        {
            return Response.status( Response.Status.CONFLICT )
                           .entity( Map.of(
                                   "status", "refused",
                                   "error", "not_running",
                                   "message", "Session must be RUNNING to refresh — current state: "
                                              + sessionTracker.state().name(),
                                   "state", sessionTracker.state().name() ) )
                           .build();
        }
        if ( sessionTracker.token().isEmpty() )
        {
            return Response.status( Response.Status.CONFLICT )
                           .entity( Map.of(
                                   "status", "refused",
                                   "error", "no_token",
                                   "message", "No token held locally — connect first.",
                                   "state", sessionTracker.state().name() ) )
                           .build();
        }
        session.refreshToken();
        return Response.ok( Map.of(
                "status", "ok",
                "message", "refreshjwt sent — reply lands async, poll /api/v1/state for the new expiresAt",
                "state", sessionTracker.state().name() ) ).build();
    }

    /**
     * {@code POST /api/v1/connect-with-bootstrap} — run bootstrap then open the WS session.
     * <p>
     * Step 1 {@code bootstrap.run()} (idempotent, re-runs the full sequence); on
     * {@link BootstrapException} returns HTTP 502 ({@code BAD_GATEWAY}) with {@code step=bootstrap}
     * and the connect step is NOT attempted (logged WARN). Step 2 {@code session.connectAndWait(...)};
     * on success HTTP 200 with the bootstrap identity + token metadata, on {@link SessionException}
     * HTTP 502 with {@code step=connect} + current state + the already-successful bootstrap status
     * (logged WARN). Backs the dashboard "Connect to Miniserver" button.
     */
    @POST
    @Path( "/connect-with-bootstrap" )
    @Operation( summary = "Atomically run HTTP bootstrap + open WS session",
                description = "Convenience for the dashboard's 'Connect to Miniserver' button. " +
                              "Runs jdev/cfg/apiKey + jdev/sys/getPublicKey, then if that " +
                              "succeeds opens the WS and runs the handshake (keyexchange + getkey2 " +
                              "+ getjwt). If bootstrap fails, the connect step is NOT attempted " +
                              "and the response surfaces the bootstrap error. If connect fails after " +
                              "a successful bootstrap, the response surfaces the connect error and " +
                              "the bootstrap status is included so the operator sees the partial " +
                              "progress." )
    public Response connectWithBootstrap()
    {
        // Step 1 — bootstrap. Re-runs the full sequence every time.
        MiniserverIdentity identity;
        try
        {
            identity = bootstrap.run();
        }
        catch ( BootstrapException e )
        {
            LOG.warnf( "POST /api/v1/connect-with-bootstrap → bootstrap step failed: %s", LogText.reason( e ) );
            return Response.status( Response.Status.BAD_GATEWAY )
                           .entity( Map.of(
                                   "status", "failed",
                                   "step", "bootstrap",
                                   "error", "bootstrap_failed",
                                   "message", LogText.reason( e ) ) )
                           .build();
        }

        // Step 2 — connect. Bootstrap success guarantees the public key is
        // loaded, so connect() can proceed straight to the handshake.
        long timeoutSec = config.miniserver().connection().http().requestTimeout().toSeconds() + 10;
        try
        {
            MiniserverToken       token = session.connectAndWait( timeoutSec );
            Map< String, Object > body  = new LinkedHashMap<>();
            body.put( "status", "success" );
            body.put( "state", sessionTracker.state().name() );
            body.put( "bootstrap", Map.of(
                    "durationMs", bootstrapTracker.lastDuration().map( d -> ( Object ) d.toMillis() ).orElse( -1L ),
                    "serial", identity.serial(),
                    "version", identity.version().toString(),
                    "generation", identity.generation().name(),
                    "httpsStatus", identity.httpsStatus().name() ) );
            body.put( "token", Map.of(
                    "expiresAt", token.expiresAt().toString(),
                    "tokenRights", token.tokenRights(),
                    "unsecurePass", token.unsecurePass() ) );
            return Response.ok( body ).build();
        }
        catch ( SessionException e )
        {
            LOG.warnf( "POST /api/v1/connect-with-bootstrap → connect step failed: %s", LogText.reason( e ) );
            return Response.status( Response.Status.BAD_GATEWAY )
                           .entity( Map.of(
                                   "status", "failed",
                                   "step", "connect",
                                   "error", "handshake_failed",
                                   "message", LogText.reason( e ),
                                   "state", sessionTracker.state().name(),
                                   "bootstrap", Map.of(
                                           "status", "success",
                                           "durationMs", bootstrapTracker.lastDuration().map( d -> ( Object ) d.toMillis() ).orElse( -1L ) ) ) )
                           .build();
        }
    }
}
