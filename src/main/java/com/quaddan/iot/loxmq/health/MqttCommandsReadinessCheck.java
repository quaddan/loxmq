/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.health;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.transport.MqttClient;
import com.quaddan.iot.loxmq.transport.subscribe.CommandSubscriber;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * Readiness check: can commands arrive from the broker?
 *
 * <p>{@code UP} when the broker has accepted the subscription to the two
 * inbound topics ({@code …/command} and {@code …/api}) on the connection in
 * place. A connection that is open does not say it: a broker can refuse a
 * subscription — an access rule that does not let this user subscribe — and
 * keep the connection. {@code mqtt-broker} is then {@code UP}, states go
 * out, and nothing published on the command topics reaches loxmq. This
 * check is the one that tells.
 *
 * <p>{@code DOWN} without a connection to the broker, during the moment the
 * answer of the broker is awaited after a connection, and for as long as it
 * refuses ({@code CommandSubscriber} asks again by itself).
 */
@Readiness
@ApplicationScoped
public class MqttCommandsReadinessCheck implements HealthCheck
{
    @Inject
    LoxoneConfig      config;
    @Inject
    MqttClient        mqtt;
    @Inject
    CommandSubscriber subscriber;

    @Override
    public HealthCheckResponse call()
    {
        boolean isUp = subscriber.subscribed();
        String  reason;
        if ( isUp )
        {
            reason = "subscribed to the command topics — commands can arrive";
        }
        else if ( !mqtt.isConnected() )
        {
            reason = "no connection to the broker";
        }
        else
        {
            reason = subscriber.problem()
                               .map( problem -> "connected to the broker, but " + problem
                                                + " — commands cannot arrive; loxmq asks again by itself" )
                               .orElse( "subscription asked, no answer of the broker yet" );
        }
        return HealthCheckResponse.named( "mqtt-commands" )
                                  .status( isUp )
                                  .withData( "command.topic", config.transport().topics().subscribe().command().topic() )
                                  .withData( "api.topic", config.transport().topics().subscribe().api().topic() )
                                  .withData( "reason", reason )
                                  .build();
    }
}
