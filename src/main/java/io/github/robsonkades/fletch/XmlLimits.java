/*
 * Copyright 2026 Robson Kades
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.robsonkades.fletch;

/**
 * Immutable resource limits shared by extraction and whole-document validation.
 * Each call starts with fresh counters. Extraction uses {@link #defaults()}
 * and validation uses {@link #untrustedInput()} unless given explicit limits.
 *
 * <pre>{@code
 * XmlLimits limits = XmlLimits.builder()
 *         .maxInputBytes(8 * 1024 * 1024)
 *         .maxDepth(64)
 *         .maxElements(100_000)
 *         .maxNameBytes(256)
 *         .maxAttributesPerElement(32)
 *         .maxTextBytes(1024 * 1024)
 *         .build();
 * Book book = Xml.extract(bytes, limits, BOOK_MAPPING);
 * }</pre>
 *
 * <p>Limits apply to the input and structure actually consumed by extraction;
 * they do not turn selective extraction into whole-document validation. Depth,
 * element counts, start-tag names and attributes include skipped subtrees.
 * Extraction counts text and CDATA within each selected value. In
 * {@link Xml#validate(byte[], XmlLimits) validation}, the text budget covers
 * the entire root including descendant text. Each attribute has its own
 * text budget. A cursor replay does not count an element twice.
 *
 * <p>Limit violations raise {@link XmlException}. Earlier callbacks may
 * already have run. Capturing an element with {@link XmlCursor#elementXml()}
 * or {@link XmlMapping.Builder#element} also applies {@link #maxFragmentBytes()}.
 *
 * <p>The defaults preserve the existing resource ceilings: 16 MiB per text or
 * attribute value, 16 MiB per fragment and 1,024 attributes per element, with no additional input,
 * depth, element-count or name-length limit. Independent implementation ceilings
 * still apply: buffered documents must fit a Java array, and streaming token
 * windows and copied open-name scratch are capped at 16 MiB. These limits do not
 * bound allocations made by caller callbacks or guarantee a maximum heap size.
 */
public final class XmlLimits {
    private static final XmlLimits DEFAULTS = new Builder().build();
    private static final XmlLimits UNTRUSTED_INPUT = new Builder()
            .maxInputBytes(2 * 1024 * 1024)
            .maxDepth(64)
            .maxElements(20_000)
            .maxNameBytes(256)
            .maxAttributesPerElement(64)
            .maxTextBytes(1024 * 1024)
            .build();

    /** Original input byte budget. See {@link #maxInputBytes()}. */
    final long maxInputBytes;
    /** Maximum depth, with the root at one. See {@link #maxDepth()}. */
    final int maxDepth;
    /** Maximum number of distinct start tags. See {@link #maxElements()}. */
    final long maxElements;
    /** UTF-8 budget for a single raw name. See {@link #maxNameBytes()}. */
    final int maxNameBytes;
    /** Attribute count ceiling for a single start tag. See {@link #maxAttributesPerElement()}. */
    final int maxAttributesPerElement;
    /** Raw text or attribute budget in UTF-8 bytes. See {@link #maxTextBytes()}. */
    final int maxTextBytes;
    /** UTF-8 budget for an entire captured element. See {@link #maxFragmentBytes()}. */
    final int maxFragmentBytes;

    private XmlLimits(final Builder builder) {
        maxInputBytes = builder.maxInputBytes;
        maxDepth = builder.maxDepth;
        maxElements = builder.maxElements;
        maxNameBytes = builder.maxNameBytes;
        maxAttributesPerElement = builder.maxAttributesPerElement;
        maxTextBytes = builder.maxTextBytes;
        maxFragmentBytes = builder.maxFragmentBytes;
    }

    /**
     * Returns the existing extraction ceilings without additional limits.
     *
     * @return the shared, immutable default limits
     */
    public static XmlLimits defaults() {
        return DEFAULTS;
    }

    /**
     * Returns the default profile for whole-document validation. It allows 2 MiB of
     * original input, depth 64, 20,000 elements, 256 UTF-8 bytes per name,
     * 64 attributes per element and 1 MiB of text. The fragment limit remains 16 MiB.
     *
     * @return shared immutable limits suitable as a starting point for untrusted documents
     */
    public static XmlLimits untrustedInput() {
        return UNTRUSTED_INPUT;
    }

    /**
     * Starts a resource limit configuration.
     *
     * @return a fresh builder initialized with the default limits
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Returns the maximum original input size, in bytes, including a BOM or
     * encoding declaration. Strings count UTF-8 bytes. Legacy byte encodings
     * count original bytes before transcoding. Their UTF-8 size can be larger.
     *
     * <p>Arrays and strings are checked in full, even with early exit. Streams
     * are limited as they are read, including read-ahead. If parsing needs more
     * input at the limit, one extra byte may be consumed to distinguish EOF from
     * oversized input. UTF-8 and US-ASCII mappings can exit early. Document
     * cursors and ISO-8859-1 or UTF-16 mappings consume the stream before
     * returning successfully. Bindings may run before a later stream error.
     *
     * @return the input byte limit; {@link Long#MAX_VALUE} adds no limit
     */
    public long maxInputBytes() {
        return maxInputBytes;
    }

    /**
     * Returns the depth limit, counting the document element as depth 1.
     *
     * @return maximum element depth
     */
    public int maxDepth() {
        return maxDepth;
    }

    /**
     * Returns the element count limit, including empty elements and skipped subtrees.
     *
     * @return maximum distinct start tags scanned
     */
    public long maxElements() {
        return maxElements;
    }

    /**
     * Returns the maximum UTF-8 byte length of an element or attribute name,
     * including any prefix. Start tags are checked throughout scanned content;
     * end tags in skipped subtrees are also measured when this limit is set.
     * Processing-instruction targets and declaration pseudo-attributes are excluded.
     *
     * @return the name byte limit
     */
    public int maxNameBytes() {
        return maxNameBytes;
    }

    /**
     * Returns the attribute count limit, including namespace declarations.
     *
     * @return maximum attributes per scanned start tag
     */
    public int maxAttributesPerElement() {
        return maxAttributesPerElement;
    }

    /**
     * Returns the maximum UTF-8 content bytes per selected text value or per
     * attribute in any scanned start tag. Bytes are counted before entity
     * decoding, whitespace normalization and trimming. Text and CDATA runs
     * within a selected value count together. During validation, all text
     * and CDATA within the root count toward one total. Markup is excluded.
     *
     * @return the content byte limit
     */
    public int maxTextBytes() {
        return maxTextBytes;
    }

    /**
     * Returns the maximum UTF-8 size of one captured element, including its tags.
     * The same budget applies to literal XML and {@link XmlMapping.Builder#element}
     * captures. Nested markup and unchanged entity spellings count toward this
     * limit. A value of zero prevents even an empty element from being captured.
     *
     * @return the fragment byte limit (16 MiB by default)
     */
    public int maxFragmentBytes() {
        return maxFragmentBytes;
    }

    /**
     * Mutable configuration builder; use one thread while constructing limits.
     */
    public static final class Builder {
        private long maxInputBytes = Long.MAX_VALUE;
        private int maxDepth = Integer.MAX_VALUE;
        private long maxElements = Long.MAX_VALUE;
        private int maxNameBytes = Integer.MAX_VALUE;
        private int maxAttributesPerElement = 1024;
        private int maxTextBytes = 16 * 1024 * 1024;
        private int maxFragmentBytes = 16 * 1024 * 1024;

        private Builder() {
        }

        /**
         * Sets the original input byte limit. See {@link XmlLimits#maxInputBytes()}.
         *
         * @param value positive maximum; {@link Long#MAX_VALUE} adds no limit
         * @return this builder
         * @throws IllegalArgumentException if value is not positive
         */
        public Builder maxInputBytes(final long value) {
            if (value <= 0) {
                throw new IllegalArgumentException("maxInputBytes must be positive");
            }
            maxInputBytes = value;
            return this;
        }

        /**
         * Sets the element depth limit, including skipped and self-closing elements.
         *
         * @param value positive maximum; the document element has depth 1
         * @return this builder
         * @throws IllegalArgumentException if value is not positive
         */
        public Builder maxDepth(final int value) {
            if (value <= 0) {
                throw new IllegalArgumentException("maxDepth must be positive");
            }
            maxDepth = value;
            return this;
        }

        /**
         * Sets the distinct scanned element limit. Cursor replays are counted once.
         *
         * @param value positive maximum; {@link Long#MAX_VALUE} adds no limit
         * @return this builder
         * @throws IllegalArgumentException if value is not positive
         */
        public Builder maxElements(final long value) {
            if (value <= 0) {
                throw new IllegalArgumentException("maxElements must be positive");
            }
            maxElements = value;
            return this;
        }

        /**
         * Sets the element and attribute name limit, measured in UTF-8 bytes.
         *
         * @param value positive maximum
         * @return this builder
         * @throws IllegalArgumentException if value is not positive
         */
        public Builder maxNameBytes(final int value) {
            if (value <= 0) {
                throw new IllegalArgumentException("maxNameBytes must be positive");
            }
            maxNameBytes = value;
            return this;
        }

        /**
         * Sets the attribute count limit. Zero permits only attribute-free elements.
         *
         * @param value maximum from 0 through the implementation ceiling of 1,024
         * @return this builder
         * @throws IllegalArgumentException if value is outside that range
         */
        public Builder maxAttributesPerElement(final int value) {
            if (value < 0 || value > 1024) {
                throw new IllegalArgumentException("maxAttributesPerElement must be between 0 and 1024");
            }
            maxAttributesPerElement = value;
            return this;
        }

        /**
         * Sets the selected text and scanned attribute content limit.
         *
         * @param value maximum from 0 through the implementation ceiling of 16 MiB
         * @return this builder
         * @throws IllegalArgumentException if value is outside that range
         */
        public Builder maxTextBytes(final int value) {
            if (value < 0 || value > 16 * 1024 * 1024) {
                throw new IllegalArgumentException("maxTextBytes must be between 0 and 16777216");
            }
            maxTextBytes = value;
            return this;
        }

        /**
         * Limits each captured element, including markup, after transcoding to UTF-8.
         *
         * @param value nonnegative maximum in bytes
         * @return this builder
         * @throws IllegalArgumentException if value is negative
         */
        public Builder maxFragmentBytes(final int value) {
            if (value < 0) {
                throw new IllegalArgumentException("maxFragmentBytes must be nonnegative");
            }
            maxFragmentBytes = value;
            return this;
        }

        /**
         * Captures this builder's configuration.
         *
         * @return a new immutable snapshot, unaffected by later changes to this builder
         */
        public XmlLimits build() {
            return new XmlLimits(this);
        }
    }
}
