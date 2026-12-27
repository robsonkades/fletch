/*
 * Copyright 2026 Robson Kades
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
package io.github.robsonkades.fletch;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import javax.xml.namespace.QName;

/**
 * Constrains the expanded names of the root and selected descendants during
 * {@link Xml#validate(byte[], XmlLimits, XmlNamespacePolicy) validation}.
 * Instances are immutable and reusable. The policy compares namespace URIs
 * and local names. It leaves prefix-sensitive extraction paths unchanged.
 *
 * <pre>{@code
 * XmlNamespacePolicy policy = XmlNamespacePolicy.of(
 *         new QName("urn:shop", "order"), new QName("urn:shop", "item"));
 * byte[] xml = "<order xmlns='urn:shop'><item/></order>".getBytes(StandardCharsets.UTF_8);
 * Xml.validate(xml, XmlLimits.untrustedInput(), policy);
 * }</pre>
 *
 * <p>A mismatch raises {@link XmlException} with reason
 * {@link XmlException.Reason#NAMESPACE_MISMATCH}. The policy does not check
 * element order, cardinality or attribute values.
 */
public final class XmlNamespacePolicy {
    private final String rootName;
    private final Map<String, String> namespaces;

    private XmlNamespacePolicy(final QName root, final QName[] elements) {
        final Map<String, String> expected = new HashMap<>();
        register(expected, root);
        for (QName element : elements) {
            register(expected, element);
        }
        rootName = root.getLocalPart();
        namespaces = Map.copyOf(expected);
    }

    /**
     * Checks the root's expanded name and binds each listed local name (including the
     * root's name) to one namespace URI throughout the document. Prefixes may vary.
     * Other element names and all attributes are outside this policy. A listed
     * descendant may be absent or repeated.
     *
     * @param root     expected document element
     * @param elements additional element names to protect wherever they occur
     * @return a reusable policy
     * @throws IllegalArgumentException for an empty or qualified local part, or conflicting URI bindings
     * @throws NullPointerException     if any argument or element is null
     */
    public static XmlNamespacePolicy of(final QName root, final QName... elements) {
        return new XmlNamespacePolicy(root, Objects.requireNonNull(elements, "elements"));
    }

    private static void register(final Map<String, String> expected, final QName name) {
        Objects.requireNonNull(name, "element name");
        final String local = name.getLocalPart();
        if (local.isEmpty() || local.indexOf(':') >= 0) {
            throw new IllegalArgumentException("Expected an unprefixed local element name");
        }
        final String uri = name.getNamespaceURI();
        final String previous = expected.putIfAbsent(local, uri);
        if (previous != null && !previous.equals(uri)) {
            throw new IllegalArgumentException("Conflicting namespace URIs for " + local);
        }
    }

    /**
     * Checks the expanded name delivered by the namespace-aware reader.
     *
     * @param root  whether this is the document element
     * @param uri   namespace URI, empty for an unqualified element
     * @param local unprefixed local name
     * @return whether the name meets the root constraint and any registered URI constraint
     */
    boolean accepts(final boolean root, final String uri, final String local) {
        if (root && !rootName.equals(local)) {
            return false;
        }
        final String expected = namespaces.get(local);
        return expected == null || expected.equals(uri);
    }
}
