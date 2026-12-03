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

import javax.naming.NamingException;

/**
 * The naming server refused a lookup because the request named another node ({@code StrictStickinessHost}) than the one that
 * answered it. The server refuses before it creates anything, so the request can be sent again. It is a {@link NamingException}
 * and not a {@link javax.naming.CommunicationException}, so that the provider fail-over does not blocklist a healthy provider.
 */
final class StrictStickinessRefusedException extends NamingException {

    private static final long serialVersionUID = 1L;

    StrictStickinessRefusedException(final String intendedNode) {
        super("The lookup was refused by a node that is not the node that holds the transaction branch (" + intendedNode + ")");
    }
}
