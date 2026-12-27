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

import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Supplier;

/**
 * Extracts values from XML and validates complete documents.
 *
 * <p>With an {@link XmlExtractor}, navigate from the document cursor to
 * the root, then read its attributes and direct children in any order.
 *
 * <pre>{@code
 * record Book(String title, Integer year) {}
 *
 * XmlExtractor<Book> readBook = book -> new Book(
 *         book.value("title", String.class),
 *         book.value("year", Integer.class));
 * String xml = "<book><year>2026</year><title>Fletch</title></book>";
 * Book book = Xml.extract(xml, doc -> doc.child("book", readBook));
 * }</pre>
 *
 * <p>For known paths, use {@link #mapping} to define an {@link XmlMapping}
 * and pass it to {@link #extract(byte[], XmlMapping)} or a stream or string
 * overload. Both APIs match raw names. For example, {@code soap:Body} includes
 * the prefix, while an element in a default namespace needs only its local name.
 *
 * <h2>Input and resource use</h2>
 * <p>Encoded input supports UTF-8, US-ASCII, ISO-8859-1 and UTF-16.
 * A Java string is already decoded, so its encoding declaration is ignored
 * during extraction. Keep byte arrays unchanged for the duration of the call.
 * Streams remain open even on failure.
 *
 * <p>A document cursor buffers a stream in full before invoking the extractor
 * so it can revisit siblings. A mapping scans a sliding window and retains
 * open element captures across refills. It can invoke bindings before a later
 * read fails. See {@link XmlLimits#maxInputBytes()} for read-ahead and early
 * exit, and {@link XmlLimits#maxFragmentBytes()} for the capture budget.
 *
 * <h2>Selective extraction and validation</h2>
 * <p>Extraction uses {@link XmlLimits#defaults()} unless given explicit limits.
 * The scanner rejects DTDs it encounters and decodes predefined entities and
 * numeric character references in selected values. Skipped subtrees normally
 * receive balance checks. {@link XmlMapping.Builder#strictSkip()} also checks
 * their closing names. An extractor can return with content still unexamined.
 *
 * <p>Use {@link #validate(byte[], XmlLimits)} for namespace-aware checks
 * through the end of the document. The overloads without explicit limits
 * use {@link XmlLimits#untrustedInput()}. To check element namespace URIs,
 * supply an {@link XmlNamespacePolicy}. Validation alone produces no mapped
 * values and performs no schema or signature checks.
 *
 * <h2>Error contract</h2>
 * <p>Parse failures surface as {@link XmlException}. Diagnostic positions use
 * scanner byte offsets or SAX line and column numbers when available.
 * I/O failures while reading an
 * {@link InputStream} preserve the underlying {@code IOException} as the
 * cause. Exceptions raised by callbacks and value parsers, such as
 * {@link NumberFormatException}, propagate unchanged.
 */
public final class Xml {

    /**
     * Reusable engines, striped by thread id. An engine holds only scratch
     * buffers, so a stale slot costs one fresh allocation, never corruption;
     * nested/reentrant extractions simply take a fresh engine.
     */
    private static final AtomicReferenceArray<XmlCursorEngine> POOL = new AtomicReferenceArray<>(8);

    private Xml() {
    }

    /**
     * Validates one complete document with {@link XmlLimits#untrustedInput()}.
     *
     * @param xml encoded document bytes
     * @throws XmlException if validation fails
     * @throws NullPointerException if xml is null
     */
    public static void validate(final byte[] xml) {
        validate(xml, XmlLimits.untrustedInput());
    }

    /**
     * Validates through EOF with {@link XmlLimits#untrustedInput()}.
     *
     * @param input caller-owned stream, left open
     * @throws XmlException if validation or reading fails
     * @throws NullPointerException if input is null
     */
    public static void validate(final InputStream input) {
        validate(input, XmlLimits.untrustedInput());
    }

    /**
     * Checks one complete XML 1.0 document with namespaces and explicit resource limits.
     * DTDs and XInclude directives are forbidden. Validation performs no external
     * resolution, schema loading, transformation or signature verification.
     * Text limits cover the root's complete raw text and CDATA, including descendants.
     *
     * @param xml    encoded document bytes
     * @param limits resource limits for this document
     * @throws XmlException         on rejection, with the category available from {@link XmlException#reason()}
     * @throws NullPointerException if either argument is null
     */
    public static void validate(final byte[] xml, final XmlLimits limits) {
        new XmlValidator(limits, null).validate(Objects.requireNonNull(xml, "xml"));
    }

    /**
     * Checks a document through EOF using the same policy as {@link #validate(byte[], XmlLimits)}.
     * All supported encodings stream through a scan window.
     *
     * @param input  caller-owned stream, consumed on success and left open
     * @param limits resource limits for this document
     * @throws XmlException         on rejection or an input error
     * @throws NullPointerException if either argument is null
     */
    public static void validate(final InputStream input, final XmlLimits limits) {
        new XmlValidator(limits, null).validate(Objects.requireNonNull(input, "input"));
    }

    /**
     * Validates a complete document and checks its element namespaces against the supplied policy.
     *
     * @param xml    encoded document bytes
     * @param limits resource limits for this document
     * @param policy expected root and protected element names
     * @throws XmlException if validation fails
     * @throws NullPointerException if any argument is null
     */
    public static void validate(final byte[] xml, final XmlLimits limits, final XmlNamespacePolicy policy) {
        new XmlValidator(limits, Objects.requireNonNull(policy, "policy")).validate(Objects.requireNonNull(xml, "xml"));
    }

    /**
     * Validates through EOF and checks element namespaces as in
     * {@link #validate(byte[], XmlLimits, XmlNamespacePolicy)}.
     *
     * @param input  caller-owned stream, left open
     * @param limits resource limits for this document
     * @param policy expected root and protected element names
     * @throws XmlException if validation or reading fails
     * @throws NullPointerException if any argument is null
     */
    public static void validate(final InputStream input, final XmlLimits limits, final XmlNamespacePolicy policy) {
        new XmlValidator(limits, Objects.requireNonNull(policy, "policy")).validate(Objects.requireNonNull(
                input,
                "input"
        ));
    }

    /**
     * Selects a complete element as a literal XML string. Pass the extractor
     * to {@link XmlCursor#child} or {@link XmlCursor#children} to capture
     * subtrees, or directly to {@code extract} to capture the document element.
     * Each result includes its tags and counts against {@link XmlLimits#maxFragmentBytes()}.
     *
     * <pre>{@code
     * String root = Xml.extract("<?xml version='1.0'?><r><a/></r>", Xml.elementXml());
     * // root is "<r><a/></r>"
     * }</pre>
     *
     * @return a reusable extractor for {@link XmlCursor#elementXml()}
     */
    public static XmlExtractor<String> elementXml() {
        return XmlCursor::elementXml;
    }

    /**
     * Extracts a typed result from an XML {@link InputStream} in a single
     * forward pass.
     *
     * <p>The stream is read fully into the engine's reusable buffer and is
     * <em>not</em> closed — lifecycle stays with the caller. Character
     * encoding is auto-detected from the byte-order mark or the XML
     * declaration.
     *
     * @param <T>       the result type produced by the extractor
     * @param input     the stream to read; consumed but not closed
     * @param extractor extraction logic invoked with a cursor positioned
     *                  before the document's root element
     * @return whatever the extractor returns (possibly {@code null})
     * @throws XmlException if scanned content is malformed, a limit is exceeded, or an I/O error
     *                      occurs while reading
     * @throws NullPointerException if either argument is null
     */
    public static <T> T extract(final InputStream input, final XmlExtractor<T> extractor) {
        return extract(input, XmlLimits.defaults(), extractor);
    }

    /**
     * Extracts with explicit resource limits, buffering the stream in full.
     * The caller retains ownership of the stream; it is never closed here.
     *
     * @param <T>       result type
     * @param input     encoded XML stream
     * @param limits    immutable resource limits
     * @param extractor extraction logic, starting before the document element
     * @return the extractor's result, possibly null
     * @throws XmlException         if a limit is exceeded, scanned content is malformed or reading fails
     * @throws NullPointerException if any argument is null
     */
    public static <T> T extract(final InputStream input, final XmlLimits limits, final XmlExtractor<T> extractor) {
        Objects.requireNonNull(extractor, "extractor");
        Objects.requireNonNull(limits, "limits");
        final XmlCursorEngine engine = take();
        try {
            engine.limits = limits;
            return engine.extract(input, extractor);
        } finally {
            release(engine);
        }
    }

    /**
     * Extracts a typed result from an XML {@code String} in a single forward
     * pass.
     *
     * <p>Prefer the {@code byte[]} or {@link InputStream} overloads when
     * reading from files or the network to avoid an intermediate
     * {@code String} allocation.
     *
     * @param <T>       the result type produced by the extractor
     * @param xml       the XML document text
     * @param extractor extraction logic invoked with a cursor positioned
     *                  before the document's root element
     * @return whatever the extractor returns (possibly {@code null})
     * @throws XmlException if scanned content is malformed or a resource limit is exceeded
     * @throws NullPointerException if either argument is null
     */
    public static <T> T extract(final String xml, final XmlExtractor<T> extractor) {
        return extract(xml, XmlLimits.defaults(), extractor);
    }

    /**
     * Extracts with explicit resource limits. Input size is measured as UTF-8
     * bytes before the encoded array is allocated.
     *
     * @param <T>       result type
     * @param xml       XML text
     * @param limits    immutable resource limits
     * @param extractor extraction logic, starting before the document element
     * @return the extractor's result, possibly null
     * @throws XmlException         if a limit is exceeded or scanned content is malformed
     * @throws NullPointerException if any argument is null
     */
    public static <T> T extract(final String xml, final XmlLimits limits, final XmlExtractor<T> extractor) {
        Objects.requireNonNull(extractor, "extractor");
        Objects.requireNonNull(limits, "limits");
        final XmlCursorEngine engine = take();
        try {
            engine.limits = limits;
            return engine.extract(xml, extractor);
        } finally {
            release(engine);
        }
    }

    /**
     * Extracts a typed result from a raw XML byte array in a single forward
     * pass. Encoding is auto-detected from the byte-order mark or the XML
     * declaration. UTF-8 documents are scanned in place.
     *
     * @param <T>       the result type produced by the extractor
     * @param bytes     the encoded XML document
     * @param extractor extraction logic invoked with a cursor positioned
     *                  before the document's root element
     * @return whatever the extractor returns (possibly {@code null})
     * @throws XmlException if scanned content is malformed or a resource limit is exceeded
     * @throws NullPointerException if either argument is null
     */
    public static <T> T extract(final byte[] bytes, final XmlExtractor<T> extractor) {
        return extract(bytes, XmlLimits.defaults(), extractor);
    }

    /**
     * Extracts with explicit resource limits. The entire array's byte length is
     * checked before parsing, even if the extractor returns early.
     *
     * @param <T>       result type
     * @param bytes     encoded XML document
     * @param limits    immutable resource limits
     * @param extractor extraction logic, starting before the document element
     * @return the extractor's result, possibly null
     * @throws XmlException         if a limit is exceeded or scanned content is malformed
     * @throws NullPointerException if any argument is null
     */
    public static <T> T extract(final byte[] bytes, final XmlLimits limits, final XmlExtractor<T> extractor) {
        Objects.requireNonNull(extractor, "extractor");
        Objects.requireNonNull(limits, "limits");
        final XmlCursorEngine engine = take();
        try {
            engine.limits = limits;
            return engine.extract(bytes, extractor);
        } finally {
            release(engine);
        }
    }

    /**
     * Starts a declarative extraction {@link XmlMapping mapping} — the push-style
     * counterpart to the cursor. A mapping declares every wanted value up front
     * as a path and fills a mutable draft in a single order-independent pass;
     * compile it once as a {@code static final} constant and run it with
     * {@link #extract(byte[], XmlMapping)}.
     *
     * @param <D>           the draft type accumulated while reading a document
     * @param draftSupplier creates one fresh draft per extracted document
     * @return a builder to declare paths on
     * @throws NullPointerException if draftSupplier is null
     */
    public static <D> XmlMapping.Builder<D> mapping(final Supplier<D> draftSupplier) {
        return XmlMapping.builder(draftSupplier);
    }

    /**
     * Runs a compiled {@link XmlMapping} against a raw XML byte array. Encoding is
     * auto-detected from the byte-order mark or the XML declaration; UTF-8
     * documents are scanned in place with zero copying.
     *
     * @param <T>     the result type produced by the mapping's finisher
     * @param bytes   the encoded XML document
     * @param mapping the compiled extraction mapping
     * @return the finisher's result, possibly {@code null}
     * @throws XmlException if scanned content is malformed or a resource limit is exceeded
     * @throws NullPointerException if either argument is null
     */
    public static <T> T extract(final byte[] bytes, final XmlMapping<T> mapping) {
        return extract(bytes, XmlLimits.defaults(), mapping);
    }

    /**
     * Runs a mapping with explicit limits, checking the entire array's byte
     * length before parsing, even if the mapping exits early.
     *
     * @param <T>     result type
     * @param bytes   encoded XML document
     * @param limits  immutable resource limits
     * @param mapping compiled mapping with callbacks suitable for the calling thread
     * @return the mapping finisher's result, possibly {@code null}
     * @throws XmlException         if a limit is exceeded or scanned content is malformed
     * @throws NullPointerException if any argument is null
     */
    public static <T> T extract(final byte[] bytes, final XmlLimits limits, final XmlMapping<T> mapping) {
        Objects.requireNonNull(mapping, "mapping");
        Objects.requireNonNull(limits, "limits");
        return mapping.extract(bytes, limits);
    }

    /**
     * Runs a compiled {@link XmlMapping} against an XML {@code String}. Prefer the
     * {@code byte[]} or {@link InputStream} overloads when reading from files
     * or the network to avoid an intermediate {@code String} allocation.
     *
     * @param <T>     the result type produced by the mapping's finisher
     * @param xml     the XML document text
     * @param mapping the compiled extraction mapping
     * @return the finisher's result, possibly {@code null}
     * @throws XmlException if scanned content is malformed or a resource limit is exceeded
     * @throws NullPointerException if either argument is null
     */
    public static <T> T extract(final String xml, final XmlMapping<T> mapping) {
        return extract(xml, XmlLimits.defaults(), mapping);
    }

    /**
     * Runs a mapping with explicit limits. Input size is measured as UTF-8
     * bytes before the encoded array is allocated.
     *
     * @param <T>     result type
     * @param xml     XML text
     * @param limits  immutable resource limits
     * @param mapping compiled mapping with callbacks suitable for the calling thread
     * @return the mapping finisher's result, possibly {@code null}
     * @throws XmlException         if a limit is exceeded or scanned content is malformed
     * @throws NullPointerException if any argument is null
     */
    public static <T> T extract(final String xml, final XmlLimits limits, final XmlMapping<T> mapping) {
        Objects.requireNonNull(mapping, "mapping");
        Objects.requireNonNull(limits, "limits");
        return mapping.extract(xml, limits);
    }

    /**
     * Runs a compiled {@link XmlMapping} against an XML {@link InputStream}.
     * All supported encodings use a sliding window. Bindings can run before
     * a subsequent input error. The caller owns and closes the stream.
     * See {@link XmlLimits#maxInputBytes()} for early exit and read-ahead.
     *
     * @param <T>     the result type produced by the mapping's finisher
     * @param input   caller-owned stream, possibly read only in part
     * @param mapping the compiled extraction mapping
     * @return the finisher's result, possibly {@code null}
     * @throws XmlException if scanned content is malformed, a limit is exceeded, or an I/O error
     *                      occurs while reading
     * @throws NullPointerException if either argument is null
     */
    public static <T> T extract(final InputStream input, final XmlMapping<T> mapping) {
        return extract(input, XmlLimits.defaults(), mapping);
    }

    /**
     * Runs a mapping with explicit limits. See {@link XmlLimits#maxInputBytes()}
     * for the input budget, read-ahead and early-exit contract. The stream is
     * never closed here.
     *
     * @param <T>     result type
     * @param input   encoded XML stream
     * @param limits  immutable resource limits
     * @param mapping compiled mapping with callbacks suitable for the calling thread
     * @return the mapping finisher's result, possibly {@code null}
     * @throws XmlException         if a limit is exceeded, scanned content is malformed or reading fails
     * @throws NullPointerException if any argument is null
     */
    public static <T> T extract(final InputStream input, final XmlLimits limits, final XmlMapping<T> mapping) {
        Objects.requireNonNull(mapping, "mapping");
        Objects.requireNonNull(limits, "limits");
        return mapping.extract(input, limits);
    }

    private static XmlCursorEngine take() {
        final int slot = (int) Thread.currentThread().getId() & 7;
        final XmlCursorEngine engine = POOL.getAndSet(slot, null);
        return engine != null ? engine : new XmlCursorEngine();
    }

    private static void release(final XmlCursorEngine engine) {
        engine.trimForReuse();
        POOL.set((int) Thread.currentThread().getId() & 7, engine);
    }
}
