/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.state;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.bootstrap.BootstrapException;
import com.quaddan.iot.loxmq.miniserver.bootstrap.BootstrapOrchestrator;
import com.quaddan.iot.loxmq.miniserver.identity.HttpsStatus;
import com.quaddan.iot.loxmq.miniserver.identity.MiniserverGeneration;
import com.quaddan.iot.loxmq.miniserver.identity.MiniserverIdentity;
import com.quaddan.iot.loxmq.miniserver.identity.MiniserverVersion;
import com.quaddan.iot.loxmq.miniserver.session.MiniserverConnectedEvent;
import jakarta.enterprise.inject.Vetoed;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The firmware check — without ever asking the real server: the answer of
 * {@code update.loxone.com} is replaced by a text of the same shape.
 * Pure POJO test.
 */
class FirmwareUpdateServiceTest
{
    /** The shape of Loxone's {@code updatecheck.xml}: one {@code <update>} block per kind of Miniserver. */
    private static final String UPDATE_CHECK = """
            <?xml version="1.0" encoding="utf-8"?>
            <Miniserversoftware>
              <update type="ms" Name="LoxLIVE">
                <LatestRelease Version="12030428" Path="x"/>
              </update>
              <update type="ms2" Name="Miniserver">
                <LatestBeta Version="17040102" Path="x"/>
                <LatestRelease Version="17031123" Path="x"/>
              </update>
            </Miniserversoftware>
            """;

    private TestableService service;
    private List< String >  submitted;

    /** The service with its answer from the internet replaced, and the number of times it asked.
     *  {@code @Vetoed}: a plain object for this test, not a second bean of the application. */
    @Vetoed
    private static final class TestableService extends FirmwareUpdateService
    {
        String    answer  = UPDATE_CHECK;
        Exception failure = null;
        int       fetched = 0;

        @Override
        String fetch() throws Exception
        {
            fetched++;
            if ( failure != null )
            {
                throw failure;
            }
            return answer;
        }
    }

    @BeforeEach
    void build()
    {
        service                 = new TestableService();
        service.miniserverState = new MiniserverState();
        service.config          = Mockito.mock( LoxoneConfig.class, Mockito.RETURNS_DEEP_STUBS );
        submitted               = new ArrayList<>();
        // A runner that runs the diagnostic at once, and remembers its name.
        service.diagnostics = new DiagnosticsRunner()
        {
            @Override
            public void submit( String name, Runnable diagnostic )
            {
                submitted.add( name );
                diagnostic.run();
            }
        };
        // The Miniserver, asked again for its identity, answers what loxmq already holds…
        service.bootstrap = Mockito.mock( BootstrapOrchestrator.class );
        Mockito.when( service.bootstrap.refreshIdentity() )
               .thenAnswer( asked -> service.miniserverState.identity().orElseThrow() );
        automatic( true );
    }

    /** …unless a test says that its firmware changed meanwhile. */
    private void miniserverNowReports( String version )
    {
        Mockito.when( service.bootstrap.refreshIdentity() ).thenAnswer( asked ->
        {
            MiniserverIdentity held = service.miniserverState.identity().orElseThrow();
            MiniserverIdentity now  = new MiniserverIdentity(
                    held.serial(), MiniserverVersion.parse( version ), null, false, true, held.address(),
                    held.httpsStatus(), held.generation() );
            service.miniserverState.update( now );
            return now;
        } );
    }

    private void automatic( boolean on )
    {
        Mockito.when( service.config.miniserver().firmwareCheck().automatic() ).thenReturn( on );
    }

    private void installed( String version, MiniserverGeneration generation )
    {
        service.miniserverState.update( new MiniserverIdentity(
                "50:4F:94:AA:BB:CC", MiniserverVersion.parse( version ), null, false, true, "192.0.2.10",
                HttpsStatus.SUPPORTED, generation ) );
    }

    private static MiniserverConnectedEvent established()
    {
        return new MiniserverConnectedEvent( Instant.now(), Optional.empty() );
    }

    // ---------------------------------------------------------------- reading the answer

    @Test
    @DisplayName( "the latest release is read in the block of the right kind of Miniserver, digits in pairs" )
    void parseLatest_readsTheRightBlock()
    {
        assertThat( FirmwareUpdateService.parseLatest( UPDATE_CHECK, "ms2" ) ).contains( new MiniserverVersion( 17, 3, 11, 23 ) );
        assertThat( FirmwareUpdateService.parseLatest( UPDATE_CHECK, "ms" ) ).contains( new MiniserverVersion( 12, 3, 4, 28 ) );
    }

    @Test
    @DisplayName( "an unknown kind, or an answer of another shape, gives nothing" )
    void parseLatest_unknownOrOddAnswer()
    {
        assertThat( FirmwareUpdateService.parseLatest( UPDATE_CHECK, "msc" ) ).isEmpty();
        assertThat( FirmwareUpdateService.parseLatest( "<html>captive portal</html>", "ms2" ) ).isEmpty();
        assertThat( FirmwareUpdateService.parseLatest( "<update type=\"ms2\"></update>", "ms2" ) ).isEmpty();
    }

    // ---------------------------------------------------------------- the check

    @Test
    @DisplayName( "older firmware installed ⇒ update available; same or newer ⇒ up to date" )
    void runCheck_compares()
    {
        installed( "17.0.3.31", MiniserverGeneration.GEN2 );
        assertThat( service.runCheck() ).hasValueSatisfying( status ->
        {
            assertThat( status.latest() ).isEqualTo( new MiniserverVersion( 17, 3, 11, 23 ) );
            assertThat( status.upToDate() ).isFalse();
        } );

        installed( "17.3.11.23", MiniserverGeneration.GEN2 );
        assertThat( service.runCheck() ).hasValueSatisfying( status -> assertThat( status.upToDate() ).isTrue() );
        assertThat( service.status() ).isPresent();
    }

    @Test
    @DisplayName( "Miniserver updated while loxmq runs ⇒ the check reads the new version, not the one read at start" )
    void runCheck_readsTheInstalledVersionAgain()
    {
        installed( "17.0.3.31", MiniserverGeneration.GEN2 );
        assertThat( service.runCheck() ).hasValueSatisfying( status -> assertThat( status.upToDate() ).isFalse() );

        miniserverNowReports( "17.3.11.23" );

        assertThat( service.runCheck() ).hasValueSatisfying( status -> assertThat( status.upToDate() ).isTrue() );
        // What the dashboard shows comes from there.
        assertThat( service.miniserverState.identity().orElseThrow().version() )
                .isEqualTo( new MiniserverVersion( 17, 3, 11, 23 ) );
    }

    @Test
    @DisplayName( "the Miniserver cannot be asked again ⇒ the version held is compared, the check still answers" )
    void runCheck_usesTheVersionHeldWhenTheMiniserverCannotBeAsked()
    {
        installed( "17.0.3.31", MiniserverGeneration.GEN2 );
        Mockito.when( service.bootstrap.refreshIdentity() )
               .thenThrow( new BootstrapException( "Step 1 (jdev/cfg/apiKey): HTTP call failed — connect timed out" ) );

        assertThat( service.runCheck() ).hasValueSatisfying( status -> assertThat( status.upToDate() ).isFalse() );
        assertThat( service.fetched ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "no Miniserver identity yet ⇒ nothing is asked" )
    void runCheck_withoutIdentityAsksNothing()
    {
        assertThat( service.runCheck() ).isEmpty();
        assertThat( service.fetched ).isZero();
        Mockito.verifyNoInteractions( service.bootstrap );
    }

    @Test
    @DisplayName( "the server cannot be reached ⇒ no result, no exception, the last result is kept" )
    void runCheck_failureKeepsTheLastResult()
    {
        installed( "17.0.3.31", MiniserverGeneration.GEN2 );
        service.runCheck();
        FirmwareUpdateService.Status before = service.status().orElseThrow();

        service.failure = new java.net.ConnectException( "no route to host" );

        assertThat( service.runCheck() ).isEmpty();
        assertThat( service.status() ).contains( before );
    }

    // ---------------------------------------------------------------- when a session is established

    @Test
    @DisplayName( "session established ⇒ the check is handed to the diagnostics runner, not run by the observer" )
    void established_handsTheCheckOver()
    {
        installed( "17.0.3.31", MiniserverGeneration.GEN2 );

        service.onMiniserverConnected( established() );

        assertThat( submitted ).containsExactly( "Firmware check" );
        assertThat( service.fetched ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "firmware-check.automatic=false ⇒ nothing is asked when a session is established; asking for it still works" )
    void established_doesNothingWhenAutomaticIsOff()
    {
        installed( "17.0.3.31", MiniserverGeneration.GEN2 );
        automatic( false );

        service.onMiniserverConnected( established() );

        assertThat( submitted ).isEmpty();
        assertThat( service.fetched ).isZero();

        assertThat( service.runCheck() ).isPresent();
        assertThat( service.fetched ).isEqualTo( 1 );
    }
}
