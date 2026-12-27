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
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * The engine behind the {@link XmlCursor} API: one reusable scanning context
 * per extraction, driven pull-style by {@link XmlCursorImpl}.
 *
 * <p>A document cursor buffers its entire input for replay. A cursor invoked
 * by {@link XmlMapping.Builder#element} borrows the normalized range of a
 * complete element for the callback. Both keep recorded spans stable.
 *
 * <p>Engines are pooled by {@link Xml}; an engine serves one extraction at a
 * time and is not thread-safe.
 */
final class XmlCursorEngine extends ByteScanner {

    /** First name byte of the most recent live match, valid until the next lookup. */
    int hitS;
    /** Exclusive end of the matched name, also the start of the attribute region. */
    int hitE;
    /** Index of the closing {@code >} of the matched start tag. */
    int hitGt;
    /** Whether the last live match ends with {@code />}. */
    boolean hitSelfClose;
    private XmlCursorImpl.PendingSpans firstPending;
    private boolean pendingInUse;
    private String encodedName;
    private byte[] encodedBytes;

    /**
     * Supplies independent sibling storage to a cursor that scanned past a child.
     * Only the first such request in an extraction can reuse the engine's storage.
     *
     * @return an empty set of pending sibling spans
     */
    XmlCursorImpl.PendingSpans pendingSpans() {
        if (pendingInUse) {
            return new XmlCursorImpl.PendingSpans();
        }
        pendingInUse = true;
        if (firstPending == null) {
            firstPending = new XmlCursorImpl.PendingSpans();
        }
        return firstPending;
    }

    /**
     * Encodes a requested name, reusing the last result for the same string instance.
     *
     * @param name raw name including any prefix
     * @return engine-owned UTF-8 bytes for comparison
     */
    byte[] nameBytes(final String name) {
        if (name != encodedName) {
            encodedBytes = name.getBytes(StandardCharsets.UTF_8);
            encodedName = name;
        }
        return encodedBytes;
    }

    /** Creates a cursor engine with the default initial stream buffer. */
    XmlCursorEngine() {
        super(DEFAULT_WINDOW);
    }

    /**
     * Prepares a stable document view, detecting the byte encoding.
     *
     * @param <T>       result type
     * @param bytes     encoded document, borrowed for the call
     * @param extractor callback starting before the document element
     * @return the callback result, possibly {@code null}
     * @throws XmlException if the input cannot be read within the configured limits
     */
    <T> T extract(final byte[] bytes, final XmlExtractor<T> extractor) {
        Objects.requireNonNull(bytes, "bytes");
        try {
            prepare(bytes, bytes.length, true);
            return go(extractor);
        } finally {
            releaseSource();
        }
    }

    /**
     * Encodes the entire string as UTF-8 for random access during replay.
     *
     * @param <T>       result type
     * @param xml       decoded document text
     * @param extractor callback starting before the document element
     * @return the callback result, possibly {@code null}
     * @throws XmlException if the input cannot be read within the configured limits
     */
    <T> T extract(final String xml, final XmlExtractor<T> extractor) {
        Objects.requireNonNull(xml, "xml");
        try {
            prepareString(xml);
            return go(extractor);
        } finally {
            releaseSource();
        }
    }

    /**
     * Buffers the entire input before invoking the document extractor.
     *
     * @param <T>       result type
     * @param input     caller-owned stream, left open
     * @param extractor callback starting before the document element
     * @return the callback result, possibly {@code null}
     * @throws XmlException if the input cannot be read within the configured limits
     */
    <T> T extract(final InputStream input, final XmlExtractor<T> extractor) {
        Objects.requireNonNull(input, "input");
        try {
            beginStream(input);
            drainFully();
            prepare(b, n, true);
            return go(extractor);
        } finally {
            releaseSource();
        }
    }

    private <T> T go(final XmlExtractor<T> extractor) {
        return go(extractor, false);
    }

    /**
     * Runs a cursor directly on an already scanned element. The fragment's
     * original input size was checked by the mapping engine. The cursor borrows
     * the normalized range only until the extractor returns.
     *
     * @param <T>       extractor result type
     * @param bytes     stable buffer containing the complete element
     * @param start     index of the opening angle bracket
     * @param end       exclusive end of the element
     * @param budget    limits for navigation within the fragment
     * @param extractor callback starting on the selected element
     * @return the callback result, possibly {@code null}
     * @throws XmlException if the element cannot be read within the supplied limits
     */
    <T> T extractElement(
            final byte[] bytes, final int start, final int end, final XmlLimits budget,
            final XmlExtractor<T> extractor
    ) {
        try {
            limits = budget;
            prepareRange(bytes, start, end);
            return go(extractor, true);
        } finally {
            releaseSource();
            trimForReuse();
        }
    }

    private <T> T go(final XmlExtractor<T> extractor, final boolean element) {
        final XmlCursorImpl.Ctx ctx = new XmlCursorImpl.Ctx();
        ctx.pos = scanFrom;
        final XmlCursorImpl root = new XmlCursorImpl(this, ctx);
        ctx.owner = root;
        try {
            return element ? root.documentElement(extractor) : extractor.extract(root);
        } finally {
            if (pendingInUse) {
                if (!firstPending.resetForReuse()) {
                    firstPending = null;
                }
                pendingInUse = false;
            }
            encodedName = null;
            encodedBytes = null;
        }
    }
}
