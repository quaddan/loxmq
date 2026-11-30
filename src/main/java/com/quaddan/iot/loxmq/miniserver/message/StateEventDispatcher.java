/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.message;

import com.quaddan.iot.loxmq.util.AppThreads;
import io.quarkus.runtime.Shutdown;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.NotificationOptions;
import org.jboss.logging.Logger;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * The single ordered thread on which every decoded state event is delivered
 * to its observers.
 *
 * <h3>Why</h3>
 * {@code Event.fireAsync(event)} hands each event to the shared worker pool.
 * Two events fired one after the other can then be processed in any order, so
 * two successive updates of the SAME state could reach the MQTT broker
 * inverted — and the retained (final) value on the broker would be the older
 * one. For a state bridge the order is part of the contract: the last value
 * published must be the last value received.
 *
 * <p>Firing with {@link #options()} keeps the delivery asynchronous (the
 * WebSocket reader thread is never blocked by an observer) but runs it on ONE
 * thread, first in / first out.
 *
 * <h3>Also used for resynchronisation</h3>
 * {@link #execute(Runnable)} queues a task on the same thread, after every
 * event already fired. {@code StatesPublisher} uses it to republish its
 * last-known values when the broker comes back, so that a republished value
 * can never overtake — or be overtaken by — a live update.
 *
 * <h3>{@link Startup}</h3>
 * Same reason as the other schedulers of the session: the bean is first used
 * from the WebSocket reader thread, which is not a Quarkus-managed thread.
 */
@ApplicationScoped
@Startup
public class StateEventDispatcher
{
    private static final Logger LOG = Logger.getLogger( StateEventDispatcher.class );

    private ExecutorService     executor;
    private NotificationOptions options;

    @PostConstruct
    void init()
    {
        executor = Executors.newSingleThreadExecutor( AppThreads.daemon( "loxone-state-dispatch" ) );
        options  = NotificationOptions.ofExecutor( executor );
    }

    @Shutdown
    void shutdown()
    {
        if ( executor != null )
        {
            executor.shutdownNow();
        }
    }

    /** Pass to {@code Event.fireAsync(event, options())} to deliver the event
     *  on the ordered thread. */
    public NotificationOptions options()
    {
        return options;
    }

    /** Queue a task on the ordered thread, behind everything already fired.
     *  Silently ignored once the application is shutting down. */
    public void execute( Runnable task )
    {
        try
        {
            executor.execute( task );
        }
        catch ( RejectedExecutionException e )
        {
            LOG.debug( "State dispatcher is shut down — task ignored" );
        }
    }
}
