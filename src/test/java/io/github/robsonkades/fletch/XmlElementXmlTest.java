/*
 * Copyright 2026 Robson Kades
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software distributed
 * under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
 * CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package io.github.robsonkades.fletch;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XmlElementXmlTest {
    private static final String ITEM = "<p:item n='>'>  Café\r\n&amp;&#38;<![CDATA[</p:item>]]>"
            + "<!-- </p:item> --><?pi ok?><p:item /></p:item>";
    private static final String ORDER = "<order xmlns:p='urn:test'>" + ITEM + "<p:item/><last/></order>";

    private static final XmlMapping<List<String>> ITEMS = Xml.mapping(ArrayList<String>::new)
            .elementXml("/order/p:item", List::add)
            .build(List::copyOf);

    private static ByteArrayInputStream stream(final String xml) {
        return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void lexicalSpellingIsIdenticalForLiveAndReplayedElements() {
        assertEquals(ORDER, Xml.extract("<?xml version='1.0'?>\n" + ORDER + "<!--after-->", Xml.elementXml()));
        assertEquals(
                List.of(ITEM, "<p:item/>"), Xml.extract(
                        ORDER, doc -> doc.child(
                                "order", order -> {
                                    assertEquals("<last/>", order.child("last", Xml.elementXml()));
                                    assertNull(order.child("missing", Xml.elementXml()));
                                    return order.children("p:item", Xml.elementXml());
                                }
                        )
                )
        );
        assertEquals(List.of(ITEM, "<p:item/>"), Xml.extract(stream(ORDER), ITEMS));
        assertEquals(List.of(), Xml.extract("<order/>", ITEMS));
    }

    @Test
    void supportedEncodingsYieldTheSameFragmentCharacters() {
        final byte[] latin1 = ("<?xml version='1.0' encoding='ISO-8859-1'?>" + ORDER)
                .getBytes(StandardCharsets.ISO_8859_1);
        for (final byte[] bytes : List.of(latin1, ORDER.getBytes(StandardCharsets.UTF_16))) {
            assertEquals(ORDER, Xml.extract(bytes, Xml.elementXml()));
            assertEquals(List.of(ITEM, "<p:item/>"), Xml.extract(new ByteArrayInputStream(bytes), ITEMS));
        }
    }

    @Test
    void partialCursorReadsStillReturnTheCompleteCurrentElement() {
        final String result = Xml.extract(
                ORDER, doc -> doc.child(
                        "order", order -> {
                            assertEquals("<last/>", order.child("last", Xml.elementXml()));
                            assertEquals(ORDER, order.elementXml());
                            assertTrue(order.children("p:item", Xml.elementXml()).isEmpty());
                            return order.attribute("xmlns:p", String.class);
                        }
                )
        );
        assertEquals("urn:test", result);
    }

    private static final class ItemDraft {
        String sku;
        int quantity;
        final List<String> adjustments = new ArrayList<>();
        String xml;
    }

    private record Item(String sku, int quantity, List<String> adjustments, String xml) {
    }

    @Test
    void overlappingGroupCapturesCrossStreamWindowsAndBindBeforeCommit() {
        final XmlMapping<List<Item>> mapping = Xml.mapping(ArrayList<Item>::new)
                .group(
                        "/order/item", ItemDraft::new, (order, item) ->
                                order.add(new Item(item.sku, item.quantity, List.copyOf(item.adjustments), item.xml))
                )
                .elementXml((item, xml) -> item.xml = xml)
                .attr("@sku", (item, v) -> item.sku = v.asString())
                .text("quantity", (item, v) -> item.quantity = v.asInt())
                .group("adjustment", StringBuilder::new, (item, adj) -> item.adjustments.add(adj.toString()))
                .elementXml(StringBuilder::append)
                .endGroup()
                .endGroup()
                .build(List::copyOf);
        final String adjustment = "<adjustment><!--" + "é".repeat(85_000) + "--></adjustment>";
        final String first = "<item sku='A'><quantity>2</quantity>" + adjustment + "<adjustment/></item>";
        final String second = "<item sku='B'/>";
        final String doc = "<order>" + first + second + "</order>";
        final List<Item> expected = List.of(
                new Item("A", 2, List.of(adjustment, "<adjustment/>"), first),
                new Item("B", 0, List.of(), second)
        );
        assertEquals(expected, Xml.extract(stream(doc), mapping));
        assertEquals(expected, Xml.extract(doc, mapping));
    }

    @Test
    void fragmentBudgetIncludesMarkupAndUsesTranscodedUtf8Bytes() {
        final int size = ITEM.getBytes(StandardCharsets.UTF_8).length;
        final XmlLimits exact = XmlLimits.builder().maxFragmentBytes(size).maxTextBytes(8).build();
        final XmlLimits shortLimit = XmlLimits.builder().maxFragmentBytes(size - 1).build();
        assertEquals(ITEM, Xml.extract(ITEM, exact, Xml.elementXml()));
        assertEquals(ITEM, Xml.extract(stream(ORDER), exact, ITEMS).get(0));
        assertThrows(XmlException.class, () -> Xml.extract(ITEM, shortLimit, Xml.elementXml()));
        try (var session = ITEMS.openSession(shortLimit)) {
            assertThrows(XmlException.class, () -> session.extract(stream(ORDER)));
            final String large = "<order><p:item>" + "a".repeat(200_000) + "</p:item></order>";
            assertThrows(XmlException.class, () -> session.extract(stream(large)));
            assertEquals(List.of("<p:item/>"), session.extract(stream("<order><p:item/></order>")));
        }
    }

    @Test
    void groupRelativeFragmentsRemainIntactAcrossShortReadsAndExactStreamLimit() {
        final String value = "<value>" + "🙂".repeat(18_000) + "</value>";
        final String doc = "<r><group>" + value + "<value /></group><group/></r>";
        final var mapping = Xml.mapping(ArrayList<List<String>>::new)
                .group("/r/group", ArrayList<String>::new, List::add)
                .elementXml("value", List::add)
                .endGroup()
                .build(List::copyOf);
        final byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
        final XmlLimits limits = XmlLimits.builder().maxInputBytes(bytes.length)
                .maxFragmentBytes(value.getBytes(StandardCharsets.UTF_8).length).build();
        final var input = new ByteArrayInputStream(bytes) {
            @Override
            public synchronized int read(final byte[] b, final int off, final int len) {
                return super.read(b, off, Math.min(len, 7));
            }
        };
        assertEquals(List.of(List.of(value, "<value />"), List.of()), Xml.extract(input, limits, mapping));
    }

    @Test
    void conflictingBindingsAndForeignGroupPathsFailAtBuildTime() {
        assertThrows(
                XmlException.class, () -> Xml.mapping(ArrayList<String>::new)
                        .elementXml("/r/v", List::add).text("/r/v", (d, v) -> d.add(v.asString())).build(List::copyOf)
        );
        assertThrows(
                XmlException.class, () -> Xml.mapping(ArrayList<String>::new)
                        .elementXml("/r/g", List::add)
                        .group("/r/g", StringBuilder::new, (d, g) -> d.add(g.toString())).endGroup()
                        .build(List::copyOf)
        );
    }

    @Test
    void mismatchedAndTruncatedDescendantsFailEvenInsideUnmappedContent() {
        for (final String broken : List.of(
                "<order><p:item><x><a></b></x></p:item></order>",
                "<order><p:item><x/>"
        )) {
            assertThrows(XmlException.class, () -> Xml.extract(broken, Xml.elementXml()));
            assertThrows(XmlException.class, () -> Xml.extract(stream(broken), ITEMS));
        }
    }

    @Test
    void earlyExitCompletesOpenCapturesAndRequiredFragmentsIncludeEmptyElements() {
        final var enclosing = Xml.mapping(ArrayList<String>::new)
                .elementXml("/order", List::add)
                .text("/order/id", (list, value) -> list.add(value.asString()))
                .required("/order/id").build(List::copyOf);
        final String order = "<order><id>1</id><later/></order>";
        assertEquals(List.of("1", order), Xml.extract(stream(order), enclosing));
        final var required = Xml.mapping(ArrayList<String>::new)
                .elementXml("/order/item", List::add).required("/order/item").build(List::copyOf);
        assertEquals(List.of("<item/>"), Xml.extract("<order><item/><broken", required));
    }
}
