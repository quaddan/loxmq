/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.state;

import com.quaddan.iot.loxmq.util.AppThreads;
import com.quaddan.iot.loxmq.util.logging.LogText;
import io.quarkus.runtime.Shutdown;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Runs the diagnostics of a new session — the SD-card self-test, the firmware
 * check — on a thread of their own.
 *
 * <h3>Why</h3>
 * The observers of {@code MiniserverConnectedEvent} are called one after the
 * other on a single worker thread. A diagnostic that waits for the network
 * holds back every observer that comes after it: arming the keepalive,
 * indexing the structure file, publishing to MQTT. The firmware check asks a
 * server on the internet and can wait 10 seconds when it cannot be reached;
 * the SD-card test takes as long as the Miniserver needs.
 *
 * <p>Handed over here, a diagnostic lets its observer return at once. The
 * diagnostics run one at a time, in the order they were handed over.
 */
@ApplicationScoped
@Startup
public class DiagnosticsRunner
{
    private static final Logger LOG = Logger.getLogger( DiagnosticsRunner.class );

    private ExecutorService executor;

    @PostConstruct
    void init()
    {
        executor = Executors.newSingleThreadExecutor( AppThreads.daemon( "loxone-diagnostics" ) );
    }

    @Shutdown
    void stop()
    {
        if ( executor != null )
        {
            executor.shutdownNow();
        }
    }

    /**
     * Queues {@code diagnostic} and returns at once. A diagnostic that throws
     * is logged and does not stop the following ones. Ignored once the
     * application is shutting down.
     *
     * @param name what the diagnostic is, for the log
     */
    public void submit( String name, Runnable diagnostic )
    {
        try
        {
            executor.execute( () ->
            {
                try
                {
                    diagnostic.run();
                }
                catch ( RuntimeException e )
                {
                    LOG.warnf( "%s failed — %s", name,
                               LogText.reason( e ) );
                }
            } );
        }
        catch ( RejectedExecutionException shuttingDown )
        {
            LOG.debugf( "%s not started — loxmq is shutting down", name );
        }
    }
}
