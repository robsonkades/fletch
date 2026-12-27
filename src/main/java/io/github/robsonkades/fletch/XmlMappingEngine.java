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
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Executes one compiled {@link XmlMapping} at a time on a single worker.
 * The scanner advances over the input while a state stack tracks the matched
 * path and a separate draft stack tracks open groups. Attribute callbacks
 * run at the start tag. A complete element binds before its group commits.
 *
 * <p>UTF-8 arrays are scanned in place. Strings use reusable UTF-8 storage.
 * On streams, a sliding window retains incomplete tokens and a shared
 * prefix buffer preserves open captures across refills. Captures are bounded
 * by {@link XmlLimits#maxFragmentBytes()}. Additional storage depends on
 * nesting, selected values, drafts and the optional canonical string cache.
 *
 * <p>Unmatched subtrees normally receive balance checks. Strict skipping
 * and open captures also require matching names in those subtrees.
 * A satisfied {@link XmlMapping.Builder#required} condition permits exit
 * after the current step and any outstanding captures.
 *
 * <h2>Encodings</h2>
 * <p>UTF-8 and US-ASCII are scanned natively. ISO-8859-1 (detected from the
 * XML declaration) and UTF-16 (detected from the byte-order mark or a
 * {@code 3C 00}/{@code 00 3C} prefix) are transcoded incrementally on streams.
 * Other encodings are rejected.
 *
 * @param <T> the mapping's result type
 */
final class XmlMappingEngine<T> extends ByteScanner {

    // Canonicalization cache for XmlValue.asCanonical(): open-addressed,
    // bounded, lazily allocated so mappings that never canonicalize pay nothing.
    private static final int CANON_INITIAL_SIZE = 16;
    private static final int CANON_MAX_SIZE = 1024;
    private static final int CANON_MAX_LEN = 64;
    private static final int CANON_PROBES = 8;
    private final XmlMapping<T> mapping;
    private final Val val = new Val();
    private XmlCursorEngine elementCursor;
    // Matched-container state stack; stack[0] is the synthetic document state.
    private int[] stack = new int[32];
    // Absolute starts, indexed by matched depth, only for mappings capturing XML.
    private long[] fragmentStarts;
    // Draft stack: drafts[0] is the document draft, deeper entries are open groups.
    private Object[] drafts = new Object[8];
    private int draftTop;
    private long bound;
    private boolean done;
    private long[] canonHash;
    private byte[][] canonBytes;
    private String[] canonVal;
    private int canonCount;

    /**
     * Creates a worker for a single compiled definition with the default window.
     *
     * @param mapping tables and callbacks shared by all extractions on this engine
     */
    XmlMappingEngine(final XmlMapping<T> mapping) {
        this(mapping, DEFAULT_WINDOW);
    }

    /**
     * Sets the initial stream window size so tests can force token boundaries.
     *
     * @param mapping compiled definition
     * @param window  requested initial size in bytes, with a minimum of 16
     */
    XmlMappingEngine(final XmlMapping<T> mapping, final int window) {
        super(window);
        this.mapping = mapping;
        if (mapping.attrHash.length > 0) {
            attributeValues = new int[16];
        }
        if (mapping.stateFragment != null) {
            fragmentStarts = new long[stack.length];
        }
        this.strictSkip = mapping.strictSkip;
    }

    // ------------------------------------------------------------------ entry points

    /**
     * Extracts from a raw XML document. Encoding is detected from the
     * byte-order mark or the XML declaration; UTF-8 input is scanned in
     * place with zero copying.
     *
     * @param xml the encoded document
     * @return the mapping's result
     * @throws XmlException if scanned content is malformed or a limit is exceeded
     */
    public T extract(final byte[] xml) {
        Objects.requireNonNull(xml, "xml");
        try {
            prepare(xml, xml.length, true);
            return run(scanFrom);
        } finally {
            clearExtraction();
        }
    }

    /**
     * Extracts from an XML string. The text is encoded to UTF-8 once; any
     * encoding pseudo-attribute in the XML declaration is ignored, as the
     * content is already decoded.
     *
     * @param xml the document text
     * @return the mapping's result
     * @throws XmlException if scanned content is malformed or a limit is exceeded
     */
    public T extract(final String xml) {
        Objects.requireNonNull(xml, "xml");
        try {
            prepareString(xml);
            return run(scanFrom);
        } finally {
            clearExtraction();
        }
    }

    /**
     * Extracts from a stream, processing it through the engine's sliding
     * window. The scanner retains the current token and any open XML
     * fragment. The stream is <em>not</em> closed — lifecycle stays
     * with the caller. ISO-8859-1 and UTF-16 streams are transcoded on refill.
     *
     * @param xml caller-owned stream, subject to {@link XmlLimits#maxInputBytes()}
     * @return the mapping's result
     * @throws XmlException if scanning, a limit check or an input operation fails
     */
    public T extract(final InputStream xml) {
        Objects.requireNonNull(xml, "xml");
        try {
            beginEncodedStream(xml);
            return run(scanFrom);
        } finally {
            clearExtraction();
        }
    }

    // ------------------------------------------------------------------ fused scan loop

    private void clearExtraction() {
        releaseSource();
        val.set(null, 0, 0);
        Arrays.fill(drafts, null);
    }

    /**
     * Scans until EOF or a satisfied early-exit condition with no open capture.
     * At normal EOF the stack must be empty and one root must have been seen.
     *
     * @param i scan start in the initial window
     * @return the result of finishing the document draft
     */
    private T run(int i) {
        done = false;
        bound = 0;
        draftTop = 0;
        drafts[0] = mapping.rootDraft.get();
        stack[0] = 0;
        int sp = 0;
        boolean rootSeen = false;

        while (true) {
            int lt = Swar.memchr(b, i, n, '<');
            while (lt < 0) {
                final int sh = more(n);           // scanned content is dead here
                if (sh < 0) {
                    if (sp != 0) {
                        throw fail("Unexpected end of document", n);
                    }
                    if (!rootSeen) {
                        throw fail("No root element found", 0);
                    }
                    return mapping.finisher.apply(drafts[0]);
                }
                i = 0;
                lt = Swar.memchr(b, i, n, '<');
            }
            i = lt;
            while (i + 2 > n) {
                final int sh = more(i);
                if (sh < 0) {
                    throw fail("Unexpected end of document", i);
                }
                i -= sh;
            }
            final int c = b[i + 1] & 0xFF;
            if (c == '/') {
                int s, e, nx;
                while (true) {
                    s = i + 2;
                    e = nameEnd(s);
                    if (e < n) {
                        nx = closeAngleOr(e);
                        if (nx >= 0) {
                            break;
                        }
                    }
                    final int sh = more(i);
                    if (sh < 0) {
                        throw fail("Malformed end tag", i);
                    }
                    i -= sh;
                }
                final int st = stack[sp];
                if (sp == 0 || !nameMatches(mapping.blob, mapping.stateNameOff[st], mapping.stateNameLen[st], s, e)) {
                    throw fail("Mismatched end tag", i);
                }
                final int g = mapping.stateGroup[st];
                if (mapping.stateFragment != null && mapping.stateFragment[st] >= 0) {
                    bindFragment(st, fragmentStarts[sp], nx);
                }
                if (g >= 0) {
                    commitGroup(g);
                }
                sp--;
                i = nx;
            } else if (c == '?') {
                i = skipPi(i);
            } else if (c == '!') {
                i = bang(i);
            } else {
                if (sp == 0 && rootSeen) {
                    throw fail("Multiple root elements", i);
                }
                int s, e, gt;
                while (true) {
                    s = i + 1;
                    e = nameEnd(s);
                    if (e < n) {
                        if (e == s) {
                            throw fail("Invalid markup", i);
                        }
                        gt = tagEndOr(e);
                        if (gt >= 0) {
                            break;
                        }
                    }
                    final int sh = more(i);
                    if (sh < 0) {
                        throw fail("Unterminated start tag", i);
                    }
                    i -= sh;
                }
                checkElement(sp + 1, i);
                if (sp == 0) {
                    rootSeen = true;
                }
                final long h = Swar.hash(b, s, e - s);
                final int t = mapping.transition(stack[sp], h, b, s, e - s);
                final boolean selfClose = b[gt - 1] == '/';
                if (t < 0) {
                    i = selfClose ? gt + 1 : skipSubtree(gt + 1, s, e, sp + 1);
                } else {
                    final int g = mapping.stateGroup[t];
                    final boolean capture = mapping.stateFragment != null && mapping.stateFragment[t] >= 0;
                    final long start = base + i;
                    if (capture && fragmentStart < 0) {
                        fragmentStart = start;
                    }
                    if (g >= 0) {
                        beginGroup(g);
                    }
                    if (mapping.attrCount[t] != 0) {
                        bindAttrs(t);
                    }
                    if (selfClose) {
                        if (capture) {
                            bindFragment(t, start, gt + 1);
                        }
                        if (g >= 0) {
                            commitGroup(g);
                        }
                        i = gt + 1;
                    } else if (mapping.stateText[t] >= 0) {
                        i = leaf(t, mapping.stateText[t], gt + 1, sp + 1);
                    } else {
                        if (++sp == stack.length) {
                            stack = Arrays.copyOf(stack, sp << 1);
                            if (fragmentStarts != null) {
                                fragmentStarts = Arrays.copyOf(fragmentStarts, stack.length);
                            }
                        }
                        stack[sp] = t;
                        if (capture) {
                            fragmentStarts[sp] = start;
                        }
                        i = gt + 1;
                    }
                }
            }
            if (done && fragmentStart < 0) {
                finishTranscoding();
                break;
            }
        }
        return mapping.finisher.apply(drafts[0]);
    }

    // ------------------------------------------------------------------ groups and binding

    private void bindFragment(final int state, final long start, final int end) {
        selectFragment(start, end);
        if (fragmentStart == start) {
            fragmentStart = -1;
        }
        bind(mapping.stateFragment[state], valA, valS, valE);
    }

    private void beginGroup(final int g) {
        if (++draftTop == drafts.length) {
            drafts = Arrays.copyOf(drafts, draftTop << 1);
        }
        drafts[draftTop] = mapping.groupDraft[g].get();
        bound &= ~mapping.groupReset[g];
    }

    private void commitGroup(final int g) {
        final Object child = drafts[draftTop];
        drafts[draftTop--] = null;
        mapping.groupCommit[g].accept(drafts[draftTop], child);
    }

    private void bind(final int f, final byte[] arr, final int s, final int e) {
        final long bit = 1L << f;
        if ((mapping.onceMask & bit) != 0 && (bound & bit) != 0) {
            return;
        }
        val.set(arr, s, e);
        mapping.bindings[f].bind(drafts[draftTop], val);
        bound |= bit;
        final long req = mapping.requiredMask;
        if (req != 0 && (bound & req) == req && draftTop == 0) {
            done = true;
        }
    }

    /**
     * Reads a matched leaf element's text through the shared scanner and
     * binds it when non-blank, returning the index just past the end tag.
     */
    private int leaf(final int t, final int f, final int start, final int depth) {
        final int nx = readLeafText(mapping.blob, mapping.stateNameOff[t], mapping.stateNameLen[t], start, depth);
        if (valS < valE) {
            bind(f, valA, valS, valE);
        }
        return nx;
    }

    // ------------------------------------------------------------------ attributes

    /**
     * Reuse the validated offsets from tagEndOr, in source order.
     */
    private void bindAttrs(final int state) {
        int remaining = mapping.attrCount[state];
        for (int i = 0; i < attributeEnd && remaining > 0; i += 2) {
            final int as = attributeSpans[i];
            final int len = attributeSpans[i + 1] - as;
            final int field = mapping.attribute(state, Swar.hash(b, as, len), b, as, len);
            if (field >= 0) {
                final int vs = attributeValues[i];
                final int ve = attributeValues[i + 1];
                if (ve > vs) {
                    bindAttrValue(field, vs, ve);
                }
                remaining--;
            }
        }
    }

    private void bindAttrValue(final int f, final int vs, final int ve) {
        checkTextSize(ve - vs, vs);
        validateXmlBytes(vs, ve, false);
        if (attrDirty(vs, ve)) {
            cookAttrValue(vs, ve);
            bind(f, cook, 0, cookLen);
        } else {
            bind(f, b, vs, ve);
        }
    }

    /**
     * Returns a {@code String} for {@code a[s, e)}, deduplicated through the
     * engine cache. Hash hits verify the stored bytes, so a collision costs
     * a probe, never a wrong value; a full probe window or an oversized
     * value falls back to a fresh {@code String}.
     */
    private String canonical(final byte[] a, final int s, final int e) {
        final int len = e - s;
        if (len > CANON_MAX_LEN) {
            return new String(a, s, len, StandardCharsets.UTF_8);
        }
        if (canonVal == null) {
            canonHash = new long[CANON_INITIAL_SIZE];
            canonBytes = new byte[CANON_INITIAL_SIZE][];
            canonVal = new String[CANON_INITIAL_SIZE];
        }
        // Mix the fingerprint locally so short values use more than their first byte.
        final long h = Long.rotateRight(Swar.hash(a, s, len) * 0x9E3779B97F4A7C15L, 32);
        while (true) {
            final int size = canonVal.length;
            final int mask = size - 1;
            int idx = (int) h & mask;
            for (int probe = 0; probe < CANON_PROBES; probe++) {
                final String hit = canonVal[idx];
                if (hit == null) {
                    if (size < CANON_MAX_SIZE && canonCount >= size / 2) {
                        break;
                    }
                    canonHash[idx] = h;
                    canonBytes[idx] = Arrays.copyOfRange(a, s, e);
                    canonVal[idx] = new String(a, s, len, StandardCharsets.UTF_8);
                    canonCount++;
                    return canonVal[idx];
                }
                if (canonHash[idx] == h && canonBytes[idx].length == len
                        && Arrays.equals(canonBytes[idx], 0, len, a, s, e)) {
                    return hit;
                }
                idx = (idx + 1) & mask;
            }
            if (size == CANON_MAX_SIZE) {
                return new String(a, s, len, StandardCharsets.UTF_8);
            }
            growCanonicalCache();
        }
    }

    private void growCanonicalCache() {
        final long[] oldHash = canonHash;
        final byte[][] oldBytes = canonBytes;
        final String[] oldVal = canonVal;
        final int oldMask = oldVal.length - 1;
        final int size = oldVal.length << 1;
        final long[] hashes = new long[size];
        final byte[][] bytes = new byte[size][];
        final String[] values = new String[size];
        // Below the maximum size, occupancy never exceeds one half. Start
        // after a hole to preserve cluster order, including wraparound;
        // doubling then cannot increase an existing entry's probe distance.
        int start = 0;
        while (oldVal[start] != null) {
            start++;
        }
        for (int offset = 1; offset <= oldVal.length; offset++) {
            final int from = (start + offset) & oldMask;
            if (oldVal[from] == null) {
                continue;
            }
            int to = (int) oldHash[from] & (size - 1);
            while (values[to] != null) {
                to = (to + 1) & (size - 1);
            }
            hashes[to] = oldHash[from];
            bytes[to] = oldBytes[from];
            values[to] = oldVal[from];
        }
        canonHash = hashes;
        canonBytes = bytes;
        canonVal = values;
    }

    // ------------------------------------------------------------------ value flyweight

    /**
     * Adapts an extractor to the internal fragment callback. Only this engine
     * may invoke the adapter, using its own value view over the captured bytes.
     *
     * @param <D>       type of the receiving draft
     * @param <V>       extractor result type
     * @param extractor reads the captured element with a scoped cursor
     * @param binding   receives the draft and extractor result, including {@code null}
     * @return a binding that borrows the engine's cursor for the callback
     */
    static <D, V> XmlBinding<D> elementBinding(final XmlExtractor<V> extractor, final BiConsumer<D, V> binding) {
        return (draft, value) -> binding.accept(draft, ((XmlMappingEngine<?>.Val) value).element(extractor));
    }

    /**
     * Reuses one byte range for successive binding calls. A fragment extractor
     * borrows this range until its callback returns. Retaining the view would
     * expose subsequent values or a released input.
     */
    private final class Val implements XmlValue {

        private byte[] a;
        private int s;
        private int e;

        void set(final byte[] arr, final int start, final int end) {
            this.a = arr;
            this.s = start;
            this.e = end;
        }

        <V> V element(final XmlExtractor<V> extractor) {
            if (elementCursor == null) {
                elementCursor = new XmlCursorEngine();
            }
            return elementCursor.extractElement(a, s, e, limits, extractor);
        }

        @Override
        public String asString() {
            return new String(a, s, e - s, StandardCharsets.UTF_8);
        }

        @Override
        public <V> V as(final Class<V> type) {
            if (type == LocalDate.class) {
                return TypeConverter.convert(a, s, e, type);
            }
            return XmlValue.super.as(type);
        }

        @Override
        public String asCanonical() {
            return canonical(a, s, e);
        }

        @Override
        public long asLong() {
            return TypeConverter.parseLong(a, s, e);
        }

        @Override
        public int asInt() {
            return TypeConverter.parseInt(a, s, e);
        }

        @Override
        public double asDouble() {
            return Double.parseDouble(asString());
        }

        @Override
        public BigDecimal asDecimal() {
            return TypeConverter.parseDecimal(a, s, e);
        }

        @Override
        public boolean asBoolean() {
            return TypeConverter.parseBoolean(a, s, e);
        }

        @Override
        public Instant asInstant() {
            return TypeConverter.parseInstant(a, s, e);
        }

        @Override
        public <E extends Enum<E>> E asEnum(final Class<E> type) {
            return Enum.valueOf(type, asString());
        }
    }
}
