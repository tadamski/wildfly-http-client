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
import java.util.function.Function;
import java.util.function.Supplier;

import javax.transaction.xa.Xid;

import jakarta.transaction.RollbackException;
import jakarta.transaction.Synchronization;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;

import org.wildfly.httpclient.common.HttpStickinessHelper;
import org.wildfly.httpclient.common.HttpTargetContext;
import org.wildfly.transaction.client.ContextTransactionManager;
import org.wildfly.transaction.client.LocalTransaction;

/**
 * Client-side access to the node a transaction is pinned to, as stored in {@link HttpTargetContext}. It is shared by the
 * naming client (a {@code ?stateful} lookup inside a transaction) and the EJB client (invocations and session creation inside
 * the same transaction), so that both agree on the node that holds the transaction branch.
 * <p>
 * The pin of a transaction is keyed by {@link HttpStickinessHelper#stickinessKey(int, byte[])} of the global transaction id,
 * the same key that the XA completion path uses. Only a {@link LocalTransaction} has a key that can be derived without
 * outflowing it to a remote node; any other transaction has none, and then nothing is pinned.
 */
public final class TransactionPins {

    // The two suppliers are the seam that lets a unit test run without a transaction manager.
    static volatile Supplier<Transaction> currentTransaction = () -> ContextTransactionManager.getInstance().getTransaction();
    static volatile Function<Transaction, String> keyFunction = TransactionPins::localTransactionKey;

    private TransactionPins() {
        // forbidden instantiation
    }

    /**
     * Returns the transaction that is associated with the calling thread. Must be called on the application thread, not on a
     * client I/O thread.
     *
     * @return the transaction, or {@code null} if there is none
     */
    public static Transaction current() {
        return currentTransaction.get();
    }

    /**
     * Returns the key under which the pin of the given transaction is stored.
     *
     * @param transaction the transaction, may be {@code null}
     * @return the key, or {@code null} if there is no transaction or its key cannot be derived
     */
    public static String keyOf(final Transaction transaction) {
        return transaction == null ? null : keyFunction.apply(transaction);
    }

    /**
     * Pins the transaction to the node at the given URI, unless it is pinned there already (first writer wins). The pin is
     * dropped when the transaction completes, so that it cannot outlive the transaction even if the transaction never took part
     * in a remote XA operation, which is what otherwise clears it.
     *
     * @param targetContext the target context that holds the pin
     * @param transaction the transaction
     * @param uri the target URI
     * @param node the node that holds the transaction branch
     * @return the node that the transaction was already pinned to, or {@code null} if this call pinned it
     */
    public static String pin(final HttpTargetContext targetContext, final Transaction transaction, final URI uri, final String node) {
        final String key = keyOf(transaction);
        if (key == null) {
            return null;
        }
        final String previous = targetContext.setTransactionPin(key, uri, node);
        if (previous == null) {
            try {
                transaction.registerSynchronization(new Synchronization() {
                    @Override
                    public void beforeCompletion() {
                    }

                    @Override
                    public void afterCompletion(final int status) {
                        targetContext.clearTransactionPin(key);
                    }
                });
            } catch (RollbackException | IllegalStateException | SystemException e) {
                // the transaction is already ending: nothing can use this pin any more
                targetContext.clearTransactionPin(key);
            }
        }
        return previous;
    }

    private static String localTransactionKey(final Transaction transaction) {
        if (transaction instanceof LocalTransaction) {
            final Xid xid = ((LocalTransaction) transaction).getXid();
            return HttpStickinessHelper.stickinessKey(xid.getFormatId(), xid.getGlobalTransactionId());
        }
        return null;
    }
}
