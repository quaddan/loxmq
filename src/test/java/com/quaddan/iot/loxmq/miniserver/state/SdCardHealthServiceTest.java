/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.state;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.http.MiniserverHttpClient;
import com.quaddan.iot.loxmq.miniserver.session.MiniserverConnectedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * The SD-card self-test — without a Miniserver: the answer to
 * {@code jdev/sys/sdtest} is given by the test. Pure POJO test.
 */
@DisplayName( "SD-card self-test — the answer of the Miniserver, read and kept" )
class SdCardHealthServiceTest
{
    private SdCardHealthService service;
    private List< String >      submitted;

    @BeforeEach
    void build()
    {
        service            = new SdCardHealthService();
        service.httpClient = Mockito.mock( MiniserverHttpClient.class );
        service.config     = Mockito.mock( LoxoneConfig.class, Mockito.RETURNS_DEEP_STUBS );
        service.jsonMapper = new ObjectMapper();
        submitted          = new ArrayList<>();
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
        credentials( base64( "loxmq" ), base64( "s3cret" ) );
    }

    private void credentials( String user, String password )
    {
        Mockito.when( service.config.miniserver().security().credentials().user() ).thenReturn( user );
        Mockito.when( service.config.miniserver().security().credentials().password() ).thenReturn( password );
    }

    private void miniserverAnswers( String body )
    {
        Mockito.when( service.httpClient.fetchSdTest( anyString() ) ).thenReturn( body );
    }

    private static String envelope( String code, String value )
    {
        return "{\"LL\":{\"control\":\"dev/sys/sdtest\",\"value\":\"" + value + "\",\"Code\":\"" + code + "\"}}";
    }

    private static String base64( String text )
    {
        return Base64.getEncoder().encodeToString( text.getBytes( StandardCharsets.UTF_8 ) );
    }

    // ---------------------------------------------------------------- the answer

    @Test
    @DisplayName( "a healthy report ⇒ the result is returned and kept for the dashboard" )
    void healthyReport()
    {
        miniserverAnswers( envelope( "200", SdCardStatusTest.REPORT ) );

        Optional< SdCardStatus > result = service.runSelfTest();

        assertThat( result ).hasValueSatisfying( status ->
        {
            assertThat( status.healthy() ).isTrue();
            assertThat( status.detail() ).startsWith( "SD Performance: Read: 7182kB/s" ).doesNotContain( "UsedForSlcArea" );
            assertThat( status.checkedAt() ).isBetween( Instant.now().minusSeconds( 5 ), Instant.now().plusSeconds( 1 ) );
        } );
        assertThat( service.status() ).isEqualTo( result );
    }

    @Test
    @DisplayName( "a report without \"No error\" ⇒ a result all the same, marked not healthy" )
    void reportOfAProblem()
    {
        miniserverAnswers( envelope( "200", "SD Performance: Read: 120kB/s, Write: 80kB/s, Error (3 1)" ) );

        assertThat( service.runSelfTest() ).hasValueSatisfying( status -> assertThat( status.healthy() ).isFalse() );
        assertThat( service.status() ).isPresent();
    }

    @Test
    @DisplayName( "an answer without the LL envelope is read the same way" )
    void answerWithoutTheEnvelope()
    {
        miniserverAnswers( "{\"value\":\"No error (0 0)\",\"Code\":\"200\"}" );

        assertThat( service.runSelfTest() ).hasValueSatisfying( status -> assertThat( status.healthy() ).isTrue() );
    }

    @Test
    @DisplayName( "refused by the Miniserver (Code other than 200) ⇒ no result, the last one is kept" )
    void refused()
    {
        miniserverAnswers( envelope( "200", SdCardStatusTest.REPORT ) );
        Optional< SdCardStatus > first = service.runSelfTest();

        miniserverAnswers( envelope( "403", "" ) );

        assertThat( service.runSelfTest() ).isEmpty();
        assertThat( service.status() ).isEqualTo( first );
    }

    @Test
    @DisplayName( "the Miniserver cannot be reached ⇒ no result, no exception, the last result is kept" )
    void failureKeepsTheLastResult()
    {
        miniserverAnswers( envelope( "200", SdCardStatusTest.REPORT ) );
        Optional< SdCardStatus > first = service.runSelfTest();

        Mockito.when( service.httpClient.fetchSdTest( anyString() ) ).thenThrow( new IllegalStateException( "connection refused" ) );

        assertThat( service.runSelfTest() ).isEmpty();
        assertThat( service.status() ).isEqualTo( first );
    }

    @Test
    @DisplayName( "an answer that is not JSON ⇒ no result, no exception" )
    void answerThatCannotBeRead()
    {
        miniserverAnswers( "<html>401 Unauthorized</html>" );

        assertThat( service.runSelfTest() ).isEmpty();
        assertThat( service.status() ).isEmpty();
    }

    @Test
    @DisplayName( "nothing asked yet ⇒ nothing to show" )
    void nothingBeforeTheFirstTest()
    {
        assertThat( service.status() ).isEmpty();
    }

    // ---------------------------------------------------------------- who is asking

    @Test
    @DisplayName( "the request carries the account of the settings, decoded, as HTTP Basic" )
    void basicHeaderFromTheSettings()
    {
        miniserverAnswers( envelope( "200", SdCardStatusTest.REPORT ) );

        service.runSelfTest();

        ArgumentCaptor< String > header = ArgumentCaptor.forClass( String.class );
        Mockito.verify( service.httpClient ).fetchSdTest( header.capture() );
        assertThat( header.getValue() ).isEqualTo( "Basic " + base64( "loxmq:s3cret" ) );
    }

    @Test
    @DisplayName( "an account written in clear in the settings is used as it is" )
    void accountInClearIsAccepted()
    {
        // "lox mq" and "p@ss word!" are not Base64 (space, @, !): they are taken as written.
        credentials( "lox mq", "p@ss word!" );
        miniserverAnswers( envelope( "200", SdCardStatusTest.REPORT ) );

        service.runSelfTest();

        ArgumentCaptor< String > header = ArgumentCaptor.forClass( String.class );
        Mockito.verify( service.httpClient ).fetchSdTest( header.capture() );
        assertThat( header.getValue() ).isEqualTo( "Basic " + base64( "lox mq:p@ss word!" ) );
    }

    // ---------------------------------------------------------------- when a session is established

    @Test
    @DisplayName( "session established ⇒ the test is handed to the diagnostics runner, not run by the observer" )
    void established_handsTheTestOver()
    {
        miniserverAnswers( envelope( "200", SdCardStatusTest.REPORT ) );

        service.onMiniserverConnected( new MiniserverConnectedEvent( Instant.now(), Optional.empty() ) );

        assertThat( submitted ).containsExactly( "SD card self-test" );
        assertThat( service.status() ).isPresent();
    }
}
