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

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A compiled set of XML paths and callbacks that produces one result per document.
 *
 * <p>Start with {@link Xml#mapping}, declare paths on the builder and call
 * {@link Builder#build} once. Each extraction creates a fresh document draft,
 * applies callbacks as matching values become available and passes the draft
 * to the finisher. Unmatched paths leave the corresponding defaults intact.
 * A mapping can process a stream without buffering the entire document.
 *
 * <pre>{@code
 * record Book(String title, long year) {}
 *
 * class Draft { String title; long year; }
 *
 * XmlMapping<Book> books = Xml.mapping(Draft::new)
 *         .text("/book/title", (d, v) -> d.title = v.asString())
 *         .text("/book/year",  (d, v) -> d.year = v.asLong())
 *         .build(d -> new Book(d.title, d.year));
 *
 * Book book = Xml.extract("<book><year>2026</year><title>Fletch</title></book>", books);
 * }</pre>
 *
 * <h2>Paths</h2>
 * <p>Paths start at the document root and use literal tag names, as in
 * {@code /order/customer/name}. Include any prefix in the name, for example
 * {@code /soap:Envelope/soap:Body}. A default namespace needs no prefix.
 * Append {@code @} and the name to select an attribute, as in {@code /order@id}.
 * Wildcards and predicates have no special meaning.
 *
 * <h2>Bindings</h2>
 * <p>Read an {@link XmlValue} during its {@link XmlBinding} callback.
 * A text binding receives trimmed, non-blank values. An attribute binding
 * receives non-empty values without trimming. Repeated bindings can append
 * values to a list. {@link Builder#element} and {@link Builder#elementXml}
 * process complete elements, including empty ones, after descendant bindings.
 * A stream retains open captures up to {@link XmlLimits#maxFragmentBytes()}.
 *
 * <h2>Repeating structures</h2>
 * <p>{@link Builder#group group} declares a repeating element with its own
 * draft: the engine creates one group draft per occurrence, fills the group's
 * relative paths into it, and commits it to the parent draft when the element
 * closes. Groups can nest.
 *
 * <pre>{@code
 * class Line { String sku; int qty; }
 * XmlMapping<List<String>> lines = Xml.mapping(ArrayList<String>::new)
 *         .group("/order/item", Line::new, (order, line) -> order.add(line.sku + " x " + line.qty))
 *             .attr("@sku", (line, value) -> line.sku = value.asString())
 *             .text("qty", (line, value) -> line.qty = value.asInt())
 *         .endGroup()
 *         .build(List::copyOf);
 * }</pre>
 *
 * <h2>Choices and early exit</h2>
 * <p>{@link Builder#firstOf} binds the first non-blank alternative in
 * document order. {@link Builder#required} identifies bindings that allow
 * an early exit once satisfied. Missing values still reach the finisher
 * as draft defaults. Check mandatory fields in the finisher.
 *
 * <h2>Thread safety and reuse</h2>
 * <p>A compiled mapping is immutable — define it as a {@code static final}
 * constant and share it across threads. Running it through
 * {@link Xml#extract(byte[], XmlMapping)} draws a reusable engine from an
 * internal pool. For a batch on one worker thread, {@link #openSession()} keeps
 * a dedicated engine across documents. Callbacks must be safe to invoke
 * concurrently with separate drafts when sharing a mapping across workers.
 *
 * <h2>Semantics and limits</h2>
 * <p>A mapping supports up to 64 fields across all scopes. The alternatives
 * in one {@code firstOf} share a field. A group itself uses no field.
 * {@link Xml} describes supported encodings, selective checks and failures.
 * Bindings may run before a later read, parse or conversion failure. Exceptions
 * from callbacks propagate unchanged and earlier side effects remain visible.
 *
 * @param <T> the result type produced by the mapping's finisher
 */
public final class XmlMapping<T> {

    // ------------------------------------------------------------------ compiled tables
    // States are the nodes of the path trie, numbered breadth-first from the
    // synthetic document state 0. Per-state transition slices index the
    // flattened transition arrays; matches verify name bytes against `blob`.

    /** Creates the document draft before scanning begins. */
    final Supplier<Object> rootDraft;
    /** Converts the root draft to a result after a successful scan or early exit. */
    final Function<Object, T> finisher;
    /** Callbacks indexed by field ID, shared by all alternatives of a choice. */
    final XmlBinding<Object>[] bindings;
    /** Bits for fields that accept only their first value in a scope. */
    final long onceMask;
    /** Fields that together permit early exit, or zero to scan through EOF. */
    final long requiredMask;
    /** Whether to compare closing names in unmatched subtrees. */
    final boolean strictSkip;

    /** First child transition of each state in the packed transition arrays. */
    final int[] transBase;
    /** Number of child transitions starting at each state's {@link #transBase}. */
    final int[] transCount;
    /** Raw name hash for each candidate child transition. */
    final long[] transHash;
    /** Destination state for each child transition. */
    final int[] transTarget;
    /** Starting byte of each transition name in {@link #blob}. */
    final int[] transNameOff;
    /** UTF-8 length of each transition name. */
    final int[] transNameLen;

    /** Offset of the name used to verify each state's closing tag. */
    final int[] stateNameOff;
    /** Name length in bytes for each state, zero for the synthetic root. */
    final int[] stateNameLen;
    /** Text field ID for each state, or {@code -1} when no text is bound. */
    final int[] stateText;
    /** Capture field IDs, with {@code -1} for unselected states. Null if no path captures elements. */
    final int[] stateFragment;
    /** Group entered at each state, or {@code -1} to keep the current draft. */
    final int[] stateGroup;

    /** First attribute entry of each state in the packed attribute arrays. */
    final int[] attrBase;
    /** Number of selected attribute names for each state. */
    final int[] attrCount;
    /** Raw name hash for each selected attribute. */
    final long[] attrHash;
    /** Field ID to bind when an attribute matches. */
    final int[] attrField;
    /** Starting byte of each attribute name in {@link #blob}. */
    final int[] attrNameOff;
    /** UTF-8 length of each selected attribute name. */
    final int[] attrNameLen;

    /** Packed UTF-8 element and attribute names shared by lookup and end-tag checks. */
    final byte[] blob;

    /** Factories indexed by group ID, invoked once per occurrence. */
    final Supplier<Object>[] groupDraft;
    /** Callbacks receiving the parent and completed group drafts at group close. */
    final BiConsumer<Object, Object>[] groupCommit;
    /** Field bits to clear on group entry, including fields owned by nested groups. */
    final long[] groupReset;

    private final AtomicReferenceArray<XmlMappingEngine<T>> pool = new AtomicReferenceArray<>(8);
    private final XmlMappingCode generated;
    private final int[][] transitions;
    private final int[][] attributes;

    /**
     * Shares the definition's tables and callbacks while assigning an independent
     * engine pool to a generated lookup program.
     *
     * @param source    compiled definition whose layout has been checked
     * @param generated program accepted by {@link XmlMappingCode#bind}
     */
    XmlMapping(final XmlMapping<T> source, final XmlMappingCode generated) {
        this.generated = generated;
        transitions = attributes = null;
        rootDraft = source.rootDraft;
        finisher = source.finisher;
        bindings = source.bindings;
        onceMask = source.onceMask;
        requiredMask = source.requiredMask;
        strictSkip = source.strictSkip;
        transBase = source.transBase;
        transCount = source.transCount;
        transHash = source.transHash;
        transTarget = source.transTarget;
        transNameOff = source.transNameOff;
        transNameLen = source.transNameLen;
        stateNameOff = source.stateNameOff;
        stateNameLen = source.stateNameLen;
        stateText = source.stateText;
        stateFragment = source.stateFragment;
        stateGroup = source.stateGroup;
        attrBase = source.attrBase;
        attrCount = source.attrCount;
        attrHash = source.attrHash;
        attrField = source.attrField;
        attrNameOff = source.attrNameOff;
        attrNameLen = source.attrNameLen;
        blob = source.blob;
        groupDraft = source.groupDraft;
        groupCommit = source.groupCommit;
        groupReset = source.groupReset;
    }

    @SuppressWarnings("unchecked")
    private XmlMapping(final Spec spec, final Function<?, T> finish) {
        this.generated = null;
        this.rootDraft = (Supplier<Object>) spec.rootDraft;
        this.finisher = (Function<Object, T>) finish;
        this.bindings = spec.fields.toArray(new XmlBinding[0]);
        this.onceMask = spec.onceMask;
        this.requiredMask = spec.requiredMask;
        this.strictSkip = spec.strictSkip;

        // Build the path trie: groups first so entry insertion can see them.
        final Node root = new Node(null);
        final Node[] groupNodes = new Node[spec.groups.size()];
        for (int g = 0; g < spec.groups.size(); g++) {
            final Node nd = insert(root, spec.groups.get(g).steps());
            if (nd.group != -1) {
                throw new XmlException("Duplicate group path: " + Spec.display(spec.groups.get(g).steps(), null));
            }
            nd.group = g;
            groupNodes[g] = nd;
        }
        for (final Entry en : spec.entries) {
            final Node nd = insert(root, en.steps());
            if (en.attr() != null) {
                if (nd.attrNames.contains(en.attr())) {
                    throw new XmlException("Duplicate attribute target: " + en.display());
                }
                nd.attrNames.add(en.attr());
                nd.attrFields.add(en.field());
            } else if ((spec.fragmentMask & (1L << en.field())) != 0) {
                if (nd.fragment >= 0 || nd.text >= 0) {
                    throw new XmlException("Duplicate element target: " + en.display());
                }
                nd.fragment = en.field();
            } else {
                if (nd.fragment >= 0) {
                    throw new XmlException("Duplicate element target: " + en.display());
                }
                if (nd.text != -1) {
                    throw new XmlException("Duplicate text target: " + en.display());
                }
                if (nd.group != -1) {
                    throw new XmlException("Text target on a group element: " + en.display());
                }
                nd.text = en.field();
            }
        }

        // A text target consumes its whole element, so it cannot also be a
        // container the mapping descends into.
        for (final Entry en : spec.entries) {
            if (en.attr() == null && (spec.fragmentMask & (1L << en.field())) == 0) {
                final Node nd = walk(root, en.steps());
                if (!nd.children.isEmpty()) {
                    throw new XmlException("Text target must be a leaf path: " + en.display());
                }
            }
        }

        // Every path must cross exactly its owning chain of groups: a foreign
        // path through a group subtree would bind against the wrong draft.
        for (final Entry en : spec.entries) {
            checkGroupCrossing(root, en.steps(), spec, en.group(), en.display());
        }
        for (int g = 0; g < spec.groups.size(); g++) {
            final Group grp = spec.groups.get(g);
            final String[] outer = java.util.Arrays.copyOf(grp.steps(), grp.steps().length - 1);
            checkGroupCrossing(root, outer, spec, grp.parent(), Spec.display(grp.steps(), null));
        }

        // Number states breadth-first and flatten.
        final List<Node> nodes = new ArrayList<>();
        root.id = 0;
        nodes.add(root);
        for (int idx = 0; idx < nodes.size(); idx++) {
            for (final Node child : nodes.get(idx).children.values()) {
                child.id = nodes.size();
                nodes.add(child);
            }
        }
        final int n = nodes.size();
        transBase = new int[n];
        transCount = new int[n];
        stateNameOff = new int[n];
        stateNameLen = new int[n];
        stateText = new int[n];
        stateFragment = spec.fragmentMask == 0 ? null : new int[n];
        stateGroup = new int[n];
        attrBase = new int[n];
        attrCount = new int[n];

        final ByteArrayOutputStream blobOut = new ByteArrayOutputStream();
        final List<Long> tHash = new ArrayList<>();
        final List<Integer> tTarget = new ArrayList<>();
        final List<Integer> tOff = new ArrayList<>();
        final List<Integer> tLen = new ArrayList<>();
        final List<Long> aHash = new ArrayList<>();
        final List<Integer> aField = new ArrayList<>();
        final List<Integer> aOff = new ArrayList<>();
        final List<Integer> aLen = new ArrayList<>();

        for (final Node nd : nodes) {
            final int s = nd.id;
            stateText[s] = nd.text;
            if (stateFragment != null) {
                stateFragment[s] = nd.fragment;
            }
            stateGroup[s] = nd.group;
            transBase[s] = tHash.size();
            transCount[s] = nd.children.size();
            for (final Node child : nd.children.values()) {
                final byte[] nb = child.name.getBytes(StandardCharsets.UTF_8);
                stateNameOff[child.id] = blobOut.size();
                stateNameLen[child.id] = nb.length;
                tHash.add(Swar.hash(nb, 0, nb.length));
                tTarget.add(child.id);
                tOff.add(blobOut.size());
                tLen.add(nb.length);
                blobOut.writeBytes(nb);
            }
            attrBase[s] = aHash.size();
            attrCount[s] = nd.attrNames.size();
            for (int k = 0; k < nd.attrNames.size(); k++) {
                final byte[] nb = nd.attrNames.get(k).getBytes(StandardCharsets.UTF_8);
                aHash.add(Swar.hash(nb, 0, nb.length));
                aField.add(nd.attrFields.get(k));
                aOff.add(blobOut.size());
                aLen.add(nb.length);
                blobOut.writeBytes(nb);
            }
        }
        transHash = toLongs(tHash);
        transTarget = toInts(tTarget);
        transNameOff = toInts(tOff);
        transNameLen = toInts(tLen);
        attrHash = toLongs(aHash);
        attrField = toInts(aField);
        attrNameOff = toInts(aOff);
        attrNameLen = toInts(aLen);
        blob = blobOut.toByteArray();
        transitions = index(transBase, transCount, transHash, transNameOff, transNameLen);
        attributes = index(attrBase, attrCount, attrHash, attrNameOff, attrNameLen);

        groupDraft = new Supplier[spec.groups.size()];
        groupCommit = new BiConsumer[spec.groups.size()];
        groupReset = new long[spec.groups.size()];
        for (int g = 0; g < spec.groups.size(); g++) {
            groupDraft[g] = (Supplier<Object>) spec.groups.get(g).draft();
            groupCommit[g] = (BiConsumer<Object, Object>) spec.groups.get(g).commit();
        }
        for (final Entry en : spec.entries) {
            for (int g = en.group(); g >= 0; g = spec.groups.get(g).parent()) {
                groupReset[g] |= 1L << en.field();
            }
        }
    }

    /**
     * Starts a mapping definition.
     *
     * @param <D>           the draft type accumulated while reading a document
     * @param draftSupplier creates one fresh draft per extracted document
     * @return a builder to declare paths on
     */
    static <D> Builder<D> builder(final Supplier<D> draftSupplier) {
        Objects.requireNonNull(draftSupplier, "draftSupplier");
        return new Builder<>(draftSupplier);
    }

    private static Node insert(final Node root, final String[] steps) {
        Node cur = root;
        for (final String step : steps) {
            cur = cur.children.computeIfAbsent(step, Node::new);
        }
        return cur;
    }

    private static Node walk(final Node root, final String[] steps) {
        Node cur = root;
        for (final String step : steps) {
            cur = cur.children.get(step);
        }
        return cur;
    }

    private static void checkGroupCrossing(
            final Node root, final String[] steps, final Spec spec,
            final int owner, final String display
    ) {
        final List<Integer> crossed = new ArrayList<>();
        Node cur = root;
        for (final String step : steps) {
            cur = cur.children.get(step);
            if (cur.group != -1) {
                crossed.add(cur.group);
            }
        }
        final List<Integer> expected = new ArrayList<>();
        for (int g = owner; g >= 0; g = spec.groups.get(g).parent()) {
            expected.add(0, g);
        }
        if (!crossed.equals(expected)) {
            throw new XmlException("Path crosses a group it does not belong to: " + display
                    + " (declare it on that group's builder)");
        }
    }

    private static long[] toLongs(final List<Long> list) {
        final long[] a = new long[list.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = list.get(i);
        }
        return a;
    }

    private static int[] toInts(final List<Integer> list) {
        final int[] a = new int[list.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = list.get(i);
        }
        return a;
    }

    /**
     * Allocates a worker-local engine with its own stacks, buffers and value cache.
     *
     * @return a fresh engine bound to this mapping
     */
    XmlMappingEngine<T> newEngine() {
        return new XmlMappingEngine<>(this);
    }

    /**
     * Opens a reusable session with default resource limits. Create, use and
     * close it on the worker thread that processes the documents.
     *
     * @return a new session owned by the caller; close it after the batch
     * @see #openSession(XmlLimits)
     */
    public XmlMappingSession<T> openSession() {
        return openSession(XmlLimits.defaults());
    }

    /**
     * Opens a reusable session with fixed resource limits applied independently
     * to every document. The session owns a dedicated engine outside the pool.
     *
     * <p>Use one session per worker thread, preferably in a try-with-resources
     * block. A session rejects calls from other threads and recursive extraction
     * or closing from its callbacks. This mapping may still be shared, provided
     * its callbacks are safe to invoke concurrently with separate drafts.
     *
     * @param limits immutable resource limits for each extraction
     * @return a new session owned by the caller; close it after the batch
     * @throws NullPointerException if limits is null
     */
    public XmlMappingSession<T> openSession(final XmlLimits limits) {
        return new XmlMappingSession<>(this, Objects.requireNonNull(limits, "limits"));
    }

    /**
     * Applies the mapping to encoded bytes with {@link XmlLimits#defaults()}.
     *
     * @param xml input document
     * @return the finisher's result, possibly {@code null}
     * @throws XmlException if scanning fails or a limit is exceeded
     */
    T extract(final byte[] xml) {
        return extract(xml, XmlLimits.defaults());
    }

    /**
     * Applies the mapping to decoded text with {@link XmlLimits#defaults()}.
     *
     * @param xml input document
     * @return the finisher's result, possibly {@code null}
     * @throws XmlException if scanning fails or a limit is exceeded
     */
    T extract(final String xml) {
        return extract(xml, XmlLimits.defaults());
    }

    /**
     * Applies the mapping to a caller-owned stream with {@link XmlLimits#defaults()}.
     *
     * @param xml input document
     * @return the finisher's result, possibly {@code null}
     * @throws XmlException if scanning fails or a limit is exceeded
     */
    T extract(final InputStream xml) {
        return extract(xml, XmlLimits.defaults());
    }

    /**
     * Extracts from a raw XML document using a pooled engine. Encoding is
     * detected from the byte-order mark or the XML declaration.
     *
     * @param xml    the encoded document
     * @param limits resource budgets for this call
     * @return the finisher's result
     * @throws XmlException if scanned content is malformed or a limit is exceeded
     */
    T extract(final byte[] xml, final XmlLimits limits) {
        final XmlMappingEngine<T> s = take();
        try {
            s.limits = limits;
            return s.extract(xml);
        } finally {
            release(s);
        }
    }

    // ------------------------------------------------------------------ builder

    /**
     * Extracts from an XML string using a pooled engine.
     *
     * @param xml    the document text
     * @param limits resource budgets for this call
     * @return the finisher's result
     * @throws XmlException if scanned content is malformed or a limit is exceeded
     */
    T extract(final String xml, final XmlLimits limits) {
        final XmlMappingEngine<T> s = take();
        try {
            s.limits = limits;
            return s.extract(xml);
        } finally {
            release(s);
        }
    }

    /**
     * Extracts from a stream using a pooled engine and a sliding window.
     * The stream is not closed.
     *
     * @param xml    caller-owned stream, possibly read only in part
     * @param limits resource budgets for this call
     * @return the finisher's result
     * @throws XmlException if scanning, a limit check or an input operation fails
     */
    T extract(final InputStream xml, final XmlLimits limits) {
        final XmlMappingEngine<T> s = take();
        try {
            s.limits = limits;
            return s.extract(xml);
        } finally {
            release(s);
        }
    }

    // ------------------------------------------------------------------ declaration model

    private XmlMappingEngine<T> take() {
        final int slot = (int) Thread.currentThread().getId() & 7;
        final XmlMappingEngine<T> s = pool.getAndSet(slot, null);
        return s != null ? s : new XmlMappingEngine<>(this);
    }

    private void release(final XmlMappingEngine<T> s) {
        s.trimForReuse();
        pool.set((int) Thread.currentThread().getId() & 7, s);
    }

    // Keep the compact linear slices for small states. Large fan-outs use a
    // half-full table of 1-based offsets into the same immutable metadata.
    private int[][] index(
            final int[] bases, final int[] counts, final long[] hashes,
            final int[] offsets, final int[] lengths
    ) {
        int[][] indexes = null;
        for (int state = 0; state < counts.length; state++) {
            final int count = counts[state];
            if (count < 16) {
                continue;
            }
            if (indexes == null) {
                indexes = new int[counts.length][];
            }
            final int[] table = new int[Integer.highestOneBit(count - 1) << 2];
            final int mask = table.length - 1;
            for (int k = bases[state]; k < bases[state] + count; k++) {
                int slot = slot(hashes[k], blob, offsets[k], lengths[k], mask);
                while (table[slot] != 0) {
                    slot = (slot + 1) & mask;
                }
                table[slot] = k + 1;
            }
            indexes[state] = table;
        }
        return indexes;
    }

    private static int slot(long hash, final byte[] bytes, final int off, final int len, final int mask) {
        // Swar.hash samples the first sixteen bytes. Include suffixes of
        // longer names and mix high bits before reducing to a small table.
        if (len > 16) {
            hash ^= Swar.hash(bytes, off + len - 8, 8);
        }
        final long mixed = (hash ^ (hash >>> 33)) * 0xff51afd7ed558ccdL;
        return (int) (mixed ^ (mixed >>> 33)) & mask;
    }

    private int indexed(
            final int[] table, final long h, final byte[] b, final int off, final int len,
            final long[] hashes, final int[] lengths, final int[] offsets, final int[] targets
    ) {
        final int mask = table.length - 1;
        for (int slot = slot(h, b, off, len, mask); table[slot] != 0; slot = (slot + 1) & mask) {
            final int k = table[slot] - 1;
            if (hashes[k] == h && lengths[k] == len
                    && java.util.Arrays.equals(blob, offsets[k], offsets[k] + len, b, off, off + len)) {
                return targets[k];
            }
        }
        return -1;
    }

    /**
     * Looks up a child element by its complete name. The hash filters candidates
     * before a byte comparison, including when generated code handles the lookup.
     *
     * @param state current mapping state
     * @param h     scanner hash of the raw name
     * @param b     scan window
     * @param off   start of the name in the window
     * @param len   length of the name in bytes
     * @return destination state, or {@code -1} for an unselected child
     */
    int transition(final int state, final long h, final byte[] b, final int off, final int len) {
        if (generated != null) {
            return generated.transition(state, h, b, off, len);
        }
        if (transitions != null && transitions[state] != null) {
            return indexed(transitions[state], h, b, off, len, transHash, transNameLen, transNameOff, transTarget);
        }
        int k = transBase[state];
        final int end = k + transCount[state];
        for (; k < end; k++) {
            if (transHash[k] == h && transNameLen[k] == len
                    && java.util.Arrays.equals(blob, transNameOff[k], transNameOff[k] + len, b, off, off + len)) {
                return transTarget[k];
            }
        }
        return -1;
    }

    // ------------------------------------------------------------------ compilation

    /**
     * Resolves a complete attribute name within its owning element's state.
     *
     * @param state current mapping state
     * @param h     scanner hash of the raw name
     * @param b     scan window
     * @param off   start of the name in the window
     * @param len   length of the name in bytes
     * @return binding field ID, or {@code -1} for an unselected attribute
     */
    int attribute(final int state, final long h, final byte[] b, final int off, final int len) {
        if (generated != null) {
            return generated.attribute(state, h, b, off, len);
        }
        if (attributes != null && attributes[state] != null) {
            return indexed(attributes[state], h, b, off, len, attrHash, attrNameLen, attrNameOff, attrField);
        }
        final int end = attrBase[state] + attrCount[state];
        for (int k = attrBase[state]; k < end; k++) {
            if (attrHash[k] == h && attrNameLen[k] == len
                    && java.util.Arrays.equals(blob, attrNameOff[k], attrNameOff[k] + len, b, off, off + len)) {
                return attrField[k];
            }
        }
        return -1;
    }

    /**
     * Collects absolute paths for an {@link XmlMapping}. Start with
     * {@link Xml#mapping} and finish with {@link #build}. Confine the mutable
     * builder and its group builders to one thread. Each declaration checks
     * path syntax. Compilation checks conflicts across declarations.
     *
     * @param <D> the draft type bindings write into
     */
    public static final class Builder<D> {

        private final Spec spec;

        private Builder(final Supplier<D> draft) {
            this.spec = new Spec(draft);
        }

        /**
         * Binds the text content of the element at {@code path}. The binding
         * runs for each non-blank occurrence in document order. The value includes
         * descendant text and CDATA. This path must be a leaf of the mapping,
         * even when the input element has children. Its attributes can still be bound.
         *
         * @param path    absolute element path, e.g. {@code /order/total}
         * @param binding stores the value on the draft
         * @return this builder
         * @throws NullPointerException if the binding is null
         * @throws XmlException if the path is invalid or the mapping exceeds 64 fields
         */
        public Builder<D> text(final String path, final XmlBinding<D> binding) {
            spec.addText(Spec.elemSteps(path, true), -1, path, binding);
            return this;
        }

        /**
         * Supplies the complete literal XML of every matching element, including empty ones.
         * The caller can retain the string. It preserves tags, entity references
         * and CDATA after input decoding. Ancestor namespace declarations are
         * outside the fragment. The entire capture, including markup, counts
         * against {@link XmlLimits#maxFragmentBytes()}. Descendant bindings
         * run before this callback.
         *
         * @param path    absolute element path
         * @param binding receives the draft and XML at the closing tag
         * @return this builder
         * @throws NullPointerException if the binding is null
         * @throws XmlException if the path is invalid or the mapping exceeds 64 fields
         */
        public Builder<D> elementXml(final String path, final BiConsumer<D, String> binding) {
            spec.addFragment(Spec.elemSteps(path, true), -1, binding);
            return this;
        }

        /**
         * Runs an extractor on each complete matching element, including empty ones.
         * The cursor starts on the element and can revisit its children in any order.
         * It is valid only during the callback. A stream retains the open fragment
         * up to {@link XmlLimits#maxFragmentBytes()} and can deliver results before EOF.
         * The extractor receives the selected element directly. For example,
         * {@code item.attribute("id", String.class)} reads the item's own ID.
         * Descendant paths can be bound independently. The binding runs even
         * when the extractor returns {@code null}.
         *
         * @param path      absolute element path
         * @param extractor reads one matching element
         * @param binding   receives the draft and result, including null, in document order
         * @param <V>       the extracted value type
         * @return this builder
         * @throws NullPointerException if the extractor or binding is null
         * @throws XmlException         if the path is invalid or the binding limit is exceeded
         */
        public <V> Builder<D> element(
                final String path, final XmlExtractor<V> extractor,
                final BiConsumer<D, V> binding
        ) {
            Objects.requireNonNull(extractor, "extractor");
            Objects.requireNonNull(binding, "binding");
            spec.addFragmentBinding(
                    Spec.elemSteps(path, true), -1,
                    XmlMappingEngine.elementBinding(extractor, binding)
            );
            return this;
        }

        /**
         * Binds an attribute value. The path names the element and the
         * attribute after {@code @}, e.g. {@code /order@id}. Missing and empty
         * attributes leave the draft unchanged. Whitespace-only values bind.
         * Matching attributes bind in source order before child elements.
         *
         * @param path    absolute attribute path
         * @param binding stores the value on the draft
         * @return this builder
         * @throws NullPointerException if the binding is null
         * @throws XmlException if the path is invalid or the mapping exceeds 64 fields
         */
        public Builder<D> attr(final String path, final XmlBinding<D> binding) {
            spec.addAttr(path, true, null, -1, binding);
            return this;
        }

        /**
         * Binds the first non-blank text among the alternatives in document
         * order. Empty and blank occurrences leave the choice open. All paths
         * share one field, so later matches are ignored after the first binding.
         * Use {@link XmlCursor#firstOf} to select by element presence instead.
         *
         * @param binding stores the winning value on the draft
         * @param paths   two or more absolute element paths
         * @return this builder
         * @throws NullPointerException if the binding is null
         * @throws XmlException if fewer than two paths are supplied, a path is invalid
         *                      or the mapping exceeds 64 fields
         */
        public Builder<D> firstOf(final XmlBinding<D> binding, final String... paths) {
            spec.addFirstOf(paths, true, null, -1, binding);
            return this;
        }

        /**
         * Declares a repeating element with its own per-occurrence draft.
         * Paths declared on the returned group builder are relative to
         * {@code path}; when each occurrence closes, {@code commit} receives
         * the parent draft and the completed group draft. This includes empty
         * occurrences. Declare all paths inside the group on its own builder.
         *
         * @param <G>    the group draft type
         * @param path   absolute path of the repeating element
         * @param draft  creates one draft per occurrence
         * @param commit appends the completed occurrence to the parent draft
         * @return a builder scoped to the group
         * @throws NullPointerException if the draft supplier or commit callback is null
         * @throws XmlException if the path is invalid or the group is already declared
         */
        public <G> GroupBuilder<G, Builder<D>> group(
                final String path, final Supplier<G> draft,
                final BiConsumer<D, G> commit
        ) {
            final int idx = spec.addGroup(Spec.elemSteps(path, true), path, -1, draft, commit);
            return new GroupBuilder<>(spec, this, idx, Spec.elemSteps(path, true));
        }

        /**
         * Enables early exit once every marked field has bound a value. This is
         * an optimization. A missing value does not raise an error and the finisher
         * still runs on a successful scan. Validate mandatory fields in the finisher.
         *
         * <p>Mark any alternative of a {@link #firstOf} declaration to require its
         * shared field. Blank text and empty attributes do not satisfy a requirement.
         * A captured empty element does. The engine completes the current scan step
         * and any open captures before stopping, so other callbacks can still run.
         * See {@link XmlLimits#maxInputBytes()} for stream consumption.
         *
         * @param path absolute path of a previously declared binding outside any group
         * @return this builder
         * @throws XmlException if the path is unknown or belongs to a group
         */
        public Builder<D> required(final String path) {
            spec.require(path);
            return this;
        }

        /**
         * Compares complete start and end names in skipped subtrees.
         * By default a balanced but mismatched pair such as {@code <a></b>}
         * can pass through an unselected subtree. This option retains the
         * open names needed to check those pairs across stream refills.
         *
         * <p>Ignored text and content beyond early exit remain unchecked.
         * Use {@link Xml#validate(byte[])} to check a complete document.
         *
         * @return this builder
         */
        public Builder<D> strictSkip() {
            spec.strictSkip = true;
            return this;
        }

        /**
         * Compiles the declared paths into an immutable mapping.
         *
         * @param <T>      the result type
         * @param finisher converts a successfully scanned draft to a result, possibly {@code null}
         * @return an immutable mapping with its own engine pool
         * @throws NullPointerException if the finisher is null
         * @throws XmlException if targets conflict, a text target has mapped descendants,
         *                      or a path crosses a group declared in a different scope
         */
        public <T> XmlMapping<T> build(final Function<D, T> finisher) {
            Objects.requireNonNull(finisher, "finisher");
            return new XmlMapping<>(spec, finisher);
        }
    }

    /**
     * Declares paths inside a repeating {@code group}, relative to the group
     * element. Omit the leading slash. Each occurrence gets its own draft
     * and its own {@link #firstOf} choices. The group commits after its
     * bindings run, including for an empty element. {@link #endGroup()}
     * returns to the enclosing builder.
     *
     * @param <G> the group draft type
     * @param <P> the enclosing builder type
     */
    public static final class GroupBuilder<G, P> {

        private final Spec spec;
        private final P parent;
        private final int idx;
        private final String[] base;

        private GroupBuilder(final Spec spec, final P parent, final int idx, final String[] base) {
            this.spec = spec;
            this.parent = parent;
            this.idx = idx;
            this.base = base;
        }

        /**
         * Binds the text content of a child element, relative to the group
         * element (e.g. {@code prod/cProd}). Each non-blank occurrence
         * follows the same trimming and leaf rules as {@link Builder#text}.
         *
         * @param path    group-relative element path
         * @param binding stores the value on the group draft
         * @return this group builder
         * @throws NullPointerException if the binding is null
         * @throws XmlException if the path is invalid or the mapping exceeds 64 fields
         */
        public GroupBuilder<G, P> text(final String path, final XmlBinding<G> binding) {
            spec.addText(Spec.concat(base, Spec.elemSteps(path, false)), idx, path, binding);
            return this;
        }

        /**
         * Captures this group's complete XML after its children bind and before group commit.
         * Even an empty group produces a fragment. Its markup counts toward
         * {@link XmlLimits#maxFragmentBytes()}.
         *
         * @param binding receives the group draft and an independent XML String
         * @return this group builder
         * @throws NullPointerException if the binding is null
         * @throws XmlException if the mapping exceeds 64 fields
         */
        public GroupBuilder<G, P> elementXml(final BiConsumer<G, String> binding) {
            spec.addFragment(base, idx, binding);
            return this;
        }

        /**
         * Captures each matching descendant as a literal XML string, including
         * its tags. Each fragment has its own {@link XmlLimits#maxFragmentBytes()}
         * budget, even when the group also captures its enclosing XML.
         *
         * @param path    group-relative element path
         * @param binding receives the group draft and XML
         * @return this group builder
         * @throws NullPointerException if the binding is null
         * @throws XmlException if the path is invalid or the mapping exceeds 64 fields
         */
        public GroupBuilder<G, P> elementXml(final String path, final BiConsumer<G, String> binding) {
            spec.addFragment(Spec.concat(base, Spec.elemSteps(path, false)), idx, binding);
            return this;
        }

        /**
         * Binds an attribute, relative to the group element: {@code @nItem}
         * addresses the group element itself, {@code prod@ean} a descendant.
         *
         * @param path    group-relative attribute path
         * @param binding stores the value on the group draft
         * @return this group builder
         * @throws NullPointerException if the binding is null
         * @throws XmlException if the path is invalid or the mapping exceeds 64 fields
         */
        public GroupBuilder<G, P> attr(final String path, final XmlBinding<G> binding) {
            spec.addAttr(path, false, base, idx, binding);
            return this;
        }

        /**
         * Binds the first non-blank alternative in document order. The choice
         * resets on entry to each occurrence, including nested groups.
         *
         * @param binding stores the winning value on the group draft
         * @param paths   two or more group-relative element paths
         * @return this group builder
         * @throws NullPointerException if the binding is null
         * @throws XmlException if fewer than two paths are supplied, a path is invalid
         *                      or the mapping exceeds 64 fields
         */
        public GroupBuilder<G, P> firstOf(final XmlBinding<G> binding, final String... paths) {
            spec.addFirstOf(paths, false, base, idx, binding);
            return this;
        }

        /**
         * Declares a nested repeating element inside this group.
         *
         * @param <G2>   the nested group draft type
         * @param path   group-relative path of the repeating element
         * @param draft  creates one draft per occurrence
         * @param commit appends each completed occurrence to this group's draft
         * @return a builder scoped to the nested group
         * @throws NullPointerException if the draft supplier or commit callback is null
         * @throws XmlException if the path is invalid or the group is already declared
         */
        public <G2> GroupBuilder<G2, GroupBuilder<G, P>> group(
                final String path, final Supplier<G2> draft,
                final BiConsumer<G, G2> commit
        ) {
            final String[] steps = Spec.concat(base, Spec.elemSteps(path, false));
            final int nested = spec.addGroup(steps, path, idx, draft, commit);
            return new GroupBuilder<>(spec, this, nested, steps);
        }

        /**
         * Closes this group scope.
         *
         * @return the enclosing builder
         */
        public P endGroup() {
            return parent;
        }
    }

    /**
     * Mutable declaration set shared by the root and group builders.
     * Paths are stored as absolute steps. Multiple alternative paths can
     * point to one field, while field masks track choice and capture semantics.
     */
    private static final class Spec {

        private static final String[] NO_STEPS = new String[0];

        final Supplier<?> rootDraft;
        final List<Entry> entries = new ArrayList<>();
        final List<Group> groups = new ArrayList<>();
        final List<XmlBinding<?>> fields = new ArrayList<>();
        final List<Integer> fieldGroup = new ArrayList<>();
        final Map<String, Integer> fieldByPath = new HashMap<>();
        long fragmentMask;
        long onceMask;
        long requiredMask;
        boolean strictSkip;

        Spec(final Supplier<?> rootDraft) {
            this.rootDraft = rootDraft;
        }

        static String display(final String[] steps, final String attr) {
            final StringBuilder sb = new StringBuilder();
            for (final String s : steps) {
                sb.append('/').append(s);
            }
            if (attr != null) {
                sb.append('@').append(attr);
            }
            return sb.toString();
        }

        static String[] elemSteps(final String path, final boolean absolute) {
            if (path == null) {
                throw new XmlException("Path must not be null");
            }
            String p = path;
            if (absolute) {
                if (!p.startsWith("/")) {
                    throw new XmlException("Path must start with '/': " + path);
                }
                p = p.substring(1);
            } else if (p.startsWith("/")) {
                throw new XmlException("Group-relative path must not start with '/': " + path);
            }
            if (p.isEmpty()) {
                throw new XmlException("Path must name an element: " + path);
            }
            final String[] steps = p.split("/", -1);
            for (final String step : steps) {
                validateStep(step, path);
            }
            return steps;
        }

        static void validateStep(final String step, final String path) {
            if (step.isEmpty()) {
                throw new XmlException("Empty step in path: " + path);
            }
            for (int i = 0; i < step.length(); i++) {
                final char c = step.charAt(i);
                if (c <= ' ' || c == '<' || c == '>' || c == '@' || c == '&' || c == '"' || c == '\'' || c == '=') {
                    throw new XmlException("Invalid character '" + c + "' in path: " + path);
                }
            }
        }

        static String[] concat(final String[] base, final String[] rel) {
            if (rel.length == 0) {
                return base;
            }
            final String[] all = new String[base.length + rel.length];
            System.arraycopy(base, 0, all, 0, base.length);
            System.arraycopy(rel, 0, all, base.length, rel.length);
            return all;
        }

        int newField(final XmlBinding<?> binding, final int group) {
            Objects.requireNonNull(binding, "binding");
            if (fields.size() == 64) {
                throw new XmlException("A mapping supports at most 64 bound fields");
            }
            fields.add(binding);
            fieldGroup.add(group);
            return fields.size() - 1;
        }

        void addText(final String[] steps, final int group, final String path, final XmlBinding<?> binding) {
            final int f = newField(binding, group);
            entries.add(new Entry(steps, null, f, group, display(steps, null)));
            fieldByPath.putIfAbsent(display(steps, null), f);
        }

        <D> void addFragment(final String[] steps, final int group, final BiConsumer<D, String> binding) {
            Objects.requireNonNull(binding, "binding");
            final XmlBinding<D> xml = (draft, value) -> binding.accept(draft, value.asString());
            addFragmentBinding(steps, group, xml);
        }

        void addFragmentBinding(final String[] steps, final int group, final XmlBinding<?> binding) {
            final int field = newField(binding, group);
            fragmentMask |= 1L << field;
            final String path = display(steps, null);
            entries.add(new Entry(steps, null, field, group, path));
            fieldByPath.putIfAbsent(path, field);
        }

        void addAttr(
                final String path, final boolean absolute, final String[] base, final int group,
                final XmlBinding<?> binding
        ) {
            final int at = path == null ? -1 : path.lastIndexOf('@');
            if (at < 0) {
                throw new XmlException("Attribute path must contain '@': " + path);
            }
            final String name = path.substring(at + 1);
            validateStep(name, path);
            final String elem = path.substring(0, at);
            String[] steps;
            if (absolute) {
                steps = elemSteps(elem, true);
            } else {
                steps = elem.isEmpty() ? NO_STEPS : elemSteps(elem, false);
                steps = concat(base, steps);
            }
            if (steps.length == 0) {
                throw new XmlException("Attribute path must name an element: " + path);
            }
            final int f = newField(binding, group);
            entries.add(new Entry(steps, name, f, group, display(steps, name)));
            fieldByPath.putIfAbsent(display(steps, name), f);
        }

        void addFirstOf(
                final String[] paths, final boolean absolute, final String[] base, final int group,
                final XmlBinding<?> binding
        ) {
            if (paths == null || paths.length < 2) {
                throw new XmlException("firstOf requires at least two alternative paths");
            }
            final int f = newField(binding, group);
            onceMask |= 1L << f;
            for (final String path : paths) {
                String[] steps = elemSteps(path, absolute);
                if (!absolute) {
                    steps = concat(base, steps);
                }
                entries.add(new Entry(steps, null, f, group, display(steps, null)));
                fieldByPath.putIfAbsent(display(steps, null), f);
            }
        }

        int addGroup(
                final String[] steps, final String path, final int parent, final Supplier<?> draft,
                final BiConsumer<?, ?> commit
        ) {
            Objects.requireNonNull(draft, "draft");
            Objects.requireNonNull(commit, "commit");
            for (final Group g : groups) {
                if (java.util.Arrays.equals(g.steps, steps)) {
                    throw new XmlException("Duplicate group path: " + path);
                }
            }
            groups.add(new Group(steps, parent, draft, commit));
            return groups.size() - 1;
        }

        void require(final String path) {
            final Integer f = fieldByPath.get(path);
            if (f == null) {
                throw new XmlException("required() must reference a declared path: " + path);
            }
            if (fieldGroup.get(f) != -1) {
                throw new XmlException("Paths inside groups cannot be required: " + path);
            }
            requiredMask |= 1L << f;
        }
    }

    /**
     * One path targeting a binding in the compiled mapping.
     *
     * @param steps   absolute element names from the document root
     * @param attr    raw attribute name, or {@code null} for an element target
     * @param field   binding ID, shared by all paths in one choice
     * @param group   owning group ID, or {@code -1} for the document draft
     * @param display path used in diagnostics
     */
    private record Entry(String[] steps, String attr, int field, int group, String display) {
    }

    /**
     * Declaration of one repeating scope.
     *
     * @param steps  absolute path of the repeating element
     * @param parent enclosing group ID, or {@code -1} for the document
     * @param draft  factory for a single occurrence
     * @param commit callback attaching the completed draft to its parent
     */
    private record Group(String[] steps, int parent, Supplier<?> draft, BiConsumer<?, ?> commit) {
    }

    /**
     * Temporary path trie node. Insertion order fixes the breadth-first state
     * numbering shared by compiled tables and generated lookups.
     */
    private static final class Node {
        final String name;
        final Map<String, Node> children = new LinkedHashMap<>();
        final List<String> attrNames = new ArrayList<>();
        final List<Integer> attrFields = new ArrayList<>();
        int text = -1;
        int fragment = -1;
        int group = -1;
        int id = -1;

        Node(final String name) {
            this.name = name;
        }
    }
}
