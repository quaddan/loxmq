/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.command;

/**
 * The checks made on the text of a command before it is sent to the
 * Miniserver. Text arrives from MQTT or from the REST API as it was typed or
 * generated elsewhere; these checks keep out what can never be a valid
 * command, and nothing more:
 *
 * <ul>
 *   <li>the <b>address</b> of what is commanded (a control's UUID or name, a
 *       virtual input, a block, an input) must be there and hold no control
 *       character — such a name does not exist on a Miniserver;</li>
 *   <li>the <b>value</b> sent must be there and hold no NUL character: the
 *       encrypted command is ended by a NUL, so everything after an embedded
 *       one would be cut off.</li>
 * </ul>
 *
 * <p>Nothing else is restricted on purpose: a control may be addressed by
 * its name, and a value may be free text.
 */
final class CommandText
{
    private CommandText()
    {
    }

    /** Why {@code value} cannot be an address, or {@code null} when it can. */
    static String addressProblem( String field, String value )
    {
        if ( value == null || value.isBlank() )
        {
            return field + " is missing";
        }
        for ( int i = 0; i < value.length(); i++ )
        {
            if ( Character.isISOControl( value.charAt( i ) ) )
            {
                return field + " contains a control character";
            }
        }
        return null;
    }

    /** Why {@code value} cannot be sent, or {@code null} when it can. */
    static String valueProblem( String field, String value, boolean mayBeEmpty )
    {
        if ( value == null || ( !mayBeEmpty && value.isBlank() ) )
        {
            return field + " is missing";
        }
        if ( value.indexOf( '\0' ) >= 0 )
        {
            return field + " contains a NUL character";
        }
        return null;
    }
}
