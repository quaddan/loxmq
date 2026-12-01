/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.transport;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * In-memory {@link MqttClient} for tests — captures every publish + every
 * subscribe, lets tests assert what would have hit the wire.
 *
 * <p>Same pattern as {@code FakeMiniserverWebSocket} for the WebSocket
 * side. Installed via
 * {@code QuarkusMock.installMockForType(fake, HiveMqClient.class)} in
 * each test that wants to short-circuit the real broker.
 *
 * <h3>Why extends, not just implements</h3>
 * {@link io.quarkus.test.junit.QuarkusMock#installMockForType} requires
 * the mock to be assignable from the bean's <i>concrete</i> type, so the
 * fake extends {@link HiveMqClient} (not just implements
 * {@link MqttClient}). The parent's {@code @PostConstruct} would build a
 * real HiveMQ client + try to allocate Netty resources — we work around
 * this by overriding every interface method without ever calling
 * {@code super}. The parent's {@code @Inject} fields stay null, which is
 * fine: they're never dereferenced.
 *
 * <h3>Thread-safety</h3>
 * The publishers / subscribers in production fire from the WS reader
 * thread + the Quarkus async dispatcher; the test then asserts from the
 * JUnit main thread. Concurrent collections + an {@link AtomicBoolean}
 * keep that race-safe.
 */
public class FakeMqttClient extends HiveMqClient
{
    public record Publish(String topic, int qos, boolean retain, byte[] payload)
    {
    }

    public record Subscription(String topicFilter, int qos, MqttMessageHandler handler)
    {
    }

    /** A request — {@code SUBSCRIBE} or {@code UNSUBSCRIBE} — as the "broker"
     *  received it, with the name of the thread that made it. */
    public record Sent(String kind, String topicFilter, String thread)
    {
    }

    private record NextRequestHook(Predicate< Thread > on, Runnable run)
    {
    }

    private final AtomicBoolean                     connected       = new AtomicBoolean( false );
    private final List< Publish >                   publishes       = new CopyOnWriteArrayList<>();
    private final List< Publish >                   waited          = new CopyOnWriteArrayList<>();
    private final List< Subscription >              subscriptions   = new CopyOnWriteArrayList<>();
    /** Unsubscribe audit trail. Each entry is a topic filter passed to
     *  {@link #unsubscribe}. Used by tests to verify the
     *  CommandSubscriber correctly drops the previous callback before
     *  re-subscribing on a reconnect. */
    private final List< String >                    unsubscribes    = new CopyOnWriteArrayList<>();
    /** Captured per-topic handlers — useful when a test wants to inject a
     *  fake inbound MQTT message and verify the subscriber's behaviour. */
    private final Map< String, MqttMessageHandler > handlersByTopic = new ConcurrentHashMap<>();
    /** When set, a request for a subscription gets no answer until
     *  {@link #failHeldSubscriptions} — a broker that takes its time. */
    public volatile boolean                         holdAnswers;
    private final List< CompletableFuture< Void > > held            = new CopyOnWriteArrayList<>();
    /** Every request, in the order the "broker" received them. */
    private final List< Sent >                      requests        = new CopyOnWriteArrayList<>();
    private final AtomicReference< NextRequestHook > nextRequestHook = new AtomicReference<>();
    /** The topic filters whose subscription the "broker" refuses, and why. */
    private final Map< String, String >             refusals        = new ConcurrentHashMap<>();

    @Override
    public void connect()
    {
        connected.set( true );
    }

    @Override
    public void disconnect()
    {
        connected.set( false );
    }

    @Override
    public boolean isConnected()
    {
        return connected.get();
    }

    @Override
    public void publish( String topic, int qos, boolean retain, byte[] payload )
    {
        publishes.add( new Publish( topic, qos, retain, payload ) );
    }

    /** Recorded like any publish; {@link #waitedPublishes()} says which ones were waited for. */
    @Override
    public boolean publishAndWait( String topic, int qos, boolean retain, byte[] payload, java.time.Duration wait )
    {
        if ( !connected.get() )
        {
            return false;
        }
        Publish p = new Publish( topic, qos, retain, payload );
        publishes.add( p );
        waited.add( p );
        return true;
    }

    /** The publishes made with {@code publishAndWait}, in order. */
    public List< Publish > waitedPublishes()
    {
        return List.copyOf( waited );
    }

    /** Every request is recorded, accepted or not. A topic filter named with
     *  {@link #refuseSubscriptionsTo} is refused as a broker refuses: the
     *  answer fails, nothing is delivered, the connection stays. */
    @Override
    public CompletionStage< Void > subscribe( String topicFilter, int qos, MqttMessageHandler handler )
    {
        received( "SUBSCRIBE", topicFilter );
        subscriptions.add( new Subscription( topicFilter, qos, handler ) );
        if ( holdAnswers )
        {
            CompletableFuture< Void > answer = new CompletableFuture<>();
            held.add( answer );
            return answer;
        }
        String refusal = refusals.get( topicFilter );
        if ( refusal != null )
        {
            return CompletableFuture.failedFuture( new TransportException( refusal ) );
        }
        handlersByTopic.put( topicFilter, handler );
        return CompletableFuture.completedFuture( null );
    }

    /** From now on the broker refuses the subscription to {@code topicFilter}, with this reason. */
    public void refuseSubscriptionsTo( String topicFilter, String reason )
    {
        refusals.put( topicFilter, reason );
    }

    /** The broker accepts the subscription to {@code topicFilter} again. */
    public void acceptSubscriptionsTo( String topicFilter )
    {
        refusals.remove( topicFilter );
    }

    /** The broker answers the OLDEST request it was keeping ({@link #holdAnswers}), and that one
     *  only: it fails, with this reason. */
    public void failOneHeldSubscription( String reason )
    {
        held.remove( 0 ).completeExceptionally( new TransportException( reason ) );
    }

    /** The broker answers the requests it was keeping ({@link #holdAnswers}): they fail, with this reason. */
    public void failHeldSubscriptions( String reason )
    {
        for ( CompletableFuture< Void > answer : held )
        {
            answer.completeExceptionally( new TransportException( reason ) );
        }
        held.clear();
    }

    /**
     * Runs {@code run} at the entry of the next request — subscribe or
     * unsubscribe — made on a thread that {@code on} accepts, before the
     * request is received; once. Lets a test make something happen at the
     * very moment a request goes out.
     */
    public void beforeNextRequestOn( Predicate< Thread > on, Runnable run )
    {
        nextRequestHook.set( new NextRequestHook( on, run ) );
    }

    private void received( String kind, String topicFilter )
    {
        NextRequestHook hook = nextRequestHook.get();
        if ( hook != null && hook.on().test( Thread.currentThread() ) && nextRequestHook.compareAndSet( hook, null ) )
        {
            hook.run().run();
        }
        requests.add( new Sent( kind, topicFilter, Thread.currentThread().getName() ) );
    }

    /** Every request, in the order the "broker" received them. */
    public List< Sent > requests()
    {
        return List.copyOf( requests );
    }

    /** {@code true} when the "broker" holds a subscription to {@code topicFilter}:
     *  what is published there is delivered. */
    public boolean holds( String topicFilter )
    {
        return handlersByTopic.containsKey( topicFilter );
    }

    /** How many times the subscription to {@code topicFilter} was asked for. */
    public long requestsFor( String topicFilter )
    {
        return subscriptions.stream().filter( s -> s.topicFilter().equals( topicFilter ) ).count();
    }

    /** Drop the per-topic handler. Tests can assert that the subscriber
     *  correctly unsubscribes before re-subscribing on a reconnect,
     *  ensuring no callback accumulation. The {@link #subscriptions}
     *  history is preserved (it's an audit trail) but
     *  {@link #handlersByTopic} is updated so {@link #deliverInbound}
     *  routes to the most-recent handler. The {@link #unsubscribes}
     *  audit trail records every call so tests can assert the order of
     *  operations. */
    @Override
    public void unsubscribe( String topicFilter )
    {
        received( "UNSUBSCRIBE", topicFilter );
        unsubscribes.add( topicFilter );
        handlersByTopic.remove( topicFilter );
    }

    /** Audit of unsubscribe calls in order. */
    public List< String > unsubscribes()
    {
        return List.copyOf( unsubscribes );
    }

    // -------- test API --------------------------------------------------

    public List< Publish > publishes()
    {
        return List.copyOf( publishes );
    }

    public List< Subscription > subscriptions()
    {
        return List.copyOf( subscriptions );
    }

    /** Find the most recent publish on {@code topic}; null if none. */
    public Publish lastOn( String topic )
    {
        Publish found = null;
        for ( Publish p : publishes )
        {
            if ( p.topic().equals( topic ) )
            {
                found = p;
            }
        }
        return found;
    }

    /** Simulate an inbound broker LIVE message on a previously-subscribed
     *  filter (retained=false). Useful for command-subscriber tests. */
    public void deliverInbound( String topicFilter, String topic, byte[] payload )
    {
        deliverInbound( topicFilter, topic, payload, false );
    }

    /** Simulate an inbound broker message with the retained flag of your
     *  choice. Exercises the retained-drop path in {@code CommandSubscriber}. */
    public void deliverInbound( String topicFilter, String topic, byte[] payload, boolean retained )
    {
        MqttMessageHandler handler = handlersByTopic.get( topicFilter );
        if ( handler != null )
        {
            handler.accept( topic, payload, retained );
        }
    }

    public void clear()
    {
        publishes.clear();
        subscriptions.clear();
        handlersByTopic.clear();
    }
}
