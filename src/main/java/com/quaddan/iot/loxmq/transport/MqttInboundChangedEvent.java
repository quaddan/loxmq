/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import java.time.Instant;

/**
 * Fired by {@code CommandSubscriber} when what the broker says of the
 * subscription to the inbound topics changes on a connection that stays
 * open: accepted, refused, or accepted at last after a refusal.
 *
 * <p>A connection and a disconnection have their own events
 * ({@link MqttConnectedEvent}, {@link MqttDisconnectedEvent}); this one is
 * for what happens in between, so that a page that shows the state of the
 * broker can refresh.
 *
 * <p>Sync fire ({@code .fire()}), like the two others.
 *
 * @param at         instant of the change
 * @param subscribed {@code true} when the broker has accepted every
 *                   inbound subscription: commands can arrive
 * @param problem    why they cannot, empty when they can
 */
public record MqttInboundChangedEvent( Instant at, boolean subscribed, String problem )
{
}
