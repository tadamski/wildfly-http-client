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
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.undertow.client.ClientExchange;
import io.undertow.client.ClientRequest;
import io.undertow.client.ClientResponse;
import io.undertow.server.handlers.PathHandler;
import io.undertow.util.HttpString;

import org.jboss.ejb.client.StatelessEJBLocator;
import org.jboss.ejb.server.Association;
import org.jboss.ejb.server.CancelHandle;
import org.jboss.ejb.server.ClusterTopologyListener;
import org.jboss.ejb.server.InvocationRequest;
import org.jboss.ejb.server.ListenerHandle;
import org.jboss.ejb.server.ModuleAvailabilityListener;
import org.jboss.ejb.server.SessionOpenRequest;
import org.jboss.ejb.client.SessionID;
import org.jboss.marshalling.Marshaller;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.common.annotation.NotNull;
import org.wildfly.httpclient.common.ContentType;
import org.wildfly.httpclient.common.HttpStickinessHelper;
import org.wildfly.httpclient.common.HttpTargetContext;
import org.wildfly.httpclient.common.WildflyHttpContext;
import org.wildfly.transaction.client.SimpleXid;

/**
 * A session open that is sent inside a transaction names the node that holds the transaction branch
 * ({@code StrictStickinessHost}). A node that is not that node must refuse the request before it imports the
 * transaction or creates the session; otherwise the transaction would be split across two nodes without any error.
 * <p>
 * The request is sent through the client's own request pipeline ({@link RequestBuilder}, the session-open body
 * encoder, {@link HttpTargetContext#sendRequest}). The stickiness handler adds the same two request items as
 * {@code HttpEJBReceiver.SessionCreationStickinessHandler} does inside a transaction: the {@code JSESSIONID} cookie
 * and {@code StrictStickinessHost}. The server is mounted on its own path with an association that counts the
 * session-open requests that reach it, so the test can tell a refusal before dispatch from a refusal after it.
 */
@RunWith(EJBTestServer.class)
public class SessionOpenStickinessCheckTestCase {

    private static final String NODE = "node-a";
    private static final String OTHER_NODE = "node-b";
    private static final String MOUNT = "/session-open-stickiness-check";
    private static final HttpString STRICT_STICKINESS_HOST = new HttpString("StrictStickinessHost");
    private static final HttpString STRICT_STICKINESS_RESULT = new HttpString("StrictStickinessResult");

    private final AtomicInteger sessionOpenRequests = new AtomicInteger();

    @Before
    public void before() {
        System.setProperty("jboss.node.name", NODE);
        EJBTestServer.registerServicesHandler("common/v1/affinity", exchange -> putResponseHeader(exchange, SET_COOKIE, "JSESSIONID=" + EJBTestServer.INITIAL_SESSION_AFFINITY));
        EJBTestServer.registerServicesHandler("common/v1/backend", exchange -> putResponseHeader(exchange, new HttpString("Backend"), EJBTestServer.getDefaultServerURL() + "?node=localhost"));

        final PathHandler mount = new PathHandler();
        mount.addPrefixPath("/ejb", new HttpRemoteEjbService(new CountingAssociation(), null, null, name -> true).createHttpHandler());
        EJBTestServer.registerPathHandler(MOUNT, mount);
    }

    @After
    public void after() {
        System.clearProperty("jboss.node.name");
    }

    /** The request names another node: this node refuses before the request reaches the association. */
    @Test
    public void testSessionOpenNamingAnotherNodeIsRefusedBeforeDispatch() throws Exception {
        final Outcome outcome = openSessionInTransaction(OTHER_NODE, null);

        Assert.assertEquals("A refusal is an HTTP 200 answer", 200, outcome.status);
        Assert.assertEquals("The answer must say that strict stickiness failed", "failed", outcome.stickinessResult);
        Assert.assertEquals("The answer must name the node that the request was meant for", OTHER_NODE, outcome.stickinessHost);
        Assert.assertEquals("receiveSessionOpenRequest must not be called for a refused request", 0, sessionOpenRequests.get());
    }

    /** The request names this node: it is served, which shows that the counter in the test would see a request that got through. */
    @Test
    public void testSessionOpenNamingThisNodeIsServed() throws Exception {
        final Outcome outcome = openSessionInTransaction(NODE, Constants.EJB_RESPONSE_NEW_SESSION);

        Assert.assertEquals("A served session open is an HTTP 204 answer", 204, outcome.status);
        Assert.assertEquals("The served answer must report strict stickiness success", "success", outcome.stickinessResult);
        Assert.assertEquals("The served answer must name this node", NODE, outcome.stickinessHost);
        Assert.assertEquals("receiveSessionOpenRequest must be called once for a served request", 1, sessionOpenRequests.get());
    }

    private Outcome openSessionInTransaction(final String strictStickinessHost, final ContentType expectedResponse) throws Exception {
        final URI uri = new URI(EJBTestServer.getDefaultRootServerURL() + MOUNT);
        final HttpTargetContext targetContext = WildflyHttpContext.getCurrent().getTargetContext(uri);
        final StatelessEJBLocator<EchoRemote> locator = new StatelessEJBLocator<>(EchoRemote.class, SimpleInvocationTestCase.APP, SimpleInvocationTestCase.MODULE, SimpleInvocationTestCase.BEAN, "");
        final ClientRequest request = new RequestBuilder(targetContext, RequestType.CREATE_SESSION).setLocator(locator).setView(EchoRemote.class.getName()).createRequest();
        final Marshaller marshaller = targetContext.getHttpMarshallerFactory().createMarshaller(new HttpProtocolV1ObjectResolver(uri), HttpProtocolV1ObjectTable.INSTANCE);
        final TransactionInfo transaction = TransactionInfo.remoteTransaction(new SimpleXid(1, new byte[]{1, 2, 3}, new byte[]{4}));

        final CompletableFuture<Outcome> result = new CompletableFuture<>();
        targetContext.sendRequest(request, null, null,
                ClientHandlers.createSessionHttpBodyEncoder(marshaller, transaction),
                new HttpTargetContext.HttpStickinessHandler() {
                    @Override
                    public void prepareRequest(final ClientRequest request) {
                        HttpStickinessHelper.addEncodedSessionID(request, "client-session-id", strictStickinessHost);
                        HttpStickinessHelper.addStrictStickinessHost(request, strictStickinessHost);
                    }

                    @Override
                    public void processResponse(final ClientExchange exchange) {
                        final ClientResponse response = exchange.getResponse();
                        result.complete(new Outcome(response.getResponseCode(),
                                response.getResponseHeaders().getFirst(STRICT_STICKINESS_RESULT),
                                response.getResponseHeaders().getFirst(STRICT_STICKINESS_HOST)));
                    }
                },
                null, result::completeExceptionally, expectedResponse, null);
        return result.get(10, TimeUnit.SECONDS);
    }

    private static final class Outcome {
        private final int status;
        private final String stickinessResult;
        private final String stickinessHost;

        private Outcome(final int status, final String stickinessResult, final String stickinessHost) {
            this.status = status;
            this.stickinessResult = stickinessResult;
            this.stickinessHost = stickinessHost;
        }
    }

    private final class CountingAssociation implements Association {
        @Override
        public <T> CancelHandle receiveInvocationRequest(@NotNull final InvocationRequest invocationRequest) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CancelHandle receiveSessionOpenRequest(@NotNull final SessionOpenRequest sessionOpenRequest) {
            sessionOpenRequests.incrementAndGet();
            sessionOpenRequest.convertToStateful(SessionID.createSessionID("SFSB_ID".getBytes(StandardCharsets.UTF_8)));
            return null;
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
}
