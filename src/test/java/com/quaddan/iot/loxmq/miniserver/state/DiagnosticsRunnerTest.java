/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.state;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The diagnostics of a new session run on a thread of their own, so that a
 * slow one never holds back whoever handed it over. Pure POJO test.
 */
class DiagnosticsRunnerTest
{
    private DiagnosticsRunner runner;

    @BeforeEach
    void start()
    {
        runner = new DiagnosticsRunner();
        runner.init();
    }

    @AfterEach
    void stop()
    {
        runner.stop();
    }

    @Test
    @DisplayName( "submit returns at once, even while a diagnostic is waiting for the network" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void submitDoesNotWait() throws Exception
    {
        CountDownLatch started = new CountDownLatch( 1 );
        CountDownLatch release = new CountDownLatch( 1 );

        long before = System.nanoTime();
        runner.submit( "slow diagnostic", () ->
        {
            started.countDown();
            awaitQuietly( release );
        } );
        long submitMs = TimeUnit.NANOSECONDS.toMillis( System.nanoTime() - before );

        assertThat( started.await( 2, TimeUnit.SECONDS ) ).as( "the diagnostic runs" ).isTrue();
        assertThat( submitMs ).as( "the caller did not wait for it" ).isLessThan( 500 );
        release.countDown();
    }

    @Test
    @DisplayName( "diagnostics run one at a time, in the order they were handed over, on a thread called loxone-diagnostics" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void oneAtATimeInOrder() throws Exception
    {
        List< String > order  = new CopyOnWriteArrayList<>();
        CountDownLatch done   = new CountDownLatch( 3 );
        for ( String name : List.of( "first", "second", "third" ) )
        {
            runner.submit( name, () ->
            {
                order.add( name + "@" + Thread.currentThread().getName() );
                done.countDown();
            } );
        }

        assertThat( done.await( 2, TimeUnit.SECONDS ) ).isTrue();
        assertThat( order ).containsExactly( "first@loxone-diagnostics", "second@loxone-diagnostics", "third@loxone-diagnostics" );
    }

    @Test
    @DisplayName( "a diagnostic that throws does not stop the following ones" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void failureIsContained() throws Exception
    {
        CountDownLatch next = new CountDownLatch( 1 );

        runner.submit( "broken diagnostic", () ->
        {
            throw new IllegalStateException( "boom" );
        } );
        runner.submit( "next diagnostic", next::countDown );

        assertThat( next.await( 2, TimeUnit.SECONDS ) ).isTrue();
    }

    @Test
    @DisplayName( "after the stop, a diagnostic is ignored without an error" )
    void ignoredAfterStop()
    {
        runner.stop();

        assertThatCode( () -> runner.submit( "late diagnostic", () -> { } ) ).doesNotThrowAnyException();
    }

    private static void awaitQuietly( CountDownLatch latch )
    {
        try
        {
            latch.await( 3, TimeUnit.SECONDS );
        }
        catch ( InterruptedException e )
        {
            Thread.currentThread().interrupt();
        }
    }
}
