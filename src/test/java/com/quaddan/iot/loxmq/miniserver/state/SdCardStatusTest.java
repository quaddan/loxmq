/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.state;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reading the report of the SD-card self-test ({@code jdev/sys/sdtest}).
 * Pure POJO test.
 *
 * <p>The beginning and the end of {@link #REPORT} are the report quoted in
 * {@link SdCardStatus}; the four fields in the middle carry the names the
 * class leaves out of the dashboard, with values made up for this test.
 */
@DisplayName( "SD-card report — verdict and what the dashboard shows of it" )
class SdCardStatusTest
{
    static final String REPORT =
            "SD Performance: Read: 7182kB/s, Write: 6808kB/s, No error (0 0), Usage: 0.00%, Used: 1%, "
            + "UsedForSlcArea: 2, UsedForMlcArea: 3, UsedSlcSpareBlock: 4, UsedMlcSpareBlock: 5, PowerOnCycles: 187";

    private static final Instant AT = Instant.parse( "2026-11-29T10:15:30Z" );

    @Test
    @DisplayName( "\"No error\" in the report ⇒ healthy, whatever the case" )
    void markerMeansHealthy()
    {
        assertThat( SdCardStatus.parse( REPORT, AT ).healthy() ).isTrue();
        assertThat( SdCardStatus.parse( REPORT.toUpperCase( Locale.ROOT ), AT ).healthy() ).isTrue();
        assertThat( SdCardStatus.parse( "  " + REPORT + "  ", AT ).healthy() ).isTrue();
    }

    @Test
    @DisplayName( "a report without the marker ⇒ not healthy, and the report is still shown" )
    void noMarkerMeansAProblem()
    {
        // Made up: what matters is that the marker is not there.
        SdCardStatus status = SdCardStatus.parse( "SD Performance: Read: 120kB/s, Write: 80kB/s, Error (3 1), Used: 97%", AT );

        assertThat( status.healthy() ).isFalse();
        assertThat( status.detail() ).isEqualTo( "SD Performance: Read: 120kB/s, Write: 80kB/s, Error (3 1), Used: 97%" );
    }

    @Test
    @DisplayName( "the four wear-levelling counters are left out; \"Used\" stays" )
    void internalCountersAreLeftOut()
    {
        SdCardStatus status = SdCardStatus.parse( REPORT, AT );

        assertThat( status.detail() )
                .isEqualTo( "SD Performance: Read: 7182kB/s, Write: 6808kB/s, No error (0 0), Usage: 0.00%, Used: 1%, "
                            + "PowerOnCycles: 187" );
        assertThat( status.detail() ).doesNotContain( "UsedForSlcArea", "UsedForMlcArea", "UsedSlcSpareBlock", "UsedMlcSpareBlock" );
    }

    @Test
    @DisplayName( "a field is left out by its whole name, not by its beginning" )
    void onlyTheExactNamesAreLeftOut()
    {
        SdCardStatus status = SdCardStatus.parse( "No error, UsedForSlcAreaTotal: 9, Used: 1%, UsedForSlcArea: 2", AT );

        assertThat( status.detail() ).isEqualTo( "No error, UsedForSlcAreaTotal: 9, Used: 1%" );
    }

    @Test
    @DisplayName( "the spaces around the commas are made regular" )
    void layoutIsMadeRegular()
    {
        assertThat( SdCardStatus.parse( "No error,Read: 1kB/s ,  Write: 2kB/s", AT ).detail() )
                .isEqualTo( "No error, Read: 1kB/s, Write: 2kB/s" );
    }

    @Test
    @DisplayName( "no report at all ⇒ not healthy, nothing to show" )
    void nothingReceived()
    {
        assertThat( SdCardStatus.parse( null, AT ) ).isEqualTo( new SdCardStatus( false, "", AT ) );
        assertThat( SdCardStatus.parse( "   ", AT ) ).isEqualTo( new SdCardStatus( false, "", AT ) );
    }

    @Test
    @DisplayName( "the time of the check is the one given" )
    void timeIsKept()
    {
        assertThat( SdCardStatus.parse( REPORT, AT ).checkedAt() ).isEqualTo( AT );
    }
}
