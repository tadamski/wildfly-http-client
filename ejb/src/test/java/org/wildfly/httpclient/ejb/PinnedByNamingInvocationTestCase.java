/*
 * JBoss, Home of Professional Open Source.
 * Copyright 2026 Red Hat, Inc., and individual contributors
 * as indicated by the @author tags.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.wildfly.httpclient.ejb;

import static io.undertow.util.Headers.SET_COOKIE;
import static org.wildfly.httpclient.common.HeadersHelper.putResponseHeader;

import java.net.URI;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.handlers.PathHandler;
import io.undertow.util.HttpString;

import jakarta.transaction.HeuristicMixedException;
import jakarta.transaction.HeuristicRollbackException;
import jakarta.transaction.RollbackException;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;

import org.jboss.ejb.client.EJBClient;
import org.jboss.ejb.client.StatelessEJBLocator;
import org.jboss.ejb.client.URIAffinity;
import org.jboss.ejb.server.Association;
import org.jboss.ejb.server.CancelHandle;
import org.jboss.ejb.server.ClusterTopologyListener;
import org.jboss.ejb.server.InvocationRequest;
import org.jboss.ejb.server.ListenerHandle;
import org.jboss.ejb.server.ModuleAvailabilityListener;
import org.jboss.ejb.server.SessionOpenRequest;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestName;
import org.junit.runner.RunWith;
import org.wildfly.common.annotation.NotNull;
import org.wildfly.httpclient.common.HttpStickinessHelper;
import org.wildfly.httpclient.common.HttpTargetContext;
import org.wildfly.httpclient.common.WildflyHttpContext;
import org.wildfly.httpclient.naming.TransactionPins;
import org.wildfly.transaction.client.ContextTransactionManager;
import org.wildfly.transaction.client.LocalTransactionContext;
import org.wildfly.transaction.client.SimpleXid;
import org.wildfly.transaction.client.XAImporter;
import org.wildfly.transaction.client.spi.LocalTransactionProvider;

/**
 * Inside a transaction, the request of an EJB invocation names the node that the transaction is pinned to
 * ({@code StrictStickinessHost}). The pin is learned from the response of an earlier invocation of the transaction (the EJB pin),
 * or, if there is none yet, from the node that answered a {@code ?stateful} lookup of the naming client (the naming pin, kept in
 * {@link HttpTargetContext#getTransactionPin}). A naming pin has no {@code JSESSIONID} cookie behind it, as the cookie only comes
 * with the response of an EJB invocation, so the request carries {@code StrictStickinessHost} alone.
 * <p>
 * The calls go through the client's own pipeline: a proxy, a {@link org.wildfly.transaction.client.LocalTransaction} that is
 * associated with the thread, {@code HttpEJBReceiver} and its {@code InvocationStickinessHandler}. The server is mounted on its own
 * path for each test (the client keeps the cookies of a URI, so tests must not share one). A handler in front of the server records
 * the {@code StrictStickinessHost} header and the {@code JSESSIONID} cookie of every request, and removes the header before the
 * server looks at it, so that a request that names another node than the server's is not refused: the request is what these
 * tests look at, not the refusal.
 * <p>
 * The server only sets {@code StrictStickinessHost} and the cookie on a response if it imported the transaction, which the test
 * server does not do. A test that needs an EJB pin makes the handler in front of the server add both to the response of the
 * invocation, as a server that imported the transaction does.
 */
@RunWith(EJBTestServer.class)
public class PinnedByNamingInvocationTestCase {

    /** The node that answers an invocation. */
    private static final String NODE = "node-a";
    /** Another node, which the naming client pinned the transaction to. */
    private static final String NAMING_NODE = "node-b";
    private static final String MOUNT = "/pinned-by-naming-invocation";
    private static final HttpString STRICT_STICKINESS_HOST = new HttpString("StrictStickinessHost");
    private static final AtomicInteger TRANSACTION_IDS = new AtomicInteger();

    @Rule
    public final TestName testName = new TestName();

    private final List<SeenRequest> seen = new CopyOnWriteArrayList<>();
    private volatile boolean answerWithNode;
    private URI uri;
    private LocalTransactionContext previousTransactionContext;

    @Before
    public void before() throws Exception {
        EJBTestServer.registerServicesHandler("common/v1/affinity", exchange -> putResponseHeader(exchange, SET_COOKIE, "JSESSIONID=" + EJBTestServer.INITIAL_SESSION_AFFINITY));
        EJBTestServer.registerServicesHandler("common/v1/backend", exchange -> putResponseHeader(exchange, new HttpString("Backend"), EJBTestServer.getDefaultServerURL() + "?node=localhost"));

        final String mountPath = MOUNT + "/" + testName.getMethodName();
        final PathHandler mount = new PathHandler();
        mount.addPrefixPath("/ejb", new RecordingHandler(new HttpRemoteEjbService(new EchoAssociation(), null, null, name -> true).createHttpHandler()));
        EJBTestServer.registerPathHandler(mountPath, mount);
        uri = new URI(EJBTestServer.getDefaultRootServerURL() + mountPath);

        previousTransactionContext = LocalTransactionContext.getContextManager().getThreadDefault();
        LocalTransactionContext.getContextManager().setThreadDefault(new LocalTransactionContext(new TestTransactionProvider()));
    }

    @After
    public void after() throws Exception {
        try {
            if (ContextTransactionManager.getInstance().getTransaction() != null) {
                ContextTransactionManager.getInstance().rollback();
            }
        } finally {
            LocalTransactionContext.getContextManager().setThreadDefault(previousTransactionContext);
        }
    }

    /**
     * The naming client pinned the transaction to a node and no EJB response has come yet: the request names that node, and as
     * there is no cookie for it, nothing else.
     */
    @Test
    public void testNamingPinSendsStrictStickinessHost() throws Exception {
        final Transaction transaction = beginTransaction();
        final String key = TransactionPins.keyOf(transaction);
        Assert.assertNotNull("The key of a local transaction is derived without outflowing it", key);
        final HttpTargetContext targetContext = WildflyHttpContext.getCurrent().getTargetContext(uri);
        Assert.assertNull("The naming client pins the transaction first", targetContext.setTransactionPin(key, uri, NODE));
        answerWithNode = false;

        Assert.assertEquals("ok", invoke());

        Assert.assertEquals("One request", 1, seen.size());
        Assert.assertEquals("The request must name the node of the naming pin", NODE, seen.get(0).strictStickinessHost);
        Assert.assertNull("There is no cookie for the node yet, so none can be sent: " + seen.get(0), seen.get(0).cookie);
    }

    /**
     * Both a naming pin and an EJB pin exist, for different nodes: the node of the EJB response is named, the naming pin is not
     * looked at (it is not replaced either: the first writer of a pin wins).
     */
    @Test
    public void testEjbPinTakesPrecedenceOverNamingPin() throws Exception {
        final Transaction transaction = beginTransaction();
        final String key = TransactionPins.keyOf(transaction);
        Assert.assertNotNull("The key of a local transaction is derived without outflowing it", key);
        final HttpTargetContext targetContext = WildflyHttpContext.getCurrent().getTargetContext(uri);
        Assert.assertNull("The naming client pins the transaction first", targetContext.setTransactionPin(key, uri, NAMING_NODE));
        answerWithNode = true;

        // the first call has no EJB pin yet, so it is sent to the node of the naming pin; NODE answers it
        Assert.assertEquals("ok", invoke());
        Assert.assertEquals("One request", 1, seen.size());
        Assert.assertEquals("The first request must name the node of the naming pin", NAMING_NODE, seen.get(0).strictStickinessHost);
        Assert.assertNull("The first request has no cookie: " + seen.get(0), seen.get(0).cookie);
        Assert.assertEquals("The naming pin is not replaced by the answer", NAMING_NODE, targetContext.getTransactionPin(key, uri));

        // the response established the EJB pin: NODE
        Assert.assertEquals("ok", invoke());
        Assert.assertEquals("Two requests", 2, seen.size());
        Assert.assertEquals("The second request must name the node of the EJB pin, not the naming pin", NODE, seen.get(1).strictStickinessHost);
        Assert.assertNotNull("The second request carries the cookie of the node that answered", seen.get(1).cookie);
        Assert.assertEquals("The cookie of the second request is the one of the node that answered", NODE, HttpStickinessHelper.extractRouteFromEncodedSessionID(seen.get(1).cookie));
        Assert.assertEquals("The naming pin is still not replaced", NAMING_NODE, targetContext.getTransactionPin(key, uri));
    }

    /** Neither the EJB client nor the naming client pinned the transaction: the load balancer is free to choose, no header is sent. */
    @Test
    public void testNoPinSendsNoHeader() throws Exception {
        final Transaction transaction = beginTransaction();
        final String key = TransactionPins.keyOf(transaction);
        Assert.assertNotNull("The key of a local transaction is derived without outflowing it", key);
        final HttpTargetContext targetContext = WildflyHttpContext.getCurrent().getTargetContext(uri);
        Assert.assertNull("Nothing is pinned yet", targetContext.getTransactionPin(key, uri));
        answerWithNode = true;

        Assert.assertEquals("ok", invoke());

        Assert.assertEquals("One request", 1, seen.size());
        Assert.assertNull("The request must not name a node: " + seen.get(0), seen.get(0).strictStickinessHost);
        Assert.assertNull("The request must not carry a cookie: " + seen.get(0), seen.get(0).cookie);
        // the invocation was in the transaction: its answer is shared as the pin of the transaction (so the request above was not
        // empty just because the call was outside of a transaction)
        Assert.assertEquals("The node that answered is the pin of the transaction", NODE, targetContext.getTransactionPin(key, uri));
    }

    private Transaction beginTransaction() throws Exception {
        ContextTransactionManager.getInstance().begin();
        return ContextTransactionManager.getInstance().getTransaction();
    }

    private String invoke() throws Exception {
        final StatelessEJBLocator<EchoRemote> locator = new StatelessEJBLocator<>(EchoRemote.class, SimpleInvocationTestCase.APP, SimpleInvocationTestCase.MODULE, SimpleInvocationTestCase.BEAN, "");
        final EchoRemote proxy = EJBClient.createProxy(locator);
        EJBClient.setStrongAffinity(proxy, URIAffinity.forUri(uri));
        return proxy.echo("hello");
    }

    private static final class SeenRequest {
        private final String strictStickinessHost;
        private final String cookie;

        private SeenRequest(final String strictStickinessHost, final String cookie) {
            this.strictStickinessHost = strictStickinessHost;
            this.cookie = cookie;
        }

        @Override
        public String toString() {
            return "StrictStickinessHost=" + strictStickinessHost + ", JSESSIONID=" + cookie;
        }
    }

    /** Records what the client sent, and answers the way a server that imported the transaction does if the test asks for it. */
    private final class RecordingHandler implements HttpHandler {
        private final HttpHandler next;

        private RecordingHandler(final HttpHandler next) {
            this.next = next;
        }

        @Override
        public void handleRequest(final HttpServerExchange exchange) throws Exception {
            seen.add(new SeenRequest(exchange.getRequestHeaders().getFirst(STRICT_STICKINESS_HOST),
                    HttpStickinessHelper.hasEncodedSessionID(exchange) ? HttpStickinessHelper.getEncodedSessionID(exchange) : null));
            exchange.getRequestHeaders().remove(STRICT_STICKINESS_HOST);
            if (answerWithNode) {
                HttpStickinessHelper.addEncodedSessionID(exchange, "server-session-id", NODE);
                HttpStickinessHelper.addStrictStickinessHost(exchange, NODE);
                HttpStickinessHelper.addStrictStickinessResult(exchange, "success");
            }
            next.handleRequest(exchange);
        }
    }

    private static final class EchoAssociation implements Association {
        @Override
        public <T> CancelHandle receiveInvocationRequest(@NotNull final InvocationRequest invocationRequest) {
            try {
                invocationRequest.getRequestContent(getClass().getClassLoader()).writeInvocationResult("ok");
            } catch (Exception e) {
                invocationRequest.writeException(e);
            }
            return null;
        }

        @Override
        public CancelHandle receiveSessionOpenRequest(@NotNull final SessionOpenRequest sessionOpenRequest) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ListenerHandle registerClusterTopologyListener(@NotNull final ClusterTopologyListener clusterTopologyListener) {
            return null;
        }

        @Override
        public ListenerHandle registerModuleAvailabilityListener(@NotNull final ModuleAvailabilityListener moduleAvailabilityListener) {
            return null;
        }
    }

    /**
     * The smallest provider that makes {@link ContextTransactionManager#begin()} return a
     * {@link org.wildfly.transaction.client.LocalTransaction}. It keeps the resources of a transaction and runs the
     * synchronizations when the transaction is rolled back, as a transaction manager does; there is no transaction manager on the
     * class path of this module.
     */
    private static final class TestTransactionProvider implements LocalTransactionProvider {

        // the transaction that the thread has: ContextTransactionManager checks it against what it believes to be associated
        private final ThreadLocal<Transaction> current = new ThreadLocal<>();

        private final TransactionManager transactionManager = new TransactionManager() {
            @Override
            public void begin() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void commit() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void rollback() {
                final Transaction transaction = current.get();
                current.remove();
                ((TestTransaction) transaction).complete(Status.STATUS_ROLLEDBACK);
            }

            @Override
            public void setRollbackOnly() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int getStatus() {
                final Transaction transaction = current.get();
                return transaction == null ? Status.STATUS_NO_TRANSACTION : ((TestTransaction) transaction).status;
            }

            @Override
            public Transaction getTransaction() {
                return current.get();
            }

            @Override
            public void setTransactionTimeout(final int seconds) {
            }

            @Override
            public Transaction suspend() {
                final Transaction transaction = current.get();
                current.remove();
                return transaction;
            }

            @Override
            public void resume(final Transaction transaction) {
                current.set(transaction);
            }
        };

        @Override
        public TransactionManager getTransactionManager() {
            return transactionManager;
        }

        @Override
        public XAImporter getXAImporter() {
            return LocalTransactionProvider.EMPTY.getXAImporter();
        }

        @Override
        public Transaction createNewTransaction(final int timeout) {
            return new TestTransaction(timeout);
        }

        @Override
        public boolean isImported(@NotNull final Transaction transaction) {
            return false;
        }

        @Override
        public void registerInterposedSynchronization(@NotNull final Transaction transaction, @NotNull final Synchronization sync) {
            ((TestTransaction) transaction).synchronizations.add(sync);
        }

        @Override
        public Object getResource(@NotNull final Transaction transaction, @NotNull final Object key) {
            return ((TestTransaction) transaction).resources.get(key);
        }

        @Override
        public void putResource(@NotNull final Transaction transaction, @NotNull final Object key, final Object value) {
            ((TestTransaction) transaction).resources.put(key, value);
        }

        @Override
        public Object putResourceIfAbsent(@NotNull final Transaction transaction, @NotNull final Object key, final Object value) {
            return ((TestTransaction) transaction).resources.putIfAbsent(key, value);
        }

        @Override
        public boolean getRollbackOnly(@NotNull final Transaction transaction) {
            return false;
        }

        @Override
        public Object getKey(@NotNull final Transaction transaction) {
            return ((TestTransaction) transaction).xid;
        }

        @Override
        public void commitLocal(@NotNull final Transaction transaction) throws RollbackException, HeuristicMixedException, HeuristicRollbackException, SecurityException, IllegalStateException, SystemException {
            ((TestTransaction) transaction).complete(Status.STATUS_COMMITTED);
        }

        @Override
        public void rollbackLocal(@NotNull final Transaction transaction) throws IllegalStateException, SystemException {
            ((TestTransaction) transaction).complete(Status.STATUS_ROLLEDBACK);
        }

        @Override
        public void dropLocal(@NotNull final Transaction transaction) {
        }

        @Override
        public void dropRemote(@NotNull final Transaction transaction) {
        }

        @Override
        public int getTimeout(@NotNull final Transaction transaction) {
            return ((TestTransaction) transaction).timeout;
        }

        @Override
        public Xid getXid(@NotNull final Transaction transaction) {
            return ((TestTransaction) transaction).xid;
        }

        @Override
        public String getNodeName() {
            return "client-node";
        }
    }

    private static final class TestTransaction implements Transaction {
        private final Xid xid = new SimpleXid(1, new byte[]{(byte) TRANSACTION_IDS.incrementAndGet()}, new byte[]{1});
        private final int timeout;
        private final ConcurrentMap<Object, Object> resources = new ConcurrentHashMap<>();
        private final List<Synchronization> synchronizations = new CopyOnWriteArrayList<>();
        private volatile int status = Status.STATUS_ACTIVE;

        private TestTransaction(final int timeout) {
            this.timeout = timeout;
        }

        private void complete(final int finalStatus) {
            status = finalStatus;
            for (Synchronization synchronization : synchronizations) {
                synchronization.afterCompletion(finalStatus);
            }
        }

        @Override
        public void commit() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void rollback() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setRollbackOnly() {
            status = Status.STATUS_MARKED_ROLLBACK;
        }

        @Override
        public int getStatus() {
            return status;
        }

        /** As a transaction manager does: the resource is started on a branch of the transaction, which is what gives it its Xid. */
        @Override
        public boolean enlistResource(final XAResource xaRes) throws SystemException {
            try {
                xaRes.start(new SimpleXid(xid.getFormatId(), xid.getGlobalTransactionId(), new byte[]{2}), XAResource.TMNOFLAGS);
            } catch (XAException e) {
                final SystemException systemException = new SystemException(e.getMessage());
                systemException.initCause(e);
                throw systemException;
            }
            return true;
        }

        @Override
        public boolean delistResource(final XAResource xaRes, final int flag) {
            return true;
        }

        @Override
        public void registerSynchronization(final Synchronization sync) {
            synchronizations.add(sync);
        }
    }
}
