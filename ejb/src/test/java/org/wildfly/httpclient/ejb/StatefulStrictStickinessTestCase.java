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

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.undertow.util.HttpString;

import org.jboss.ejb.client.ClusterAffinity;
import org.jboss.ejb.client.EJBClient;
import org.jboss.ejb.client.StatelessEJBLocator;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Whether the client names the node of a stateful session in its requests depends on what the server says
 * about the session. A session that lives on one node must only be served by that node, so a node that is not
 * the one the client named refuses the call. A session that the container keeps cluster-wide may move to
 * another member, so the client must leave the choice to the load balancer.
 */
@RunWith(EJBTestServer.class)
public class StatefulStrictStickinessTestCase {

    private static final String NODE = "node-a";
    private static final HttpString STRICT_STICKINESS_HOST = new HttpString("StrictStickinessHost");
    private static final int CALLS = 4;

    private final List<Boolean> namedTheNode = new CopyOnWriteArrayList<>();

    @Before
    public void before() {
        System.setProperty("jboss.node.name", NODE);
        EJBTestServer.registerServicesHandler("common/v1/affinity", exchange -> putResponseHeader(exchange, SET_COOKIE, "JSESSIONID=" + EJBTestServer.INITIAL_SESSION_AFFINITY));
        EJBTestServer.registerServicesHandler("common/v1/backend", exchange -> putResponseHeader(exchange, new HttpString("Backend"), EJBTestServer.getDefaultServerURL() + "?node=localhost"));
        EJBTestServer.setHandler((invocation, affinity, out, method, handle, attachments) -> {
            final ServerHandlers.HttpInvocationHandler.ResolvedInvocation resolved = (ServerHandlers.HttpInvocationHandler.ResolvedInvocation) invocation;
            namedTheNode.add(resolved.getExchange().getRequestHeaders().contains(STRICT_STICKINESS_HOST));
            return "ok";
        });
    }

    @After
    public void after() {
        EJBTestServer.setReportedStrongAffinity(null);
        System.clearProperty("jboss.node.name");
    }

    private void invokeStatefulBean() throws Exception {
        final StatelessEJBLocator<EchoRemote> locator = new StatelessEJBLocator<>(EchoRemote.class, SimpleInvocationTestCase.APP, SimpleInvocationTestCase.MODULE, SimpleInvocationTestCase.BEAN, "");
        final EchoRemote proxy = EJBClient.createSessionProxy(locator);
        for (int i = 0; i < CALLS; i++) {
            Assert.assertEquals("ok", proxy.echo("hello"));
        }
        Assert.assertEquals(CALLS, namedTheNode.size());
    }

    /** The container reports no cluster affinity: the session lives on this node, later calls name it. */
    @Test
    public void testSessionOfASingleNodeIsPinnedToIt() throws Exception {
        invokeStatefulBean();

        Assert.assertTrue("A call after the first answer must name the node: " + namedTheNode, namedTheNode.get(CALLS - 1));
    }

    /** The container reports a cluster affinity: another member can serve the session, so no node is named. */
    @Test
    public void testClusteredSessionIsNotPinnedToANode() throws Exception {
        EJBTestServer.setReportedStrongAffinity(new ClusterAffinity("ejb"));

        invokeStatefulBean();

        Assert.assertFalse("No call may name the node of a clustered session: " + namedTheNode, namedTheNode.contains(Boolean.TRUE));
    }
}
