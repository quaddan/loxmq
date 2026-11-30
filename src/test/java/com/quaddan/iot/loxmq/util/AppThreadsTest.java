/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The program's code must always see the program's class loader — also on a
 * thread of the JDK, and on a thread started from one (see {@link AppThreads}
 * for what goes wrong otherwise in the packaged jar).
 *
 * <p>Pure POJO test. A "foreign" class loader that knows nothing stands in
 * for the one the workers of the JDK HTTP client carry.
 */
class AppThreadsTest
{
    private static final ClassLoader APP = AppThreads.class.getClassLoader();

    private static ClassLoader foreign()
    {
        return new ClassLoader( null ) { };
    }

    /** Runs {@code body} on a thread whose context class loader is {@code loader}. */
    private static void onThreadWith( ClassLoader loader, Runnable body ) throws InterruptedException
    {
        AtomicReference< Throwable > failure = new AtomicReference<>();
        Thread thread = new Thread( body, "foreign-thread" );
        thread.setContextClassLoader( loader );
        thread.setUncaughtExceptionHandler( ( t, e ) -> failure.set( e ) );
        thread.start();
        thread.join( 5_000 );
        assertThat( failure.get() ).as( "failure on the foreign thread" ).isNull();
    }

    @Test
    @DisplayName( "inAppContext: the call sees the program's class loader, then the thread gets its own back" )
    void inAppContext_setsAndRestores() throws Exception
    {
        ClassLoader                    foreign = foreign();
        AtomicReference< ClassLoader > during  = new AtomicReference<>();
        AtomicReference< ClassLoader > after   = new AtomicReference<>();

        onThreadWith( foreign, () ->
        {
            AppThreads.inAppContext( () -> during.set( Thread.currentThread().getContextClassLoader() ) );
            after.set( Thread.currentThread().getContextClassLoader() );
        } );

        assertThat( during.get() ).isSameAs( APP );
        assertThat( after.get() ).isSameAs( foreign );
    }

    @Test
    @DisplayName( "inAppContext: the thread gets its own loader back even when the call throws" )
    void inAppContext_restoresAfterAFailure() throws Exception
    {
        ClassLoader                    foreign = foreign();
        AtomicReference< ClassLoader > after   = new AtomicReference<>();

        onThreadWith( foreign, () ->
        {
            assertThatThrownBy( () -> AppThreads.inAppContext( () ->
            {
                throw new IllegalStateException( "boom" );
            } ) ).isInstanceOf( IllegalStateException.class );
            after.set( Thread.currentThread().getContextClassLoader() );
        } );

        assertThat( after.get() ).isSameAs( foreign );
    }

    @Test
    @DisplayName( "inAppContext: a thread started during the call inherits the program's class loader" )
    void inAppContext_isInheritedByThreadsStartedInside() throws Exception
    {
        AtomicReference< ClassLoader > inherited = new AtomicReference<>();

        onThreadWith( foreign(), () -> AppThreads.inAppContext( () ->
        {
            // What a Quarkus worker, or a lazily started executor, does when
            // its first task is submitted from a WebSocket callback.
            Thread child = new Thread( () -> inherited.set( Thread.currentThread().getContextClassLoader() ) );
            child.start();
            try
            {
                child.join( 5_000 );
            }
            catch ( InterruptedException e )
            {
                Thread.currentThread().interrupt();
            }
        } ) );

        assertThat( inherited.get() ).isSameAs( APP );
    }

    @Test
    @DisplayName( "daemon(name): a named daemon thread that sees the program's class loader, whoever starts it" )
    void daemon_threadsSeeTheProgramClassLoader() throws Exception
    {
        ExecutorService                executor = Executors.newSingleThreadExecutor( AppThreads.daemon( "loxone-test" ) );
        AtomicReference< ClassLoader > seen     = new AtomicReference<>();
        AtomicReference< String >      name     = new AtomicReference<>();
        AtomicReference< Boolean >     daemon   = new AtomicReference<>();
        try
        {
            // The executor starts its thread at the first task — submitted
            // here from a thread that carries a foreign class loader.
            onThreadWith( foreign(), () ->
            {
                try
                {
                    executor.submit( () ->
                    {
                        Thread t = Thread.currentThread();
                        seen.set( t.getContextClassLoader() );
                        name.set( t.getName() );
                        daemon.set( t.isDaemon() );
                    } ).get( 5, TimeUnit.SECONDS );
                }
                catch ( Exception e )
                {
                    throw new IllegalStateException( e );
                }
            } );
        }
        finally
        {
            executor.shutdownNow();
        }

        assertThat( seen.get() ).isSameAs( APP );
        assertThat( name.get() ).isEqualTo( "loxone-test" );
        assertThat( daemon.get() ).isTrue();
    }
}
