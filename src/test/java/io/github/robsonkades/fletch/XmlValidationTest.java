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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.xml.namespace.QName;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.github.robsonkades.fletch.XmlException.Reason.FORBIDDEN_FEATURE;
import static io.github.robsonkades.fletch.XmlException.Reason.INVALID_XML;
import static io.github.robsonkades.fletch.XmlException.Reason.IO;
import static io.github.robsonkades.fletch.XmlException.Reason.LIMIT_EXCEEDED;
import static io.github.robsonkades.fletch.XmlException.Reason.NAMESPACE_MISMATCH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class XmlValidationTest {
    private static final XmlNamespacePolicy ORDER_NAMES = XmlNamespacePolicy.of(
            new QName("urn:shop", "order"), new QName("urn:shop", "total"));
    private static final XmlLimits LIMITS = XmlLimits.builder().maxInputBytes(1_000_000)
            .maxElements(1000).maxDepth(32).build();

    private static void accept(final byte[] input, final XmlLimits limits) {
        Xml.validate(input, limits);
        Xml.validate(new XmlMappingTest.Drip(input, 13), limits);
    }

    private static void reject(final byte[] input, final XmlLimits limits, final XmlException.Reason reason) {
        assertEquals(reason, assertThrows(XmlException.class, () -> Xml.validate(input, limits)).reason());
        assertEquals(
                reason, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(new XmlMappingTest.Drip(input, 13), limits)
                ).reason()
        );
    }

    private static byte[] utf8(final String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void overlappingValidationsKeepPoliciesIsolatedWhenAllIdleReadersAreInUse() throws Exception {
        final int workers = 12;
        final var executor = Executors.newFixedThreadPool(workers);
        final var parsing = new CountDownLatch(workers);
        final List<Future<?>> results = new ArrayList<>();
        try {
            for (int i = 0; i < workers; i++) {
                final String uri = "urn:order:" + i;
                results.add(executor.submit(() -> {
                    final var names = XmlNamespacePolicy.of(new QName(uri, "order"), new QName(uri, "item"));
                    // Fill the encoding probe first. Reading the tail happens with a SAX reader in use.
                    final byte[] prefix = utf8("<order xmlns='" + uri + "'>" + " ".repeat(512));
                    final var tail = new ByteArrayInputStream(utf8("<item/></order>")) {
                        @Override
                        public int read(final byte[] buffer, final int offset, final int length) {
                            if (pos == 0) {
                                parsing.countDown();
                                try {
                                    assertTrue(parsing.await(10, TimeUnit.SECONDS), "validations blocked on the pool");
                                } catch (InterruptedException ex) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError(ex);
                                }
                            }
                            return super.read(buffer, offset, length);
                        }
                    };
                    Xml.validate(new SequenceInputStream(new ByteArrayInputStream(prefix), tail), LIMITS, names);
                    assertEquals(
                            NAMESPACE_MISMATCH, assertThrows(
                                    XmlException.class,
                                    () -> Xml.validate(utf8("<order/>"), LIMITS, names)
                            ).reason()
                    );
                    Xml.validate(utf8("<order xmlns='" + uri + "'/>"), LIMITS, names);
                }));
            }
            for (Future<?> result : results) {
                result.get(20, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void latin1LengthChecksTheArrayCeilingBeforeNarrowing() {
        final int ceiling = Integer.MAX_VALUE - 8;
        assertEquals(ceiling, ByteScanner.latin1OutputLength(ceiling - 1, 1));
        assertEquals(
                LIMIT_EXCEEDED, assertThrows(
                        XmlException.class,
                        () -> ByteScanner.latin1OutputLength(ceiling, 1)
                ).reason()
        );
        assertEquals(
                LIMIT_EXCEEDED, assertThrows(
                        XmlException.class,
                        () -> ByteScanner.latin1OutputLength(ceiling, ceiling)
                ).reason()
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"ISO-8859-1", "UTF-16LE"})
    void defaultValidationBoundsOriginalBytesDuringTranscoding(final String encoding) {
        final int limit = 2 * 1024 * 1024;
        final String prefix = "<?xml version='1.0' encoding='" + encoding + "'?>";
        final int chars = (limit + 512) / (encoding.equals("UTF-16LE") ? 2 : 1);
        final byte[] source = (prefix + " ".repeat(chars - prefix.length() - 4) + "<r/>")
                .getBytes(Charset.forName(encoding));
        assertEquals(LIMIT_EXCEEDED, assertThrows(XmlException.class, () -> Xml.validate(source)).reason());
        final ByteArrayInputStream stream = new ByteArrayInputStream(source);
        assertEquals(LIMIT_EXCEEDED, assertThrows(XmlException.class, () -> Xml.validate(stream)).reason());
        assertEquals(source.length - limit - 1, stream.available());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ISO-8859-1", "UTF-16LE"})
    void invalidTranscodedStreamFailsWithoutDrainingTheTail(final String encoding) {
        final byte[] source = ("<?xml version='1.0' encoding='" + encoding + "'?><r>\0" + " ".repeat(100_000) + "</r>")
                .getBytes(Charset.forName(encoding));
        final ByteArrayInputStream stream = new ByteArrayInputStream(source);
        assertEquals(INVALID_XML, assertThrows(XmlException.class, () -> Xml.validate(stream)).reason());
        assertTrue(stream.available() > 0);
    }

    @Test
    void defaultValidationAppliesTheProfileToArraysAndStreams() {
        final byte[] exact = utf8("<r>".repeat(64) + "</r>".repeat(64));
        Xml.validate(exact);
        Xml.validate(new ByteArrayInputStream(exact));
        final byte[] deeper = utf8("<r>".repeat(65) + "</r>".repeat(65));
        assertEquals(LIMIT_EXCEEDED, assertThrows(XmlException.class, () -> Xml.validate(deeper)).reason());
        assertEquals(
                LIMIT_EXCEEDED, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(new ByteArrayInputStream(deeper))
                ).reason()
        );
        accept(deeper, XmlLimits.builder().maxDepth(65).build());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<order xmlns='urn:shop'><total/><s:total xmlns:s='urn:shop'/><note xmlns='urn:other'/></order>",
            "<s:order xmlns:s='urn:shop'/>"})
    void namespacePolicyAcceptsEquivalentPrefixesAndOptionalFields(final String xml) {
        final byte[] bytes = utf8(xml);
        Xml.validate(bytes, LIMITS, ORDER_NAMES);
        Xml.validate(new XmlMappingTest.Drip(bytes, 13), LIMITS, ORDER_NAMES);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<order/>", "<order xmlns='urn:other'/>", "<total xmlns='urn:shop'/>",
            "<order xmlns='urn:shop'><total/><group xmlns='urn:other'><total/></group></order>",
            "<order xmlns='urn:shop'><total xmlns=''/></order>",
            "<s:order xmlns:s='urn:shop'><s:total xmlns:s='urn:other'/></s:order>"})
    void namespacePolicyRejectsUnexpectedExpandedNames(final String xml) {
        final byte[] bytes = utf8(xml);
        assertEquals(
                NAMESPACE_MISMATCH, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(bytes, LIMITS, ORDER_NAMES)
                ).reason()
        );
        assertEquals(
                NAMESPACE_MISMATCH, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(new XmlMappingTest.Drip(bytes, 13), LIMITS, ORDER_NAMES)
                ).reason()
        );
    }

    @Test
    void namespacePolicyAllowsExplicitlyUnqualifiedNamesAndRejectsConflictingRules() {
        final QName root = new QName("order");
        final XmlNamespacePolicy plain = XmlNamespacePolicy.of(root, new QName("urn:foreign", "note"));
        Xml.validate(utf8("<order><note xmlns='urn:foreign'/></order>"), LIMITS, plain);
        assertEquals(
                NAMESPACE_MISMATCH, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(utf8("<order xmlns='urn:shop'/>"), LIMITS, plain)
                ).reason()
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> XmlNamespacePolicy.of(root, new QName("urn:other", "order"))
        );
        assertThrows(IllegalArgumentException.class, () -> XmlNamespacePolicy.of(new QName("s:order")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "US-ASCII", "ISO-8859-1", "UTF-16", "UTF-16LE", "UTF-16BE"})
    void acceptsSupportedEncodings(final String name) {
        final String content = name.equals("US-ASCII") ? "&#233;" : "é";
        final String document = "<?xml version='1.0' encoding='" + name + "'?>"
                + "<a:r xmlns:a='urn:a' a:id='4'>" + content + "</a:r><!--end-->";
        accept(document.getBytes(Charset.forName(name)), LIMITS);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<a/><b/>", "<a/>tail", "<1/>", "<r><a></b></r>",
            "<r><p:x/></r>", "<r xmlns:a='urn:x' xmlns:b='urn:x' a:n='1' b:n='2'/>",
            "<r><unused>&unknown;</unused></r>", "<r/> <!--truncated", "<r a='&#0;'/>"})
    void reportsWholeDocumentAndNamespaceErrors(final String xml) {
        reject(utf8(xml), LIMITS, INVALID_XML);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<!DOCTYPE r><r/>", "<r xmlns:q='http://www.w3.org/2001/XInclude'><q:include/></r>",
            "<?xml version='1.1'?><r/>"})
    void rejectsProhibitedFeatures(final String xml) {
        reject(utf8(xml), LIMITS, FORBIDDEN_FEATURE);
    }

    @Test
    void literalTextAndInertMetadataAreAccepted() {
        accept(
                utf8("<?xml-stylesheet href='urn:example:style'?>"
                        + "<r xmlns:xsi='http://www.w3.org/2001/XMLSchema-instance' xsi:schemaLocation='urn:a urn:s'>"
                        + "<![CDATA[<!DOCTYPE r>]]><!-- literal <xi:include/> --><?note ok?></r>"), LIMITS
        );
    }

    @Test
    void lexicalLimitsCountNamespaceAttributesRawEntitySpellingsAndDescendantText() {
        final byte[] xml = utf8("<r xmlns='u'><é note='&amp;'>a<![CDATA[é]]></é>&amp;</r>");
        final XmlLimits exact = XmlLimits.builder().maxInputBytes(xml.length).maxDepth(2).maxElements(2)
                .maxNameBytes(5).maxAttributesPerElement(1).maxTextBytes(8).build();
        accept(xml, exact);
        reject(xml, XmlLimits.builder().maxInputBytes(xml.length - 1).build(), LIMIT_EXCEEDED);
        reject(xml, XmlLimits.builder().maxDepth(1).build(), LIMIT_EXCEEDED);
        reject(xml, XmlLimits.builder().maxElements(1).build(), LIMIT_EXCEEDED);
        reject(xml, XmlLimits.builder().maxNameBytes(4).build(), LIMIT_EXCEEDED);
        reject(xml, XmlLimits.builder().maxAttributesPerElement(0).build(), LIMIT_EXCEEDED);
        reject(xml, XmlLimits.builder().maxTextBytes(7).build(), LIMIT_EXCEEDED);
        reject(utf8("<r é='&amp;'/>"), XmlLimits.builder().maxTextBytes(4).build(), LIMIT_EXCEEDED);
        reject(utf8("<é/>"), XmlLimits.builder().maxNameBytes(1).build(), LIMIT_EXCEEDED);
    }

    @Test
    void streamBoundariesPreserveTerminatorsAndUnicode() {
        final String text = "🙂".repeat(20_000);
        final String padding = "a".repeat(70_000);
        final byte[] xml = utf8("<r><?p " + padding + "?><!--" + padding + "--><![CDATA[" + text
                + "]]><x a='" + padding + "'/></r>");
        final XmlLimits exact = XmlLimits.builder().maxTextBytes(80_000).build();
        accept(xml, exact);
        reject(xml, XmlLimits.builder().maxTextBytes(79_999).build(), LIMIT_EXCEEDED);
    }

    @Test
    void rejectsMalformedBytesEvenInIgnoredContent() {
        final byte[] bytes = utf8("<r><!--x--></r>");
        bytes[7] = (byte) 0xff;
        reject(bytes, LIMITS, INVALID_XML);
    }

    @Test
    void preservesCallerStreamAndIoFailures() {
        final byte[] xml = utf8("<r/>");
        final ByteArrayInputStream input = new ByteArrayInputStream(xml) {
            @Override
            public void close() {
                fail("caller owns stream");
            }
        };
        Xml.validate(input, LIMITS);
        assertEquals(0, input.available());
        final IOException failure = new IOException("input interrupted");
        final InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }
        };
        final XmlException error = assertThrows(XmlException.class, () -> Xml.validate(broken, LIMITS));
        assertEquals(IO, error.reason());
        assertSame(failure, error.getCause());
    }
}
