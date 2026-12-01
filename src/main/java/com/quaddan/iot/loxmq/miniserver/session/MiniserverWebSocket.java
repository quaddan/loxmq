/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import java.net.URI;

/**
 * Abstraction over the WebSocket transport between the binding and the
 * Miniserver. One method per outbound operation, one {@link Listener} per
 * inbound channel — keeps the {@code SessionOrchestrator} testable with a
 * fake implementation (no embedded WS server needed for unit tests).
 *
 * <h3>Why an interface</h3>
 * The production impl is {@link JdkMiniserverWebSocket} built on top of
 * {@link java.net.http.WebSocket}. Tests substitute a fake that records
 * outbound frames and lets the test code drive inbound deliveries on demand.
 * The {@code SessionOrchestrator} only ever sees this interface.
 *
 * <h3>Threading</h3>
 * {@link #sendText(String)} is safe to call from any thread.
 * {@link Listener#onText} is invoked on the WebSocket's internal reader
 * thread (single-threaded per spec). Multi-fragment messages are joined
 * before being delivered as one {@code onText} call — Loxone text frames
 * are small enough that this is fine.
 */
public interface MiniserverWebSocket
{
    /** Opens a WebSocket connection. Returns once the WS handshake has completed (or thrown). */
    void connect( URI uri, Listener listener );

    /** Sends a text frame. Errors propagate as {@link SessionException}. */
    void sendText( String text );

    /** Closes the WebSocket cleanly with the given reason phrase. Idempotent. */
    void close( String reason );

    // ----------------------------------------------------------------------
    //  Operations tied to ONE connection
    //
    //  The transport is a single shared object, but connections come and go
    //  (reconnects, operator disconnect + connect). The variants below name
    //  the listener the connection was opened for, so that an action meant
    //  for one connection can never land on the next one. They do nothing —
    //  or fail, for a send — when the transport has since been handed to
    //  another listener.
    // ----------------------------------------------------------------------

    /** Sends a text frame on the connection opened for {@code owner}. */
    default void sendText( Listener owner, String text )
    {
        sendText( text );
    }

    /** Closes cleanly the connection opened for {@code owner}. */
    default void close( Listener owner, String reason )
    {
        close( reason );
    }

    /**
     * Drops the connection opened for {@code owner} at once, without the
     * closing handshake — for a peer that no longer answers, where waiting
     * for its Close reply would only delay the reconnection.
     */
    default void abort( Listener owner )
    {
        close( owner, "aborted" );
    }

    /**
     * From now on, watch the line of the connection opened for {@code owner}:
     * a peer that vanishes — power cut, cable pulled — sends neither a Close
     * frame nor an error, and only its silence tells. When nothing has been
     * received for too long the transport ends the connection itself and
     * tells {@code owner} through {@link Listener#onClose} with code 1006,
     * the code of a connection that ended without a Close frame. The watch
     * stops with the connection.
     *
     * <p>Asked for once the session is established: what a Miniserver
     * answers before that was not measured, and the handshake has its own
     * deadline.
     */
    default void watchSilence( Listener owner )
    {
    }

    /** True if a session is currently open. */
    boolean isOpen();

    /** Callback contract for inbound WebSocket events. */
    interface Listener
    {
        /**
         * {@code false} once the connection attempt this listener stands for
         * has ended on our side — stopped by the operator, replaced by a
         * newer attempt, given up. The transport asks before it opens a
         * connection for this listener: a connect that comes late, after a
         * newer one, must not take the place of the connection in use.
         */
        default boolean stillWanted()
        {
            return true;
        }

        void onOpen();

        void onText( String message );

        void onBinary( byte[] data );

        void onClose( int statusCode, String reason );

        void onError( Throwable error );

        /**
         * A message was dropped while it was being received, and will not be
         * delivered: it grew past what it was allowed to become.
         *
         * @param kind                {@code "text"} or {@code "binary"}
         * @param received            size received when it was dropped — bytes,
         *                            or characters for a text
         * @param allowed             the size it was allowed, in bytes
         * @param overAnnouncedLength {@code true} when {@code allowed} is the
         *                            length its header announced;
         *                            {@code false} when it is the ceiling of
         *                            the connection
         */
        default void onMessageDropped( String kind, long received, long allowed, boolean overAnnouncedLength )
        {
        }
    }
}
