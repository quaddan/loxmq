/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport.subscribe;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import com.quaddan.iot.loxmq.miniserver.command.MiniserverCommandEvent;
import com.quaddan.iot.loxmq.testresources.LogCapture;
import com.quaddan.iot.loxmq.transport.FakeMqttClient;
import com.quaddan.iot.loxmq.transport.HiveMqClient;
import com.quaddan.iot.loxmq.transport.MqttConnectedEvent;
import com.quaddan.iot.loxmq.transport.MqttDisconnectedEvent;
import com.quaddan.iot.loxmq.transport.MqttInboundChangedEvent;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * A connection to the broker that is open says nothing about its
 * subscriptions: a broker can refuse the one to a command topic — an access
 * rule that does not let this user subscribe — and keep the connection.
 * States then go out and no command comes in.
 *
 * <p>What is checked here: the answer of the broker is kept, a subscription
 * that was not obtained is asked for again for as long as the connection
 * lasts, and the readiness check, the REST status and the page event stream
 * say it.
 *
 * <p>How a real broker refuses was measured (HiveMQ client against a
 * Mosquitto that denies subscriptions): the request fails with the code
 * {@code NOT_AUTHORIZED}, the connection stays open, and a later request is
 * accepted once the rule is corrected. {@link FakeMqttClient} plays that.
 */
@QuarkusTest
@DisplayName( "Inbound subscriptions — a refusal of the broker is kept, said, and asked for again" )
class CommandSubscriptionsTest
{
    private static final String REFUSAL = "refused by the broker: NOT_AUTHORIZED";

    /** Short, so that several requests fit in a test. */
    private static final Duration RETRY = Duration.ofMillis( 100 );

    @Singleton
    public static class Recorder
    {
        public final List< MqttInboundChangedEvent > changes  = new CopyOnWriteArrayList<>();
        public final List< MiniserverCommandEvent >  commands = new CopyOnWriteArrayList<>();

        public void onChange( @Observes MqttInboundChangedEvent e ) { changes.add( e ); }

        public void onCommand( @Observes MiniserverCommandEvent e ) { commands.add( e ); }
    }

    @Inject
    LoxoneConfig                   config;
    @Inject
    CommandSubscriber              subscriber;
    @Inject
    Recorder                       recorder;
    @Inject
    Event< MqttConnectedEvent >    connected;
    @Inject
    Event< MqttDisconnectedEvent > disconnected;

    private FakeMqttClient broker;
    private String         commandTopic;
    private String         apiTopic;

    @BeforeEach
    void install()
    {
        broker = new FakeMqttClient();
        QuarkusMock.installMockForType( broker, HiveMqClient.class );
        broker.connect();
        commandTopic = config.transport().topics().subscribe().command().topic();
        apiTopic     = config.transport().topics().subscribe().api().topic();
        subscriber.retryEvery( RETRY );
        recorder.changes.clear();
        recorder.commands.clear();
    }

    @AfterEach
    void endTheConnection()
    {
        // Stops the timer of a test that left a subscription refused.
        disconnected.fire( new MqttDisconnectedEvent( Instant.now(), "USER", "end of the test" ) );
    }

    private static void await( String what, BooleanSupplier condition )
    {
        long deadline = System.nanoTime() + Duration.ofSeconds( 5 ).toNanos();
        while ( System.nanoTime() < deadline && !condition.getAsBoolean() )
        {
            try { Thread.sleep( 10 ); }
            catch ( InterruptedException e ) { Thread.currentThread().interrupt(); return; }
        }
        assertThat( condition.getAsBoolean() ).as( what ).isTrue();
    }

    private static String commandsCheck( String field )
    {
        return "checks.find { it.name == 'mqtt-commands' }." + field;
    }

    @Test
    @DisplayName( "the broker accepts both subscriptions ⇒ subscribed, nothing to report, the readiness check is UP" )
    void accepted_commandsCanArrive()
    {
        connected.fire( new MqttConnectedEvent() );

        assertThat( subscriber.subscribed() ).isTrue();
        assertThat( subscriber.problem() ).isEmpty();
        assertThat( recorder.changes ).as( "told once, when both were accepted" ).hasSize( 1 );
        assertThat( recorder.changes.get( 0 ).subscribed() ).isTrue();
        given().when().get( "/q/health/ready" )
               .then().body( commandsCheck( "status" ), equalTo( "UP" ) );
        given().when().get( "/api/v1/transport/status" )
               .then().statusCode( 200 )
               .body( "connected", equalTo( true ) )
               .body( "commandsSubscribed", equalTo( true ) )
               .body( "commandsProblem", nullValue() );
    }

    @Test
    @DisplayName( "before any connection to the broker ⇒ not subscribed, and no refusal to report" )
    void withoutAConnection_notSubscribed()
    {
        broker.disconnect();

        assertThat( subscriber.subscribed() ).isFalse();
        assertThat( subscriber.problem() ).isEmpty();
        given().when().get( "/q/health/ready" )
               .then().body( commandsCheck( "status" ), equalTo( "DOWN" ) )
               .body( commandsCheck( "data.reason" ), equalTo( "no connection to the broker" ) );
    }

    @Test
    @DisplayName( "the broker refuses the command topic and keeps the connection ⇒ not subscribed, the reason is kept and shown, the request is made again and again, the log says it once" )
    void refusal_isKept_said_andAskedAgain()
    {
        broker.refuseSubscriptionsTo( commandTopic, REFUSAL );

        List< String > log = LogCapture.linesOf( CommandSubscriber.class.getName(), () ->
        {
            connected.fire( new MqttConnectedEvent() );
            await( "the command topic is asked for again, several times", () -> broker.requestsFor( commandTopic ) >= 4 );
        } );

        assertThat( broker.isConnected() ).as( "the connection stays" ).isTrue();
        assertThat( subscriber.subscribed() ).isFalse();
        assertThat( subscriber.problem() ).hasValueSatisfying( problem ->
                assertThat( problem ).contains( commandTopic ).contains( "NOT_AUTHORIZED" ).doesNotContain( apiTopic ) );
        assertThat( broker.requestsFor( apiTopic ) ).as( "what was accepted is not asked for again" ).isEqualTo( 1 );
        assertThat( log.stream().filter( line -> line.contains( "No subscription to" ) ) )
                .as( "one warning for the refusal, not one per request" ).hasSize( 1 )
                .allSatisfy( line -> assertThat( line ).contains( commandTopic ).contains( "NOT_AUTHORIZED" ) );
        assertThat( recorder.changes ).as( "the pages are told once" ).hasSize( 1 );
        assertThat( recorder.changes.get( 0 ).subscribed() ).isFalse();
        assertThat( recorder.changes.get( 0 ).problem() ).contains( commandTopic );

        given().when().get( "/q/health/ready" )
               .then().statusCode( 503 )
               .body( commandsCheck( "status" ), equalTo( "DOWN" ) )
               .body( commandsCheck( "data.reason" ), containsString( "NOT_AUTHORIZED" ) )
               .body( commandsCheck( "data.reason" ), containsString( commandTopic ) );
        given().when().get( "/api/v1/transport/status" )
               .then().statusCode( 200 )
               .body( "connected", equalTo( true ) )
               .body( "commandsSubscribed", equalTo( false ) )
               .body( "commandsProblem", containsString( "NOT_AUTHORIZED" ) );
    }

    @Test
    @DisplayName( "the rule is corrected on the broker ⇒ the next request is accepted: subscribed again by itself, commands arrive, nothing more is asked" )
    void refusalLifted_subscribedAgainByItself() throws Exception
    {
        broker.refuseSubscriptionsTo( commandTopic, REFUSAL );
        connected.fire( new MqttConnectedEvent() );
        assertThat( subscriber.subscribed() ).isFalse();

        List< String > log = LogCapture.linesOf( CommandSubscriber.class.getName(), () ->
        {
            broker.acceptSubscriptionsTo( commandTopic );
            await( "subscribed without a new connection", subscriber::subscribed );
        } );

        assertThat( subscriber.problem() ).isEmpty();
        assertThat( log ).anySatisfy( line -> assertThat( line ).contains( "now accepts" ).contains( commandTopic ) );
        assertThat( recorder.changes ).as( "the refusal, then its end" ).hasSize( 2 );
        assertThat( recorder.changes.get( 1 ).subscribed() ).isTrue();
        assertThat( recorder.changes.get( 1 ).problem() ).isEmpty();
        given().when().get( "/q/health/ready" )
               .then().body( commandsCheck( "status" ), equalTo( "UP" ) );

        broker.deliverInbound( commandTopic, commandTopic,
                               "{\"uuid\":\"1072755d-024f-4540-ffff112233445566/AI1\",\"command\":\"on\"}".getBytes( StandardCharsets.UTF_8 ) );
        assertThat( recorder.commands ).as( "a command published now reaches the program" ).hasSize( 1 );

        long asked = broker.requestsFor( commandTopic );
        Thread.sleep( RETRY.toMillis() * 5 );
        assertThat( broker.requestsFor( commandTopic ) ).as( "nothing is asked for once it is obtained" ).isEqualTo( asked );
    }

    @Test
    @DisplayName( "the connection to the broker ends while a subscription is refused ⇒ nothing more is asked, and nothing is reported as refused" )
    void endOfTheConnection_stopsAsking() throws Exception
    {
        broker.refuseSubscriptionsTo( commandTopic, REFUSAL );
        connected.fire( new MqttConnectedEvent() );
        assertThat( subscriber.problem() ).isPresent();

        broker.disconnect();
        disconnected.fire( new MqttDisconnectedEvent( Instant.now(), "SERVER", "broker gone" ) );
        long asked = broker.requestsFor( commandTopic );
        Thread.sleep( RETRY.toMillis() * 5 );

        assertThat( broker.requestsFor( commandTopic ) ).isEqualTo( asked );
        assertThat( subscriber.subscribed() ).isFalse();
        assertThat( subscriber.problem() ).as( "a refusal belongs to its connection" ).isEmpty();
    }

    @Test
    @DisplayName( "both topics refused ⇒ both are named, and each is asked for again at the same pace" )
    void bothRefused_bothAskedAgain()
    {
        broker.refuseSubscriptionsTo( commandTopic, REFUSAL );
        broker.refuseSubscriptionsTo( apiTopic, REFUSAL );

        connected.fire( new MqttConnectedEvent() );
        await( "asked again", () -> broker.requestsFor( commandTopic ) >= 3 && broker.requestsFor( apiTopic ) >= 3 );

        assertThat( subscriber.problem() ).hasValueSatisfying( problem ->
                assertThat( problem ).contains( commandTopic ).contains( apiTopic ) );
        assertThat( Math.abs( broker.requestsFor( commandTopic ) - broker.requestsFor( apiTopic ) ) )
                .as( "one timer for the two: never one topic asked for far more often than the other" ).isLessThanOrEqualTo( 1 );
    }

    // ----------------------------------------------------------------------
    //  The broker goes away and comes back at the very moment a request goes
    //  out. A request meant for the earlier connection must not go out after
    //  the requests of the new one: its UNSUBSCRIBE would drop what the new
    //  connection just obtained, and its answer — ignored, it belongs to a
    //  connection that is over — would leave loxmq saying the opposite of
    //  what the broker holds.
    // ----------------------------------------------------------------------

    /** The thread that plays the broker going away and coming back. */
    private static final String RECONNECTION = "test-broker-reconnects";

    /** The thread of the timer that asks again. */
    private static final String RETRY_THREAD = "loxmq-mqtt-resubscribe";

    /**
     * At the next request made on a thread that {@code on} accepts, the broker
     * goes away and comes back — on another thread, which is given half a
     * second: the events of the new connection run meanwhile, unless they are
     * kept waiting. {@code before} runs first on that thread, {@code after}
     * on the thread of the request once the half second is over.
     */
    private AtomicReference< Thread > reconnectAtTheNextRequestOn( Predicate< Thread > on, Runnable before, Runnable after )
    {
        AtomicReference< Thread > reconnection = new AtomicReference<>();
        broker.beforeNextRequestOn( on, () ->
        {
            Thread thread = new Thread( () ->
            {
                before.run();
                broker.disconnect();
                disconnected.fire( new MqttDisconnectedEvent( Instant.now(), "SERVER", "broker restarted" ) );
                broker.connect();
                connected.fire( new MqttConnectedEvent() );
            }, RECONNECTION );
            reconnection.set( thread );
            thread.start();
            try { thread.join( 500 ); }
            catch ( InterruptedException e ) { Thread.currentThread().interrupt(); }
            after.run();
        } );
        return reconnection;
    }

    private FakeMqttClient.Sent lastRequestFor( String topic )
    {
        List< FakeMqttClient.Sent > all = broker.requests().stream().filter( r -> r.topicFilter().equals( topic ) ).toList();
        return all.get( all.size() - 1 );
    }

    /** What loxmq says of the subscriptions is what the broker holds. */
    private void assertLoxmqSaysWhatTheBrokerHolds()
    {
        assertThat( subscriber.subscribed() ).as( "subscribed, according to loxmq" )
                                             .isEqualTo( broker.holds( commandTopic ) && broker.holds( apiTopic ) );
        assertThat( subscriber.problem().isPresent() ).as( "a refusal reported, according to loxmq" )
                                                      .isEqualTo( !broker.holds( commandTopic ) || !broker.holds( apiTopic ) );
    }

    @Test
    @DisplayName( "the broker comes back just as a retry goes out ⇒ the retry of the earlier connection is not sent after the requests of the new one, and loxmq says what the broker holds" )
    void retryOfAnEarlierConnection_doesNotFollowTheRequestsOfTheNewOne() throws Exception
    {
        broker.refuseSubscriptionsTo( commandTopic, REFUSAL );
        AtomicReference< Thread > reconnection = reconnectAtTheNextRequestOn(
                thread -> thread.getName().equals( RETRY_THREAD ),
                // The rule is corrected while the broker restarts: the new connection obtains it.
                () -> broker.acceptSubscriptionsTo( commandTopic ),
                // Then it is refused again — a request that goes out from now on is refused, and
                // the new connection asks again only in an hour: nothing else comes in between.
                () ->
                {
                    broker.refuseSubscriptionsTo( commandTopic, REFUSAL );
                    subscriber.retryEvery( Duration.ofHours( 1 ) );
                } );

        connected.fire( new MqttConnectedEvent() );                  // refused: a retry is planned
        await( "a retry ran into the restart of the broker", () -> reconnection.get() != null );
        reconnection.get().join( 5_000 );
        await( "the retry has gone out", () -> broker.requests().stream().anyMatch(
                r -> r.kind().equals( "SUBSCRIBE" ) && r.topicFilter().equals( commandTopic ) && r.thread().equals( RETRY_THREAD ) ) );

        assertThat( reconnection.get().isAlive() ).isFalse();
        assertThat( lastRequestFor( commandTopic ).thread() )
                .as( "the last request for %s is one of the new connection", commandTopic ).isEqualTo( RECONNECTION );
        assertLoxmqSaysWhatTheBrokerHolds();
    }

    @Test
    @DisplayName( "the broker comes back while the requests of a connection go out ⇒ none of them follows the requests of the new connection, and loxmq says what the broker holds" )
    void requestsOfAnEarlierConnection_doNotFollowThoseOfTheNewOne() throws Exception
    {
        Thread testThread = Thread.currentThread();
        AtomicReference< Thread > reconnection = reconnectAtTheNextRequestOn(
                thread -> thread == testThread,
                () -> { },
                // From now on the broker refuses the api topic, and the new connection asks again
                // only in an hour: nothing else comes in between.
                () ->
                {
                    broker.refuseSubscriptionsTo( apiTopic, REFUSAL );
                    subscriber.retryEvery( Duration.ofHours( 1 ) );
                } );

        connected.fire( new MqttConnectedEvent() );                  // the broker restarts while its requests go out
        reconnection.get().join( 5_000 );

        assertThat( reconnection.get().isAlive() ).isFalse();
        for ( String topic : List.of( commandTopic, apiTopic ) )
        {
            assertThat( lastRequestFor( topic ).thread() )
                    .as( "the last request for %s is one of the new connection", topic ).isEqualTo( RECONNECTION );
        }
        assertLoxmqSaysWhatTheBrokerHolds();
    }

    /** The lock of the subscriber — taken by this thread, the subscriber re-enters it here. */
    private static Object lockOf( CommandSubscriber subscriber ) throws ReflectiveOperationException
    {
        java.lang.reflect.Field field = CommandSubscriber.class.getDeclaredField( "inbound" );
        field.setAccessible( true );
        return field.get( io.quarkus.arc.ClientProxy.unwrap( subscriber ) );
    }

    private static boolean retryThreadIs( Thread.State state )
    {
        return Thread.getAllStackTraces().keySet().stream()
                     .anyMatch( thread -> thread.getName().equals( RETRY_THREAD ) && thread.getState() == state );
    }

    /** The SUBSCRIBE requests made so far by the timer that asks again. */
    private long retrySubscribes()
    {
        return broker.requests().stream()
                     .filter( r -> r.kind().equals( "SUBSCRIBE" ) && r.thread().equals( RETRY_THREAD ) )
                     .count();
    }

    @Test
    @DisplayName( "a retry of an earlier connection, already started when the broker came back, runs late ⇒ it leaves the timer of the new connection alone: the refused topics are asked again once per interval, not twice" )
    void lateRetryOfAnEarlierConnection_leavesTheTimerOfTheNewOneAlone() throws Exception
    {
        Object inbound = lockOf( subscriber );
        broker.refuseSubscriptionsTo( commandTopic, REFUSAL );
        broker.refuseSubscriptionsTo( apiTopic, REFUSAL );
        synchronized ( inbound )
        {
            // The retry of the first connection starts on time and waits for this lock:
            // started, it can no longer be cancelled.
            connected.fire( new MqttConnectedEvent() );
            await( "the retry of the first connection has started and waits", () -> retryThreadIs( Thread.State.BLOCKED ) );

            // Meanwhile the broker goes away and comes back; the answers of the new
            // connection arrive one by one, and the first refusal plans its retry.
            broker.disconnect();
            disconnected.fire( new MqttDisconnectedEvent( Instant.now(), "SERVER", "broker restarted" ) );
            subscriber.retryEvery( Duration.ofSeconds( 1 ) );
            broker.holdAnswers = true;
            broker.connect();
            connected.fire( new MqttConnectedEvent() );
            broker.failOneHeldSubscription( REFUSAL );
        }
        // The retry of the first connection gets the lock now, and runs.
        await( "the late retry has run", () -> !retryThreadIs( Thread.State.BLOCKED ) && !retryThreadIs( Thread.State.RUNNABLE ) );
        // The second refusal: a retry is planned already, none more may be.
        broker.failOneHeldSubscription( REFUSAL );
        long before = retrySubscribes();

        await( "the retry of the new connection has gone out (due after 1 s)", () -> retrySubscribes() - before >= 2 );
        Thread.sleep( 1_200 );                                       // a second timer, planned a moment later, would have gone off too

        assertThat( retrySubscribes() - before )
                .as( "the two refused topics asked again once each, by one retry — not twice, by two" ).isEqualTo( 2 );
    }

    @Test
    @DisplayName( "an answer that arrives for an earlier connection says nothing of the one in place" )
    void answerOfAnEarlierConnection_isIgnored()
    {
        broker.holdAnswers = true;
        connected.fire( new MqttConnectedEvent() );                 // the broker takes its time…
        disconnected.fire( new MqttDisconnectedEvent( Instant.now(), "SERVER", "broker gone" ) );
        broker.holdAnswers = false;
        connected.fire( new MqttConnectedEvent() );                 // …a new connection is accepted at once
        assertThat( subscriber.subscribed() ).isTrue();

        broker.failHeldSubscriptions( REFUSAL );                    // the answers of the first one, at last

        assertThat( subscriber.subscribed() ).isTrue();
        assertThat( subscriber.problem() ).isEmpty();
    }

    @Test
    @DisplayName( "a request that fails because the connection went away is not a refusal: nothing is reported, the next connection asks again" )
    void requestLostWithTheConnection_isNotARefusal()
    {
        broker.holdAnswers = true;
        connected.fire( new MqttConnectedEvent() );
        broker.disconnect();                                        // the connection is gone, its end not announced yet

        List< String > log = LogCapture.linesOf( CommandSubscriber.class.getName(),
                                                 () -> broker.failHeldSubscriptions( "connection lost" ) );

        assertThat( subscriber.problem() ).isEmpty();
        assertThat( log ).noneMatch( line -> line.contains( "No subscription to" ) );
        assertThat( recorder.changes ).isEmpty();
    }
}
