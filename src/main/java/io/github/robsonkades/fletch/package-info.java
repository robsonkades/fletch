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
/**
 * Extracts Java values from XML and checks complete XML documents.
 *
 * <h2>Choosing an entry point</h2>
 * <ul>
 *   <li>Use an {@link io.github.robsonkades.fletch.XmlExtractor} to navigate
 *       direct children with an {@link io.github.robsonkades.fletch.XmlCursor}.
 *       The outer cursor starts before the root. Reading children out of order
 *       replays saved byte ranges, so a document cursor buffers the entire input.</li>
 *   <li>Use {@link io.github.robsonkades.fletch.Xml#mapping} to compile paths into
 *       an {@link io.github.robsonkades.fletch.XmlMapping}. On streams, the mapping
 *       can deliver records as their closing tags arrive. An
 *       {@link io.github.robsonkades.fletch.XmlBinding} must read its
 *       {@link io.github.robsonkades.fletch.XmlValue} during the callback.</li>
 *   <li>Use {@link io.github.robsonkades.fletch.XmlMapping.Builder#element} to run
 *       a cursor on each complete matching element within a mapping. To retain
 *       the markup itself, use {@link io.github.robsonkades.fletch.Xml#elementXml()}
 *       or {@link io.github.robsonkades.fletch.XmlMapping.Builder#elementXml}.</li>
 * </ul>
 *
 * <p>Both examples read the same two quantities in document order.
 * <pre>{@code
 * String xml = "<order><item qty='2'/><item qty='5'/></order>";
 * XmlExtractor<Integer> quantity = item -> item.attribute("qty", Integer.class);
 * List<Integer> quantities = Xml.extract(xml,
 *         doc -> doc.child("order", order -> order.children("item", quantity)));
 *
 * XmlMapping<List<Integer>> mapping = Xml.mapping(ArrayList<Integer>::new)
 *         .element("/order/item", quantity, List::add)
 *         .build(List::copyOf);
 * List<Integer> mapped = Xml.extract(xml, mapping);
 * }</pre>
 *
 * <h2>Input and lifetime</h2>
 * <p>{@link io.github.robsonkades.fletch.Xml} accepts text, byte arrays and
 * caller-owned streams for extraction. Keep input bytes stable during the call
 * and close streams yourself. Share a compiled mapping when its callbacks are
 * safe to invoke concurrently. For a batch, open one
 * {@link io.github.robsonkades.fletch.XmlMappingSession} per worker thread.
 *
 * <h2>Validation and limits</h2>
 * <p>Extraction matches literal names, including prefixes, and checks only
 * the content it scans. For a namespace-aware XML 1.0 check through the end of
 * the document, call {@link io.github.robsonkades.fletch.Xml#validate(byte[])}.
 * An optional {@link io.github.robsonkades.fletch.XmlNamespacePolicy} constrains
 * the root and selected element names. Validation consumes its input, so keep
 * the same bytes or reopen the source for a subsequent extraction.
 *
 * <p>Extraction uses {@link io.github.robsonkades.fletch.XmlLimits#defaults()}
 * unless given explicit limits. Validation defaults to
 * {@link io.github.robsonkades.fletch.XmlLimits#untrustedInput()}.
 * Parsing, resource and input failures raise
 * {@link io.github.robsonkades.fletch.XmlException}. Application callbacks
 * and Java value parsers can throw their own exceptions.
 */
package io.github.robsonkades.fletch;
