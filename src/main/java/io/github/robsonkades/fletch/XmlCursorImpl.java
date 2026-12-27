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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Order-tolerant {@link XmlCursor} implemented directly over the byte-level
 * scanning engine ({@link XmlCursorEngine}).
 *
 * <h2>Order tolerance by span capture</h2>
 * <p>The document or selected fragment stays available during extraction.
 * Skipped siblings are remembered as four {@code int}s for the name span and
 * links in document order. Larger sets get a lazy name index. A later request
 * replays the matching bytes. In-order reads need no pending storage.
 *
 * <h2>Scope model</h2>
 * <p>A cursor reads the content of one element (its <em>scope</em>). Live
 * cursors share the engine's single forward position through a {@link Ctx};
 * a replayed child gets its own {@code Ctx} over the buffered span, so replay
 * never disturbs the live scan. The start tag's spans are kept for
 * {@link #attribute} (parsed lazily on first request) and {@link #name}.
 *
 * <p>After a live child extractor returns, the parent drains whatever the
 * extractor left unread — at skip speed — so the parent always resumes at
 * the next sibling. The scope's end tag is verified against the element name
 * (complete byte comparison); content skipped inside unread subtrees is balance-checked
 * only.
 */
final class XmlCursorImpl implements XmlCursor {

    private static final int MISS = -2;
    private static final int LIVE = -1;
    private static final String[] DOCUMENT_ELEMENT = new String[0];
    private final XmlCursorEngine eng;
    private final Ctx ctx;
    private final int depth;
    // Start-tag identity: name span (nameS < 0 marks the synthetic root
    // cursor) and attribute region. End tags compare the complete name span.
    private final int nameS;
    private final int nameE;
    private final int attrS;
    private final int attrE;
    /**
     * Allocated only when a request scans past a sibling.
     */
    private PendingSpans pending;
    /**
     * Stops the live search. A miss can leave pending siblings available for replay.
     */
    private boolean closed;
    /**
     * True once this element's own end tag was consumed from its context.
     */
    private boolean endConsumed;
    /**
     * Root cursor only: a second top-level element is a hard error.
     */
    private boolean rootElementSeen;
    private String tag;

    /**
     * Root cursor, positioned before the document element.
     *
     * @param eng scanner holding a stable document or captured element
     * @param ctx live scan position for this extraction
     */
    XmlCursorImpl(final XmlCursorEngine eng, final Ctx ctx) {
        this.eng = eng;
        this.ctx = ctx;
        this.depth = 0;
        this.nameS = -1;
        this.nameE = -1;
        this.attrS = 0;
        this.attrE = 0;
    }

    /**
     * Element cursor, positioned just after the element's start tag.
     */
    private XmlCursorImpl(
            final XmlCursorEngine eng, final Ctx ctx, final int nameS, final int nameE,
            final int attrS, final int attrE, final boolean selfClosed, final int depth
    ) {
        this.eng = eng;
        this.ctx = ctx;
        this.depth = depth;
        this.nameS = nameS;
        this.nameE = nameE;
        this.attrS = attrS;
        this.attrE = attrE;
        if (selfClosed) {
            this.closed = true;
            this.endConsumed = true;
        }
    }

    @Override
    public boolean exists(final String name) {
        Objects.requireNonNull(name, "name");
        if (ctx.owner != this) {
            throw new XmlException("Cursor used out of scope: a nested extraction is still active");
        }
        final int q = locate(name, null);
        if (q == MISS) {
            return false;
        }
        if (q == LIVE) {
            // Revisit only the matched start tag on the next operation. Siblings
            // crossed by locate remain pending; the matched subtree stays live,
            // preserving child draining and complete end-tag validation.
            ctx.pos = eng.hitS - 1;
            // A root match has just set this flag. Reading that same start tag
            // again must not be mistaken for a second document element.
            if (nameS < 0) {
                rootElementSeen = false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // XmlCursor interface
    // -------------------------------------------------------------------------

    @Override
    public <T> T child(final String name, final XmlExtractor<T> extractor) {
        return extractChild(locate(name, null), extractor);
    }

    /**
     * Selects the remaining root regardless of its name, including one saved
     * during an earlier unsuccessful lookup.
     *
     * @param <T>       extractor result type
     * @param extractor callback starting on the root
     * @return the callback result, or {@code null} if the root was already consumed
     */
    <T> T documentElement(final XmlExtractor<T> extractor) {
        return extractChild(locate(null, DOCUMENT_ELEMENT), extractor);
    }

    private <T> T extractChild(final int q, final XmlExtractor<T> extractor) {
        if (q == MISS) {
            return null;
        }
        if (q == LIVE) {
            final XmlCursorImpl child = new XmlCursorImpl(
                    eng, ctx,
                    eng.hitS, eng.hitE, eng.hitE, eng.hitGt, eng.hitSelfClose, depth + 1
            );
            ctx.owner = child;
            final T result = extractor.extract(child);
            drain(child);
            return result;
        }
        return extractor.extract(replayCursor(q));
    }

    @Override
    public <T> List<T> children(final String name, final XmlExtractor<T> extractor) {
        final List<T> results = new ArrayList<>();
        for (int q = pending == null ? -1 : pending.head; q >= 0; ) {
            final PendingSpans spans = pending;
            final int next = spans.next(q);
            if (pendingMatches(q, name, null)) {
                final XmlCursorImpl child = replayCursor(q);
                final int version = spans.version;
                results.add(extractor.extract(child));
                // A callback can itself consume or discard this parent's pending
                // siblings. Do not follow a link to a removed/reused slot then.
                q = pending == spans && version == spans.version ? next : pending == null ? -1 : pending.head;
            } else {
                q = next;
            }
        }
        while (true) {
            final int q = liveLocate(name, null);
            if (q == MISS) {
                break;
            }
            final XmlCursorImpl child = new XmlCursorImpl(
                    eng, ctx,
                    eng.hitS, eng.hitE, eng.hitE, eng.hitGt, eng.hitSelfClose, depth + 1
            );
            ctx.owner = child;
            results.add(extractor.extract(child));
            drain(child);
        }
        return results;
    }

    @Override
    public <T> T value(final String name, final Class<T> type) {
        return readValue(locate(name, null), type);
    }

    @Override
    public <T> T firstOf(final Class<T> type, final String... names) {
        return readValue(locate(null, names), type);
    }

    @Override
    public <T> T attribute(final String name, final Class<T> type) {
        if (nameS < 0) {
            return null;
        }
        final byte[] b = eng.b;
        int j = attrS;
        while (true) {
            while (j < attrE && (b[j] & 0xFF) <= ' ') {
                j++;
            }
            if (j >= attrE || b[j] == '/') {
                return null;
            }
            final int as = j;
            while (j < attrE) {
                final int c = b[j] & 0xFF;
                if (c == '=' || c <= ' ') {
                    break;
                }
                j++;
            }
            final int ae = j;
            if (ae == as) {
                throw eng.fail("Malformed attribute", as);
            }
            while (j < attrE && (b[j] & 0xFF) <= ' ') {
                j++;
            }
            if (j >= attrE || b[j] != '=') {
                throw eng.fail("Malformed attribute", as);
            }
            j++;
            while (j < attrE && (b[j] & 0xFF) <= ' ') {
                j++;
            }
            if (j >= attrE) {
                throw eng.fail("Malformed attribute", as);
            }
            final int q = b[j] & 0xFF;
            if (q != '"' && q != '\'') {
                throw eng.fail("Unquoted attribute value", j);
            }
            final int vs = ++j;
            final int ve = Swar.memchr(b, j, attrE, q);
            if (ve < 0) {
                throw eng.fail("Unterminated attribute value", vs);
            }
            j = ve + 1;
            if (nameEq(name, as, ae)) {
                eng.checkTextSize(ve - vs, vs);
                eng.validateXmlBytes(vs, ve, false);
                if (vs >= ve) {
                    return null;
                }
                if (eng.attrDirty(vs, ve)) {
                    eng.cookAttrValue(vs, ve);
                    return TypeConverter.convert(eng.cook, 0, eng.cookLen, type);
                }
                return TypeConverter.convert(b, vs, ve, type);
            }
        }
    }

    @Override
    public String name() {
        if (nameS < 0) {
            return null;
        }
        if (tag == null) {
            tag = new String(eng.b, nameS, nameE - nameS, StandardCharsets.UTF_8);
        }
        return tag;
    }

    @Override
    public String elementXml() {
        if (ctx.owner != this) {
            throw new XmlException("Cursor used out of scope");
        }
        if (nameS < 0) {
            return documentElement(Xml.elementXml());
        }
        final int end = eng.b[attrE - 1] == '/' ? attrE + 1
                : eng.scanSubtree(attrE + 1, nameS, nameE, depth, true);
        eng.selectFragment(nameS - 1, end);
        ctx.pos = end;
        endConsumed = true;
        skip();
        return new String(eng.valA, eng.valS, eng.valE - eng.valS, StandardCharsets.UTF_8);
    }

    @Override
    public void skip() {
        pending = null;
        closed = true;
    }

    /**
     * Finds the next direct child matching {@code one} (or any of
     * {@code any}). Returns a pending-quad index, {@link #LIVE} with the hit
     * stashed on the engine, or {@link #MISS}.
     */
    private int locate(final String one, final String[] any) {
        if (pending != null && pending.head >= 0) {
            if (pending.used >= 16 && any != DOCUMENT_ELEMENT) {
                final int hit = one != null ? pending.find(this, one) : pending.firstOf(this, any);
                if (hit >= 0) {
                    return hit;
                }
            } else {
                for (int q = pending.head; q >= 0; q = pending.next(q)) {
                    if (pendingMatches(q, one, any)) {
                        return q;
                    }
                }
            }
        }
        return liveLocate(one, any);
    }

    // -------------------------------------------------------------------------
    // Child location: buffered spans first, then the live scan
    // -------------------------------------------------------------------------

    /**
     * Scans forward in this scope for the next matching direct child,
     * recording every non-matching sibling crossed as a pending span. Ends
     * the scope — and consumes its end tag — on a miss.
     */
    private int liveLocate(final String one, final String[] any) {
        if (closed) {
            return MISS;
        }
        if (ctx.owner != this) {
            throw new XmlException("Cursor used out of scope: a nested extraction is still active");
        }
        final byte[] b = eng.b;
        int i = ctx.pos;
        while (true) {
            final int lt = Swar.memchr(b, i, eng.n, '<');
            if (lt < 0) {
                if (nameS >= 0) {
                    throw eng.fail("Unexpected end of document", eng.n);
                }
                if (!rootElementSeen) {
                    throw eng.fail("No root element found", 0);
                }
                ctx.pos = eng.n;
                closed = true;
                endConsumed = true;
                return MISS;
            }
            if (lt + 2 > eng.n) {
                throw eng.fail("Unexpected end of document", lt);
            }
            final int c = b[lt + 1] & 0xFF;
            if (c == '/') {
                if (nameS < 0) {
                    throw eng.fail("Unexpected end tag", lt);
                }
                final int s = lt + 2;
                final int e = eng.nameEnd(s);
                final int nx = eng.closeAngleOr(e);
                if (nx < 0) {
                    throw eng.fail("Malformed end tag", lt);
                }
                if (!eng.nameMatches(b, nameS, nameE - nameS, s, e)) {
                    throw eng.fail("Mismatched end tag", lt);
                }
                ctx.pos = nx;
                closed = true;
                endConsumed = true;
                return MISS;
            }
            if (c == '?') {
                i = eng.skipPi(lt);
                continue;
            }
            if (c == '!') {
                i = eng.bang(lt);
                continue;
            }
            final int s = lt + 1;
            final int e = eng.nameEnd(s);
            if (e == s) {
                throw eng.fail("Invalid markup", lt);
            }
            final int gt = eng.tagEndOr(e);
            if (gt < 0) {
                throw eng.fail("Unterminated start tag", lt);
            }
            eng.checkElement(depth + 1, lt);
            final boolean selfClose = b[gt - 1] == '/';
            if (nameS < 0) {
                if (rootElementSeen) {
                    throw eng.fail("Multiple root elements", lt);
                }
                rootElementSeen = true;
            }
            if (matches(one, any, s, e)) {
                eng.hitS = s;
                eng.hitE = e;
                eng.hitGt = gt;
                eng.hitSelfClose = selfClose;
                ctx.pos = gt + 1;
                return LIVE;
            }
            final int subEnd = selfClose ? gt + 1 : eng.skipSubtree(gt + 1, s, e, depth + 1);
            if (pending == null) {
                pending = eng.pendingSpans();
            }
            pending.add(b, s, e);
            ctx.pos = subEnd;
            i = subEnd;
        }
    }

    /**
     * Consumes whatever a live child's extractor left unread — at skip speed
     * — so this cursor resumes at the child's next sibling.
     */
    private void drain(final XmlCursorImpl child) {
        ctx.owner = this;
        if (child.endConsumed) {
            return;
        }
        child.closed = true;
        final byte[] b = eng.b;
        int i = ctx.pos;
        while (true) {
            final int lt = Swar.memchr(b, i, eng.n, '<');
            if (lt < 0 || lt + 2 > eng.n) {
                throw eng.fail("Unexpected end of document", eng.n);
            }
            final int c = b[lt + 1] & 0xFF;
            if (c == '/') {
                final int s = lt + 2;
                final int e = eng.nameEnd(s);
                final int nx = eng.closeAngleOr(e);
                if (nx < 0) {
                    throw eng.fail("Malformed end tag", lt);
                }
                if (!eng.nameMatches(b, child.nameS, child.nameE - child.nameS, s, e)) {
                    throw eng.fail("Mismatched end tag", lt);
                }
                child.endConsumed = true;
                ctx.pos = nx;
                return;
            }
            if (c == '?') {
                i = eng.skipPi(lt);
            } else if (c == '!') {
                i = eng.bang(lt);
            } else {
                final int e = eng.nameEnd(lt + 1);
                if (e == lt + 1) {
                    throw eng.fail("Invalid markup", lt);
                }
                final int gt = eng.tagEndOr(e);
                if (gt < 0) {
                    throw eng.fail("Unterminated start tag", lt);
                }
                eng.checkElement(child.depth + 1, lt);
                i = b[gt - 1] == '/' ? gt + 1 : eng.skipSubtree(gt + 1, lt + 1, e, child.depth + 1);
            }
        }
    }

    /**
     * Builds a cursor replaying a buffered sibling, on its own context.
     */
    private XmlCursorImpl replayCursor(final int q) {
        final int s = pending.spans[q << 2];
        pending.remove(q);
        final int e = eng.nameEnd(s);
        final int gt = eng.tagEndOr(e);
        final boolean selfClose = eng.b[gt - 1] == '/';
        final Ctx replay = new Ctx();
        replay.pos = gt + 1;
        final XmlCursorImpl cur = new XmlCursorImpl(eng, replay, s, e, e, gt, selfClose, depth + 1);
        replay.owner = cur;
        return cur;
    }

    private <T> T readValue(final int q, final Class<T> type) {
        if (q == MISS) {
            return null;
        }
        if (q == LIVE) {
            if (eng.hitSelfClose) {
                return null;
            }
            ctx.pos = eng.readLeafText(eng.b, eng.hitS, eng.hitE - eng.hitS, ctx.pos, depth + 1);
            return convert(type);
        }
        final int ns = pending.spans[q << 2];
        final int ne = pending.spans[(q << 2) + 1];
        pending.remove(q);
        final int gt = eng.tagEndOr(ne);
        if (eng.b[gt - 1] == '/') {
            return null;
        }
        eng.readLeafText(eng.b, ns, ne - ns, gt + 1, depth + 1);
        return convert(type);
    }

    // -------------------------------------------------------------------------
    // Values
    // -------------------------------------------------------------------------

    private <T> T convert(final Class<T> type) {
        return TypeConverter.convert(eng.valA, eng.valS, eng.valE, type);
    }

    private boolean pendingMatches(final int q, final String one, final String[] any) {
        return matches(one, any, pending.spans[q << 2], pending.spans[(q << 2) + 1]);
    }

    // -------------------------------------------------------------------------
    // Pending spans and name matching
    // -------------------------------------------------------------------------

    private boolean matches(final String one, final String[] any, final int s, final int e) {
        if (one != null) {
            return nameEq(one, s, e);
        }
        if (any == DOCUMENT_ELEMENT) {
            return true;
        }
        for (final String name : any) {
            if (nameEq(name, s, e)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Compares a requested name against raw tag bytes without allocating:
     * ASCII names — the overwhelming case — compare char-to-byte; anything
     * else falls back to a UTF-8 encode of the requested name.
     */
    private boolean nameEq(final String want, final int s, final int e) {
        final byte[] b = eng.b;
        final int len = e - s;
        final int chars = want.length();
        if (chars == len) {
            int j = 0;
            while (j < len) {
                final char c = want.charAt(j);
                if (c >= 0x80) {
                    break;
                }
                if (c != (b[s + j] & 0xFF)) {
                    return false;
                }
                j++;
            }
            if (j == len) {
                return true;
            }
        } else {
            boolean ascii = true;
            for (int j = 0; j < chars; j++) {
                if (want.charAt(j) >= 0x80) {
                    ascii = false;
                    break;
                }
            }
            if (ascii) {
                return false;
            }
        }
        final byte[] w = eng.nameBytes(want);
        return w.length == len && Arrays.equals(w, 0, len, b, s, e);
    }

    /**
     * One forward scan position, shared by the chain of live cursors over it.
     */
    static final class Ctx {
        /** Next byte to scan in the engine's stable input. */
        int pos;
        /** Only this cursor may advance the shared position. */
        XmlCursorImpl owner;

        /** Creates an unassigned position for a document or an independent replay. */
        Ctx() {
        }
    }

    /**
     * Array-backed links avoid copying all later siblings on every replay.
     */
    static final class PendingSpans {
        // Quads of (nameS, nameE, previous, next); -1 ends a chain.
        private int[] spans = new int[16];
        private int used;
        private int head = -1;
        private int tail = -1;
        private int free = -1;
        private int version;
        // Lazy bucket heads, tails, previous and next links. Each chain is in
        // document order. At either end ~slot records the owning bucket.
        private int[] index;
        private int buckets;

        /** Starts with room for four siblings and defers the name index until needed. */
        PendingSpans() {
        }

        /**
         * Resets links and invalidates the name index between documents.
         * Large arrays are left for the engine to discard.
         *
         * @return whether this instance was reset and can be retained
         */
        boolean resetForReuse() {
            if (spans.length > 4096) {
                return false;
            }
            head = tail = free = -1;
            used = buckets = version = 0;
            return true;
        }

        private static int hash(final byte[] bytes, final int start, final int end) {
            int h = 0;
            for (int i = start; i < end; i++) {
                h = 31 * h + (bytes[i] & 255);
            }
            return h;
        }

        private int bucket(final int h) {
            return (h ^ (h >>> 16)) & (buckets - 1);
        }

        private void buildIndex(final byte[] bytes) {
            buckets = spans.length >>> 2;
            if (index == null || index.length < spans.length) {
                index = new int[spans.length];
            }
            Arrays.fill(index, 0, 2 * buckets, -1);
            for (int q = head; q >= 0; q = next(q)) {
                appendIndex(bytes, q);
            }
        }

        private void appendIndex(final byte[] bytes, final int q) {
            final int slot = bucket(hash(bytes, spans[q << 2], spans[(q << 2) + 1]));
            final int last = index[buckets + slot];
            if (last < 0) {
                index[slot] = q;
            } else {
                index[3 * buckets + last] = q;
            }
            index[buckets + slot] = q;
            index[2 * buckets + q] = last < 0 ? ~slot : last;
            index[3 * buckets + q] = ~slot;
        }

        private void removeIndex(final int q) {
            final int prev = index[2 * buckets + q];
            final int next = index[3 * buckets + q];
            if (prev < 0) {
                index[~prev] = next;
            } else {
                index[3 * buckets + prev] = next;
            }
            if (next < 0) {
                index[buckets + ~next] = prev;
            } else {
                index[2 * buckets + next] = prev;
            }
        }

        /**
         * Finds the earliest pending alternative by source position. Recycled slot
         * numbers need not follow document order.
         *
         * @param cursor owner of the pending spans
         * @param names  candidate raw names
         * @return matching slot, or {@code -1} if none matched
         */
        int firstOf(final XmlCursorImpl cursor, final String[] names) {
            int first = -1;
            for (final String name : names) {
                final int q = find(cursor, name);
                if (q >= 0 && (first < 0 || spans[q << 2] < spans[first << 2])) {
                    first = q;
                }
            }
            return first;
        }

        /**
         * Builds the name index on demand and compares the full names in the
         * selected bucket without removing a match.
         *
         * @param cursor cursor with access to the original input
         * @param name   raw name to locate
         * @return first matching slot in document order, or {@code -1} on a miss
         */
        int find(final XmlCursorImpl cursor, final String name) {
            if (buckets == 0) {
                buildIndex(cursor.eng.b);
            }
            int h = name.hashCode();
            for (int i = 0; i < name.length(); i++) {
                if (name.charAt(i) >= 128) {
                    final byte[] bytes = cursor.eng.nameBytes(name);
                    h = hash(bytes, 0, bytes.length);
                    break;
                }
            }
            for (int q = index[bucket(h)]; q >= 0; q = index[3 * buckets + q]) {
                final int at = q << 2;
                if (cursor.nameEq(name, spans[at], spans[at + 1])) {
                    return q;
                }
            }
            return -1;
        }

        /**
         * Follows the document-order chain.
         *
         * @param q pending slot
         * @return successor slot, or {@code -1} for the final sibling
         */
        int next(final int q) {
            return spans[(q << 2) + 3];
        }

        /**
         * Appends a skipped sibling in document order, recycling a slot if possible.
         * When the storage outgrows the index, the next lookup rebuilds it.
         *
         * @param bytes     input used to index the raw name
         * @param nameStart first name byte after the opening angle bracket
         * @param nameEnd   exclusive end of the name
         */
        void add(final byte[] bytes, final int nameStart, final int nameEnd) {
            final int q;
            if (free >= 0) {
                q = free;
                free = next(q);
            } else {
                if (used << 2 == spans.length) {
                    spans = Arrays.copyOf(spans, spans.length << 1);
                }
                q = used++;
            }
            final int at = q << 2;
            spans[at] = nameStart;
            spans[at + 1] = nameEnd;
            spans[at + 2] = tail;
            spans[at + 3] = -1;
            if (tail < 0) {
                head = q;
            } else {
                spans[(tail << 2) + 3] = q;
            }
            tail = q;
            if (buckets != 0) {
                if (q >= buckets) {
                    buckets = 0; // Rebuild lazily after geometric growth.
                } else {
                    appendIndex(bytes, q);
                }
            }
            version++;
        }

        /**
         * Unlinks the consumed sibling from both chains in constant time and
         * makes its slot available for a later sibling.
         *
         * @param q slot to remove
         */
        void remove(final int q) {
            final int at = q << 2;
            final int previous = spans[at + 2];
            final int next = spans[at + 3];
            if (previous < 0) {
                head = next;
            } else {
                spans[(previous << 2) + 3] = next;
            }
            if (next < 0) {
                tail = previous;
            } else {
                spans[(next << 2) + 2] = previous;
            }
            if (buckets != 0) {
                removeIndex(q);
            }
            spans[at + 3] = free;
            free = q;
            version++;
        }
    }
}
