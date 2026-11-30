/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.message;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Holds every message of the Miniserver against the header that announced it.
 *
 * <h3>What the document says</h3>
 * "Communicating with the Miniserver", §Understanding the messages: messages
 * sent by the Miniserver "are always prequeled by a binary message that
 * contains a MessageHeader" — it tells "what kind of data is going to be sent
 * next and how large the payload is going to be". A header marked "estimated"
 * "is always followed by an exact Header".
 *
 * <h3>What is checked</h3>
 * The header is the only thing in the protocol that says what a message is
 * and how large it must be, so the pairing is checked, not assumed — before
 * the message is decoded or processed:
 * <ul>
 *   <li>a header announces ONE message — a second message after the same
 *       header has no header of its own;</li>
 *   <li>the size received must be the announced length, in bytes, unless the
 *       header is marked "estimated" (the exact header that follows replaces
 *       it; an estimated length is never held against a message);</li>
 *   <li>a text message must be announced as one: by a header of type
 *       {@code TEXT_MESSAGE}, or {@code BINARY_FILE} — the structure file
 *       arrives as a text message under that type;</li>
 *   <li>a header never outlives its connection ({@link #reset()}).</li>
 * </ul>
 * A message that fails is counted ({@link #mismatches()}) and logged. With
 * {@code loxone.miniserver.header-check=enforce} (the default) it is refused
 * — a table cut short, glued to another one, or read with the type of
 * another header would otherwise be published as states; a reply cut short
 * would be acted upon. With {@code observe} it is let through as before.
 *
 * <h3>Measured, the document gives no unit</h3>
 * Gen2 Miniserver, firmware 17.3.11.12, 2026-11-29, eight sessions: 370
 * state tables of 24 to 35 700 bytes and 35 text messages of 82 to 198 383
 * bytes; every one preceded by a header, every announced length equal to the
 * size received <b>in bytes</b> (the structure file: 198 383 bytes for
 * 198 003 characters). The only estimated header seen is the one of the
 * structure file (198 867 announced), followed at once by its exact header.
 * Replies to commands come under {@code TEXT_MESSAGE}; the structure file
 * under {@code BINARY_FILE}.
 *
 * <h3>Threading</h3>
 * Called from the reader thread of the current WebSocket connection — one
 * message at a time, in the order received. The methods are synchronised
 * because the reader thread changes with every connection.
 */
@ApplicationScoped
public class MessageGate
{
    private static final Logger LOG = Logger.getLogger( MessageGate.class );

    /**
     * What became of a message held against its header.
     *
     * @param problem why the message is not the one its header announced, or
     *                {@code null} when it is
     * @param refused {@code true} when the message must not be decoded or
     *                processed
     */
    public record Verdict( String problem, boolean refused )
    {
        static final Verdict OK = new Verdict( null, false );
    }

    @Inject
    LoxoneConfig config;

    /** The header in hand: the last one received on this connection. */
    private MessageHeader current;

    /** {@code true} once a message was received for {@link #current}. */
    private boolean used;

    /** {@code loxone.miniserver.header-check=enforce}. Read once in {@link #init()}. */
    private volatile boolean enforce = true;

    /** Messages whose size was compared with the length of an exact header. */
    private final AtomicLong checked = new AtomicLong();

    /** Messages that did not match their header. */
    private final AtomicLong mismatches = new AtomicLong();

    @PostConstruct
    void init()
    {
        enforce = config.miniserver().headerCheck() == LoxoneConfig.Miniserver.HeaderCheck.ENFORCE;
        LOG.infof( "Messages of the Miniserver are held against their header: %s",
                   enforce ? "enforce — a message that does not match is refused"
                           : "observe — a message that does not match is counted and let through" );
    }

    /** Switches between {@code enforce} and {@code observe} — for the tests:
     *  the setting itself is read once, at start-up. A method, not a field:
     *  the tests hold a proxy of this bean. */
    void enforce( boolean enforce )
    {
        this.enforce = enforce;
    }

    /** {@code true} when a message that does not match its header is refused. */
    public boolean enforcing()
    {
        return enforce;
    }

    /**
     * Forget the header in hand. Called when a connection opens: a header
     * received on a connection that is gone says nothing about the messages
     * of the next one.
     */
    public synchronized void reset()
    {
        current = null;
        used    = false;
    }

    /** A header was received: it announces the next message. */
    synchronized void header( MessageHeader header )
    {
        current = header;
        used    = false;
    }

    /**
     * A header frame was received (see {@link #isHeader}). A frame that
     * cannot be read as a header leaves no header in hand: the message that
     * follows it will not match.
     */
    public synchronized void header( byte[] frame )
    {
        try
        {
            header( new MessageHeader( ByteBuffer.wrap( frame ).order( ByteOrder.LITTLE_ENDIAN ) ) );
        }
        catch ( RuntimeException unreadable )
        {
            current = null;
            used    = false;
            LOG.debugf( "Header frame could not be read: %s", LogText.reason( unreadable ) );
        }
    }

    /** The header in hand, {@code null} when there is none. */
    synchronized MessageHeader current()
    {
        return current;
    }

    /**
     * A binary payload of {@code size} bytes was received. Without any
     * header it is always refused: there is no type to decode it with.
     */
    synchronized Verdict binary( int size )
    {
        if ( current == null )
        {
            return mismatch( "State table", "decoded", "no header was received before it", size, true, true );
        }
        String problem = used ? "the header before it was already used by another message" : sizeProblem( size );
        used = true;
        return problem == null ? Verdict.OK
                               : mismatch( "State table", "decoded", problem, size, enforce, false );
    }

    /**
     * A text message of {@code utf8Bytes} bytes was received (see
     * {@link #utf8Length}).
     */
    public synchronized Verdict text( int utf8Bytes )
    {
        if ( current == null )
        {
            return mismatch( "Text message", "processed", "no header was received before it", utf8Bytes, enforce, false );
        }
        String      problem;
        MessageType type = current.getNextMessageType();
        if ( used )
        {
            problem = "the header before it was already used by another message";
        }
        else if ( type != MessageType.TEXT_MESSAGE && type != MessageType.BINARY_FILE )
        {
            problem = "the header before it announced something else than a text";
        }
        else
        {
            problem = sizeProblem( utf8Bytes );
        }
        used = true;
        return problem == null ? Verdict.OK
                               : mismatch( "Text message", "processed", problem, utf8Bytes, enforce, false );
    }

    /**
     * A message was dropped by the transport while it was being received: it
     * grew larger than what it was allowed to.
     *
     * @param overAnnouncedLength {@code true} when the limit was the length
     *                            its header announced — a mismatch like any
     *                            other; {@code false} when it was the ceiling
     *                            of {@code loxone.miniserver.connection.ws.max-message-bytes}
     */
    public void dropped( boolean overAnnouncedLength, String what )
    {
        if ( !overAnnouncedLength )
        {
            LOG.warnf( "Message dropped while it was being received: %s", what );
            return;
        }
        long n = mismatches.incrementAndGet();
        if ( worthLogging( n ) )
        {
            LOG.warnf( "Message dropped while it was being received: %s [%d so far]", what, ( Long ) n );
        }
    }

    /** Number of messages whose size was compared with the length of an exact header. */
    public long checked()
    {
        return checked.get();
    }

    /** Number of messages that did not match their header (see the class comment). */
    public long mismatches()
    {
        return mismatches.get();
    }

    /**
     * Why a message of {@code size} bytes is not the one {@link #current}
     * announced, or {@code null} when it is. Counts the comparisons made.
     */
    private String sizeProblem( int size )
    {
        if ( current.isSizeEstimated() )
        {
            // "An Estimated-Header is always followed by an exact Header": one
            // that is not gives no length to compare with.
            return null;
        }
        checked.incrementAndGet();
        long announced = current.announcedLength();
        return announced == size ? null : "announced " + announced + " bytes, received " + size;
    }

    /**
     * Count a message that does not match its header and say so — the first
     * ones in full, then one line in a hundred: a broken stream repeats.
     *
     * @param handled       what is normally done with the message ("decoded",
     *                      "processed")
     * @param alwaysRefused the refusal does not depend on the setting
     */
    private Verdict mismatch( String subject, String handled, String problem, int size, boolean refused, boolean alwaysRefused )
    {
        long n = mismatches.incrementAndGet();
        if ( worthLogging( n ) )
        {
            String outcome = !refused ? handled + " all the same (loxone.miniserver.header-check=observe)"
                             : alwaysRefused ? "not " + handled
                                             : "not " + handled + " (loxone.miniserver.header-check=enforce)";
            LOG.warnf( "%s that does not match its header (%s, %d bytes): %s — %s [%d so far]",
                       subject,
                       current == null ? "no header" : current.getNextMessageType(),
                       ( Integer ) size, problem, outcome, ( Long ) n );
        }
        return new Verdict( problem, refused );
    }

    private static boolean worthLogging( long n )
    {
        return n <= 5 || n % 100 == 0;
    }

    // ---------------------------------------------------------------------
    //  What a frame or a text is, without keeping anything
    // ---------------------------------------------------------------------

    /** {@code true} when a binary frame is a header: eight bytes, the first one {@code 0x03}. */
    public static boolean isHeader( byte[] frame )
    {
        return frame != null
               && frame.length == MessageHeader.getMessageHeaderLength()
               && frame[ 0 ] == ( byte ) MessageHeader.getDefaultBinType();
    }

    /**
     * The length a header announces for the next message, when it announces
     * one exactly: {@code -1} for a frame that is not a header, and for a
     * header whose length is only estimated.
     */
    public static long exactLengthAnnounced( byte[] frame )
    {
        if ( !isHeader( frame ) || frame[ 2 ] != 0 )
        {
            return -1;
        }
        return Integer.toUnsignedLong( ByteBuffer.wrap( frame, 4, 4 ).order( ByteOrder.LITTLE_ENDIAN ).getInt() );
    }

    /**
     * The size of a text in bytes once encoded in UTF-8 — the unit of the
     * length a header announces. Computed without building the bytes.
     */
    public static int utf8Length( CharSequence text )
    {
        int bytes  = 0;
        int length = text.length();
        for ( int i = 0; i < length; i++ )
        {
            char c = text.charAt( i );
            if ( c < 0x80 )
            {
                bytes++;
            }
            else if ( c < 0x800 )
            {
                bytes += 2;
            }
            else if ( Character.isHighSurrogate( c ) && i + 1 < length && Character.isLowSurrogate( text.charAt( i + 1 ) ) )
            {
                bytes += 4;
                i++;
            }
            else
            {
                bytes += 3;
            }
        }
        return bytes;
    }
}
