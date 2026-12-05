/*
 * JBoss, Home of Professional Open Source.
 * Copyright 2017 Red Hat, Inc., and individual contributors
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

import static java.lang.Boolean.TRUE;
import static java.lang.Boolean.parseBoolean;
import static org.wildfly.httpclient.transaction.ClientHandlers.xidHttpBodyEncoder;
import static org.wildfly.httpclient.transaction.ClientHandlers.emptyHttpBodyDecoder;
import static org.wildfly.httpclient.transaction.Constants.MISDIRECTED_REQUEST;
import static org.wildfly.httpclient.transaction.Constants.READ_ONLY;
import static org.wildfly.httpclient.transaction.RequestType.XA_BEFORE_COMPLETION;
import static org.wildfly.httpclient.transaction.RequestType.XA_COMMIT;
import static org.wildfly.httpclient.transaction.RequestType.XA_FORGET;
import static org.wildfly.httpclient.transaction.RequestType.XA_PREPARE;
import static org.wildfly.httpclient.transaction.RequestType.XA_ROLLBACK;

import io.undertow.client.ClientExchange;
import io.undertow.client.ClientRequest;
import org.jboss.marshalling.Marshaller;
import org.wildfly.httpclient.common.HttpMarshallerFactory;
import org.wildfly.httpclient.common.HttpStickinessHelper;
import org.wildfly.httpclient.common.HttpTargetContext;
import org.wildfly.httpclient.common.HttpTargetContext.ResponseContext;
import org.wildfly.security.auth.client.AuthenticationConfiguration;
import org.wildfly.transaction.client.spi.SubordinateTransactionControl;

import javax.net.ssl.SSLContext;
import javax.transaction.xa.XAException;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

/**
 * Represents a remote subordinate transaction that is managed over HTTP protocol.
 *
 * @author <a href="mailto:david.lloyd@redhat.com">David M. Lloyd</a>
 */
class HttpSubordinateTransactionHandle implements SubordinateTransactionControl {

    // Upper bound for sending one operation again after a node refused it as misdirected: about two seconds.
    static final int MISDIRECTED_MAX_ATTEMPTS = 20;
    static final long MISDIRECTED_PAUSE_MILLIS = 100;

    private final HttpTargetContext targetContext;
    private final Xid id;
    private final SSLContext sslContext;
    private final AuthenticationConfiguration authenticationConfiguration;
    private final String routeHint;

    HttpSubordinateTransactionHandle(final Xid id, final HttpTargetContext targetContext, SSLContext sslContext, AuthenticationConfiguration authenticationConfiguration) {
        this(id, targetContext, sslContext, authenticationConfiguration, null);
    }

    /**
     * @param routeHint the node that holds the branch, remembered from before a restart, used when this client no
     *                  longer knows the route of the transaction. May be {@code null}.
     */
    HttpSubordinateTransactionHandle(final Xid id, final HttpTargetContext targetContext, SSLContext sslContext, AuthenticationConfiguration authenticationConfiguration, String routeHint) {
        this.routeHint = routeHint;
        this.id = id;
        this.targetContext = targetContext;
        this.sslContext = sslContext;
        this.authenticationConfiguration = authenticationConfiguration;
    }

    Xid getId() {
        return id;
    }

    @Override
    public void commit(boolean onePhase) throws XAException {
        try {
            processOperation(XA_COMMIT, null, onePhase ? TRUE : null);
        } finally {
            clearStickiness();
        }
    }

    @Override
    public void rollback() throws XAException {
        try {
            processOperation(XA_ROLLBACK);
        } finally {
            clearStickiness();
        }
    }

    @Override
    public void end(int flags) throws XAException {
        //TODO:
    }

    @Override
    public void beforeCompletion() throws XAException {
        processOperation(XA_BEFORE_COMPLETION);
    }

    @Override
    public int prepare() throws XAException {
        boolean readOnly = processOperation(XA_PREPARE, (result) -> {
            String header = result.getResponseHeader(READ_ONLY);
            return parseBoolean(header);
        }, null);
        return readOnly ? XAResource.XA_RDONLY : XAResource.XA_OK;
    }

    @Override
    public void forget() throws XAException {
        try {
            processOperation(XA_FORGET);
        } finally {
            clearStickiness();
        }
    }

    private void clearStickiness() {
        targetContext.clearTransactionStickiness(HttpStickinessHelper.stickinessKey(id.getFormatId(), id.getGlobalTransactionId()));
    }

    private void processOperation(RequestType requestType) throws XAException {
        processOperation(requestType, null, null);
    }

    /**
     * Sends the operation and, when a node refuses it because it was addressed to another node (a load balancer
     * ignored the {@code StrictStickinessHost} header), sends it again. The refusing node closes the connection,
     * so each attempt is balanced afresh. The refusal is final only after all attempts have failed, and is then
     * reported as {@code XAER_RMFAIL} ("try again later") and never as {@code XAER_NOTA} ("already finished").
     */
    private <T> T processOperation(RequestType requestType, Function<ResponseContext, T> resultFunction, Boolean onePhase) throws XAException {
        for (int attempt = 1; ; attempt++) {
            try {
                return processOperationOnce(requestType, resultFunction, onePhase);
            } catch (XAException e) {
                if (!isMisdirected(e) || attempt >= MISDIRECTED_MAX_ATTEMPTS) {
                    throw e;
                }
            }
            try {
                Thread.sleep(MISDIRECTED_PAUSE_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw HttpRemoteTransactionMessages.MESSAGES.interruptedXA(XAException.XAER_RMERR);
            }
        }
    }

    static boolean isMisdirected(XAException e) {
        return e.errorCode == XAException.XAER_RMFAIL && e.getMessage() != null && e.getMessage().startsWith(MISDIRECTED_REQUEST);
    }

    private <T> T processOperationOnce(RequestType requestType, Function<ResponseContext, T> resultFunction, Boolean onePhase) throws XAException {
        final RequestBuilder builder = new RequestBuilder(targetContext, requestType).setOnePhase(onePhase);
        final ClientRequest request = builder.createRequest();
        final CompletableFuture<T> result = new CompletableFuture<>();
        final HttpMarshallerFactory marshallerFactory = targetContext.getHttpMarshallerFactory();
        final Marshaller marshaller = marshallerFactory.createMarshaller(result);
        if (marshaller != null) {
            targetContext.sendRequest(request, sslContext, authenticationConfiguration,
                    xidHttpBodyEncoder(marshaller, id), new SubordinateTransactionStickinessHandler(targetContext, id, routeHint), emptyHttpBodyDecoder(result, resultFunction), result::completeExceptionally, null, null);
        }
        try {
            try {
                return result.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw HttpRemoteTransactionMessages.MESSAGES.interruptedXA(XAException.XAER_RMERR);
            }
        } catch (ExecutionException e) {
            try {
                throw e.getCause();
            } catch (XAException ex) {
                throw ex;
            } catch (Throwable ex) {
                XAException xaException = new XAException(XAException.XAER_RMERR);
                xaException.initCause(ex);
                throw xaException;
            }
        }
    }

    public static class SubordinateTransactionStickinessHandler implements HttpTargetContext.HttpStickinessHandler {
        private final HttpTargetContext targetContext;
        private final Xid xid;
        private final String routeHint;

        public SubordinateTransactionStickinessHandler() {
            this.targetContext = null;
            this.xid = null;
            this.routeHint = null;
        }

        public SubordinateTransactionStickinessHandler(HttpTargetContext targetContext, Xid xid) {
            this(targetContext, xid, null);
        }

        SubordinateTransactionStickinessHandler(HttpTargetContext targetContext, Xid xid, String routeHint) {
            this.targetContext = targetContext;
            this.xid = xid;
            this.routeHint = routeHint;
        }

        /**
         * A handler for a request that belongs to no single transaction, such as a recovery scan, and that names
         * the node it is meant for. With a {@code null} hint the handler adds nothing, like the no-argument one.
         */
        static SubordinateTransactionStickinessHandler forRouteHint(String routeHint) {
            return new SubordinateTransactionStickinessHandler(null, null, routeHint);
        }

        @Override
        public void prepareRequest(ClientRequest request) {
            if (targetContext == null) {
                // No transaction to look a route up for: only a hint given by the caller can be sent.
                if (routeHint != null) {
                    HttpStickinessHelper.addStrictStickinessHost(request, routeHint);
                }
                return;
            }
            String key = HttpStickinessHelper.stickinessKey(xid.getFormatId(), xid.getGlobalTransactionId());
            String route = targetContext.getTransactionStickyRoute(key);
            String sessionId = targetContext.getTransactionStickySessionId(key);
            if (route != null && sessionId != null) {
                HttpStickinessHelper.addEncodedSessionID(request, sessionId, route);
                HttpStickinessHelper.addStrictStickinessHost(request, route);
            } else if (routeHint != null) {
                // This client restarted and forgot the route; only the node name that was stored with the
                // transaction is left. There is no session id, so a load balancer cannot be steered, but the
                // node holding the branch refuses a request addressed to a different node.
                HttpStickinessHelper.addStrictStickinessHost(request, routeHint);
            }
        }

        @Override
        public void processResponse(ClientExchange result) {
        }
    }
}
