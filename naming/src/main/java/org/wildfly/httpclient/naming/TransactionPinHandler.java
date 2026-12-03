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

import io.undertow.client.ClientExchange;
import io.undertow.client.ClientRequest;
import io.undertow.client.ClientResponse;
import jakarta.transaction.Transaction;

import org.wildfly.httpclient.common.HttpStickinessHelper;
import org.wildfly.httpclient.common.HttpTargetContext;

/**
 * Stickiness of a {@code ?stateful} lookup that is made inside a transaction.
 * <ul>
 *   <li>Request: if the transaction is already pinned to a node at this URI, the request names that node
 *       ({@code StrictStickinessHost}), so that the session is created on the node that holds the transaction branch.</li>
 *   <li>Response: if the server refused the request because it is not that node, fail with
 *       {@link StrictStickinessRefusedException} (the lookup is then sent again). Otherwise, the node that answered becomes the
 *       pin of the transaction if it has none yet.</li>
 * </ul>
 * The transaction is captured on the application thread; the response is processed on a client I/O thread.
 */
final class TransactionPinHandler implements HttpTargetContext.HttpStickinessHandler {

    private final HttpTargetContext targetContext;
    private final URI uri;
    private final Transaction transaction;
    private final String txKey;

    TransactionPinHandler(final HttpTargetContext targetContext, final URI uri, final Transaction transaction, final String txKey) {
        this.targetContext = targetContext;
        this.uri = uri;
        this.transaction = transaction;
        this.txKey = txKey;
    }

    @Override
    public void prepareRequest(final ClientRequest request) {
        final String pin = targetContext.getTransactionPin(txKey, uri);
        if (pin != null) {
            HttpStickinessHelper.addStrictStickinessHost(request, pin);
            HttpNamingClientMessages.MESSAGES.infof("TransactionPinHandler: lookup %s carries the transaction pin %s", request.getPath(), pin);
        }
    }

    @Override
    public void processResponse(final ClientExchange result) throws Exception {
        final ClientResponse response = result.getResponse();
        if (HttpStickinessHelper.isStrictStickinessFailure(response)) {
            final String intended = HttpStickinessHelper.hasStrictStickinessHost(response) ? HttpStickinessHelper.getStrictStickinessHost(response) : null;
            HttpNamingClientMessages.MESSAGES.infof("TransactionPinHandler: lookup refused, the transaction is pinned to %s", intended);
            throw new StrictStickinessRefusedException(intended);
        }
        if (HttpStickinessHelper.hasStrictStickinessHost(response)) {
            final String node = HttpStickinessHelper.getStrictStickinessHost(response);
            final String previous = TransactionPins.pin(targetContext, transaction, uri, node);
            HttpNamingClientMessages.MESSAGES.infof("TransactionPinHandler: lookup answered by %s, previous pin %s", node, previous);
        }
    }
}
