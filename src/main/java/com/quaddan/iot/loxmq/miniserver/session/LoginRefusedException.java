/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

/**
 * The Miniserver answered the login with a refusal: code {@code 401}, wrong
 * user name or password, or code {@code 423}, the user is disabled
 * ("Communicating with the Miniserver", §"What can go wrong?" and
 * §"Error-Codes"). Since 17.2 also {@code 460} to {@code 467}: the user needs
 * a login code (§"Multi-Factor Authentication"); since 17.3 a {@code 401}
 * whose reason is {@code pwdChangeRequired}: the user has to set a new
 * password first (§"Required password change").
 *
 * <p>Unlike a Miniserver that cannot be reached, a refusal does not go away
 * by trying again: every new attempt is one more failed login, and after too
 * many of them the Miniserver blocks the client (close code 4003). Whoever
 * drives the connection therefore handles it apart — the session spaces its
 * retries out, and the start-up chain does not make the service manager
 * restart the program.
 */
public class LoginRefusedException extends SessionException
{
    private static final long serialVersionUID = 1L;

    private final String code;

    public LoginRefusedException( String message, String code )
    {
        super( message );
        this.code = code;
    }

    /** The code the Miniserver answered: {@code 401}, {@code 423}, or {@code 460} to {@code 467}. */
    public String code()
    {
        return code;
    }

    /** {@code true} when {@code failure}, or one of its causes, is a refused login. */
    public static boolean isIn( Throwable failure )
    {
        for ( Throwable t = failure; t != null; t = t.getCause() )
        {
            if ( t instanceof LoginRefusedException )
            {
                return true;
            }
            if ( t.getCause() == t )
            {
                break;
            }
        }
        return false;
    }
}
