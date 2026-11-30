/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport.publish;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.session.SessionState;
import com.quaddan.iot.loxmq.miniserver.session.SessionStateChangedEvent;
import com.quaddan.iot.loxmq.transport.FakeMqttClient;
import com.quaddan.iot.loxmq.transport.HiveMqClient;
import com.quaddan.iot.loxmq.transport.MqttConnectedEvent;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code miniserver_status} topic: what a consumer (Home Assistant) is
 * told about the connection to the Miniserver, and when.
 *
 * <p>The changes of the session are given to the publisher directly, with
 * the instant each carries — the events are asynchronous in the program and
 * may arrive out of order, which is one of the cases tested here. One test
 * goes through the event bus, to prove that the publisher listens to it.
 */
@QuarkusTest
@DisplayName( "MiniserverStatusPublisher — is the Miniserver connected: one retained message, at each change" )
class MiniserverStatusPublisherTest
{
    private static final Instant T0 = Instant.parse( "2030-01-01T10:00:00.250Z" );

    @Inject
    MiniserverStatusPublisher         publisher;
    @Inject
    LoxoneConfig                      config;
    @Inject
    ObjectMapper                      json;
    @Inject
    Event< SessionStateChangedEvent > bus;

    private FakeMqttClient fake;
    private String         topic;

    @BeforeEach
    void install()
    {
        fake = new FakeMqttClient();
        QuarkusMock.installMockForType( fake, HiveMqClient.class );
        fake.connect();
        publisher.resetForTests();
        // The dates of every test are read in one fixed time zone, whatever
        // the machine the tests run on: nine hours ahead of UTC, no summer time.
        publisher.zone = () -> ZoneId.of( "Asia/Tokyo" );
        topic = config.transport().topics().publish().miniserverStatus().topic();
    }

    @AfterEach
    void restore()
    {
        publisher.resetForTests();
    }

    // ---------- helpers ----------

    private static SessionStateChangedEvent change( SessionState from, SessionState to, Instant at, String lastError )
    {
        return new SessionStateChangedEvent( from, to, at, lastError );
    }

    private void established( Instant at )
    {
        publisher.onSessionStateChanged( change( SessionState.AWAITING_STATUS_UPDATE_REPLY, SessionState.RUNNING, at, null ) );
    }

    private List< FakeMqttClient.Publish > told()
    {
        return fake.publishes().stream().filter( p -> p.topic().equals( topic ) ).toList();
    }

    private JsonNode last() throws IOException
    {
        List< FakeMqttClient.Publish > all = told();
        assertThat( all ).as( "messages on %s", topic ).isNotEmpty();
        return json.readTree( all.get( all.size() - 1 ).payload() );
    }

    // ---------- tests ----------

    @Test
    @DisplayName( "the topic is …/miniserver_status, retained" )
    void topicAndRetain()
    {
        var spec = config.transport().topics().publish().miniserverStatus();
        assertThat( spec.topic() ).endsWith( "/miniserver_status" );
        assertThat( spec.retain() ).isTrue();

        established( T0 );

        FakeMqttClient.Publish p = told().get( 0 );
        assertThat( p.retain() ).isTrue();
        assertThat( p.qos() ).isEqualTo( spec.qos() );
    }

    @Test
    @DisplayName( "connected to the broker before any session ⇒ connected=false, and why — whatever a previous run left there is replaced" )
    void brokerConnected_beforeAnySession() throws IOException
    {
        publisher.onMqttConnected( new MqttConnectedEvent() );

        JsonNode body = last();
        assertThat( body.path( "connected" ).isBoolean() ).isTrue();
        assertThat( body.path( "connected" ).asBoolean() ).isFalse();
        assertThat( body.path( "reason" ).asText() ).isEqualTo( MiniserverStatusPublisher.NOT_YET );
        assertThat( OffsetDateTime.parse( body.path( "since" ).asText() ).toInstant() ).isBeforeOrEqualTo( Instant.now() );
    }

    @Test
    @DisplayName( "session established ⇒ connected=true, since = the instant it was established (local time with its offset, to the second), no reason" )
    void sessionEstablished() throws IOException
    {
        established( T0 );

        JsonNode body = last();
        assertThat( body.path( "connected" ).asBoolean() ).isTrue();
        assertThat( body.path( "since" ).asText() ).as( "10:00 UTC, read in Tokyo" ).isEqualTo( "2030-01-01T19:00:00+09:00" );
        assertThat( OffsetDateTime.parse( body.path( "since" ).asText() ).toInstant() )
                .as( "the same instant, whatever the zone it is written in" ).isEqualTo( Instant.parse( "2030-01-01T10:00:00Z" ) );
        assertThat( body.has( "reason" ) ).as( "no reason when connected" ).isFalse();
        assertThat( body.size() ).as( "nothing else in the message" ).isEqualTo( 2 );
    }

    @Test
    @DisplayName( "since follows the time zone of the machine, summer time included: the offset is the one of that day" )
    void sinceIsLocalTime_withTheOffsetOfThatDay() throws IOException
    {
        publisher.zone = () -> ZoneId.of( "Europe/Paris" );

        established( Instant.parse( "2030-01-15T10:00:00Z" ) );
        assertThat( last().path( "since" ).asText() ).as( "winter" ).isEqualTo( "2030-01-15T11:00:00+01:00" );

        publisher.onSessionStateChanged( change( SessionState.RUNNING, SessionState.DISCONNECTED,
                                                 Instant.parse( "2030-07-15T10:00:00.900Z" ), "WS error: reset" ) );
        assertThat( last().path( "since" ).asText() ).as( "summer" ).isEqualTo( "2030-07-15T12:00:00+02:00" );

        // A machine left on UTC: the same layout, the offset written Z.
        publisher.zone = () -> ZoneOffset.UTC;
        established( Instant.parse( "2030-07-16T10:00:00Z" ) );
        assertThat( last().path( "since" ).asText() ).isEqualTo( "2030-07-16T10:00:00Z" );
    }

    @Test
    @DisplayName( "without a zone given by a test, since is written in the time zone of the machine" )
    void sinceUsesTheZoneOfTheMachine() throws IOException
    {
        publisher.resetForTests();          // forgets the zone of the tests

        established( T0 );

        OffsetDateTime since = OffsetDateTime.parse( last().path( "since" ).asText() );
        assertThat( since.toInstant() ).isEqualTo( Instant.parse( "2030-01-01T10:00:00Z" ) );
        assertThat( since.getOffset() ).isEqualTo( ZoneId.systemDefault().getRules().getOffset( T0 ) );
    }

    @Test
    @DisplayName( "the steps of a handshake and the attempts that fail during an outage publish nothing" )
    void handshakeStepsAndFailedAttempts_publishNothing()
    {
        Instant t = T0;
        SessionState[] outage = {
                SessionState.DISCONNECTED, SessionState.CONNECTING, SessionState.FAILED,
                SessionState.CONNECTING, SessionState.AWAITING_KEY_EXCHANGE_REPLY, SessionState.AWAITING_TOKEN_REPLY,
                SessionState.FAILED, SessionState.CONNECTING, SessionState.FAILED, SessionState.CLOSED };
        for ( int i = 1; i < outage.length; i++ )
        {
            t = t.plusSeconds( 30 );
            publisher.onSessionStateChanged( change( outage[ i - 1 ], outage[ i ], t, "WS connect failed: No route to host" ) );
        }

        assertThat( told() ).as( "nothing changed for a consumer" ).isEmpty();
    }

    @Test
    @DisplayName( "session lost ⇒ connected=false, since = the instant of the loss, reason = what ended it" )
    void sessionLost_saysWhy() throws IOException
    {
        established( T0 );
        String why = "nothing received from the Miniserver for 10.2 s (close code 1006)";

        publisher.onSessionStateChanged( change( SessionState.RUNNING, SessionState.DISCONNECTED, T0.plusSeconds( 3_600 ), why ) );

        JsonNode body = last();
        assertThat( body.path( "connected" ).asBoolean() ).isFalse();
        assertThat( body.path( "since" ).asText() ).isEqualTo( "2030-01-01T20:00:00+09:00" );
        assertThat( body.path( "reason" ).asText() ).isEqualTo( why );
        assertThat( told() ).hasSize( 2 );
    }

    @Test
    @DisplayName( "session lost with nothing that says why ⇒ reason \"connection lost\"; closed on purpose ⇒ \"disconnected on request\"" )
    void reasonsWhenNothingSaysWhy() throws IOException
    {
        established( T0 );
        publisher.onSessionStateChanged( change( SessionState.RUNNING, SessionState.DISCONNECTED, T0.plusSeconds( 10 ), null ) );
        assertThat( last().path( "reason" ).asText() ).isEqualTo( MiniserverStatusPublisher.LOST );

        established( T0.plusSeconds( 20 ) );
        publisher.onSessionStateChanged( change( SessionState.RUNNING, SessionState.CLOSED, T0.plusSeconds( 30 ), null ) );
        assertThat( last().path( "connected" ).asBoolean() ).isFalse();
        assertThat( last().path( "reason" ).asText() ).isEqualTo( MiniserverStatusPublisher.ON_REQUEST );
    }

    @Test
    @DisplayName( "a change delivered late — after a newer one — is ignored: the retained message stays the newest truth" )
    void olderChangeDeliveredLate_isIgnored() throws IOException
    {
        // In truth: lost at T0+5, established again at T0+6. Delivered in the
        // other order.
        established( T0.plusSeconds( 6 ) );
        publisher.onSessionStateChanged( change( SessionState.RUNNING, SessionState.DISCONNECTED, T0.plusSeconds( 5 ), "WS error: reset" ) );

        assertThat( told() ).hasSize( 1 );
        assertThat( last().path( "connected" ).asBoolean() ).isTrue();
        assertThat( publisher.status().connected() ).isTrue();
    }

    @Test
    @DisplayName( "connected to the broker again ⇒ the same message once more: since does not move" )
    void brokerReconnected_saysItAgain() throws IOException
    {
        established( T0 );

        publisher.onMqttConnected( new MqttConnectedEvent() );
        publisher.onMqttConnected( new MqttConnectedEvent() );

        List< FakeMqttClient.Publish > all = told();
        assertThat( all ).hasSize( 3 );
        assertThat( all.get( 2 ).payload() ).isEqualTo( all.get( 0 ).payload() );
        assertThat( last().path( "since" ).asText() ).isEqualTo( "2030-01-01T19:00:00+09:00" );
    }

    @Test
    @DisplayName( "broker not connected when the session changes ⇒ nothing sent then, the truth of the moment at the next connection" )
    void changeWhileTheBrokerIsAway_isToldAtTheNextConnection() throws IOException
    {
        fake.disconnect();
        established( T0 );
        publisher.onSessionStateChanged( change( SessionState.RUNNING, SessionState.DISCONNECTED, T0.plusSeconds( 60 ), "WS error: reset" ) );
        assertThat( told() ).isEmpty();

        fake.connect();
        publisher.onMqttConnected( new MqttConnectedEvent() );

        assertThat( told() ).hasSize( 1 );
        assertThat( last().path( "connected" ).asBoolean() ).isFalse();
        assertThat( last().path( "since" ).asText() ).isEqualTo( "2030-01-01T19:01:00+09:00" );
        assertThat( last().path( "reason" ).asText() ).isEqualTo( "WS error: reset" );
    }

    @Test
    @DisplayName( "loxmq stops ⇒ connected=false \"loxmq is stopping\", waited for — and nothing is published after that last word" )
    void stop_saysNotConnected_andNothingAfter() throws IOException
    {
        established( T0 );

        publisher.onStop();

        JsonNode body = last();
        assertThat( body.path( "connected" ).asBoolean() ).isFalse();
        assertThat( body.path( "reason" ).asText() ).isEqualTo( MiniserverStatusPublisher.STOPPING );
        assertThat( fake.waitedPublishes() ).as( "the last word is waited for, so that the DISCONNECT does not overtake it" )
                                            .hasSize( 1 );
        assertThat( fake.waitedPublishes().get( 0 ).topic() ).isEqualTo( topic );
        assertThat( fake.waitedPublishes().get( 0 ).retain() ).isTrue();

        // What still arrives while the program stops changes nothing.
        int said = told().size();
        publisher.onSessionStateChanged( change( SessionState.RUNNING, SessionState.CLOSED, Instant.now().plusSeconds( 1 ), null ) );
        publisher.onMqttConnected( new MqttConnectedEvent() );
        publisher.onStop();
        assertThat( told() ).hasSize( said );
    }

    @Test
    @DisplayName( "loxmq stops while the broker is away ⇒ nothing to say, nothing fails" )
    void stopWithoutBroker()
    {
        fake.disconnect();

        publisher.onStop();

        assertThat( told() ).isEmpty();
        assertThat( publisher.status().connected() ).isFalse();
    }

    @Test
    @DisplayName( "the stop hook runs ahead of the others — the MQTT connection is closed by one of them" )
    void stopHook_runsBeforeTheOthers() throws NoSuchMethodException
    {
        // Hooks with a smaller number run first; the one that closes the
        // MQTT connection has the default. (Seen for real with
        // docs/claude/tools/release-check/stop-check.sh: the last message is
        // on the broker after a stop.)
        int priority = MiniserverStatusPublisher.class.getDeclaredMethod( "onStop" )
                                                      .getAnnotation( io.quarkus.runtime.Shutdown.class ).value();

        assertThat( priority ).isLessThan( jakarta.enterprise.inject.spi.ObserverMethod.DEFAULT_PRIORITY );
    }

    @Test
    @DisplayName( "the publisher listens to the changes of the session on the event bus" )
    @Timeout( value = 10, unit = TimeUnit.SECONDS )
    void listensToTheEventBus() throws Exception
    {
        Instant at = Instant.now().plusSeconds( 5 );
        bus.fireAsync( change( SessionState.AWAITING_STATUS_UPDATE_REPLY, SessionState.RUNNING, at, null ) )
           .toCompletableFuture().get( 5, TimeUnit.SECONDS );

        assertThat( told() ).hasSize( 1 );
        assertThat( last().path( "connected" ).asBoolean() ).isTrue();
    }
}
