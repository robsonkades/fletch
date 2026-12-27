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
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.github.robsonkades.fletch.XmlException.Reason.INVALID_XML;
import static io.github.robsonkades.fletch.XmlException.Reason.LIMIT_EXCEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XmlStreamingBindingTest {
    private static final XmlMapping<List<String>> RECORDS = Xml.mapping(ArrayList<String>::new)
            .element(
                    "/r/item", item -> {
                        assertEquals("item", item.name());
                        final String id = item.attribute("id", String.class);
                        if (id == null) {
                            return null;
                        }
                        return id + item.value("b", String.class) + item.value("a", String.class);
                    }, List::add
            )
            .build(list -> list);

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "UTF-16", "UTF-16LE", "UTF-16BE", "ISO-8859-1"})
    void progressiveDeliveryBeforeEofAndCallerOwnership(final String encoding) {
        final String xml = "<?xml version='1.0' encoding='" + encoding + "'?><r>"
                + "<item id='1'/><item id='2'/>".repeat(8_000) + "</r>";
        final var stream = new ByteArrayInputStream(xml.getBytes(Charset.forName(encoding))) {
            boolean closed;

            @Override
            public void close() {
                closed = true;
            }
        };
        final XmlMapping<Integer> plan = Xml.mapping(() -> new int[1])
                .element(
                        "/r/item", c -> c.attribute("id", Integer.class), (d, id) -> {
                            if (d[0] == 0) {
                                assertTrue(stream.available() > 0);
                            }
                            d[0] += id;
                        }
                ).build(d -> d[0]);
        assertEquals(24_000, Xml.extract(stream, plan));
        assertEquals(0, stream.available());
        assertFalse(stream.closed);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "UTF-16", "UTF-16LE", "UTF-16BE", "ISO-8859-1"})
    void splitCharactersAndReplayAcrossRefills(final String encoding) {
        final String text = encoding.equals("ISO-8859-1") ? "é".repeat(120) : "éक🚀".repeat(40);
        final String item = "<item id='x'><a>" + text + "</a><b>y</b></item>";
        final String xml = "<?xml version='1.0' encoding='" + encoding + "'?><r>" + item + "<item/>" + item + "</r>";
        final byte[] data = xml.getBytes(Charset.forName(encoding));
        final var expected = Arrays.asList("xy" + text, null, "xy" + text);
        final var limits = XmlLimits.builder().maxInputBytes(data.length).maxElements(8)
                .maxFragmentBytes(item.getBytes(StandardCharsets.UTF_8).length).build();
        final var engine = new XmlMappingEngine<>(RECORDS, 17);
        engine.limits = limits;
        assertEquals(
                expected, engine.extract(new ByteArrayInputStream(data) {
                    @Override
                    public int read(final byte[] a, final int off, final int len) {
                        return super.read(a, off, Math.min(1, len));
                    }
                })
        );
        assertEquals(expected, Xml.extract(data, limits, RECORDS));
        assertEquals(expected, Xml.extract(xml, RECORDS));
        Xml.validate(new XmlMappingTest.Drip(data, 9), limits);
        final var extra = new ByteArrayInputStream(Arrays.copyOf(data, data.length + 2));
        assertEquals(
                LIMIT_EXCEEDED,
                assertThrows(XmlException.class, () -> Xml.extract(extra, limits, RECORDS)).reason()
        );
        assertEquals(1, extra.available());
        final var small = XmlLimits.builder().maxFragmentBytes(limits.maxFragmentBytes() - 1).build();
        assertThrows(XmlException.class, () -> Xml.extract(new XmlMappingTest.Drip(data, 2), small, RECORDS));
    }

    @Test
    void earlyExitStillChecksOriginalBudgetAndMalformedUtf16SuffixBeforeFinishing() {
        final var plan = Xml.mapping(() -> new int[1]).text("/r/v", (d, v) -> d[0] = v.asInt())
                .required("/r/v").build(d -> d[0]);
        final String xml = "<r><v>42</v>" + " ".repeat(70_000) + "</r>";
        final byte[] data = xml.getBytes(StandardCharsets.UTF_16LE);
        final var small = XmlLimits.builder().maxInputBytes(data.length - 2).build();
        assertEquals(
                LIMIT_EXCEEDED, assertThrows(
                        XmlException.class,
                        () -> Xml.extract(new ByteArrayInputStream(data), small, plan)
                ).reason()
        );
        try (var session = plan.openSession()) {
            for (final byte[] suffix : List.of(
                    new byte[]{1}, new byte[]{0, (byte) 0xD8},
                    new byte[]{0, (byte) 0xDD}, new byte[]{0, (byte) 0xD8, 32, 0}
            )) {
                final byte[] bad = Arrays.copyOf(data, data.length + suffix.length);
                System.arraycopy(suffix, 0, bad, data.length, suffix.length);
                assertEquals(
                        INVALID_XML, assertThrows(
                                XmlException.class,
                                () -> session.extract(new ByteArrayInputStream(bad))
                        ).reason()
                );
                assertEquals(42, session.extract(new ByteArrayInputStream(data)));
            }
        }
    }

    @Test
    void largeStringCountsUtf8BytesBeforeAllocatingTheTranscodeBuffer() {
        final String text = "東🚀".repeat(160_000);
        final String xml = "<r>" + text + "</r>";
        final int size = xml.getBytes(StandardCharsets.UTF_8).length;
        final var engine = new XmlCursorEngine();
        engine.limits = XmlLimits.builder().maxInputBytes(size - 1).build();
        assertEquals(
                LIMIT_EXCEEDED,
                assertThrows(XmlException.class, () -> engine.extract(xml, Xml.elementXml())).reason()
        );
        assertNull(engine.trans);
        engine.limits = XmlLimits.builder().maxInputBytes(size).build();
        assertEquals(text, engine.extract(xml, doc -> doc.value("r", String.class)));
        assertEquals(size, engine.trans.length);
    }

    @Test
    void tinyInputBudgetDoesNotReduceTheNextDocumentsReadSize() {
        final var engine = RECORDS.newEngine();
        engine.limits = XmlLimits.builder().maxInputBytes(4).build();
        assertTrue(engine.extract(new ByteArrayInputStream("<r/>".getBytes(StandardCharsets.UTF_8))).isEmpty());
        final var input = new ByteArrayInputStream(("<r>" + " ".repeat(70_000) + "</r>")
                .getBytes(StandardCharsets.UTF_8)) {
            int reads;

            @Override
            public int read(final byte[] data, final int start, final int length) {
                reads++;
                return super.read(data, start, length);
            }
        };
        assertTrue(engine.extract(input).isEmpty());
        assertTrue(input.reads <= 3);
    }

    @Test
    void failedElementExtractorReleasesItsCursorForTheNextRecord() {
        final var failure = new IllegalArgumentException("bad record");
        final var plan = Xml.mapping(ArrayList<String>::new).element(
                "/r/item", item -> {
                    final String value = item.value("late", String.class);
                    if (value == null) {
                        throw failure;
                    }
                    return value + item.value("early", String.class);
                }, List::add
        ).build(List::copyOf);
        try (var session = plan.openSession()) {
            assertSame(
                    failure, assertThrows(
                            IllegalArgumentException.class,
                            () -> session.extract("<r><item><early>old</early></item></r>")
                    )
            );
            assertEquals(List.of("ab"), session.extract("<r><item><early>b</early><late>a</late></item></r>"));
        }
    }

    @Test
    void wideDispatchVerifiesCollisionsAndPreservesAttributeOffsetsAcrossCompaction() {
        final var builder = Xml.mapping(() -> new int[48]);
        final StringBuilder tag = new StringBuilder("<r>").append(" ".repeat(13)).append("<row");
        final StringBuilder children = new StringBuilder();
        for (int i = 0; i < 24; i++) {
            final int k = i;
            final String name = "commonPrefixLongerThan16" + (10 + i) + "SameSuffix";
            builder.attr("/r/row@" + name, (d, v) -> d[k] = v.asInt())
                    .text("/r/row/" + name, (d, v) -> d[24 + k] = v.asInt());
            tag.append(' ').append(name).append("='").append(i + 1).append("'");
            children.insert(0, "<" + name + ">" + (i + 25) + "</" + name + ">");
        }
        final String doc = tag + " extra='?' >" + children + "</row><row/></r>";
        final var engine = new XmlMappingEngine<>(builder.build(d -> d), 64);
        final int[] values = engine.extract(new XmlMappingTest.Drip(doc.getBytes(StandardCharsets.UTF_8), 11));
        for (int i = 0; i < 48; i++) {
            assertEquals(i + 1, values[i]);
        }
    }

    @Test
    void pendingIndexKeepsDocumentOrderWithDuplicateNamesCollisionsAndRecycledSlots() {
        final String xml = "<r>" + "<pad/>".repeat(18) + "<Aa>1</Aa><BB>2</BB><é>3</é><é>4</é>"
                + "<stop/><Aa>5</Aa><end/></r>";
        for (int attempt = 0; attempt < 3; attempt++) {
            Xml.extract(
                    xml, doc -> doc.child(
                            "r", r -> {
                                assertEquals("stop", r.child("stop", XmlCursor::name));
                                assertEquals(2, r.value("BB", Integer.class));
                                assertEquals(3, r.value("é", Integer.class));
                                assertEquals("end", r.child("end", XmlCursor::name));
                                assertEquals(1, r.firstOf(Integer.class, "é", "Aa"));
                                assertEquals(5, r.value("Aa", Integer.class));
                                assertEquals(4, r.value("é", Integer.class));
                                assertNull(r.value("BB", Integer.class));
                                assertEquals(18, r.children("pad", XmlCursor::name).size());
                                return null;
                            }
                    )
            );
        }
    }
}
