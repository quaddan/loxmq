/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.miniserver.session;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverApiConnectorSetCommand;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverApiConnectorSetCommandEvent;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommand;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommandEvent;
import com.quaddan.iot.loxmq.miniserver.crypto.LoxoneCryptoService;
import com.quaddan.iot.loxmq.transport.MqttMetrics;
import com.quaddan.iot.loxmq.util.AppThreads;
import com.quaddan.iot.loxmq.util.logging.LogText;
import io.quarkus.runtime.Shutdown;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Sends the commands meant for the Miniserver over the WebSocket of the
 * running session: those that arrive on MQTT, and those of the REST API.
 *
 * <p>{@code CommandSubscriber} parses the inbound MQTT payloads and fires CDI
 * events. They are observed here: the plain Loxone command is built,
 * encrypted with the key of the session and handed to the WebSocket. A
 * command that finds the session not {@link SessionState#RUNNING} is dropped
 * — there is no point in keeping commands for a session that is gone.
 *
 * <p>Nothing here takes part in the life of the connection: the state of the
 * session is only read ({@link SessionTracker}), and the WebSocket is only
 * written to. {@link SessionOrchestrator} owns everything else.
 *
 * <h3>{@link Startup}</h3>
 * The first command arrives on a thread of the MQTT client. Created at
 * start-up, on a thread of the program, the bean and its worker never depend
 * on what thread that is.
 */
@ApplicationScoped
@Startup
public class CommandSender
{
    private static final Logger LOG = Logger.getLogger( CommandSender.class );

    /** Dedicated audit logger for inbound-command DISPATCH outcomes
     *  (SENT / SEND-FAILED / DROP-NOT-RUNNING / DROP-QUEUE-FULL), routed to
     *  the same {@code commands} file handler that {@code CommandSubscriber}
     *  uses for the receive-side QUEUED verdict. Correlate the two by the
     *  command identity. */
    private static final Logger COMMANDS_LOG = Logger.getLogger( "commands" );

    @Inject
    LoxoneConfig        config;
    @Inject
    SessionTracker      tracker;
    @Inject
    LoxoneCryptoService crypto;
    @Inject
    MiniserverWebSocket webSocket;
    @Inject
    MqttMetrics         metrics;

    /** Single dedicated worker (bounded queue) that drains inbound MQTT
     *  commands to the Miniserver, so the broker's network event loop is
     *  never blocked by the synchronous WS send. See {@link #dispatchInbound}. */
    private ThreadPoolExecutor inboundCommandExecutor;

    @PostConstruct
    void init()
    {
        // Bounded single-thread executor for inbound command dispatch — keeps
        // the synchronous (up-to-5s) WS send off the broker's network event
        // loop and preserves FIFO command order. Overflow → AbortPolicy
        // (default) → RejectedExecutionException, caught in dispatchInbound().
        int cap = Math.max( 1, config.transport().security().inboundQueueCapacity() );
        inboundCommandExecutor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>( cap ),
                AppThreads.daemon( "loxone-inbound-cmd" ) );
        LOG.infof( "Inbound command dispatcher armed — single worker, bounded queue capacity=%d", ( Integer ) cap );
    }

    /** Application shutdown: the commands still waiting are not sent. */
    @Shutdown
    void stop()
    {
        if ( inboundCommandExecutor != null )
        {
            inboundCommandExecutor.shutdownNow();
        }
    }

    /**
     * Forward an {@link MiniserverCommand} (UUID + Loxone command string)
     * to the Miniserver as an encrypted WS text frame. Command path:
     * <pre>
     *   {cmd.prefix.root}{uuid}/{command}
     *   e.g. "jdev/sps/io/1072755d-024f-4540-…/AI1/on"
     * </pre>
     */
    public void onMiniserverCommand( @Observes MiniserverCommandEvent event )
    {
        MiniserverCommand cmd = event.command();
        // Second layer: the MQTT subscriber already refuses such a command
        // (and writes the audit line); nothing unusable is ever sent.
        if ( cmd == null || cmd.problem() != null )
        {
            LOG.warnf( "Received an unusable MiniserverCommand (%s) — dropped",
                       cmd == null ? "null" : cmd.problem() );
            return;
        }
        String plain   = config.miniserver().cmd().prefix().root() + cmd.uuid() + "/" + cmd.command();
        String auditId = LogText.oneLine( cmd.uuid() + "/" + cmd.command() );
        dispatchInbound( "command", auditId, plain );
    }

    /**
     * Forward an {@link MiniserverApiConnectorSetCommand} as an encrypted
     * {@code SET(…)} frame. Built path:
     * <pre>
     *   {cmd.prefix.root}{vti}/SET({functionBlock};{input};{value})
     *   e.g. "jdev/sps/io/VTI-LumiereBureau/SET(Lico;Lc1;Pulse)"
     * </pre>
     */
    public void onMiniserverApiSet( @Observes MiniserverApiConnectorSetCommandEvent event )
    {
        MiniserverApiConnectorSetCommand c = event.apiConnector();
        if ( c == null || c.problem() != null )
        {
            LOG.warnf( "Received an unusable MiniserverApiConnectorSetCommand (%s) — dropped",
                       c == null ? "null" : c.problem() );
            return;
        }
        String set     = "/SET(" + c.functionBlock() + ";" + c.input() + ";" + c.value() + ")";
        String plain   = config.miniserver().cmd().prefix().root() + c.virtualInputText() + set;
        String auditId = LogText.oneLine( c.virtualInputText() + set );
        dispatchInbound( "api-set", auditId, plain );
    }

    /**
     * Hand an inbound MQTT command to the single dedicated worker for
     * encryption + WS send. The enqueue is non-blocking (O(1)) so the caller
     * — the HiveMQ broker network event loop — is freed immediately; the
     * worker runs the synchronous (up-to-5s) WS send off that loop, preserving
     * FIFO order.
     *
     * <p>Overflow (queue full) is dropped in a controlled, observable way
     * ({@code DROP-QUEUE-FULL} audit + {@code queue_full} drop metric) rather
     * than blocking the broker connection or growing memory without bound. The
     * {@link SessionState#RUNNING} check is deferred to the worker so the audit
     * reflects the session state at actual send time; a command that finds the
     * session not RUNNING is dropped the same observable way
     * ({@code DROP-NOT-RUNNING} audit + {@code not_running} drop metric), and
     * so is one that could not be handed to the connection
     * ({@code SEND-FAILED} audit + {@code send_failed}).
     *
     * <p>A command that arrives while loxmq is stopping, after the worker was
     * shut down, is refused by the executor too. It is not a full queue: it is
     * recorded as {@code DROP-NOT-RUNNING} / {@code not_running}.
     */
    private void dispatchInbound( String label, String auditId, String plain )
    {
        try
        {
            inboundCommandExecutor.execute( () ->
            {
                if ( tracker.state() != SessionState.RUNNING )
                {
                    LOG.warnf( "Dropping %s %s — session is %s (not RUNNING)", label, auditId, tracker.state() );
                    COMMANDS_LOG.infof( "%s|DROP-NOT-RUNNING|%s", label, auditId );
                    metrics.recordDrop( MqttMetrics.REASON_NOT_RUNNING );
                    return;
                }
                boolean ok = sendEncryptedCommand( label, plain );
                COMMANDS_LOG.infof( "%s|%s|%s", label, ok ? "SENT" : "SEND-FAILED", auditId );
                if ( !ok )
                {
                    metrics.recordDrop( MqttMetrics.REASON_SEND_FAILED );
                }
            } );
        }
        catch ( RejectedExecutionException rejected )
        {
            if ( inboundCommandExecutor.isShutdown() )
            {
                // loxmq is stopping and the worker is gone: the queue is not
                // full, and saying so would send the operator after a flood
                // that does not exist.
                LOG.infof( "Dropping %s %s — loxmq is shutting down", label, auditId );
                COMMANDS_LOG.infof( "%s|DROP-NOT-RUNNING|%s", label, auditId );
                metrics.recordDrop( MqttMetrics.REASON_NOT_RUNNING );
                return;
            }
            LOG.warnf( "Inbound command queue FULL (capacity=%d) — dropping %s %s. A sustained flood or a "
                       + "stalled Miniserver link is backing commands up.",
                       ( Integer ) config.transport().security().inboundQueueCapacity(), label, auditId );
            COMMANDS_LOG.infof( "%s|DROP-QUEUE-FULL|%s", label, auditId );
            metrics.recordDrop( MqttMetrics.REASON_QUEUE_FULL );
        }
    }

    /** Common encrypt + send. Logs the plain command at DEBUG (operator
     *  audit) and only at WARN on failure (no secret leakage at INFO).
     *  Returns {@code true} iff the encrypted frame was handed to the socket. */
    private boolean sendEncryptedCommand( String label, String plain )
    {
        try
        {
            String encrypted = crypto.encryptCommand( plain );
            if ( encrypted == null )
            {
                LOG.warnf( "Could not encrypt %s command (encryptCommand returned null) — dropped: %s",
                           label, LogText.oneLine( plain ) );
                return false;
            }
            LOG.debugf( "→ encrypted %s: %s", label, LogText.oneLine( plain ) );
            webSocket.sendText( encrypted );
            return true;
        }
        catch ( RuntimeException e )
        {
            LOG.warnf( e, "Could not send %s command: %s", label, LogText.oneLine( plain ) );
            return false;
        }
    }

    /** Outcome of a synchronous {@link #sendCommand} from the REST / Commands-page path. */
    public enum SendResult
    {
        SENT, NOT_RUNNING, SEND_FAILED
    }

    /**
     * Synchronous command send for the REST / Commands-page path: builds
     * {@code {cmd.prefix.root}{uuid}/{command}}, encrypts it and sends it over
     * the active WebSocket, returning the outcome so the UI gets immediate
     * feedback.
     *
     * <p>Unlike the MQTT ingress — queued on a dedicated worker to protect the
     * broker event loop (see {@link #dispatchInbound}) — this runs on the
     * caller's REST worker thread (a human in the LAN, low volume), so a
     * synchronous blocking send is fine and desirable. Audited to the
     * {@code commands} log as {@code rest|SENT|…} / {@code SEND-FAILED} /
     * {@code DROP-NOT-RUNNING}.
     */
    public SendResult sendCommand( String uuid, String command )
    {
        if ( new MiniserverCommand( uuid, command ).problem() != null )
        {
            return SendResult.SEND_FAILED;
        }
        String auditId = LogText.oneLine( uuid + "/" + command );
        if ( tracker.state() != SessionState.RUNNING )
        {
            LOG.warnf( "Dropping REST command %s — session is %s (not RUNNING)", auditId, tracker.state() );
            COMMANDS_LOG.infof( "rest|DROP-NOT-RUNNING|%s", auditId );
            return SendResult.NOT_RUNNING;
        }
        String  plain = config.miniserver().cmd().prefix().root() + uuid + "/" + command;
        boolean ok    = sendEncryptedCommand( "rest", plain );
        COMMANDS_LOG.infof( "rest|%s|%s", ok ? "SENT" : "SEND-FAILED", auditId );
        return ok ? SendResult.SENT : SendResult.SEND_FAILED;
    }
}
