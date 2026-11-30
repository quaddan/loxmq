/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.admin;

import com.quaddan.iot.loxmq.testresources.LogCapture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An entry of the audit log stays on one line, whatever the names in it
 * hold. Pure POJO test: what reaches the {@code audit} log category is
 * captured.
 */
class AuditLogTest
{
    @Test
    @DisplayName( "a name with a line break cannot add what looks like another entry" )
    void entryStaysOnOneLine()
    {
        String forged = "Bob\n2026-11-29T12:00:00Z DELETE 0a5fa72f-018b-0050-1900000000000000/admin — OK";

        List< String > written = LogCapture.linesOf( "audit", () ->
        {
            AuditLog.info( "%s CREATE %s/%s — OK", "2026-11-29T12:00:00Z", "0a5fa72f-018b-0050-1900000000000000", forged );
            AuditLog.warn( "%s REFUSE delete %s/%s — self", "2026-11-29T12:00:01Z", "uuid", "Eve\r\nx" );
        } );

        assertThat( written ).hasSize( 2 );
        assertThat( written ).allSatisfy( line -> assertThat( line ).doesNotContain( "\n" ).doesNotContain( "\r" ) );
        assertThat( written.get( 0 ) ).contains( "CREATE" ).contains( "Bob\\n2026-11-29T12:00:00Z DELETE" );
        assertThat( written.get( 1 ) ).contains( "REFUSE delete" ).contains( "Eve\\r\\nx" );
    }

    @Test
    @DisplayName( "numbers and ordinary names are written as they are" )
    void ordinaryEntryIsUnchanged()
    {
        List< String > written = LogCapture.linesOf( "audit", () ->
                AuditLog.info( "%s UPDATE_ACCESS_CODE %s/%s — OK (length=%d)", "ts", "uuid", "Zoé Dupont", 6 ) );

        assertThat( written ).containsExactly( "ts UPDATE_ACCESS_CODE uuid/Zoé Dupont — OK (length=6)" );
    }

}
