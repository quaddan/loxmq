/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport.subscribe;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.discovery.ColorLightCommands;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverApiConnectorSetCommand;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverApiConnectorSetCommandEvent;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommand;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommandEvent;
import com.quaddan.iot.loxmq.transport.MqttClient;
import com.quaddan.iot.loxmq.transport.MqttConnectedEvent;
import com.quaddan.iot.loxmq.transport.MqttDisconnectedEvent;
import com.quaddan.iot.loxmq.transport.MqttInboundChangedEvent;
import com.quaddan.iot.loxmq.transport.MqttMetrics;
import com.quaddan.iot.loxmq.util.AppThreads;
import com.quaddan.iot.loxmq.util.logging.LogText;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Subscribes to the two inbound MQTT topics on every broker CONNACK and
 * translates incoming payloads into CDI events the
 * {@code SessionOrchestrator} can act on.
 *
 * <h3>Topics</h3>
 * <ul>
 *   <li>{@code loxone.transport.topics.subscribe.command.topic} —
 *       carries {@link MiniserverCommand} JSON payloads
 *       (UUID + Loxone command string).</li>
 *   <li>{@code loxone.transport.topics.subscribe.api.topic} —
 *       carries {@link MiniserverApiConnectorSetCommand} JSON payloads
 *       (Virtual Input Text + function block / input / value).</li>
 * </ul>
 *
 * <h3>Why subscribe on every CONNACK</h3>
 * The HiveMQ client builder is configured with
 * {@code clean-start=true} (the default; see
 * {@code loxone.transport.session.clean-start}). The broker drops the
 * binding's subscription state on each disconnect, so subscriptions
 * must be reissued on every reconnect. {@link MqttConnectedEvent} is
 * fired on initial connect AND on every HiveMQ auto-reconnect cycle —
 * this observer hooks both.
 *
 * <h3>JSON parsing failures</h3>
 * Bad inbound payloads are logged at {@code WARN} and dropped. We don't
 * disconnect or escalate — a typo from a downstream consumer shouldn't
 * tear down the broker connection. The bad message stays on the broker
 * (un-retained for this topic, default config) only as long as it takes
 * MQTT to deliver it once.
 *
 * <h3>Retained-message guard</h3>
 * The {@code …/command} and {@code …/api} topics are <strong>not</strong>
 * intended to carry retained messages. If something upstream
 * accidentally publishes with {@code retained=true}, the broker would
 * replay the payload on every CONNACK — pushing the same command into
 * the miniserver at each reconnect. Both handlers inspect the retained
 * flag and drop with a WARN log; the operator gets a clear actionable
 * signal in the console without the binding executing an unwanted
 * command.
 *
 * <p>This guard is critical for production safety. The originating bug
 * was caught during the initial deployment when a misconfigured
 * automation pushed a retained command and the binding cheerfully
 * triggered the matching VTI every time it reconnected to the broker.
 *
 * <h3>Payload-size guard</h3>
 * Inbound payloads larger than
 * {@code loxone.transport.security.max-inbound-payload-bytes} (default
 * 4 KB) are dropped before the JSON parse. A typical command payload
 * runs under 200 bytes; even a verbose API connector SET is well
 * under 1 KB. The cap defends against a malicious or buggy publisher
 * trying to flood the binding with a multi-MB blob: parsing such a
 * payload would burn CPU + memory for nothing (it could not be a
 * valid {@code MiniserverCommand} anyway).
 *
 * <p>Order of guards: <em>retained → size → JSON parse</em>. A
 * retained 10 MB payload is still rejected for being retained
 * (single WARN line, no size-check noise). The retained log is the
 * higher-priority operator signal — a replay loop is far more harmful
 * than a single oversized drop.
 */
@ApplicationScoped
public class CommandSubscriber
{
    private static final Logger LOG = Logger.getLogger( CommandSubscriber.class );

    /**
     * Dedicated audit logger for inbound commands — routed to the file
     * {@code logs/commands-<timestamp>-<env>.log} via the handler named
     * {@code commands} configured in {@code application.yaml}
     * ({@code quarkus.log.handler.file.commands.*}). The routing uses
     * {@code use-parent-handlers=false}, so these lines <strong>do not
     * appear</strong> in the console or the main log — only in the
     * dedicated file.
     *
     * <p>Line format ({@code |} separator for easy grep):
     * <pre>
     *   &lt;timestamp&gt; | &lt;topic&gt; | &lt;verdict&gt; | &lt;payload-or-preview&gt; [ | &lt;err&gt; ]
     * </pre>
     * where the receive-side {@code verdict} ∈ {@code QUEUED} (accepted +
     * handed to the dispatch worker), {@code DROP-RETAINED},
     * {@code DROP-OVERSIZED}, {@code DROP-MALFORMED}. The dispatch worker
     * (in {@code SessionOrchestrator}) then logs the send outcome for a
     * {@code QUEUED} command: {@code SENT}, {@code SEND-FAILED},
     * {@code DROP-NOT-RUNNING} or {@code DROP-QUEUE-FULL} — correlate by the
     * command identity.
     *
     * <p>Use cases: ops audit "who sent which command and when",
     * Home Assistant automation debugging, incident post-mortem without
     * grepping the noisy main log.
     */
    private static final Logger COMMANDS_LOG = Logger.getLogger( "commands" );

    @Inject
    LoxoneConfig config;
    @Inject
    MqttClient   mqtt;
    @Inject
    ObjectMapper jsonMapper;
    @Inject
    MqttMetrics  metrics;
    @Inject
    InboundCommandGate gate;
    @Inject
    ColorLightCommands colorLights;

    @Inject
    Event< MiniserverCommandEvent >                commandEvent;
    @Inject
    Event< MiniserverApiConnectorSetCommandEvent > apiSetEvent;
    @Inject
    Event< MqttInboundChangedEvent >               inboundChanged;

    // ----------------------------------------------------------------------
    //  What the broker says of the two subscriptions
    //
    //  A connection that is open says nothing about its subscriptions: a
    //  broker can refuse one — an access rule that does not let this user
    //  subscribe — and keep the connection. States then go out, commands do
    //  not come in, and nothing else tells. So the answer to each request is
    //  kept here, a subscription that was not obtained is asked for again
    //  every `retry-interval` for as long as the connection lasts, and
    //  whoever shows the state of the broker asks subscribed() / problem().
    // ----------------------------------------------------------------------

    /** Guards the fields below. Never held while the broker is asked. */
    private final Object                inbound  = new Object();
    /** Counts the connections to the broker and their ends: the answer to a
     *  request made on an earlier connection is recognised and ignored. */
    private long                        link;
    /** {@code true} between a connection to the broker and its end. */
    private boolean                     linked;
    /** The topics the broker accepted the subscription to, on this connection. */
    private final Set< String >         accepted = new HashSet<>();
    /** The topics whose subscription was not obtained on this connection, and why. */
    private final Map< String, String > refused  = new LinkedHashMap<>();
    /** The timer that asks again — one at most. */
    private ScheduledFuture< ? >        retry;
    private ScheduledExecutorService    timer;
    private volatile Duration           retryInterval;

    @PostConstruct
    void startTimer()
    {
        timer         = new ScheduledThreadPoolExecutor( 1, AppThreads.daemon( "loxmq-mqtt-resubscribe" ) );
        retryInterval = config.transport().topics().subscribe().retryInterval();
    }

    @PreDestroy
    void stopTimer()
    {
        if ( timer != null )
        {
            timer.shutdownNow();
        }
    }

    /** For the tests: how long before a subscription that was not obtained is asked for again. */
    void retryEvery( Duration interval )
    {
        retryInterval = interval;
    }

    /** (Re-)subscribe to the inbound topics each time MQTT establishes a
     *  session with the broker. Sync observer — runs on the firing thread
     *  (the HiveMQ worker that handled the CONNACK callback), so the
     *  subscriptions are in place before the broker can dispatch any
     *  command published during the disconnected window.
     *
     *  <p>Unsubscribe first to avoid callback accumulation. HiveMQ's
     *  async {@code subscribeWith().callback()} <em>adds</em> a callback
     *  per call; without an explicit unsubscribe in between, a reconnect
     *  leaves 2 callbacks live for the same filter, 3 after the next
     *  reconnect, etc. The bug surfaces as "1st command after reconnect
     *  works, 2nd is dropped" — QoS-1 flow-control gets confused by
     *  parallel dispatch. The unsubscribe is best-effort: the very first
     *  CONNACK has no prior subscription to drop, the broker just replies
     *  "no subscription existed" and HiveMqClient swallows it at DEBUG. */
    public void onMqttConnected( @Observes MqttConnectedEvent event )
    {
        LoxoneConfig.SubscribeSpec cmdSpec = config.transport().topics().subscribe().command();
        LoxoneConfig.SubscribeSpec apiSpec = config.transport().topics().subscribe().api();

        LOG.infof( "Resubscribing to inbound topics — command=%s (qos=%d) api=%s (qos=%d)",
                   cmdSpec.topic(), ( Integer ) cmdSpec.qos(),
                   apiSpec.topic(), ( Integer ) apiSpec.qos() );

        long            onLink;
        List< Request > sent;
        synchronized ( inbound )
        {
            // A new connection: what the previous one was told is over.
            onLink = ++link;
            linked = true;
            accepted.clear();
            refused.clear();
            cancelRetry();
            sent = send( onLink, List.of( cmdSpec.topic(), apiSpec.topic() ) );
        }
        listen( sent );
    }

    /** The connection to the broker has ended: its subscriptions with it.
     *  Nothing is asked again before the next connection. */
    public void onMqttDisconnected( @Observes MqttDisconnectedEvent event )
    {
        synchronized ( inbound )
        {
            link++;
            linked = false;
            accepted.clear();
            refused.clear();
            cancelRetry();
        }
    }

    /**
     * {@code true} when the broker has accepted the subscription to both
     * inbound topics on the connection in place: what is published there
     * reaches loxmq. {@code false} without a connection, while the answer
     * of the broker is awaited, and when it refused.
     */
    public boolean subscribed()
    {
        synchronized ( inbound )
        {
            return subscribedNow();
        }
    }

    /**
     * Why commands cannot arrive although the connection to the broker is
     * open: the subscriptions that were not obtained, each with what the
     * broker answered. Empty when nothing was refused.
     */
    public Optional< String > problem()
    {
        synchronized ( inbound )
        {
            String problem = problemNow();
            return problem.isEmpty() ? Optional.empty() : Optional.of( problem );
        }
    }

    /** Caller holds {@link #inbound}. */
    private boolean subscribedNow()
    {
        return linked && refused.isEmpty()
               && accepted.contains( config.transport().topics().subscribe().command().topic() )
               && accepted.contains( config.transport().topics().subscribe().api().topic() );
    }

    /** Caller holds {@link #inbound}. */
    private String problemNow()
    {
        return refused.entrySet().stream()
                      .map( e -> "no subscription to '" + e.getKey() + "' (" + e.getValue() + ")" )
                      .collect( Collectors.joining( "; " ) );
    }

    /** A request for the subscription to {@code topic}, sent on the
     *  connection numbered {@code onLink}, and its answer to come. */
    private record Request( long onLink, String topic, CompletionStage< Void > answer )
    {
    }

    /**
     * Asks the broker for the subscription to each of {@code topics}, on the
     * connection numbered {@code onLink}. The callback of a previous request
     * for the same topic is dropped first (see {@link #onMqttConnected}).
     *
     * <p>Caller holds {@link #inbound}, in the very section that checked that
     * this connection is the one in place. The events of the connection take
     * the same lock: a request meant for an earlier connection can never go
     * out after a newer connection was announced — the requests of the newest
     * connection are always the last ones the broker receives. (A check
     * followed by a send outside the lock let a retry of the earlier
     * connection follow them: its UNSUBSCRIBE dropped what the new connection
     * had just obtained, and its answer, ignored, left loxmq saying
     * "subscribed" while the broker held nothing.) Nothing waits here: the
     * client is handed the requests, and answers later — see
     * {@link #listen}.
     */
    private List< Request > send( long onLink, List< String > topics )
    {
        LoxoneConfig.SubscribeSpec cmdSpec = config.transport().topics().subscribe().command();
        LoxoneConfig.SubscribeSpec apiSpec = config.transport().topics().subscribe().api();
        List< Request >            sent    = new ArrayList<>( topics.size() );
        for ( String topic : topics )
        {
            boolean                 command = topic.equals( cmdSpec.topic() );
            CompletionStage< Void > answer;
            try
            {
                mqtt.unsubscribe( topic );
                answer = mqtt.subscribe( topic, command ? cmdSpec.qos() : apiSpec.qos(),
                                         command ? this::onIncomingCommand : this::onIncomingApi );
            }
            catch ( RuntimeException e )
            {
                answer = CompletableFuture.failedFuture( e );
            }
            sent.add( new Request( onLink, topic, answer ) );
        }
        return sent;
    }

    /** Hears the answers to {@code sent} — outside {@link #inbound}: an
     *  answer that is there already is handled at once, on this thread. */
    private void listen( List< Request > sent )
    {
        for ( Request request : sent )
        {
            request.answer().whenComplete( ( ok, failure ) -> answered( request.onLink(), request.topic(), failure ) );
        }
    }

    /** The broker answered the request for {@code topic} made on the
     *  connection numbered {@code onLink} — or the request failed. */
    private void answered( long onLink, String topic, Throwable failure )
    {
        MqttInboundChangedEvent change = null;
        synchronized ( inbound )
        {
            if ( onLink != link || !linked )
            {
                return;         // the answer of a connection that is over
            }
            if ( failure == null )
            {
                boolean wasRefused      = refused.remove( topic ) != null;
                boolean alreadyComplete = subscribedNow();
                accepted.add( topic );
                if ( wasRefused )
                {
                    LOG.infof( "The broker now accepts the subscription to '%s' — what is published there reaches loxmq again",
                               topic );
                }
                if ( wasRefused || ( !alreadyComplete && subscribedNow() ) )
                {
                    change = new MqttInboundChangedEvent( Instant.now(), subscribedNow(), problemNow() );
                }
            }
            else
            {
                if ( !mqtt.isConnected() )
                {
                    // The connection went away before the answer: nothing
                    // was refused, and the next connection asks again.
                    LOG.debugf( "Subscription to '%s' not answered — the connection to the broker has ended", topic );
                    return;
                }
                Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                                  ? failure.getCause() : failure;
                String    why   = LogText.reason( cause );
                accepted.remove( topic );
                String before = refused.put( topic, why );
                if ( before == null )
                {
                    LOG.warnf( "No subscription to '%s' (%s): what is published there does not reach loxmq, although the "
                               + "connection to the broker is open. Check what the broker allows this user on that topic "
                               + "(subscribe / read). loxmq asks again every %s.",
                               topic, why, retryInterval );
                }
                planRetry( onLink );
                if ( !why.equals( before ) )
                {
                    change = new MqttInboundChangedEvent( Instant.now(), false, problemNow() );
                }
            }
        }
        if ( change != null )
        {
            try
            {
                inboundChanged.fire( change );
            }
            catch ( RuntimeException e )
            {
                LOG.warnf( "Telling that the inbound subscriptions changed failed: %s", LogText.reason( e ) );
            }
        }
    }

    /** Plans one more request for what was not obtained — unless one is
     *  planned already. Caller holds {@link #inbound}. */
    private void planRetry( long onLink )
    {
        if ( retry != null && !retry.isDone() )
        {
            return;
        }
        try
        {
            retry = timer.schedule( () -> askAgain( onLink ), retryInterval.toMillis(), TimeUnit.MILLISECONDS );
        }
        catch ( RejectedExecutionException e )
        {
            LOG.debug( "No more request for the inbound subscriptions: loxmq is stopping" );
        }
    }

    /** Caller holds {@link #inbound}. */
    private void cancelRetry()
    {
        if ( retry != null )
        {
            retry.cancel( false );
            retry = null;
        }
    }

    /**
     * Run by the timer: asks again for every subscription that was not
     * obtained, if the connection it was planned on is still there. Lets
     * nothing escape.
     *
     * <p>A task of a connection that is over touches nothing — no request,
     * and not {@link #retry} either: a task that has started can no longer be
     * cancelled, and by the time it gets the lock {@code retry} may refer to
     * the timer of the new connection. Cleared there, it let the new
     * connection plan a second timer (its next refusal found none) — and the
     * refused topics were asked for twice per interval from then on. Only a
     * task of the connection in place clears it, and it clears its own
     * reference: one connection plans one task at a time.
     */
    private void askAgain( long onLink )
    {
        try
        {
            List< Request > sent;
            synchronized ( inbound )
            {
                if ( onLink != link || !linked )
                {
                    return;     // that connection is over: its task touches nothing of another one
                }
                // Cleared before the requests go out: the refusals they bring plan the next round.
                retry = null;
                sent = send( onLink, List.copyOf( refused.keySet() ) );
            }
            listen( sent );
        }
        catch ( RuntimeException e )
        {
            LOG.warnf( "Asking the broker again for the inbound subscriptions failed: %s", LogText.reason( e ) );
        }
    }

    /** MQTT handler for the command topic. Runs on a HiveMQ worker
     *  thread; CDI event dispatch is sync, so the SessionOrchestrator's
     *  observer runs here too — quick enough (string format + AES
     *  encrypt + ws send) that we don't bother handing off.
     *
     *  <p>Retained messages are dropped — see class javadoc § Retained
     *  -message guard. The check happens BEFORE the JSON parse so an
     *  accidentally retained <em>well-formed</em> command is also
     *  rejected. */
    void onIncomingCommand( String topic, byte[] payload, boolean retained )
    {
        if ( !gate.isEnabled() )
        {
            LOG.debugf( "Inbound command processing disabled — dropping message on %s. Preview: %s",
                        topic, previewBody( payload ) );
            COMMANDS_LOG.infof( "%s|DROP-DISABLED|%s", topic, previewBody( payload ) );
            metrics.recordDrop( MqttMetrics.REASON_DISABLED );
            return;
        }
        if ( retained )
        {
            LOG.warnf( "Retained message dropped on command topic %s — the …/command topic must NOT carry retained payloads "
                       + "(would replay on every CONNACK and re-trigger the miniserver command). "
                       + "Publish with retain=false. Preview: %s",
                       topic, previewBody( payload ) );
            COMMANDS_LOG.infof( "%s|DROP-RETAINED|%s", topic, previewBody( payload ) );
            metrics.recordDrop( MqttMetrics.REASON_RETAINED );
            return;
        }
        if ( exceedsInboundLimit( payload ) )
        {
            LOG.warnf( "Oversized payload dropped on command topic %s — size=%d bytes exceeds "
                       + "loxone.transport.security.max-inbound-payload-bytes=%d. "
                       + "Preview: %s",
                       topic, ( Integer ) payload.length,
                       ( Integer ) config.transport().security().maxInboundPayloadBytes(),
                       previewBody( payload ) );
            COMMANDS_LOG.infof( "%s|DROP-OVERSIZED|size=%d|%s",
                                topic, ( Integer ) payload.length, previewBody( payload ) );
            metrics.recordDrop( MqttMetrics.REASON_OVERSIZED );
            return;
        }
        String body = new String( payload, StandardCharsets.UTF_8 );
        // TRACE — ⏏ between fields, ⇨ between key/value.
        LOG.tracef( "Command arrived. Topic ⇨ %s ⏏ Message ⇨ %s", topic, LogText.oneLine( body ) );
        try
        {
            var message = jsonMapper.readTree( body );
            MiniserverCommand cmd;
            if ( message != null && message.has( "ha_light" ) && !message.has( "command" ) )
            {
                cmd = colorLights.resolve( message.path( "uuid" ).asText( "" ), message.path( "ha_light" ).asText( "" ) );
            }
            else { cmd = jsonMapper.treeToValue( message, MiniserverCommand.class ); }
            String            problem = cmd == null ? "no command in the message" : cmd.problem();
            if ( problem != null )
            {
                LOG.warnf( "Command refused on %s — %s (payload=%s)", topic, problem, LogText.oneLine( body ) );
                dropMalformed( topic, body, problem );
                return;
            }
            commandEvent.fire( new MiniserverCommandEvent( cmd ) );
            COMMANDS_LOG.infof( "%s|QUEUED|%s", topic, LogText.oneLine( body ) );
        }
        catch ( IllegalArgumentException e )
        {
            dropMalformed( topic, body, LogText.reason( e ) );
        }
        catch ( JsonProcessingException e )
        {
            LOG.warnf( "Could not parse command JSON on %s — dropped (payload=%s, error=%s)",
                       topic, LogText.oneLine( body ), LogText.oneLine( e.getOriginalMessage() ) );
            dropMalformed( topic, body, e.getOriginalMessage() );
        }
    }

    /** MQTT handler for the API-Connector SET topic. Same retained-drop
     *  rule as the command handler. */
    void onIncomingApi( String topic, byte[] payload, boolean retained )
    {
        if ( !gate.isEnabled() )
        {
            LOG.debugf( "Inbound command processing disabled — dropping message on %s. Preview: %s",
                        topic, previewBody( payload ) );
            COMMANDS_LOG.infof( "%s|DROP-DISABLED|%s", topic, previewBody( payload ) );
            metrics.recordDrop( MqttMetrics.REASON_DISABLED );
            return;
        }
        if ( retained )
        {
            LOG.warnf( "Retained message dropped on API topic %s — the …/api topic must NOT carry retained payloads "
                       + "(would replay on every CONNACK and re-trigger the VTI write). "
                       + "Publish with retain=false. Preview: %s",
                       topic, previewBody( payload ) );
            COMMANDS_LOG.infof( "%s|DROP-RETAINED|%s", topic, previewBody( payload ) );
            metrics.recordDrop( MqttMetrics.REASON_RETAINED );
            return;
        }
        if ( exceedsInboundLimit( payload ) )
        {
            LOG.warnf( "Oversized payload dropped on API topic %s — size=%d bytes exceeds "
                       + "loxone.transport.security.max-inbound-payload-bytes=%d. "
                       + "Preview: %s",
                       topic, ( Integer ) payload.length,
                       ( Integer ) config.transport().security().maxInboundPayloadBytes(),
                       previewBody( payload ) );
            COMMANDS_LOG.infof( "%s|DROP-OVERSIZED|size=%d|%s",
                                topic, ( Integer ) payload.length, previewBody( payload ) );
            metrics.recordDrop( MqttMetrics.REASON_OVERSIZED );
            return;
        }
        String body = new String( payload, StandardCharsets.UTF_8 );
        // TRACE — ⏏ between fields, ⇨ between key/value.
        LOG.tracef( "API connector SET arrived. Topic ⇨ %s ⏏ Message ⇨ %s", topic, LogText.oneLine( body ) );
        try
        {
            MiniserverApiConnectorSetCommand cmd =
                    jsonMapper.readValue( body, MiniserverApiConnectorSetCommand.class );
            String problem = cmd == null ? "no command in the message" : cmd.problem();
            if ( problem != null )
            {
                LOG.warnf( "API SET refused on %s — %s (payload=%s)", topic, problem, LogText.oneLine( body ) );
                dropMalformed( topic, body, problem );
                return;
            }
            apiSetEvent.fire( new MiniserverApiConnectorSetCommandEvent( cmd ) );
            COMMANDS_LOG.infof( "%s|QUEUED|%s", topic, LogText.oneLine( body ) );
        }
        catch ( JsonProcessingException e )
        {
            LOG.warnf( "Could not parse API SET JSON on %s — dropped (payload=%s, error=%s)",
                       topic, LogText.oneLine( body ), LogText.oneLine( e.getOriginalMessage() ) );
            dropMalformed( topic, body, e.getOriginalMessage() );
        }
    }

    /** Audit line + counter for a message that is not a usable command:
     *  not JSON, or JSON whose content cannot be sent (see
     *  {@code MiniserverCommand.problem()}). */
    private void dropMalformed( String topic, String body, String error )
    {
        COMMANDS_LOG.infof( "%s|DROP-MALFORMED|%s|err=%s", topic, LogText.oneLine( body ), LogText.oneLine( error ) );
        metrics.recordDrop( MqttMetrics.REASON_MALFORMED );
    }

    /** True when the payload exceeds the configured cap. A zero / negative
     *  cap disables the check (operator opt-out — not recommended). */
    private boolean exceedsInboundLimit( byte[] payload )
    {
        int max = config.transport().security().maxInboundPayloadBytes();
        return max > 0 && payload != null && payload.length > max;
    }

    /** Truncate the payload for safe logging — caps at 200 bytes, writes
     *  line breaks and other control characters as escapes. */
    private static String previewBody( byte[] payload )
    {
        if ( payload == null || payload.length == 0 )
        { return "(empty)"; }
        int max = 200;
        String s = LogText.oneLine( new String( payload, 0, Math.min( payload.length, max ), StandardCharsets.UTF_8 ) );
        return payload.length > max ? s + "…" : s;
    }
}
