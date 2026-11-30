/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

/**
 * WebSocket close codes documented by Loxone in
 * <i>Communicating with the Miniserver V17.0</i> (March 2026), sections
 * <i>Websocket Close Codes</i> and <i>What can go wrong</i>.
 * <p>
 * The standard RFC 6455 codes (1000-1015) are not enumerated here; they map
 * to {@link #STANDARD_OR_UNKNOWN}. The Loxone-specific {@code 4xxx} range
 * needs explicit handling — each carries a distinct recommended client
 * response — and so does {@code 1006}: no peer ever sends it, it is how a
 * connection that ended without a Close frame is reported — by the transport
 * itself when the Miniserver went silent ({@link #CONNECTION_LOST}).
 *
 * <h3>Close-code representation</h3>
 * This binding uses the JDK's {@link java.net.http.WebSocket}, which exposes
 * the close code as a bare {@code int} — {@link #from(int)} adapts it to this
 * enum.
 *
 * <h3>{@link ReconnectPolicy}</h3>
 * Each enum value carries the policy the reconnect scheduler should apply.
 * The values map roughly to "standard backoff", "wait a long time", or
 * "give up entirely" — see the constants' javadoc for the per-code
 * rationale.
 */
public enum LoxoneCloseCode
{
    /**
     * 4003 — Client blocked due to too many failed login attempts.
     * Per spec: <i>"If you are blocked due to too many failed login attempts,
     * the Miniserver will block you for a certain time. The WebSocket
     * closes right after it opens with a Close Code of 4003."</i>
     * Reconnecting immediately would only extend the block — long pause required.
     */
    LOGIN_BLOCKED(
            4003,
            "Login attempts blocked: too many failed logins. Miniserver has temporarily blacklisted this client. "
            + "Reconnecting too soon will extend the block.",
            ReconnectPolicy.LONG_PAUSE ),

    /**
     * 4004 — Some user (not necessarily the current one) was changed by an
     * administrator. The miniserver invalidates all sessions to force a
     * clean state. Safe to reconnect — the new handshake obtains a fresh token.
     * Since 17.3 also sent when the user has to set a new password (reason
     * {@code pwdChangeRequired}): the login that follows is then refused, and
     * that refusal says why (see {@code SessionOrchestrator}, loginRefused).
     */
    SOME_USER_CHANGED(
            4004,
            "Some user has been changed on the miniserver. Reconnecting with a fresh handshake.",
            ReconnectPolicy.NORMAL ),

    /**
     * 4005 — The user this binding authenticates as was changed (password,
     * permissions, etc.). Same recovery as 4004 — re-handshake with the
     * (presumably still valid) credentials.
     */
    CURRENT_USER_CHANGED(
            4005,
            "The user currently connected has been changed (by themself or by another user). "
            + "Reconnecting with a fresh handshake.",
            ReconnectPolicy.NORMAL ),

    /**
     * 4006 — The user this binding authenticates as has been disabled. Any
     * subsequent connection attempt is rejected with 401. Reconnecting is
     * pointless until an operator re-enables the user via Loxone Config.
     */
    CURRENT_USER_DISABLED(
            4006,
            "The user trying to establish a connection has been DISABLED on the miniserver. "
            + "Reconnection attempts will keep failing with 401 until the user is re-enabled in Loxone Config. "
            + "STAYING OFFLINE.",
            ReconnectPolicy.DO_NOT_RECONNECT ),

    /**
     * 4007 — Miniserver is performing a firmware update (spec: <i>"The
     * Miniserver is currently performing an update"</i>). It is unavailable
     * for a few minutes, then comes back by itself — the very situation the
     * fixed out-of-service cadence exists for. A long pause here would leave
     * the binding offline for hours after an update that took minutes.
     */
    MINISERVER_UPDATING(
            4007,
            "Miniserver is currently performing an update and will be unavailable for a few minutes. "
            + "Reconnecting on the fixed out-of-service cadence (initial delay + retry interval).",
            ReconnectPolicy.OUT_OF_SERVICE ),

    /**
     * 4008 — Miniserver has no event slots left for this client. Per spec
     * the miniserver can serve at most 31 concurrent clients with live
     * status updates. Retry with a longer delay; may succeed once another
     * client disconnects.
     */
    NO_EVENT_SLOTS(
            4008,
            "Miniserver has no event slots available for this connection (max 31 concurrent clients). "
            + "Retrying with a longer delay.",
            ReconnectPolicy.LONG_PAUSE ),

    /**
     * 4009 — Observed empirically (Miniserver fw 17.0.3.31) as the WS close
     * code emitted alongside the documented OUT_OF_SERVICE binary indicator
     * (Loxone "identifier 5") when the Miniserver goes out of service: a
     * reboot or firmware update. NOT listed in the vendored V17.0 doc, which
     * stops at 4008 — treat as a doc-drift item to re-validate against a
     * newer revision. The reboot reconnect is primarily driven by the
     * documented OUT_OF_SERVICE binary message; this mapping is the
     * belt-and-suspenders path for the close itself.
     */
    MINISERVER_OUT_OF_SERVICE(
            4009,
            "Miniserver is going out of service (reboot / firmware update). "
            + "Reconnecting on the fixed out-of-service cadence (initial delay + retry interval).",
            ReconnectPolicy.OUT_OF_SERVICE ),

    /**
     * 1006 — not a code the Miniserver sends: the WebSocket standard
     * (RFC 6455 §7.4.1) keeps it for a connection that ended without a Close
     * frame. Two things report it:
     * <ul>
     *   <li>the transport, when nothing has been received for
     *       {@code loxone.miniserver.connection.ws.lost-after-silence} — the
     *       Miniserver was switched off, a cable was pulled, it froze: none
     *       of them closes the connection;</li>
     *   <li>the WebSocket client of the JDK, when the other side ends the
     *       connection without the closing exchange — it just hangs up. (A
     *       connection that is reset, instead, is reported as an error.)</li>
     * </ul>
     * Nothing tells for how long the Miniserver will be away: reconnect at
     * once, then with the ordinary backoff, whose ceiling is short.
     */
    CONNECTION_LOST(
            1006,
            "The connection to the Miniserver ended without a closure: it stopped answering (power cut, network, "
            + "frozen) or hung up. Reconnecting now, then at short intervals until it is back.",
            ReconnectPolicy.NORMAL ),

    /**
     * RFC 6455 standard close codes (1000 normal, 1001 going away, etc.) and
     * anything we don't recognise. Standard backoff applies.
     */
    STANDARD_OR_UNKNOWN(
            -1,
            "Connection closed.",
            ReconnectPolicy.NORMAL );

    private final int             code;
    private final String          message;
    private final ReconnectPolicy policy;

    LoxoneCloseCode( int code, String message, ReconnectPolicy policy )
    {
        this.code    = code;
        this.message = message;
        this.policy  = policy;
    }

    public int code() { return code; }

    public String message() { return message; }

    public ReconnectPolicy policy() { return policy; }

    /**
     * Resolves a raw integer close code (as delivered by
     * {@link java.net.http.WebSocket.Listener#onClose}) to its Loxone-specific
     * meaning, or {@link #STANDARD_OR_UNKNOWN} for any code we don't model.
     * Always returns a non-null value.
     */
    public static LoxoneCloseCode from( int statusCode )
    {
        for ( LoxoneCloseCode lcc : values() )
        {
            if ( lcc.code == statusCode )
            {
                return lcc;
            }
        }
        return STANDARD_OR_UNKNOWN;
    }

    /**
     * What the reconnect scheduler should do in response to a given close
     * code.
     */
    public enum ReconnectPolicy
    {
        /**
         * Use the exponential-backoff ladder
         * ({@code loxone.miniserver.reconnect.*} config). Each consecutive
         * failure increases the wait via the multiplier, with a jitter
         * spread and a hard cap at {@code maxDelay}.
         */
        NORMAL,

        /**
         * Wait {@code reconnect.long-pause} before the next attempt,
         * regardless of the current backoff position. Used when the
         * miniserver explicitly asks the client to stay away for a while
         * (login block, slot exhaustion).
         */
        LONG_PAUSE,

        /**
         * Fixed-cadence "wait it out" schedule for a Miniserver
         * OUT_OF_SERVICE (reboot / firmware update): the first attempt fires
         * after {@code reconnect.out-of-service.initial-delay}, then every
         * {@code reconnect.out-of-service.retry-interval} — no exponential
         * growth, no jitter. Mirrors the transport-side OOS policy.
         */
        OUT_OF_SERVICE,

        /**
         * Do not schedule any further reconnection. Used when the miniserver
         * has indicated a condition the binding cannot recover from without
         * operator intervention (user disabled).
         */
        DO_NOT_RECONNECT
    }
}
