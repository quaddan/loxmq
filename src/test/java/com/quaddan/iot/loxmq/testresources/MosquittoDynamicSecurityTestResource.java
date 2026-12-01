/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.testresources;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A Mosquitto broker whose access rules let the test user CONNECT and
 * PUBLISH, but not SUBSCRIBE — and whose rule can be corrected while the
 * test runs, without ending the connections (the dynamic-security plugin of
 * Mosquitto, driven with {@code mosquitto_ctrl} inside the container).
 *
 * <p>That is how a broker refuses a subscription: the request is answered
 * with the code {@code NOT_AUTHORIZED} and the connection stays open
 * (measured, HiveMQ client against Mosquitto with this plugin). A classic
 * Mosquitto {@code acl_file} behaves otherwise: it grants the subscription
 * and never delivers what the user may not read (measured on 2.0.18 and
 * 2.1.4) — nothing a client can see.
 *
 * <p>The access configuration below was written by the broker itself, once,
 * in a throwaway container of the same image:
 * <pre>
 *   mosquitto_ctrl dynsec init /tmp/dynamic-security.json admin admin_pwd
 *   (broker started with the plugin on that file, then:)
 *   mosquitto_ctrl -u admin -P admin_pwd dynsec createClient loxmq_test -p loxmq_test_pwd
 *   mosquitto_ctrl -u admin -P admin_pwd dynsec createRole loxmq
 *   mosquitto_ctrl -u admin -P admin_pwd dynsec addRoleACL loxmq publishClientSend '#' allow
 *   mosquitto_ctrl -u admin -P admin_pwd dynsec addClientRole loxmq_test loxmq
 * </pre>
 * The default access of the plugin leaves subscribing denied. Test-only
 * credentials, never used anywhere else.
 */
public final class MosquittoDynamicSecurityTestResource implements QuarkusTestResourceLifecycleManager
{
    private static final String IMAGE         = "eclipse-mosquitto:2.0.18";
    private static final int    MQTT_TCP_PORT = 1883;

    public static final String AUTH_USER = "loxmq_test";
    public static final String AUTH_PASS = "loxmq_test_pwd";

    private static final String ADMIN_USER = "admin";
    private static final String ADMIN_PASS = "admin_pwd";

    /** How long the program waits before it asks again for a refused subscription, here. */
    public static final String RETRY_INTERVAL = "PT1S";

    private static final String MOSQUITTO_CONF = """
                                                 listener 1883
                                                 allow_anonymous false
                                                 plugin /usr/lib/mosquitto_dynamic_security.so
                                                 plugin_opt_config_file /mosquitto/config/dynamic-security.json
                                                 log_type all
                                                 log_dest stdout
                                                 """;

    private static final String DYNAMIC_SECURITY = """
            {
              "defaultACLAccess": { "publishClientSend": false, "publishClientReceive": true, "subscribe": false, "unsubscribe": true },
              "clients": [
                {
                  "username": "admin", "textname": "Dynsec admin user", "roles": [ { "rolename": "admin" } ],
                  "password": "olZ+lp/2KruaK2Vf7us7Z9P85iAOvDpwPUSEYxqOj9EkVpyUSDpQ0Z5XC3zCy15YpWeSE3OZVRrOsieZm+TL4A==",
                  "salt": "J5Py9joBEQB03mEd", "iterations": 101
                },
                {
                  "username": "loxmq_test", "roles": [ { "rolename": "loxmq" } ],
                  "password": "yFWhGcMO6D9nnE8NHQQFa+m6XVWQ7Vf8NEPqmf/wMupZPKM3ABygVj9CVjpqQF2zmYBNmV6qmJlTKvXVClQrvg==",
                  "salt": "sApTgoRTtSQP6D6O", "iterations": 101
                }
              ],
              "groups": [],
              "roles": [
                {
                  "rolename": "admin",
                  "acls": [
                    { "acltype": "publishClientSend",    "topic": "$CONTROL/dynamic-security/#", "priority": 0, "allow": true },
                    { "acltype": "publishClientReceive", "topic": "$CONTROL/dynamic-security/#", "priority": 0, "allow": true },
                    { "acltype": "publishClientReceive", "topic": "$SYS/#",                      "priority": 0, "allow": true },
                    { "acltype": "publishClientReceive", "topic": "#",                           "priority": 0, "allow": true },
                    { "acltype": "subscribePattern",     "topic": "$CONTROL/dynamic-security/#", "priority": 0, "allow": true },
                    { "acltype": "subscribePattern",     "topic": "$SYS/#",                      "priority": 0, "allow": true },
                    { "acltype": "subscribePattern",     "topic": "#",                           "priority": 0, "allow": true },
                    { "acltype": "unsubscribePattern",   "topic": "#",                           "priority": 0, "allow": true }
                  ]
                },
                {
                  "rolename": "loxmq",
                  "acls": [
                    { "acltype": "publishClientSend", "topic": "#", "priority": 0, "allow": true }
                  ]
                }
              ]
            }
            """;

    private static volatile GenericContainer< ? > mosquitto;
    private static volatile String                brokerHost;
    private static volatile int                   brokerPort;

    public static String brokerHost() { return brokerHost; }

    public static int brokerPort() { return brokerPort; }

    @Override
    public Map< String, String > start()
    {
        MosquittoTestResource.detectRootlessDockerSocket();
        GenericContainer< ? > container =
                new GenericContainer<>( DockerImageName.parse( IMAGE ) )
                        .withExposedPorts( MQTT_TCP_PORT )
                        .withCopyToContainer( Transferable.of( MOSQUITTO_CONF.getBytes( StandardCharsets.UTF_8 ) ),
                                              "/mosquitto/config/mosquitto.conf" )
                        // 0600: the plugin rewrites this file when a rule changes.
                        .withCopyToContainer( Transferable.of( DYNAMIC_SECURITY.getBytes( StandardCharsets.UTF_8 ), 0600 ),
                                              "/mosquitto/config/dynamic-security.json" )
                        .withLogConsumer( new Slf4jLogConsumer( LoggerFactory.getLogger( "Mosquitto" ) ) )
                        .waitingFor( Wait.forListeningPort() );
        container.start();
        mosquitto  = container;
        brokerHost = container.getHost();
        brokerPort = container.getMappedPort( MQTT_TCP_PORT );
        return Map.of(
                "loxone.transport.connection.protocol", "tcp",
                "loxone.transport.connection.secure", "false",
                "loxone.transport.connection.host", brokerHost,
                "loxone.transport.connection.port", String.valueOf( brokerPort ),
                "loxone.transport.security.credentials.enable", "true",
                "loxone.transport.security.credentials.user", base64( AUTH_USER ),
                "loxone.transport.security.credentials.password", base64( AUTH_PASS ),
                "loxone.transport.topics.subscribe.retry-interval", RETRY_INTERVAL
                     );
    }

    @Override
    public void stop()
    {
        if ( mosquitto != null )
        {
            mosquitto.stop();
            mosquitto = null;
        }
        brokerHost = null;
        brokerPort = 0;
    }

    /**
     * The rule is corrected on the broker: every user may subscribe from now
     * on. The connections in place are kept — a refused subscription only
     * comes about if the client asks again.
     */
    public static void allowSubscriptions() throws Exception
    {
        Container.ExecResult result = mosquitto.execInContainer(
                "mosquitto_ctrl", "-u", ADMIN_USER, "-P", ADMIN_PASS,
                "dynsec", "setDefaultACLAccess", "subscribe", "allow" );
        if ( result.getExitCode() != 0 )
        {
            throw new IllegalStateException( "mosquitto_ctrl failed (" + result.getExitCode() + "): "
                                             + result.getStdout() + result.getStderr() );
        }
    }

    /** How many times a client with this identifier connected to the broker. */
    public static long connectionsOf( String clientId )
    {
        return count( Pattern.compile( "New client connected from \\S+ as " + Pattern.quote( clientId ) + " " ) );
    }

    /** How many SUBSCRIBE requests the broker received from this client. */
    public static long subscribeRequestsOf( String clientId )
    {
        return count( Pattern.compile( "Received SUBSCRIBE from " + Pattern.quote( clientId ) + "$" ) );
    }

    private static long count( Pattern line )
    {
        return mosquitto.getLogs().lines().filter( l -> line.matcher( l.strip() ).find() ).count();
    }

    private static String base64( String s )
    {
        return Base64.getEncoder().encodeToString( s.getBytes( StandardCharsets.UTF_8 ) );
    }
}
