/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.util;

import java.util.concurrent.ThreadFactory;

/**
 * Makes sure the code of the program always runs on a thread that sees the
 * program's own class loader.
 *
 * <h3>Why this exists</h3>
 * In the Java version (the packaged jar), the application and its libraries
 * are loaded by a class loader of Quarkus, not by the JDK's. Quarkus and CDI
 * look classes up by name through the <em>context class loader</em> of the
 * current thread — for example when a bean is created for the first time and
 * receives its settings.
 *
 * <p>Threads started by Quarkus carry the right loader. Threads of the JDK do
 * not: the workers of {@code java.net.http.HttpClient}, which deliver the
 * WebSocket callbacks, carry the JDK's loader. And a thread created from such
 * a thread inherits it: a Quarkus worker started at that moment, or one of our
 * own executor threads, which are only started at their first task.
 *
 * <p>On such a thread, the first creation of a bean fails with
 * {@code Error injecting … LoxoneConfig} caused by
 * {@code ClassNotFoundException: jakarta.enterprise.inject.spi.InjectionPoint}.
 * The native program has a single class loader and is not concerned.
 *
 * <h3>The two entry points</h3>
 * <ul>
 *   <li>{@link #inAppContext(Runnable)} — around every callback that arrives
 *       on a thread we do not own (the WebSocket listener);</li>
 *   <li>{@link #daemon(String)} — for every thread the program creates.</li>
 * </ul>
 */
public final class AppThreads
{
    private AppThreads()
    {
    }

    /** The class loader that loaded the program. */
    public static ClassLoader classLoader()
    {
        return AppThreads.class.getClassLoader();
    }

    /**
     * Factory of daemon threads called {@code name} that see the program's
     * class loader, whichever thread happens to start them.
     */
    public static ThreadFactory daemon( String name )
    {
        return task ->
        {
            Thread thread = new Thread( task, name );
            thread.setDaemon( true );
            thread.setContextClassLoader( classLoader() );
            return thread;
        };
    }

    /**
     * Runs {@code call} with the program's class loader as the context class
     * loader of the current thread, then gives the thread its own loader
     * back. Threads started while {@code call} runs inherit the right loader.
     */
    public static void inAppContext( Runnable call )
    {
        Thread      thread   = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        ClassLoader app      = classLoader();
        if ( previous == app )
        {
            call.run();
            return;
        }
        thread.setContextClassLoader( app );
        try
        {
            call.run();
        }
        finally
        {
            thread.setContextClassLoader( previous );
        }
    }
}
