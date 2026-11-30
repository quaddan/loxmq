/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.util.logging.LogText;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Wires the MQTT client lifecycle to Quarkus's {@code StartupEvent} /
 * {@code ShutdownEvent}.
 *
 * <h3>Startup</h3>
 * If {@code loxone.transport.auto-connect=true}, opens the broker
 * connection. Failures are logged but don't fail the boot — the operator
 * can fix the broker side and re-trigger via the management API. Same
 * "fail soft on boot" stance as the miniserver session.
 *
 * <h3>Shutdown</h3>
 * {@link MqttClient#disconnect()} publishes the offline status and sends a
 * clean DISCONNECT packet (no LWT triggered). It also stops the client's
 * own reconnection attempts, so nothing connects again behind it.
 *
 * <p>Everything the transport has to do at shutdown is done here, in one
 * observer: CDI does not order the observers of one event, and a second one
 * acting on the client at the same moment could leave the broker with a
 * session it believes alive.
 */
@ApplicationScoped
public class TransportLifecycle
{
    private static final Logger LOG = Logger.getLogger( TransportLifecycle.class );

    @Inject
    LoxoneConfig config;
    @Inject
    MqttClient   mqtt;

    void onStart( @Observes StartupEvent event )
    {
        // When the master switch boot.auto-start=true, the BootAutoStarter
        // bean owns the boot chain — MQTT, bootstrap and session in strict
        // order. Skip our own per-service auto-connect to avoid a double
        // connect attempt on the broker.
        if ( config.boot().autoStart() )
        {
            LOG.debug( "transport.auto-connect skipped — boot.auto-start=true orchestrates MQTT" );
            return;
        }

        if ( !config.transport().autoConnect() )
        {
            LOG.info( "transport.auto-connect=false — call POST /api/v1/transport/connect to bring MQTT up" );
            return;
        }
        try
        {
            mqtt.connect();
        }
        catch ( TransportException e )
        {
            // Don't fail boot — operator can retry via management API
            // after fixing the broker / network / credentials.
            LOG.warnf( "MQTT auto-connect failed: %s. The binding stays up; if the broker is only "
                       + "unreachable for now, the MQTT client keeps retrying by itself.",
                       LogText.reason( e ) );
        }
    }

    void onStop( @Observes ShutdownEvent event )
    {
        LOG.debug( "ShutdownEvent → mqtt.disconnect()" );
        mqtt.disconnect();
    }
}
