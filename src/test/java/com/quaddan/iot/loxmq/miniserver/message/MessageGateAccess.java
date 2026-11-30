/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.message;

/**
 * Lets a test of another package switch the {@link MessageGate} between
 * {@code enforce} and {@code observe}: the setting itself is read once, at
 * start-up, and the method that changes it afterwards is not part of the
 * program's API.
 */
public final class MessageGateAccess
{
    private MessageGateAccess()
    {
    }

    public static void enforce( MessageGate gate, boolean enforce )
    {
        gate.enforce( enforce );
    }
}
