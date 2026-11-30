/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.admin;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.util.logging.LogText;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * The checks every admin service makes on what it was given, before it
 * becomes part of a command to the Miniserver.
 */
final class AdminInput
{
    /**
     * A Loxone UUID: hexadecimal digits and hyphens — every UUID of the
     * official documents has that form ({@code 0a5fa72f-018b-0050-1900000000000000},
     * 35 characters). The length is kept tolerant.
     *
     * <p>The character set matters as much as the length: a UUID goes into
     * the address of the request as it is ({@code deleteuser/{uuid}},
     * {@code assignusertogroup/{user}/{group}}…). A {@code /}, {@code ?},
     * {@code #} or {@code "} in it would turn the request into another one.
     */
    private static final Pattern UUID = Pattern.compile( "[0-9A-Fa-f-]{30,50}" );

    private AdminInput()
    {
    }

    /** @throws IllegalArgumentException when {@code uuid} is not a Loxone UUID */
    static void requireUuid( String uuid )
    {
        if ( uuid == null || !UUID.matcher( uuid ).matches() )
        {
            throw new IllegalArgumentException( "UUID looks malformed: " + LogText.oneLine( uuid ) );
        }
    }

    /**
     * {@code true} when {@code userName} is the Miniserver user loxmq itself
     * logs in with — the user it must never delete, disable, rename or change
     * the password of. Compared without regard to case: refusing once too
     * often is harmless, locking loxmq out is not.
     */
    static boolean isOwnUser( LoxoneConfig config, String userName )
    {
        if ( userName == null || userName.isBlank() )
        {
            return false;
        }
        return userName.equalsIgnoreCase( decodeBase64( config.miniserver().security().credentials().user() ) );
    }

    private static String decodeBase64( String value )
    {
        if ( value == null || value.isBlank() )
        {
            return "";
        }
        try
        {
            return new String( Base64.getDecoder().decode( value ), StandardCharsets.UTF_8 );
        }
        catch ( IllegalArgumentException notBase64 )
        {
            return value;
        }
    }
}
