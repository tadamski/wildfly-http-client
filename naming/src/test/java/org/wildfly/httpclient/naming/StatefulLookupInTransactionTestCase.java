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

package org.wildfly.httpclient.naming;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Hashtable;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import javax.naming.CompositeName;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.transaction.xa.XAResource;

import io.undertow.client.ClientExchange;
import io.undertow.client.ClientRequest;
import io.undertow.client.ClientResponse;
import io.undertow.server.HttpHandler;
import io.undertow.server.handlers.CookieImpl;
import io.undertow.util.HttpString;
import jakarta.transaction.Synchronization;
import jakarta.transaction.Transaction;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.httpclient.common.HTTPTestServer;
import org.wildfly.httpclient.common.HttpStickinessHelper;
import org.wildfly.httpclient.common.HttpTargetContext;
import org.wildfly.httpclient.common.WildflyHttpContext;

/**
 * A lookup of a stateful name creates a session on the node that answers it. Inside a transaction that node must be the node
 * that holds the transaction branch:
 * <ul>
 *   <li>the transaction is already pinned to a node: the lookup names it ({@code StrictStickinessHost}), a node that is not that
 *       node refuses before it looks anything up, and the client sends the lookup again;</li>
 *   <li>the transaction is not pinned yet: the lookup goes to any node, the answer names the node, and that node becomes the pin.</li>
 * </ul>
 * The server runs in this JVM, on the real naming handler; the node it claims to be is the {@code jboss.node.name} property, which
 * the handler reads on every request. No transaction manager is involved: the transaction that the client sees is a stand-in,
 * installed through the package-private seam of {@link TransactionPins}.
 */
@RunWith(HTTPTestServer.class)
public class StatefulLookupInTransactionTestCase {

    private static final String NODE = "node-a";
    private static final String OTHER_NODE = "node-b";
    private static final String SESSION_BEAN = "session";
    private static final String STATEFUL = SESSION_BEAN + "?stateful=true";
    private static final HttpString STRICT_STICKINESS_HOST = new HttpString("StrictStickinessHost");
    private static final HttpString STRICT_STICKINESS_RESULT = new HttpString("StrictStickinessResult");
    private static final AtomicInteger TX_COUNTER = new AtomicInteger();
    // the defaults of the TransactionPins seam, captured before any test replaces them
    private static final Supplier<Transaction> DEFAULT_CURRENT_TRANSACTION = TransactionPins.currentTransaction;
    private static final Function<Transaction, String> DEFAULT_KEY_FUNCTION = TransactionPins.keyFunction;

    private final AtomicInteger statefulLookups = new AtomicInteger();
    /** The StrictStickinessHost header of every request that reached the naming service, in order; {@code null} if absent. */
    private final List<String> requestHosts = Collections.synchronizedList(new ArrayList<>());
    private volatile IntFunction<String> nodeForRequest = i -> NODE;

    private String txKey;
    private FakeTransaction transaction;
    private HttpTargetContext targetContext;
    private URI uri;

    @Before
    public void before() {
        uri = URI.create(HTTPTestServer.getDefaultServerURL());
        targetContext = WildflyHttpContext.getCurrent().getTargetContext(uri);
        // the target context is cached per URI for the whole JVM, so each test gets a transaction of its own
        txKey = "test-tx-" + TX_COUNTER.incrementAndGet();
        transaction = new FakeTransaction();
        TransactionPins.currentTransaction = () -> transaction;
        TransactionPins.keyFunction = tx -> txKey;

        final Context context = new LocalContext(false) {
            @Override
            public Object lookup(final String name) throws NamingException {
                // Undertow ends the name at the '?', so the "?stateful=true" of the client's name is not part of what arrives here
                if (SESSION_BEAN.equals(name)) {
                    statefulLookups.incrementAndGet();
                    return "session@" + System.getProperty("jboss.node.name");
                }
                return super.lookup(name);
            }
        };
        final HttpHandler naming = new HttpRemoteNamingService(context, name -> true).createHandler();
        HTTPTestServer.registerServicesHandler("common/v1/affinity", exchange -> exchange.setResponseCookie(new CookieImpl("JSESSIONID", "foo")));
        HTTPTestServer.registerServicesHandler("naming", exchange -> {
            requestHosts.add(exchange.getRequestHeaders().getFirst(STRICT_STICKINESS_HOST));
            System.setProperty("jboss.node.name", nodeForRequest.apply(requestHosts.size() - 1));
            naming.handleRequest(exchange);
        });
    }

    @After
    public void after() {
        System.clearProperty("jboss.node.name");
        TransactionPins.currentTransaction = DEFAULT_CURRENT_TRANSACTION;
        TransactionPins.keyFunction = DEFAULT_KEY_FUNCTION;
        targetContext.clearTransactionPin(txKey);
    }

    // --- the transaction is pinned: the lookup names the pin

    @Test
    public void testLookupInPinnedTransactionCarriesThePin() throws Exception {
        targetContext.setTransactionPin(txKey, uri, NODE);

        final Object session = createContext().lookup(STATEFUL);

        Assert.assertEquals("session@" + NODE, session);
        Assert.assertEquals("the lookup must name the node that the transaction is pinned to", Collections.singletonList(NODE), requestHosts);
        Assert.assertEquals(1, statefulLookups.get());
    }

    @Test
    public void testNodeThatIsNotThePinRefusesBeforeTheLookup() throws Exception {
        final Outcome outcome = rawLookup(STATEFUL, OTHER_NODE);

        Assert.assertEquals("A refusal is an HTTP 200 answer", 200, outcome.status);
        Assert.assertEquals("The answer must say that strict stickiness failed", "failed", outcome.stickinessResult);
        Assert.assertEquals("The answer must name the node that the request was meant for", OTHER_NODE, outcome.stickinessHost);
        Assert.assertNotNull("The answer must have the content type that the naming client expects", outcome.contentType);
        Assert.assertEquals("Context.lookup must not be called for a refused request", 0, statefulLookups.get());
    }

    @Test
    public void testNodeThatIsThePinServesTheLookup() throws Exception {
        final Outcome outcome = rawLookup(STATEFUL, NODE);

        Assert.assertEquals(200, outcome.status);
        Assert.assertNull("A served lookup is not a refusal", outcome.stickinessResult);
        Assert.assertEquals("The answer names the node that holds the session", NODE, outcome.stickinessHost);
        Assert.assertEquals(1, statefulLookups.get());
    }

    @Test
    public void testRefusedLookupIsSentAgainUntilThePinnedNodeAnswers() throws Exception {
        targetContext.setTransactionPin(txKey, uri, NODE);
        // the first two requests reach a node that is not the pin (a load balancer that does not honour the header)
        nodeForRequest = i -> i < 2 ? OTHER_NODE : NODE;

        final Object session = createContext().lookup(STATEFUL);

        Assert.assertEquals("the session must be created on the pinned node", "session@" + NODE, session);
        Assert.assertEquals("two refusals and one served request, all naming the pin", List.of(NODE, NODE, NODE), requestHosts);
        Assert.assertEquals("a refused request must not create a session", 1, statefulLookups.get());
    }

    @Test
    public void testLookupIsGivenUpWhenNoNodeIsThePin() throws Exception {
        targetContext.setTransactionPin(txKey, uri, NODE);
        nodeForRequest = i -> OTHER_NODE;

        try {
            createContext().lookup(STATEFUL);
            Assert.fail("a lookup that no node accepts must fail");
        } catch (NamingException expected) {
            Assert.assertTrue("it must be sent again before it is given up", requestHosts.size() > 1);
        }
        Assert.assertEquals("a refused request must not create a session", 0, statefulLookups.get());
    }

    // --- the transaction is not pinned yet: the answering node becomes the pin

    @Test
    public void testAnsweringNodeBecomesThePin() throws Exception {
        final InitialContext ic = createContext();

        Assert.assertNull(targetContext.getTransactionPin(txKey, uri));
        Assert.assertEquals("session@" + NODE, ic.lookup(STATEFUL));

        Assert.assertEquals("no pin, nothing to name in the first lookup", Collections.singletonList(null), requestHosts);
        Assert.assertEquals("the answering node is the pin of the transaction", NODE, targetContext.getTransactionPin(txKey, uri));

        Assert.assertEquals("session@" + NODE, ic.lookup(STATEFUL));
        Assert.assertEquals("the next lookup names the pin", NODE, requestHosts.get(1));
    }

    @Test
    public void testPinDoesNotOutliveTheTransaction() throws Exception {
        createContext().lookup(STATEFUL);
        Assert.assertEquals(NODE, targetContext.getTransactionPin(txKey, uri));
        Assert.assertEquals("one completion hook is registered, for the pin", 1, transaction.synchronizations.size());

        transaction.complete();

        Assert.assertNull(targetContext.getTransactionPin(txKey, uri));
    }

    // --- not a stateful lookup inside a transaction: nothing changes

    @Test
    public void testStatefulLookupOutsideATransactionIsNotPinned() throws Exception {
        TransactionPins.currentTransaction = () -> null;
        targetContext.setTransactionPin(txKey, uri, OTHER_NODE);

        Assert.assertEquals("session@" + NODE, createContext().lookup(STATEFUL));

        Assert.assertEquals(Collections.singletonList(null), requestHosts);
        Assert.assertEquals("an existing pin is not touched", OTHER_NODE, targetContext.getTransactionPin(txKey, uri));
    }

    @Test
    public void testLookupOfAnotherNameInsideATransactionIsNotPinned() throws Exception {
        targetContext.setTransactionPin(txKey, uri, OTHER_NODE);

        Assert.assertEquals("test value", createContext().lookup("test"));

        Assert.assertEquals("a lookup that creates no session names no node", Collections.singletonList(null), requestHosts);
        Assert.assertEquals(OTHER_NODE, targetContext.getTransactionPin(txKey, uri));
    }

    @Test
    public void testServerDoesNotAnswerWithANodeToALookupOfAnotherName() throws Exception {
        final Outcome outcome = rawLookup("test", OTHER_NODE);

        Assert.assertEquals(200, outcome.status);
        Assert.assertNull("only a stateful name is answered with a node", outcome.stickinessHost);
        Assert.assertNull(outcome.stickinessResult);
    }

    // ---

    private InitialContext createContext() throws NamingException {
        final Hashtable<String, String> env = new Hashtable<>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "org.wildfly.naming.client.WildFlyInitialContextFactory");
        env.put(Context.PROVIDER_URL, HTTPTestServer.getDefaultServerURL());
        return new InitialContext(env);
    }

    /** Sends one lookup through the client's own request pipeline, naming {@code strictHost}, and returns what the server answered. */
    private Outcome rawLookup(final String name, final String strictHost) throws Exception {
        final ClientRequest request = new RequestBuilder(targetContext, RequestType.LOOKUP).setName(new CompositeName(name)).createRequest();
        final CompletableFuture<Outcome> result = new CompletableFuture<>();
        targetContext.sendRequest(request, null, null, null,
                new HttpTargetContext.HttpStickinessHandler() {
                    @Override
                    public void prepareRequest(final ClientRequest request) {
                        HttpStickinessHelper.addStrictStickinessHost(request, strictHost);
                    }

                    @Override
                    public void processResponse(final ClientExchange exchange) {
                        final ClientResponse response = exchange.getResponse();
                        result.complete(new Outcome(response.getResponseCode(),
                                response.getResponseHeaders().getFirst(STRICT_STICKINESS_RESULT),
                                response.getResponseHeaders().getFirst(STRICT_STICKINESS_HOST),
                                response.getResponseHeaders().getFirst(io.undertow.util.Headers.CONTENT_TYPE)));
                    }
                },
                null, result::completeExceptionally, Constants.VALUE, null, true);
        return result.get(10, TimeUnit.SECONDS);
    }

    private static final class Outcome {
        private final int status;
        private final String stickinessResult;
        private final String stickinessHost;
        private final String contentType;

        private Outcome(final int status, final String stickinessResult, final String stickinessHost, final String contentType) {
            this.status = status;
            this.stickinessResult = stickinessResult;
            this.stickinessHost = stickinessHost;
            this.contentType = contentType;
        }
    }

    /** A transaction that only remembers its synchronizations. */
    private static final class FakeTransaction implements Transaction {
        private final List<Synchronization> synchronizations = new ArrayList<>();

        void complete() {
            synchronizations.forEach(s -> s.afterCompletion(jakarta.transaction.Status.STATUS_COMMITTED));
        }

        @Override
        public void registerSynchronization(final Synchronization sync) {
            synchronizations.add(sync);
        }

        @Override
        public void commit() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean delistResource(final XAResource xaRes, final int flag) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean enlistResource(final XAResource xaRes) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int getStatus() {
            return jakarta.transaction.Status.STATUS_ACTIVE;
        }

        @Override
        public void rollback() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setRollbackOnly() {
            throw new UnsupportedOperationException();
        }
    }
}
