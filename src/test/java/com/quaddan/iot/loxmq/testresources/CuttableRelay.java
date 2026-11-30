/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.testresources;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A relay placed between the program and a fake Miniserver, whose line can
 * be cut the way a power cut does it.
 *
 * <p>While the line is whole, every connection the program opens to the
 * relay is carried, byte for byte, to the Miniserver behind it.
 *
 * <p>After {@link #cut()}:
 * <ul>
 *   <li>nothing is carried any more, in either direction — and <b>nothing is
 *       closed</b>: the program gets no end of stream, no reset, no error.
 *       What it writes is still accepted (the relay goes on reading it, and
 *       throws it away), exactly as the system of the program accepts what
 *       is written to a connection whose other end lost its power;</li>
 *   <li>new connections are refused (the port is closed), for as long as the
 *       line is cut.</li>
 * </ul>
 *
 * <p>{@link #restore()} is the Miniserver coming back: the port is open
 * again, on the same number, and the connections of before the cut are
 * reset — a Miniserver that restarted knows nothing of them and answers a
 * reset to whatever still arrives on them.
 */
public final class CuttableRelay implements AutoCloseable
{
    private final String targetHost;
    private final int    targetPort;
    private final int    port;

    private final    List< Pair >  pairs = new CopyOnWriteArrayList<>();
    private volatile ServerSocket  listener;
    private volatile boolean       closed;

    public CuttableRelay( String targetHost, int targetPort ) throws IOException
    {
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        ServerSocket l = listenOn( 0 );
        this.port     = l.getLocalPort();
        this.listener = l;
        accept( l );
    }

    /** The port the program connects to. */
    public int port()
    {
        return port;
    }

    /** From now on nothing passes and nothing is closed; new connections are refused. */
    public synchronized void cut() throws IOException
    {
        ServerSocket l = listener;
        listener = null;
        if ( l != null )
        {
            l.close();
        }
        for ( Pair pair : pairs )
        {
            pair.dead = true;
        }
    }

    /** The Miniserver is back: connections are accepted again, on the same
     *  port; those of before the cut are reset. */
    public synchronized void restore() throws IOException
    {
        if ( listener != null )
        {
            return;         // the line is whole
        }
        for ( Pair pair : pairs )
        {
            if ( pair.dead )
            {
                reset( pair.program );
                closeQuietly( pair.miniserver );
            }
        }
        ServerSocket l = listenOn( port );
        listener = l;
        accept( l );
    }

    @Override
    public synchronized void close()
    {
        closed = true;
        ServerSocket l = listener;
        listener = null;
        if ( l != null )
        {
            try { l.close(); }
            catch ( IOException ignored ) { /* stopping */ }
        }
        for ( Pair pair : pairs )
        {
            closeQuietly( pair.program );
            closeQuietly( pair.miniserver );
        }
    }

    /**
     * The WebSocket connections the program still holds: opened by it, and
     * ended by neither side. On a cut line only the program can end one — so
     * this is what it left open behind it.
     */
    public int openWebSockets()
    {
        return ( int ) pairs.stream().filter( p -> p.webSocket && !p.program.isClosed() ).count();
    }

    /** The other connections the program still holds: the ones of its HTTP
     *  requests, which its HTTP client keeps for a while to use them again. */
    public int openHttpConnections()
    {
        return ( int ) pairs.stream().filter( p -> !p.webSocket && !p.program.isClosed() ).count();
    }

    /** How many WebSocket connections the program opened since the start. */
    public int webSocketsEverOpened()
    {
        return ( int ) pairs.stream().filter( p -> p.webSocket ).count();
    }

    private static ServerSocket listenOn( int port ) throws IOException
    {
        ServerSocket l = new ServerSocket();
        l.setReuseAddress( true );
        l.bind( new InetSocketAddress( InetAddress.getLoopbackAddress(), port ) );
        return l;
    }

    private void accept( ServerSocket l )
    {
        Thread t = new Thread( () ->
        {
            while ( !l.isClosed() )
            {
                Socket program;
                try
                {
                    program = l.accept();
                }
                catch ( IOException e )
                {
                    return;         // the port was closed (cut, or the end of the test)
                }
                try
                {
                    Pair pair = new Pair( program, new Socket( targetHost, targetPort ) );
                    pairs.add( pair );
                    carry( pair, pair.program, pair.miniserver, "relay program→miniserver" );
                    carry( pair, pair.miniserver, pair.program, "relay miniserver→program" );
                }
                catch ( IOException e )
                {
                    closeQuietly( program );
                }
            }
        }, "relay-accept" );
        t.setDaemon( true );
        t.start();
    }

    /** One carried connection: its side towards the program, its side
     *  towards the Miniserver. {@code dead} once the line was cut under it;
     *  {@code webSocket} once the program asked for a WebSocket on it. */
    private static final class Pair
    {
        final Socket     program;
        final Socket     miniserver;
        volatile boolean dead;
        volatile boolean webSocket;

        Pair( Socket program, Socket miniserver )
        {
            this.program    = program;
            this.miniserver = miniserver;
        }
    }

    private void carry( Pair pair, Socket from, Socket to, String name )
    {
        Thread t = new Thread( () ->
        {
            byte[] buffer = new byte[ 16 * 1024 ];
            try
            {
                InputStream  in  = from.getInputStream();
                OutputStream out = to.getOutputStream();
                int          n;
                boolean first = from == pair.program;
                while ( ( n = in.read( buffer ) ) >= 0 )
                {
                    if ( first )
                    {
                        // What the program asks for on this connection: its
                        // first bytes are the head of an HTTP request.
                        first = false;
                        pair.webSocket = new String( buffer, 0, n, StandardCharsets.ISO_8859_1 )
                                .toLowerCase( Locale.ROOT ).contains( "upgrade: websocket" );
                    }
                    if ( pair.dead )
                    {
                        continue;       // read and thrown away: whoever wrote it notices nothing
                    }
                    out.write( buffer, 0, n );
                    out.flush();
                }
            }
            catch ( IOException ignored )
            {
                // one side went away
            }
            finally
            {
                if ( pair.dead && from == pair.miniserver && !closed )
                {
                    // The Miniserver side of a cut line ended: the program is told nothing.
                    closeQuietly( pair.miniserver );
                }
                else
                {
                    closeQuietly( pair.program );
                    closeQuietly( pair.miniserver );
                }
            }
        }, name );
        t.setDaemon( true );
        t.start();
    }

    /** Closes with a reset instead of an orderly end of stream. */
    private static void reset( Socket s )
    {
        try
        {
            if ( !s.isClosed() )
            {
                s.setSoLinger( true, 0 );
            }
        }
        catch ( IOException ignored )
        {
            // already gone
        }
        closeQuietly( s );
    }

    private static void closeQuietly( Socket s )
    {
        try
        {
            s.close();
        }
        catch ( IOException ignored )
        {
            // already gone
        }
    }
}
