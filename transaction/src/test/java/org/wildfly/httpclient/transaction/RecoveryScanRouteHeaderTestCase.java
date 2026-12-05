/*
 * JBoss, Home of Professional Open Source.
 * Copyright 2026 Red Hat, Inc., and individual contributors
 * as indicated by the @author tags.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.wildfly.httpclient.transaction;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;

import io.undertow.server.HttpHandler;
import io.undertow.server.handlers.CookieImpl;
import io.undertow.util.HttpString;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.httpclient.common.HTTPTestServer;
import org.wildfly.httpclient.common.HttpTargetContext;
import org.wildfly.httpclient.common.WildflyHttpContext;
import org.wildfly.transaction.client.LocalTransactionContext;
import org.wildfly.transaction.client.SimpleXid;
import org.wildfly.transaction.client.XAImporter;
import org.wildfly.transaction.client.spi.LocalTransactionProvider;

/**
 * A recovery scan that names the node it is meant for sends {@code StrictStickinessHost}, and is sent again when a
 * load balancer ignored that header and the node that received it refused the scan.
 * <p>
 * The server is the real {@link HttpRemoteTransactionService}; only the transaction provider behind it is a stub that
 * answers the scan. Every request that reaches the service is recorded, so the tests see what was sent, not what the
 * client meant to send.
 */
@RunWith(HTTPTestServer.class)
public class RecoveryScanRouteHeaderTestCase {

    private static final String NODE_NAME_PROPERTY = "jboss.node.name";
    private static final HttpString STRICT_STICKINESS_HOST = new HttpString("StrictStickinessHost");
    private static final String RECOVERY_PARENT = "coordinator-0";
    private static final Xid RECOVERED_XID = new SimpleXid(0x4a42, new byte[] {1, 2, 3}, new byte[] {4});

    /** The {@code StrictStickinessHost} of every request that reached the service, in order; {@code null} if absent. */
    private final List<String> requestedNodes = new CopyOnWriteArrayList<>();
    private String savedNodeName;

    @Before
    public void setup() {
        savedNodeName = System.getProperty(NODE_NAME_PROPERTY);
        final HttpHandler service = new HttpRemoteTransactionService(new LocalTransactionContext(recoveryOnlyProvider()), transaction -> null).createHandler();
        HTTPTestServer.registerServicesHandler("common/v1/affinity", exchange -> exchange.setResponseCookie(new CookieImpl("JSESSIONID", "foo")));
        HTTPTestServer.registerServicesHandler("txn", exchange -> {
            requestedNodes.add(exchange.getRequestHeaders().getFirst(STRICT_STICKINESS_HOST));
            service.handleRequest(exchange);
        });
    }

    @After
    public void restoreNodeName() {
        if (savedNodeName == null) {
            System.clearProperty(NODE_NAME_PROPERTY);
        } else {
            System.setProperty(NODE_NAME_PROPERTY, savedNodeName);
        }
    }

    @Test
    public void testRecoverSendsStrictStickinessHostWhenHintKnown() throws Exception {
        System.setProperty(NODE_NAME_PROPERTY, "node-a");

        final Xid[] recovered = peer().recover(XAResource.TMSTARTRSCAN, RECOVERY_PARENT, "node-a");

        assertRecovered(recovered);
        assertEquals(1, requestedNodes.size());
        assertEquals("node-a", requestedNodes.get(0));
    }

    @Test
    public void testRecoverSendsNoHeaderWhenHintUnknown() throws Exception {
        System.setProperty(NODE_NAME_PROPERTY, "node-b");

        assertRecovered(peer().recover(XAResource.TMSTARTRSCAN, RECOVERY_PARENT, null));
        assertRecovered(peer().recover(XAResource.TMSTARTRSCAN, RECOVERY_PARENT));

        assertEquals(2, requestedNodes.size());
        assertNull(requestedNodes.get(0));
        assertNull(requestedNodes.get(1));
    }

    /** The node that receives a scan addressed to another node refuses it; the client sends it again until the owner answers. */
    @Test
    public void testRecoverRetriesOnMisdirectedRequest() throws Exception {
        System.setProperty(NODE_NAME_PROPERTY, "node-b");

        final Thread owner = new Thread(() -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
                return;
            }
            System.setProperty(NODE_NAME_PROPERTY, "node-a");
        });
        owner.start();
        final Xid[] recovered;
        try {
            recovered = peer().recover(XAResource.TMSTARTRSCAN, RECOVERY_PARENT, "node-a");
        } finally {
            owner.join();
        }

        assertRecovered(recovered);
        assertTrue("The scan must have been refused at least once, got " + requestedNodes.size() + " request(s)", requestedNodes.size() > 1);
        for (final String node : requestedNodes) {
            assertEquals("Every attempt must name the node again", "node-a", node);
        }
    }

    /** A scan that no node ever accepts fails with the refusal, after the last attempt, and not with "nothing in doubt". */
    @Test
    public void testRecoverGivesUpAfterTheLastAttempt() throws Exception {
        System.setProperty(NODE_NAME_PROPERTY, "node-b");

        try {
            peer().recover(XAResource.TMSTARTRSCAN, RECOVERY_PARENT, "node-a");
            fail("A scan addressed to another node must not succeed");
        } catch (XAException e) {
            assertEquals(XAException.XAER_RMFAIL, e.errorCode);
            assertTrue(e.getMessage(), e.getMessage().startsWith(Constants.MISDIRECTED_REQUEST));
        }
        assertEquals(HttpSubordinateTransactionHandle.MISDIRECTED_MAX_ATTEMPTS, requestedNodes.size());
    }

    /** Only a refusal is worth sending the scan again for. */
    @Test
    public void testOtherFailureIsNotRetried() throws Exception {
        System.setProperty(NODE_NAME_PROPERTY, "node-a");

        try {
            peer().recover(XAResource.TMSTARTRSCAN, "unknown-parent", "node-a");
            fail("A scan that fails on the server must fail");
        } catch (XAException e) {
            assertEquals(XAException.XAER_RMFAIL, e.errorCode);
        }
        assertEquals(1, requestedNodes.size());
    }

    private static void assertRecovered(final Xid[] recovered) {
        assertEquals(1, recovered.length);
        assertEquals(RECOVERED_XID.getFormatId(), recovered[0].getFormatId());
        assertArrayEquals(RECOVERED_XID.getGlobalTransactionId(), recovered[0].getGlobalTransactionId());
    }

    private static HttpRemoteTransactionPeer peer() throws Exception {
        final HttpTargetContext targetContext =
                WildflyHttpContext.getCurrent().getTargetContext(new URI(HTTPTestServer.getDefaultServerURL()));
        return new HttpRemoteTransactionPeer(targetContext, null, null);
    }

    /** A provider that can do one thing: answer a recovery scan for {@link #RECOVERY_PARENT}. */
    private static LocalTransactionProvider recoveryOnlyProvider() {
        final ClassLoader loader = RecoveryScanRouteHeaderTestCase.class.getClassLoader();
        final XAImporter importer = (XAImporter) Proxy.newProxyInstance(loader, new Class<?>[] {XAImporter.class}, (proxy, method, args) -> {
            if (method.getName().equals("recover")) {
                if (RECOVERY_PARENT.equals(args[1])) {
                    return new Xid[] {RECOVERED_XID};
                }
                throw new IllegalStateException("Unknown parent " + args[1]);
            }
            throw new UnsupportedOperationException(method.getName());
        });
        return (LocalTransactionProvider) Proxy.newProxyInstance(loader, new Class<?>[] {LocalTransactionProvider.class}, (proxy, method, args) -> {
            if (method.getName().equals("getXAImporter")) {
                return importer;
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }
}
