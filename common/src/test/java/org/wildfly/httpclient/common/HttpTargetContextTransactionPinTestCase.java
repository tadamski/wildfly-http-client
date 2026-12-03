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

package org.wildfly.httpclient.common;

import java.net.URI;

import org.junit.Assert;
import org.junit.Test;

/**
 * The node pin of a transaction on {@link HttpTargetContext}: the first writer wins, a pin belongs to one transaction and one
 * target URI, and it is dropped together with the other stickiness state of the transaction.
 */
public class HttpTargetContextTransactionPinTestCase {

    private static final URI URI_A = URI.create("http://localhost:7788/wildfly-services");
    private static final URI URI_B = URI.create("http://other:7788/wildfly-services");

    private static HttpTargetContext newTargetContext() {
        return new HttpTargetContext(null, false, URI_A);
    }

    @Test
    public void testFirstWriterWins() {
        final HttpTargetContext context = newTargetContext();

        Assert.assertNull("nothing is pinned yet", context.getTransactionPin("tx", URI_A));
        Assert.assertNull("the first writer establishes the pin", context.setTransactionPin("tx", URI_A, "pod-a"));
        Assert.assertEquals("pod-a", context.getTransactionPin("tx", URI_A));
        Assert.assertEquals("a second writer learns the existing pin", "pod-a", context.setTransactionPin("tx", URI_A, "pod-b"));
        Assert.assertEquals("an existing pin is never replaced", "pod-a", context.getTransactionPin("tx", URI_A));
    }

    @Test
    public void testPinIsPerTransactionAndPerUri() {
        final HttpTargetContext context = newTargetContext();

        context.setTransactionPin("tx-1", URI_A, "pod-a");
        context.setTransactionPin("tx-2", URI_A, "pod-b");
        context.setTransactionPin("tx-1", URI_B, "pod-c");

        Assert.assertEquals("pod-a", context.getTransactionPin("tx-1", URI_A));
        Assert.assertEquals("pod-b", context.getTransactionPin("tx-2", URI_A));
        Assert.assertEquals("pod-c", context.getTransactionPin("tx-1", URI_B));
        Assert.assertNull(context.getTransactionPin("tx-2", URI_B));
    }

    @Test
    public void testClearTransactionPinLeavesOtherTransactions() {
        final HttpTargetContext context = newTargetContext();

        context.setTransactionPin("tx-1", URI_A, "pod-a");
        context.setTransactionPin("tx-2", URI_A, "pod-b");
        context.clearTransactionPin("tx-1");

        Assert.assertNull(context.getTransactionPin("tx-1", URI_A));
        Assert.assertEquals("pod-b", context.getTransactionPin("tx-2", URI_A));
    }

    @Test
    public void testClearTransactionStickinessAlsoClearsThePin() {
        final HttpTargetContext context = newTargetContext();

        context.setTransactionStickiness("tx", "pod-a", "session");
        context.setTransactionPin("tx", URI_A, "pod-a");
        context.clearTransactionStickiness("tx");

        Assert.assertNull("the end of the XA completion path drops the pin too", context.getTransactionPin("tx", URI_A));
    }

    @Test
    public void testNullArgumentsAreIgnored() {
        final HttpTargetContext context = newTargetContext();

        Assert.assertNull(context.getTransactionPin(null, URI_A));
        Assert.assertNull(context.getTransactionPin("tx", null));
        Assert.assertNull(context.setTransactionPin(null, URI_A, "pod-a"));
        Assert.assertNull(context.setTransactionPin("tx", null, "pod-a"));
        Assert.assertNull(context.setTransactionPin("tx", URI_A, null));
        Assert.assertNull(context.getTransactionPin("tx", URI_A));
        context.clearTransactionPin(null);
    }
}
