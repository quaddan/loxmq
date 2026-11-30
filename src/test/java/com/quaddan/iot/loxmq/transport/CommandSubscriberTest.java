/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverApiConnectorSetCommandEvent;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommandEvent;
import com.quaddan.iot.loxmq.testresources.LogCapture;
import com.quaddan.iot.loxmq.transport.subscribe.InboundCommandGate;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the inbound command path:
 * <ol>
 *   <li>{@link MqttConnectedEvent} fires → CommandSubscriber subscribes
 *       to the configured command + api topics.</li>
 *   <li>FakeMqttClient.deliverInbound() simulates a broker push →
 *       handler parses JSON and fires the matching CDI event.</li>
 *   <li>Malformed JSON is logged + dropped (no event fired, no
 *       exception bubbles up).</li>
 * </ol>
 */
@QuarkusTest
@DisplayName( "CommandSubscriber — MQTT inbound → CDI events" )
class CommandSubscriberTest
{
    @Singleton
    public static class CommandRecorder
    {
        public final List< MiniserverCommandEvent >                cmds = new CopyOnWriteArrayList<>();
        public final List< MiniserverApiConnectorSetCommandEvent > apis = new CopyOnWriteArrayList<>();

        public void onCmd( @Observes MiniserverCommandEvent e ) { cmds.add( e ); }

        public void onApi( @Observes MiniserverApiConnectorSetCommandEvent e ) { apis.add( e ); }

        public void clear()
        {
            cmds.clear();
            apis.clear();
        }
    }

    @Inject
    LoxoneConfig                config;
    @Inject
    Event< MqttConnectedEvent > connectedBus;
    @Inject
    CommandRecorder             recorder;
    @Inject
    InboundCommandGate          gate;

    private FakeMqttClient fake;

    @BeforeEach
    void install()
    {
        fake = new FakeMqttClient();
        QuarkusMock.installMockForType( fake, HiveMqClient.class );
        fake.connect();
        recorder.clear();
        gate.setEnabled( true );   // shared singleton — restore default before each test
        // Drive the subscribe step — the production CommandSubscriber
        // observes MqttConnectedEvent and issues subscribes on the fake.
        connectedBus.fire( new MqttConnectedEvent() );
    }

    @Test
    @DisplayName( "MqttConnectedEvent ⇒ subscribed to both inbound topics" )
    void subscribesOnConnack()
    {
        var cmdTopic = config.transport().topics().subscribe().command().topic();
        var apiTopic = config.transport().topics().subscribe().api().topic();
        var filters  = fake.subscriptions().stream().map( FakeMqttClient.Subscription::topicFilter ).toList();
        assertThat( filters ).contains( cmdTopic, apiTopic );
    }

    @Test
    @DisplayName( "reconnect ⇒ unsubscribe BEFORE re-subscribe (no callback accumulation)" )
    void reconnectUnsubscribesBeforeResubscribe()
    {
        // The @BeforeEach fired one MqttConnectedEvent → 2 subscribes,
        // 2 unsubscribes (the "first connect" path also calls unsubscribe
        // tolerantly to drop any pre-startup handler residue). Fire a
        // second event to simulate a broker reconnect.
        var cmdTopic         = config.transport().topics().subscribe().command().topic();
        var apiTopic         = config.transport().topics().subscribe().api().topic();
        int subsAfterFirst   = fake.subscriptions().size();
        int unsubsAfterFirst = fake.unsubscribes().size();

        connectedBus.fire( new MqttConnectedEvent() );

        // After reconnect : 2 more subscribes AND 2 more unsubscribes.
        // The unsubscribe-then-subscribe ordering is what keeps the
        // HiveMQ callback table from accumulating stale callbacks.
        assertThat( fake.subscriptions() ).hasSize( subsAfterFirst + 2 );
        assertThat( fake.unsubscribes() ).hasSize( unsubsAfterFirst + 2 );

        // The most-recent unsubscribe pair MUST cover BOTH topics, in
        // any order — confirms onMqttConnected drops both before re-subbing.
        var lastUnsubs = fake.unsubscribes().subList( unsubsAfterFirst,
                                                      fake.unsubscribes().size() );
        assertThat( lastUnsubs ).containsExactlyInAnyOrder( cmdTopic, apiTopic );
    }

    @Test
    @DisplayName( "after reconnect, an inbound command fires ONCE (not duplicated)" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void reconnectDoesNotDuplicateInboundEvents()
    {
        // Simulate a reconnect : without the unsubscribe-before-resubscribe
        // guard a second callback would accumulate, so the FakeMqttClient's
        // handlersByTopic would still route to ONE handler (.put replaces)
        // but in HiveMQ production it would route to BOTH. We assert here
        // on the visible-from-CDI side : exactly one MiniserverCommandEvent.
        connectedBus.fire( new MqttConnectedEvent() );

        var topic = config.transport().topics().subscribe().command().topic();
        fake.deliverInbound( topic, topic,
                             "{\"uuid\":\"1072755d-024f-4540-ffff112233445566/AI1\",\"command\":\"on\"}"
                                     .getBytes( StandardCharsets.UTF_8 ) );

        assertThat( recorder.cmds ).hasSize( 1 );
    }

    @Test
    @DisplayName( "valid command JSON on …/command ⇒ MiniserverCommandEvent fired" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void validCommand_firesEvent()
    {
        var topic = config.transport().topics().subscribe().command().topic();
        fake.deliverInbound( topic, topic,
                             "{\"uuid\":\"1072755d-024f-4540-ffff112233445566/AI1\",\"command\":\"on\"}"
                                     .getBytes( StandardCharsets.UTF_8 ) );

        assertThat( recorder.cmds ).hasSize( 1 );
        var cmd = recorder.cmds.get( 0 ).command();
        assertThat( cmd.uuid() ).isEqualTo( "1072755d-024f-4540-ffff112233445566/AI1" );
        assertThat( cmd.command() ).isEqualTo( "on" );
    }

    @Test
    @DisplayName( "inbound processing DISABLED ⇒ well-formed command dropped, NO event fired" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void disabledGate_dropsCommand()
    {
        gate.setEnabled( false );
        var topic = config.transport().topics().subscribe().command().topic();
        fake.deliverInbound( topic, topic,
                             "{\"uuid\":\"1072755d-024f-4540-ffff112233445566/AI1\",\"command\":\"on\"}"
                                     .getBytes( StandardCharsets.UTF_8 ) );

        // The gate short-circuits BEFORE the JSON parse + event fire.
        assertThat( recorder.cmds ).isEmpty();
    }

    @Test
    @DisplayName( "valid api-set JSON on …/api ⇒ MiniserverApiConnectorSetCommandEvent fired" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void validApiSet_firesEvent()
    {
        var topic = config.transport().topics().subscribe().api().topic();
        fake.deliverInbound( topic, topic,
                             ( "{\"virtual_input_text\":\"VTI-LumiereBureau\","
                               + "\"function_block\":\"Lico\","
                               + "\"input\":\"Lc1\","
                               + "\"value\":\"Pulse\"}" )
                                     .getBytes( StandardCharsets.UTF_8 ) );

        assertThat( recorder.apis ).hasSize( 1 );
        var c = recorder.apis.get( 0 ).apiConnector();
        assertThat( c.virtualInputText() ).isEqualTo( "VTI-LumiereBureau" );
        assertThat( c.functionBlock() ).isEqualTo( "Lico" );
        assertThat( c.input() ).isEqualTo( "Lc1" );
        assertThat( c.value() ).isEqualTo( "Pulse" );
    }

    @Test
    @DisplayName( "malformed JSON on …/command ⇒ dropped, no event, no exception bubbles up" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void malformedJson_isDropped()
    {
        var topic = config.transport().topics().subscribe().command().topic();
        // FakeMqttClient.deliverInbound invokes the handler directly — if the
        // handler threw, this call would throw too. The subscriber catches
        // JsonProcessingException internally and just logs.
        fake.deliverInbound( topic, topic, "not-json".getBytes( StandardCharsets.UTF_8 ) );
        assertThat( recorder.cmds ).isEmpty();
    }

    // ---- what cannot be a command is refused, and the audit log stays one entry per line ----

    /**
     * What the subscriber writes to the audit log while a message is delivered.
     * The worker that sends queued commands writes its own verdict later, from
     * its thread — {@code DROP-NOT-RUNNING} here, there is no session: for a
     * command of this test or of an earlier one, during this capture or after
     * it. Those entries are not what these tests count.
     */
    private static List< String > auditOfTheSubscriber( Runnable delivery )
    {
        return LogCapture.linesOf( "commands", delivery ).stream()
                         .filter( line -> !line.contains( "|DROP-NOT-RUNNING|" ) )
                         .toList();
    }

    @Test
    @DisplayName( "command without uuid ⇒ DROP-MALFORMED in the audit log (not QUEUED), no event" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void commandWithoutUuid_isDropped()
    {
        var topic = config.transport().topics().subscribe().command().topic();

        List< String > audit = auditOfTheSubscriber( () ->
                fake.deliverInbound( topic, topic, "{\"command\":\"on\"}".getBytes( StandardCharsets.UTF_8 ) ) );

        assertThat( recorder.cmds ).isEmpty();
        assertThat( audit ).hasSize( 1 );
        assertThat( audit.get( 0 ) ).contains( "|DROP-MALFORMED|" ).contains( "err=uuid is missing" ).doesNotContain( "QUEUED" );
    }

    @Test
    @DisplayName( "control character in the uuid ⇒ dropped, and written to the audit log as an escape" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void controlCharacterInTheUuid_isDropped()
    {
        var topic = config.transport().topics().subscribe().command().topic();

        // "abc\ndef" in JSON: a real line break inside the uuid once parsed.
        List< String > audit = auditOfTheSubscriber( () -> fake.deliverInbound(
                topic, topic, "{\"uuid\":\"abc\\ndef\",\"command\":\"on\"}".getBytes( StandardCharsets.UTF_8 ) ) );

        assertThat( recorder.cmds ).isEmpty();
        assertThat( audit ).hasSize( 1 );
        assertThat( audit.get( 0 ) ).contains( "|DROP-MALFORMED|" ).contains( "err=uuid contains a control character" );
    }

    @Test
    @DisplayName( "text after the JSON, on a second line, cannot forge an entry: the audit line stays on ONE line" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void secondLineInThePayload_cannotForgeAnAuditEntry()
    {
        var    topic  = config.transport().topics().subscribe().command().topic();
        String forged = "{\"uuid\":\"abc\",\"command\":\"on\"}\n2026-11-29 12:00:00.000|" + topic + "|SENT|door/unlock";

        // The message holds a valid command: the subscriber writes QUEUED, and the worker that
        // sends queued commands writes its own verdict a moment later, from its thread (no session
        // here: DROP-NOT-RUNNING). On a slow machine that second entry arrives during the capture,
        // elsewhere after it — so it is waited for, and what is asserted holds with it in the list.
        List< String > audit = LogCapture.awaitLinesOf( "commands", 2, () ->
                fake.deliverInbound( topic, topic, forged.getBytes( StandardCharsets.UTF_8 ) ) );

        List< String > queued = audit.stream().filter( line -> line.contains( "|QUEUED|" ) ).toList();
        assertThat( queued ).as( "one entry for the message received" ).hasSize( 1 );
        assertThat( queued.get( 0 ) ).doesNotContain( "\n" ).contains( "\\n2026-11-29 12:00:00.000" );
        assertThat( audit ).as( "no entry holds a line break, and the forged text is no entry of its own" )
                           .allSatisfy( line -> assertThat( line ).doesNotContain( "\n" ) )
                           .noneMatch( line -> line.startsWith( "2026-11-29 12:00:00.000|" ) );
    }

    @Test
    @DisplayName( "JSON null on …/command ⇒ dropped, no exception" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void jsonNull_isDropped()
    {
        var topic = config.transport().topics().subscribe().command().topic();

        List< String > audit = auditOfTheSubscriber( () ->
                fake.deliverInbound( topic, topic, "null".getBytes( StandardCharsets.UTF_8 ) ) );

        assertThat( recorder.cmds ).isEmpty();
        assertThat( audit ).hasSize( 1 );
        assertThat( audit.get( 0 ) ).contains( "|DROP-MALFORMED|" );
    }

    @Test
    @DisplayName( "a value with a line break is a valid command (free text) ⇒ event fired, audit line still on one line" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void valueWithALineBreak_isAccepted()
    {
        var topic = config.transport().topics().subscribe().command().topic();

        List< String > audit = auditOfTheSubscriber( () -> fake.deliverInbound(
                topic, topic, "{\"uuid\":\"VTI-Message\",\"command\":\"line 1\\nline 2\"}".getBytes( StandardCharsets.UTF_8 ) ) );

        assertThat( recorder.cmds ).hasSize( 1 );
        assertThat( recorder.cmds.get( 0 ).command().command() ).isEqualTo( "line 1\nline 2" );
        assertThat( audit ).allSatisfy( line -> assertThat( line ).doesNotContain( "\n" ) );
    }

    @Test
    @DisplayName( "API SET without value ⇒ DROP-MALFORMED, no event (it would be sent as the word \"null\")" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void apiSetWithoutValue_isDropped()
    {
        var topic = config.transport().topics().subscribe().api().topic();

        List< String > audit = auditOfTheSubscriber( () -> fake.deliverInbound( topic, topic,
                "{\"virtual_input_text\":\"VTI\",\"function_block\":\"Lico\",\"input\":\"Lc1\"}"
                        .getBytes( StandardCharsets.UTF_8 ) ) );

        assertThat( recorder.apis ).isEmpty();
        assertThat( audit ).hasSize( 1 );
        assertThat( audit.get( 0 ) ).contains( "|DROP-MALFORMED|" ).contains( "err=value is missing" );
    }

    @Test
    @DisplayName( "retained command (well-formed) ⇒ dropped with WARN, NO event fired (production safety)" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void retainedCommand_isDropped()
    {
        // Reproduces the originating production bug — a misconfigured
        // automation pushes a retained command. Without the guard the
        // binding would replay the command on every CONNACK.
        var topic = config.transport().topics().subscribe().command().topic();
        fake.deliverInbound( topic, topic,
                             "{\"uuid\":\"1072755d-024f-4540-ffff112233445566/AI1\",\"command\":\"on\"}"
                                     .getBytes( StandardCharsets.UTF_8 ),
                             true /* retained */ );

        // No CDI event must fire — the guard kicks in BEFORE the JSON parse,
        // so even a syntactically perfect command is rejected when retained.
        assertThat( recorder.cmds ).isEmpty();
    }

    @Test
    @DisplayName( "retained API SET ⇒ dropped with WARN, NO event fired" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void retainedApiSet_isDropped()
    {
        var topic = config.transport().topics().subscribe().api().topic();
        fake.deliverInbound( topic, topic,
                             ( "{\"virtual_input_text\":\"VTI-LumiereBureau\","
                               + "\"function_block\":\"Lico\","
                               + "\"input\":\"Lc1\","
                               + "\"value\":\"Pulse\"}" )
                                     .getBytes( StandardCharsets.UTF_8 ),
                             true /* retained */ );

        assertThat( recorder.apis ).isEmpty();
    }

    @Test
    @DisplayName( "oversized command (> 4 KB default) ⇒ dropped with WARN, NO event fired, NO JSON parse" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void oversizedCommand_isDropped()
    {
        var topic = config.transport().topics().subscribe().command().topic();
        // Build a 10 KB payload of JSON-shaped garbage (would parse as
        // valid JSON if the cap weren't enforced). The size guard kicks
        // in before the parse, so no exception is thrown — the message
        // is simply dropped.
        byte[] huge = buildOversizedPayload( 10_240 );
        fake.deliverInbound( topic, topic, huge );

        assertThat( recorder.cmds ).isEmpty();
    }

    @Test
    @DisplayName( "oversized API SET ⇒ dropped with WARN, NO event fired" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void oversizedApiSet_isDropped()
    {
        var    topic = config.transport().topics().subscribe().api().topic();
        byte[] huge  = buildOversizedPayload( 10_240 );
        fake.deliverInbound( topic, topic, huge );

        assertThat( recorder.apis ).isEmpty();
    }

    @Test
    @DisplayName( "boundary: exactly maxBytes ⇒ ACCEPTED (the cap is exclusive — >max drops, ==max passes)" )
    @Timeout( value = 5, unit = TimeUnit.SECONDS )
    void boundaryAtCap_isAccepted()
    {
        // Construct a valid command JSON that happens to be padded out
        // to exactly the configured cap. The default 4096-byte cap is
        // applied as a strict greater-than — a payload of length == cap
        // passes through. We start with a real command then pad the
        // "command" field's value up to the budget (with a letter: a
        // command made of blanks only is refused as missing).
        int    max     = config.transport().security().maxInboundPayloadBytes();
        var    topic   = config.transport().topics().subscribe().command().topic();
        String prefix  = "{\"uuid\":\"1072755d-024f-4540-ffff112233445566/AI1\",\"command\":\"";
        String suffix  = "\"}";
        int    padLen  = max - prefix.length() - suffix.length();
        String pad     = "A".repeat( padLen );
        byte[] payload = ( prefix + pad + suffix ).getBytes( StandardCharsets.UTF_8 );

        // Sanity — confirm we built exactly maxBytes.
        assertThat( payload.length ).isEqualTo( max );

        fake.deliverInbound( topic, topic, payload );

        // Still a valid command; the padded command string isn't a real
        // Loxone command but the parse succeeds and the event fires (the
        // cap is the only thing being exercised here).
        assertThat( recorder.cmds ).hasSize( 1 );
    }

    /** Build a JSON-shaped payload exactly {@code targetBytes} long.
     *  The payload IS valid JSON, so a missing size guard would not
     *  trigger a parse error — the test would silently pass for the
     *  wrong reason without this property. */
    private static byte[] buildOversizedPayload( int targetBytes )
    {
        String prefix = "{\"uuid\":\"x\",\"command\":\"";
        String suffix = "\"}";
        int    padLen = targetBytes - prefix.length() - suffix.length();
        String pad    = "A".repeat( Math.max( 0, padLen ) );
        return ( prefix + pad + suffix ).getBytes( StandardCharsets.UTF_8 );
    }
}
