/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * Loxone JWT token + sidecar metadata returned by {@code jdev/sys/getjwt/...}.
 * <p>
 * Loxone's {@code validUntil} is encoded as <b>seconds since 2009-01-01 UTC</b>
 * — not the Unix epoch. {@link #expiresAt()} converts to a regular
 * {@link Instant} for downstream use (logging, refresh-timer scheduling,
 * dashboard rendering).
 *
 * <h3>Field meanings (per V17.0 §Tokens)</h3>
 * <ul>
 *   <li>{@code token}        — the JWT itself. Hashed with the key of a
 *       {@code getkey} request, it signs the admin requests ({@code autht})
 *       and the {@code refreshjwt} / {@code killtoken} commands. loxmq does
 *       NOT use it to log in again ({@code authwithtoken}): every connection
 *       asks for a token with the password ({@code getjwt}) — and receives
 *       the same one as long as it was not cancelled (measured on a Gen2,
 *       firmware 17.3.11.12).</li>
 *   <li>{@code key}          — the key returned with the token; it "can be
 *       used for subsequent commands, just like a getkey-Result". Kept, not
 *       used: the program asks for a fresh key each time.</li>
 *   <li>{@code validUntil}   — token expiry, in "seconds since 2009-01-01 UTC"
 *       (measured: 92 days after the token was issued or renewed).</li>
 *   <li>{@code tokenRights}  — bitmap of the rights granted: the ones asked
 *       for with {@code loxone.miniserver.app.permission} that the user
 *       really has ({@code 4} = App, {@code 2} = Web, {@code 128} = Op-Modes,
 *       {@code 2048} = User-Mgmt…).</li>
 *   <li>{@code unsecurePass} — true if the user's password is considered weak
 *       by the miniserver; not actionable from the binding's side, just
 *       echoed to the dashboard for operator awareness.</li>
 * </ul>
 */
public record MiniserverToken(String token,
                              String key,
                              long validUntil,
                              int tokenRights,
                              boolean unsecurePass)
{
    /** {@code 2009-01-01T00:00:00Z} — Loxone's custom epoch base. */
    private static final Instant LOXONE_EPOCH = LocalDateTime.of( 2009, 1, 1, 0, 0, 0 )
                                                             .atZone( ZoneId.of( "UTC" ) )
                                                             .toInstant();

    /** Convert {@code validUntil} (Loxone seconds since 2009-01-01) to a regular {@link Instant}. */
    public Instant expiresAt()
    {
        return LOXONE_EPOCH.plusSeconds( validUntil );
    }

    /** True if the token's {@link #expiresAt()} is already in the past. */
    public boolean expired()
    {
        return Instant.now().isAfter( expiresAt() );
    }
}
