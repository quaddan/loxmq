/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.testresources;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

/**
 * The fake Miniserver of {@link FakeMiniserverFullResource}, reached through
 * a {@link CuttableRelay}: the program is given the address of the relay, so
 * that a test can cut the line the way a power cut does — nothing passes,
 * nothing is closed — and bring the Miniserver back.
 *
 * <p>Extra settings for the program go through
 * {@code @QuarkusTestResource(initArgs = …)}, as with the fake itself.
 */
public final class FakeMiniserverBehindARelayResource implements QuarkusTestResourceLifecycleManager
{
    private static final String HOST = "loxone.miniserver.connection.host";
    private static final String PORT = "loxone.miniserver.connection.port";

    private final FakeMiniserverFullResource miniserver = new FakeMiniserverFullResource();

    private static volatile CuttableRelay relay;

    @Override
    public void init( Map< String, String > initArgs )
    {
        miniserver.init( initArgs );
    }

    @Override
    public Map< String, String > start()
    {
        Map< String, String > config = new HashMap<>( miniserver.start() );
        try
        {
            relay = new CuttableRelay( config.get( HOST ), Integer.parseInt( config.get( PORT ) ) );
        }
        catch ( IOException e )
        {
            throw new UncheckedIOException( "the relay in front of the fake Miniserver could not be started", e );
        }
        config.put( HOST, "127.0.0.1" );
        config.put( PORT, String.valueOf( relay.port() ) );
        return config;
    }

    @Override
    public void stop()
    {
        CuttableRelay r = relay;
        relay = null;
        if ( r != null )
        {
            r.close();
        }
        miniserver.stop();
    }

    /** The Miniserver loses its power: nothing passes any more, nothing is closed. */
    public static void cutTheLine()
    {
        try
        {
            relay.cut();
        }
        catch ( IOException e )
        {
            throw new UncheckedIOException( e );
        }
    }

    /** The WebSocket connections the program still holds (see {@link CuttableRelay#openWebSockets()}). */
    public static int openWebSockets()
    {
        return relay.openWebSockets();
    }

    /** The connections of its HTTP requests the program still holds. */
    public static int openHttpConnections()
    {
        return relay.openHttpConnections();
    }

    /** How many WebSocket connections the program opened since the start. */
    public static int webSocketsEverOpened()
    {
        return relay.webSocketsEverOpened();
    }

    /** The Miniserver is back. */
    public static void restoreTheLine()
    {
        try
        {
            relay.restore();
        }
        catch ( IOException e )
        {
            throw new UncheckedIOException( e );
        }
    }
}
