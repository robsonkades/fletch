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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Scans XML bytes for cursor extraction, mapping execution and whole-document
 * validation. Each instance owns mutable input state and scratch buffers for
 * one operation at a time.
 *
 * <p>{@link XmlCursorEngine} keeps the whole document or one captured element
 * stable for replay. {@link XmlMappingEngine} and {@link XmlValidator} can
 * advance a sliding window on stream input. {@link #more} preserves an
 * unfinished token and reports how far its window offsets moved.
 *
 * <p>After encoding detection, positions refer to UTF-8 bytes. A local
 * index {@code i} corresponds to {@code base + i} in the normalized document.
 * The original input budget is accounted for separately. Unless stated
 * otherwise, byte ranges include the start and exclude the end.
 */
abstract class ByteScanner {

    /** Maximum bytes in the decoding buffer or a single streaming token window. */
    static final int MAX_TEXT = 16 * 1024 * 1024;
    /** Initial stream buffer size for normal extraction, in bytes. */
    static final int DEFAULT_WINDOW = 64 * 1024;
    /** Implementation ceiling on attributes per start tag. */
    static final int MAX_ATTRIBUTES = 1024;
    private static final int RETAIN = 1 << 20;
    private static final int MAX_DECLARATION_BYTES = 4096;
    private static final int TAG_SPACE = 0;
    private static final int TAG_NAME = 1;
    private static final int TAG_EQUALS = 2;
    private static final int TAG_QUOTE = 3;
    private static final int TAG_VALUE = 4;
    /**
     * Largest array the JVM can reliably allocate; also the document-size ceiling for buffered streams.
     */
    private static final int MAX_ARRAY = Integer.MAX_VALUE - 8;
    private static final byte[] ENCODING = "encoding".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] VERSION = "version".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] STANDALONE = "standalone".getBytes(StandardCharsets.US_ASCII);
    /** Initial stream window size in bytes before applying the input budget. */
    final int window;
    /** Budgets for the current operation, restored to defaults on release. */
    XmlLimits limits = XmlLimits.defaults();
    /** Enables complete end-tag name comparisons throughout skipped subtrees. */
    boolean strictSkip;
    /** Absolute start of the outermost open capture, or {@code -1} when none is open. */
    long fragmentStart = -1;

    /** Active input, backed by caller bytes, a transcode buffer or the stream window. */
    byte[] b;
    /** Exclusive end of readable bytes in {@link #b}. */
    int n;
    /** Initial scan index after a byte-order mark or at the start of a borrowed range. */
    int scanFrom;
    /** Borrowed stream, or {@code null} for fully buffered input. */
    InputStream src;
    /** Whether the current stream has reached the end of input. */
    boolean eof;
    /** Absolute offset of the first window byte, advanced on compaction. */
    long base;

    /** Reusable UTF-8 storage for decoded entities, normalized values and mixed text. */
    byte[] cook = new byte[256];
    /** Number of bytes written to {@link #cook} for the current value. */
    int cookLen;
    /** Reusable array for the initial input window or a fully buffered stream. */
    byte[] io;
    /** Scratch for encoded strings, transcoded documents or a transcoder's raw input. */
    byte[] trans;

    /** Backing array for the last selected value. Consume its range before scanning again. */
    byte[] valA;
    /** Inclusive value start in {@link #valA}. */
    int valS;
    /** Exclusive value end, equal to {@link #valS} for blank text. */
    int valE;
    private long inputBytes;
    private boolean asciiInput;
    private Transcoder transcoder;
    private long elements;
    private long lastElementOffset = -1;
    private byte[] fragmentPrefix;
    private int[] nameSpans = new int[32];
    private byte[] nameBytes;
    /** Pairs of start and end offsets for attribute names of the current tag, in source order. */
    int[] attributeSpans;
    /** Optional parallel value ranges, excluding quotes, for mappings with attribute bindings. */
    int[] attributeValues;
    /** Number of valid offset entries after a complete tag, twice the number of attributes. */
    int attributeEnd;
    // Wide tags use an index into attributeSpans; zero denotes an empty slot.
    // Both arrays are bounded by MAX_ATTRIBUTES and contain no document references.
    private int[] attributeTable;
    private int attributeMask;
    // Anchored token scans resume after a short read. Absolute keys survive window
    // compaction; saved tag spans are shifted only when their window moves.
    private long scannedNameStart = -1;
    private long scannedNameEnd;
    private boolean scannedNameComplete;
    private long closingStart = -1;
    private long closingScan;
    private long tagStart = -1;
    private long tagBase;
    private int tagScan, tagState, tagCount;

    // ------------------------------------------------------------------ window refill
    private int tagAttrStart, tagAttrEnd, tagValueStart, tagQuote;
    private boolean tagSpace;
    private int textBytes;

    /**
     * Creates an idle scanner. Window storage is allocated on first stream use.
     *
     * @param window requested initial window size in bytes, rounded up to at least 16
     */
    ByteScanner(final int window) {
        this.window = Math.max(window, 16);
    }

    private static boolean ciEquals(final byte[] a, final int s, final int e, final String lower) {
        if (e - s != lower.length()) {
            return false;
        }
        for (int i = 0; i < lower.length(); i++) {
            int c = a[s + i] & 0xFF;
            if (c >= 'A' && c <= 'Z') {
                c |= 0x20;
            }
            if (c != lower.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks the expanded size before narrowing it to an array length.
     * Each non-ASCII Latin-1 byte needs one additional byte in UTF-8.
     *
     * @param inputLength original byte count
     * @param highBytes   number of input bytes with the high bit set
     * @return required UTF-8 byte count
     * @throws XmlException if the result exceeds the array ceiling
     */
    static int latin1OutputLength(final int inputLength, final int highBytes) {
        final long length = (long) inputLength + highBytes;
        if (length > MAX_ARRAY) {
            throw new XmlException(
                    XmlException.Reason.LIMIT_EXCEEDED,
                    "Transcoded Latin-1 document exceeds " + MAX_ARRAY + " UTF-8 bytes", null
            );
        }
        return (int) length;
    }

    private static int hexDigit(final int c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    private static boolean xmlSpace(final byte c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    /**
     * Skips leading bytes whose unsigned value is at most the ASCII space.
     *
     * @param a value buffer
     * @param s inclusive start
     * @param e exclusive end
     * @return first remaining index, or {@code e} when all bytes were skipped
     */
    static int lstrip(final byte[] a, int s, final int e) {
        while (s < e && (a[s] & 0xFF) <= ' ') {
            s++;
        }
        return s;
    }

    /**
     * Skips trailing bytes whose unsigned value is at most the ASCII space.
     *
     * @param a value buffer
     * @param s inclusive start
     * @param e exclusive end
     * @return exclusive end of the remaining range, or {@code s} when all bytes were skipped
     */
    static int rstrip(final byte[] a, final int s, int e) {
        while (e > s && (a[e - 1] & 0xFF) <= ' ') {
            e--;
        }
        return e;
    }

    private static boolean allWs(final byte[] a, final int s, final int e) {
        for (int j = s; j < e; j++) {
            if ((a[j] & 0xFF) > ' ') {
                return false;
            }
        }
        return true;
    }

    /**
     * Refills the window while keeping {@code b[keep, n)} available. Compaction
     * can move the retained bytes even on the last read. Subtract a nonnegative
     * result from every live window index before resuming the scan.
     *
     * @param keep earliest byte still needed, or {@code n} to discard the window
     * @return left shift in bytes, or {@code -1} when no more input or movement is possible
     * @throws XmlException if reading, transcoding or a resource check fails
     */
    final int more(final int keep) {
        if (src == null || eof) {
            return -1;
        }
        if (transcoder == null && inputBytes == limits.maxInputBytes) {
            probeInputEnd();
            return -1;
        }
        int shift = 0;
        if (keep > 0 && (keep == n || n == b.length)) {
            if (fragmentStart >= 0) {
                saveFragmentPrefix(keep);
            }
            System.arraycopy(b, keep, b, 0, n - keep);
            n -= keep;
            base += keep;
            shift = keep;
        }
        if (n == b.length) {
            if (b.length >= MAX_TEXT) {
                throw limit("Token exceeds " + MAX_TEXT + " bytes", 0);
            }
            final long growth = transcoder == null ? Math.min(b.length, limits.maxInputBytes - inputBytes) : b.length;
            b = Arrays.copyOf(b, (int) Math.min(MAX_TEXT, n + growth));
            // Keep the last bounded window for the next document. A larger
            // working copy belongs only to this extraction.
            if (b.length <= RETAIN) {
                io = b;
            }
        }
        try {
            final int r = transcoder == null ? readInput() : transcoder.read();
            if (r < 0) {
                eof = true;
                return shift == 0 ? -1 : shift;
            }
            n += r;
            return shift;
        } catch (IOException e) {
            throw new XmlException(XmlException.Reason.IO, "Error reading XML stream", e);
        }
    }

    // ------------------------------------------------------------------ encoding detection

    /**
     * Reads the remaining stream fully — for engines that buffer whole documents.
     */
    final void drainFully() {
        try {
            while (!eof) {
                if (inputBytes == limits.maxInputBytes) {
                    probeInputEnd();
                    break;
                }
                if (n == b.length) {
                    // A document exactly filling the buffer needs no larger array.
                    final int next = src.read();
                    if (next < 0) {
                        eof = true;
                        break;
                    }
                    if (b.length >= MAX_ARRAY) {
                        throw limit("Document exceeds the maximum supported size of 2 GiB", 0);
                    }
                    b = Arrays.copyOf(
                            b, (int) Math.min(
                                    MAX_ARRAY,
                                    Math.min(b.length * 2L, n + limits.maxInputBytes - inputBytes)
                            )
                    );
                    if (b.length <= RETAIN) {
                        io = b;
                    }
                    b[n++] = (byte) next;
                    inputBytes++;
                    continue;
                }
                final int r = readInput();
                if (r < 0) {
                    eof = true;
                } else {
                    n += r;
                }
            }
        } catch (IOException e) {
            throw new XmlException(XmlException.Reason.IO, "Error reading XML stream", e);
        }
        src = null;
    }

    /**
     * Restrict read-ahead to the remaining original-byte budget.
     */
    private int readInput() throws IOException {
        final int read = readOriginal(b, n);
        if (read > 0 && asciiInput) {
            validateAscii(n, n + read);
        }
        return read;
    }

    private int readOriginal(final byte[] target, final int offset) throws IOException {
        final int length = (int) Math.min(target.length - offset, limits.maxInputBytes - inputBytes);
        int read = src.read(target, offset, length);
        if (read == 0) {
            // Some InputStreams make no progress on bulk reads; do not spin forever.
            final int one = src.read();
            if (one < 0) {
                return -1;
            }
            target[offset] = (byte) one;
            read = 1;
        }
        if (read > 0) {
            inputBytes += read;
        }
        return read;
    }

    /**
     * One-byte lookahead distinguishes an exact-size stream from an oversized one.
     */
    private void probeInputEnd() {
        try {
            if (src.read() >= 0) {
                throw new XmlException(
                        XmlException.Reason.LIMIT_EXCEEDED, "Input exceeds " + limits.maxInputBytes
                        + " bytes (byte offset " + inputBytes + ")", null
                );
            }
            eof = true;
        } catch (IOException e) {
            throw new XmlException(XmlException.Reason.IO, "Error reading XML stream", e);
        }
    }

    /**
     * Points the scanner at a streaming source, resetting window state. The
     * caller decides how to consume it ({@link #drainFully} or incremental
     * {@link #more} refills).
     *
     * @param stream caller-owned source to read without closing
     */
    final void beginStream(final InputStream stream) {
        resetTokenScans();
        // A previous request with a tiny budget must not shrink future reads.
        final int initial = (int) Math.min(window, limits.maxInputBytes);
        if (io == null || io.length < initial) {
            io = new byte[initial];
        }
        b = io;
        n = 0;
        base = 0;
        eof = false;
        src = stream;
        inputBytes = 0;
        elements = 0;
        lastElementOffset = -1;
    }

    /**
     * Reads the initial bytes, detects the encoding and configures incremental
     * transcoding when needed. The first token starts at {@link #scanFrom}.
     *
     * @param input caller-owned stream
     * @throws XmlException if the input cannot be read or the encoding is invalid
     */
    final void beginEncodedStream(final InputStream input) {
        beginStream(input);
        // At most a UTF-8 BOM and "<?xml " are needed to recognize a declaration.
        while (n < 9 && n < limits.maxInputBytes && more(0) >= 0) {
        }
        detectEncoding();
    }

    /**
     * Drains a transcoded stream on early exit to enforce the original byte
     * budget and detect incomplete UTF-16 sequences. Native UTF-8 and US-ASCII
     * streams keep their current read position.
     */
    final void finishTranscoding() {
        if (transcoder != null) {
            while (more(n) >= 0) {
            }
        }
    }

    /**
     * Drops every reference to caller-supplied data — the document array (or
     * view) and the stream. Engines call it from a finally block covering
     * source preparation and parsing, before any return to the pool.
     */
    final void releaseSource() {
        resetTokenScans();
        fragmentStart = -1;
        asciiInput = false;
        transcoder = null;
        src = null;
        b = null;
        valA = null;
        limits = XmlLimits.defaults();
    }

    /**
     * Drops outlier scratch buffers before either engine is returned to a pool.
     */
    final void trimForReuse() {
        limits = XmlLimits.defaults();
        if (io != null && io.length > RETAIN) {
            io = null;
        }
        if (trans != null && trans.length > RETAIN) {
            trans = null;
        }
        if (fragmentPrefix != null && fragmentPrefix.length > RETAIN) {
            fragmentPrefix = null;
        }
        if (cook.length > RETAIN) {
            cook = new byte[256];
        }
        if (nameBytes != null && nameBytes.length > RETAIN) {
            nameBytes = null;
        }
        if (nameSpans.length > RETAIN / Integer.BYTES) {
            nameSpans = new int[32];
        }
        if (attributeSpans != null && attributeSpans.length > RETAIN / Integer.BYTES) {
            attributeSpans = null;
        }
    }

    /**
     * Preserve only the part of this window belonging to the open fragment.
     */
    private void saveFragmentPrefix(final int end) {
        final int length = fragmentLength(fragmentStart, end);
        final int from = (int) Math.max(0L, fragmentStart - base);
        final int offset = (int) Math.max(0L, base - fragmentStart);
        if (fragmentPrefix == null || fragmentPrefix.length < length) {
            final long capacity = fragmentPrefix == null ? length : Math.max(length, 2L * fragmentPrefix.length);
            final int size = (int) Math.min(capacity, limits.maxFragmentBytes);
            fragmentPrefix = fragmentPrefix == null ? new byte[size] : Arrays.copyOf(fragmentPrefix, size);
        }
        System.arraycopy(b, from, fragmentPrefix, offset, end - from);
    }

    private int fragmentLength(final long start, final int end) {
        final long length = base + end - start;
        if (length > limits.maxFragmentBytes) {
            throw new XmlException("XML fragment exceeds " + limits.maxFragmentBytes + " bytes (byte offset " + start + ")");
        }
        return (int) length;
    }

    /**
     * Selects a complete XML fragment in {@link #valA}, joining any evicted
     * prefix to the live window. This validates character bytes and preserves
     * the original markup after transcoding.
     *
     * @param start absolute UTF-8 offset of the opening angle bracket
     * @param end   window index just past the final angle bracket
     * @throws XmlException if the fragment exceeds its budget or contains invalid characters
     */
    final void selectFragment(final long start, final int end) {
        final int length = fragmentLength(start, end);
        if (start >= base) {
            valA = b;
            valS = (int) (start - base);
        } else {
            saveFragmentPrefix(end);
            valA = fragmentPrefix;
            valS = (int) (start - fragmentStart);
        }
        valE = valS + length;
        final int invalid = Utf8.invalidXml(valA, valS, valE, false);
        if (invalid >= 0) {
            throw new XmlException("Invalid UTF-8 or XML character data (byte offset "
                    + (start + invalid - valS) + ")");
        }
    }

    /**
     * Checks a complete document before setting the initial scan position.
     *
     * @param doc   bytes containing a document at offset zero
     * @param len   number of document bytes
     * @param sniff whether to detect the source encoding, false for already encoded UTF-8 text
     * @throws XmlException if the size or encoding is unacceptable
     */
    final void prepare(final byte[] doc, final int len, final boolean sniff) {
        checkInputSize(len);
        prepareRange(doc, 0, len);
        if (sniff) {
            detectEncoding();
        } else {
            scanFrom = utf8BomLength();
        }
    }

    /**
     * Resets scanning to a stable slice whose original input budget has
     * already been checked. No encoding detection or copying occurs here.
     *
     * @param doc   borrowed byte buffer
     * @param start first byte to scan
     * @param end   exclusive scan boundary
     */
    final void prepareRange(final byte[] doc, final int start, final int end) {
        resetTokenScans();
        src = null;
        eof = false;
        base = 0;
        elements = 0;
        lastElementOffset = -1;
        b = doc;
        n = end;
        scanFrom = start;
    }

    /**
     * Checks a known input length against the current document budget.
     *
     * @param length original byte count, or UTF-8 byte count for a string
     * @throws XmlException if the input is too large
     */
    final void checkInputSize(final long length) {
        if (length > limits.maxInputBytes) {
            throw new XmlException(
                    XmlException.Reason.LIMIT_EXCEEDED,
                    "Input exceeds " + limits.maxInputBytes + " bytes (byte offset 0)",
                    null
            );
        }
    }

    /**
     * Encodes decoded text into reusable UTF-8 storage. Large or tightly
     * limited inputs are sized before allocating the backing array.
     *
     * @param xml document text, regardless of any declared byte encoding
     * @throws XmlException if a surrogate is unpaired or the byte count exceeds a limit
     */
    final void prepareString(final String xml) {
        final int length = xml.length();
        checkInputSize(length);
        // Size large or tightly limited inputs once. This avoids successively
        // allocating one, two and four times the input length for wide text.
        final long bound = Math.min(RETAIN, limits.maxInputBytes);
        final int size = 3L * length > bound ? encodedSize(xml) : length;
        if (trans == null || trans.length < size) {
            trans = new byte[size];
        }
        int i = 0;
        while (i < length) {
            final char c = xml.charAt(i);
            if (c >= 128) {
                break;
            }
            trans[i++] = (byte) c;
        }
        final int end = i == length ? i : encodeRemaining(xml, i);
        prepare(trans, end, false);
    }

    private static int scalarAt(final String xml, final int i) {
        final int cp = xml.codePointAt(i);
        if (cp >= 0xD800 && cp <= 0xDFFF) {
            throw new XmlException(
                    XmlException.Reason.INVALID_XML,
                    "Unpaired surrogate in XML input (UTF-16 index " + i + ")", null
            );
        }
        return cp;
    }

    private int encodedSize(final String xml) {
        long bytes = xml.length();
        for (int i = 0; i < xml.length(); i++) {
            if (xml.charAt(i) < 128) {
                continue;
            }
            final int cp = scalarAt(xml, i);
            final int units = Character.charCount(cp);
            bytes += Utf8.width(cp) - units;
            checkInputSize(bytes);
            if (bytes > MAX_ARRAY) {
                throw limit("UTF-8 document exceeds maximum array size", 0);
            }
            i += units - 1;
        }
        return (int) bytes;
    }

    private int encodeRemaining(final String xml, int i) {
        final int length = xml.length();
        int out = i;
        while (i < length) {
            while (i < length && xml.charAt(i) < 0x80) {
                trans[out++] = (byte) xml.charAt(i++);
            }
            if (i == length) {
                break;
            }
            final int cp = scalarAt(xml, i);
            i += Character.charCount(cp);
            final int min = out + Utf8.width(cp) + (length - i);
            if (trans.length < min) {
                trans = Arrays.copyOf(trans, Math.min(RETAIN, Math.max(min, 2 * trans.length)));
            }
            out = Utf8.write(trans, out, cp);
        }
        return out;
    }

    /**
     * Checks nesting and counts each new start tag before creating its
     * cursor or draft. A replay at a previously scanned offset still checks
     * depth but does not spend the element budget a second time.
     *
     * @param depth  element depth, starting at one for the root
     * @param offset start-tag position in the current window
     * @throws XmlException if the depth or element count exceeds its limit
     */
    final void checkElement(final int depth, final int offset) {
        if (limits == XmlLimits.defaults()) {
            return;
        }
        if (depth > limits.maxDepth) {
            throw limit("Element depth exceeds " + limits.maxDepth, offset);
        }
        if (limits.maxElements == Long.MAX_VALUE) {
            return;
        }
        final long absolute = base + offset;
        if (absolute <= lastElementOffset) {
            return; // Cursor replay over already counted input.
        }
        if (elements == limits.maxElements) {
            throw limit("Element count exceeds " + limits.maxElements, offset);
        }
        elements++;
        lastElementOffset = absolute;
    }

    private int utf8BomLength() {
        return n >= 3 && b[0] == (byte) 0xEF && b[1] == (byte) 0xBB && b[2] == (byte) 0xBF ? 3 : 0;
    }

    /**
     * Reconciles the byte-order mark, UTF-16 prefix and XML declaration.
     * Buffered input is converted in place or into scratch storage. Stream
     * input can switch to incremental transcoding for subsequent refills.
     *
     * @throws XmlException if the input declares an unsupported or conflicting encoding
     */
    final void detectEncoding() {
        scanFrom = utf8BomLength();
        Charset utf16 = null;
        int bom = 0;
        if (n >= 2) {
            if (b[0] == (byte) 0xFE && b[1] == (byte) 0xFF) {
                utf16 = StandardCharsets.UTF_16BE;
                bom = 2;
            } else if (b[0] == (byte) 0xFF && b[1] == (byte) 0xFE) {
                utf16 = StandardCharsets.UTF_16LE;
                bom = 2;
            } else if (b[0] == 0 && b[1] == '<') {
                utf16 = StandardCharsets.UTF_16BE;
            } else if (b[0] == '<' && b[1] == 0) {
                utf16 = StandardCharsets.UTF_16LE;
            }
        }
        if (utf16 != null) {
            if (src != null) {
                beginTranscoding(bom, utf16);
            } else {
                decodeUtf16(bom, utf16);
            }
        }

        final Charset declared = declaredEncoding();
        if (declared == null) {
            return;
        }
        if (utf16 != null) {
            if (declared != utf16 && declared != StandardCharsets.UTF_16) {
                throw fail("Encoding declaration conflicts with UTF-16 input", 0);
            }
        } else if (scanFrom != 0 && declared != StandardCharsets.UTF_8) {
            throw fail("Encoding declaration conflicts with UTF-8 BOM", 0);
        } else if (declared == StandardCharsets.US_ASCII) {
            validateAscii(scanFrom, n);
            asciiInput = true;
        } else if (declared == StandardCharsets.ISO_8859_1) {
            if (src != null) {
                beginTranscoding(scanFrom, declared);
            } else {
                latin1(b, scanFrom, n);
            }
        } else if (declared != StandardCharsets.UTF_8) {
            throw fail("Encoding declaration conflicts with input bytes", scanFrom);
        }
    }

    private void beginTranscoding(final int skip, final Charset charset) {
        transcoder = new Transcoder(skip, charset);
        eof = false;
        n = scanFrom = 0;
        while (n < 6 && more(0) >= 0) {
        }
    }

    /**
     * Keeps original-byte accounting separate from UTF-8 scanner positions.
     * The prefix is already charged. A scalar can span two input reads and
     * its UTF-8 representation can straddle a full token window.
     */
    private final class Transcoder {
        private final Charset charset;
        private final byte[] raw;
        private final byte[] partial = new byte[4];
        private int pos, end, next, stop;
        private boolean exhausted;

        Transcoder(final int skip, final Charset charset) {
            this.charset = charset;
            if (src == null) {
                raw = b;
                pos = skip;
                end = n;
                inputBytes = n;
                exhausted = true;
                return;
            }
            end = n - skip;
            // The scanner window is io. The independent trans scratch can
            // hold original bytes while the window receives UTF-8 output.
            final int size = Math.max(8192, end);
            if (trans == null || trans.length < size) {
                trans = new byte[size];
            }
            raw = trans;
            System.arraycopy(b, skip, raw, 0, end);
            exhausted = eof;
        }

        private int octet() throws IOException {
            if (pos == end) {
                if (exhausted) {
                    return -1;
                }
                if (inputBytes == limits.maxInputBytes) {
                    probeInputEnd();
                    exhausted = true;
                    return -1;
                }
                final int read = readOriginal(raw, 0);
                if (read < 0) {
                    exhausted = true;
                    return -1;
                }
                end = read;
                pos = 0;
            }
            return raw[pos++] & 255;
        }

        private int unit() throws IOException {
            final int a = octet();
            if (a < 0 || charset == StandardCharsets.ISO_8859_1) {
                return a;
            }
            final int c = octet();
            if (c < 0) {
                throw malformed(1);
            }
            return charset == StandardCharsets.UTF_16LE ? a | (c << 8) : (a << 8) | c;
        }

        private XmlException malformed(final int consumed) {
            return new XmlException(
                    XmlException.Reason.INVALID_XML, "Malformed " + charset.name()
                    + " input (byte offset " + (inputBytes - (end - pos) - consumed) + ")", null
            );
        }

        private int scalar() throws IOException {
            final int cp = unit();
            if (cp < 0 || !Character.isSurrogate((char) cp)) {
                return cp;
            }
            if (!Character.isHighSurrogate((char) cp)) {
                throw malformed(2);
            }
            final int low = unit();
            if (low < 0 || !Character.isLowSurrogate((char) low)) {
                throw malformed(low < 0 ? 2 : 4);
            }
            return Character.toCodePoint((char) cp, (char) low);
        }

        int read() throws IOException {
            int out = n;
            while (next < stop && out < b.length) {
                b[out++] = partial[next++];
            }
            while (out < b.length) {
                // Return available data before blocking on the next raw chunk.
                if (out > n && pos == end) {
                    break;
                }
                final int cp = scalar();
                if (cp < 0) {
                    break;
                }
                if (cp < 128) {
                    b[out++] = (byte) cp;
                    continue;
                }
                if (b.length - out >= Utf8.width(cp)) {
                    out = Utf8.write(b, out, cp);
                } else {
                    stop = Utf8.write(partial, 0, cp);
                    next = 0;
                    while (out < b.length) {
                        b[out++] = partial[next++];
                    }
                }
            }
            return out == n ? -1 : out - n;
        }
    }

    // ------------------------------------------------------------------ leaf text

    private void validateAscii(final int start, final int end) {
        for (int i = start; i < end; i++) {
            if (b[i] < 0) {
                throw fail("Non-ASCII byte in US-ASCII input", i);
            }
        }
    }

    /**
     * Read through the declaration terminator before choosing a decoder.
     */
    private Charset declaredEncoding() {
        final int start = scanFrom;
        if (n - start < 6 || b[start] != '<' || b[start + 1] != '?' || b[start + 2] != 'x'
                || b[start + 3] != 'm' || b[start + 4] != 'l' || !xmlSpace(b[start + 5])) {
            return null;
        }
        final int limit = start + MAX_DECLARATION_BYTES;
        int search = start + 6;
        int gt;
        while ((gt = Swar.memchr(b, search, Math.min(n, limit), '>')) < 0) {
            if (n >= limit) {
                throw limit("XML declaration exceeds " + MAX_DECLARATION_BYTES + " bytes", start);
            }
            search = n;
            if (more(0) < 0) {
                throw fail("Unterminated XML declaration", start);
            }
        }
        if (b[gt - 1] != '?') {
            throw fail("Malformed XML declaration", gt);
        }
        final int end = gt - 1;
        Charset encoding = null;
        int i = start + 5;
        while (i < end) {
            if (!xmlSpace(b[i])) {
                throw fail("Malformed XML declaration", i);
            }
            while (i < end && xmlSpace(b[i])) {
                i++;
            }
            if (i == end) {
                break;
            }
            final int name = i;
            while (i < end && b[i] >= 'a' && b[i] <= 'z') {
                i++;
            }
            final boolean enc = Arrays.equals(b, name, i, ENCODING, 0, ENCODING.length);
            if (!enc && !Arrays.equals(b, name, i, VERSION, 0, VERSION.length)
                    && !Arrays.equals(b, name, i, STANDALONE, 0, STANDALONE.length)) {
                throw fail("Unknown XML declaration attribute", name);
            }
            while (i < end && xmlSpace(b[i])) {
                i++;
            }
            if (i == end || b[i++] != '=') {
                throw fail("Malformed XML declaration", i);
            }
            while (i < end && xmlSpace(b[i])) {
                i++;
            }
            if (i == end || (b[i] != '"' && b[i] != '\'')) {
                throw fail("Malformed XML declaration", i);
            }
            final int value = i + 1;
            i = Swar.memchr(b, value, end, b[i]);
            if (i < 0) {
                throw fail("Unterminated XML declaration attribute", value);
            }
            if (enc) {
                if (encoding != null) {
                    throw fail("Duplicate encoding declaration", name);
                }
                encoding = encodingName(value, i);
            }
            i++;
        }
        return encoding;
    }

    private Charset encodingName(final int s, final int e) {
        if (ciEquals(b, s, e, "utf-8") || ciEquals(b, s, e, "utf8")) {
            return StandardCharsets.UTF_8;
        }
        if (ciEquals(b, s, e, "us-ascii") || ciEquals(b, s, e, "ascii")) {
            return StandardCharsets.US_ASCII;
        }
        if (ciEquals(b, s, e, "iso-8859-1") || ciEquals(b, s, e, "iso8859-1")
                || ciEquals(b, s, e, "latin-1") || ciEquals(b, s, e, "latin1")) {
            return StandardCharsets.ISO_8859_1;
        }
        if (ciEquals(b, s, e, "utf-16")) {
            return StandardCharsets.UTF_16;
        }
        if (ciEquals(b, s, e, "utf-16le")) {
            return StandardCharsets.UTF_16LE;
        }
        if (ciEquals(b, s, e, "utf-16be")) {
            return StandardCharsets.UTF_16BE;
        }
        throw fail("Unsupported encoding: " + new String(b, s, e - s, StandardCharsets.ISO_8859_1), s);
    }

    private void latin1(final byte[] a, final int from, final int lim) {
        int extra = 0;
        for (int i = from; i < lim; i++) {
            if (a[i] < 0) {
                extra++;
            }
        }
        final int out = latin1OutputLength(lim - from, extra);
        if (trans == null || trans.length < out) {
            trans = new byte[Math.max(out, 1024)];
        }
        int w = 0;
        for (int i = from; i < lim; i++) {
            final int c = a[i] & 0xFF;
            if (c < 0x80) {
                trans[w++] = (byte) c;
            } else {
                trans[w++] = (byte) (0xC0 | (c >> 6));
                trans[w++] = (byte) (0x80 | (c & 0x3F));
            }
        }
        this.b = trans;
        this.n = w;
        this.base = 0;
        this.scanFrom = 0;
    }

    private void decodeUtf16(final int bom, final Charset charset) {
        // Size the normalized view without a document-sized char[] or String.
        final Transcoder decoder = new Transcoder(bom, charset);
        try {
            long length = 0;
            while (decoder.pos < decoder.end) {
                length += Utf8.width(decoder.scalar());
            }
            if (length > MAX_ARRAY) {
                throw limit("UTF-8 document exceeds maximum array size", 0);
            }
            if (trans == null || trans.length < length) {
                trans = new byte[(int) length];
            }
            decoder.pos = bom;
            int out = 0;
            while (decoder.pos < decoder.end) {
                out = Utf8.write(trans, out, decoder.scalar());
            }
            b = trans;
            n = out;
            scanFrom = 0;
        } catch (IOException ex) {
            throw new AssertionError("Buffered decoder cannot read a stream", ex);
        }
    }

    /**
     * Collects a selected element's text, including descendant text and CDATA,
     * and verifies its closing name. The result is the trimmed range
     * {@code valA[valS, valE)}. Blank text produces an empty range. Simple
     * content can point into the scan window. Decoded or mixed content uses
     * {@link #cook}. Keep the expected name stable across refills.
     *
     * @param name  buffer containing the expected opening name
     * @param off   first byte of the name
     * @param len   UTF-8 length of the name
     * @param start current window index immediately after the start tag
     * @param depth element depth, including this element
     * @return window index just past the end tag
     * @throws XmlException if the selected content is malformed or exceeds a limit
     */
    final int readLeafText(final byte[] name, final int off, final int len, int start, final int depth) {
        textBytes = 0;
        // One fused scan finds the '<' and detects dirtiness ('&' entity or
        // '\r' normalization) on the way, so clean values — the dominant
        // case — need no decoding buffer. The scan resumes where it left off after
        // a refill instead of restarting from the value's first byte.
        boolean dirty = false;
        int scan = start;
        int lt;
        while (true) {
            lt = dirty ? Swar.memchr(b, scan, n, '<') : Swar.memchr3(b, scan, n, '<', '&', '\r');
            if (lt >= 0 && b[lt] != '<') {
                dirty = true;
                scan = lt + 1;
                continue;
            }
            if (lt >= 0 && lt + 2 <= n) {
                break;
            }
            checkTextSize((lt >= 0 ? lt : n) - start, start);
            if (src != null && n == b.length && b.length >= MAX_TEXT) {
                return readLongLeaf(name, off, len, start, depth);
            }
            final int resume = lt >= 0 ? lt : n;
            final int sh = more(start);           // keep the value span alive
            if (sh < 0) {
                throw fail("Unexpected end of document", n);
            }
            start -= sh;
            scan = resume - sh;
        }
        checkTextSize(lt - start, start);
        if (b[lt + 1] == '/') {
            int s, e, ret;
            while (true) {
                s = lt + 2;
                e = nameEnd(s);
                if (e < n) {
                    ret = closeAngleOr(e);
                    if (ret >= 0) {
                        break;
                    }
                }
                if (src != null && n == b.length && b.length >= MAX_TEXT) {
                    return readLongLeaf(name, off, len, start, depth);
                }
                final int sh = more(start);       // keep the value span alive too
                if (sh < 0) {
                    throw fail("Malformed end tag", lt);
                }
                start -= sh;
                lt -= sh;
            }
            if (!nameMatches(name, off, len, s, e)) {
                throw fail("Mismatched end tag", lt);
            }
            validateXmlBytes(start, lt, true);
            final int vs = lstrip(b, start, lt);
            final int ve = rstrip(b, vs, lt);
            if (vs >= ve) {
                valA = b;
                valS = 0;
                valE = 0;
            } else if (!dirty) {
                valA = b;
                valS = vs;
                valE = ve;
            } else {
                cookLen = 0;
                decodeText(vs, ve);
                setCookedTrimmed();
            }
            return ret;
        }
        cookLen = 0;
        final boolean nonWs = appendPiece(start, lt);
        endRun(0, nonWs);
        return readLeafMixed(name, off, len, lt, depth);
    }

    /**
     * Spill a near-limit value so its closing markup need not fit beside it in the window.
     */
    private int readLongLeaf(final byte[] name, final int off, final int len, int start, final int depth) {
        cookLen = 0;
        final int lt = readTextRun(start);
        return readLeafMixed(name, off, len, lt, depth);
    }

    /**
     * Rare leaf shapes: CDATA sections, comments, PIs or child elements.
     */
    private int readLeafMixed(final byte[] name, final int off, final int len, final int firstLt, final int depth) {
        int i = firstLt;
        int d = 1;
        while (true) {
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
                d--;
                if (d == 0) {
                    if (!nameMatches(name, off, len, s, e)) {
                        throw fail("Mismatched end tag", i);
                    }
                    setCookedTrimmed();
                    return nx;
                }
                if (!stackNameMatches(d - 1, s, e)) {
                    throw fail("Mismatched end tag", i);
                }
                i = nx;
            } else if (c == '!') {
                while (n - i < 4) {
                    final int sh = more(i);
                    if (sh < 0) {
                        throw fail("Invalid markup", i);
                    }
                    i -= sh;
                }
                if (b[i + 2] == '-' && b[i + 3] == '-') {
                    i = skipComment(i);
                } else if (b[i + 2] == '[') {
                    while (n - i < 9) {
                        final int sh = more(i);
                        if (sh < 0) {
                            throw fail("Invalid markup", i);
                        }
                        i -= sh;
                    }
                    checkCdataStart(i);
                    int scan = i + 9;
                    int end;
                    while ((end = cdataEndOr(scan)) < 0) {
                        int contentEnd = n;
                        if (contentEnd > i + 9 && b[contentEnd - 1] == ']') {
                            contentEnd--;
                        }
                        if (contentEnd > i + 9 && b[contentEnd - 1] == ']') {
                            contentEnd--;
                        }
                        checkRemainingText(contentEnd - i - 9, i + 9);
                        final int resume = Math.max(i + 9, n - 2);
                        final int sh = more(i);   // wanted content: anchor the whole section
                        if (sh < 0) {
                            throw fail("Unterminated CDATA section", i);
                        }
                        i -= sh;
                        scan = resume - sh;
                    }
                    appendCdata(i + 9, end);
                    i = end + 3;
                } else {
                    throw fail("DTD is not supported", i);
                }
            } else if (c == '?') {
                i = skipPi(i);
            } else {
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
                checkElement(depth + d, i);
                if (b[gt - 1] != '/') {
                    pushName(d - 1, s, e);
                    d++;
                }
                i = gt + 1;
            }
            i = readTextRun(i);
        }
    }

    /**
     * Consume a mixed-content text run without splitting references or UTF-8 sequences.
     */
    private int readTextRun(int start) {
        final int mark = cookLen;
        boolean nonWs = false;
        while (true) {
            final int next = Swar.memchr2(b, start, n, '<', '&');
            if (next < 0) {
                final int cut = safeCut(start, n);
                nonWs |= appendPiece(start, cut);
                final int shift = more(cut);
                if (shift < 0) {
                    throw fail("Unexpected end of document", cut);
                }
                start = cut - shift;
            } else {
                nonWs |= appendPiece(start, next);
                if (b[next] == '<') {
                    endRun(mark, nonWs);
                    return next;
                }
                final int before = cookLen;
                start = readReference(next);
                nonWs |= !allWs(cook, before, cookLen);
            }
        }
    }

    /**
     * Keep the current reference across refills, searching only newly arrived bytes.
     */
    private int readReference(int amp) {
        int scan = amp + 1;
        int end;
        while ((end = Swar.memchr2(b, scan, n, ';', '<')) < 0) {
            checkRemainingText(n - amp, amp);
            scan = n;
            final int shift = more(amp);
            if (shift < 0) {
                throw fail("Unterminated entity reference", amp);
            }
            amp -= shift;
            scan -= shift;
        }
        if (b[end] != ';') {
            throw fail("Unterminated entity reference", amp);
        }
        countText(end + 1 - amp, amp);
        ensureCook(cookLen + 1);
        return entity(amp, end + 1);
    }

    private void setCookedTrimmed() {
        valA = cook;
        valS = lstrip(cook, 0, cookLen);
        valE = rstrip(cook, valS, cookLen);
    }

    /**
     * Decodes one piece of a text run into the cook buffer and reports
     * whether it contained anything beyond whitespace. Pieces of one run
     * accumulate; {@link #endRun} drops runs that were entirely whitespace —
     * mirroring the cursor API, which skips whitespace-only chunks when
     * assembling mixed content.
     */
    private boolean appendPiece(final int s, final int e) {
        if (s >= e) {
            return false;
        }
        countText(e - s, s);
        validateXmlBytes(s, e, true);
        final int from = cookLen;
        decodeText(s, e);
        return !allWs(cook, from, cookLen);
    }

    private void endRun(final int mark, final boolean nonWs) {
        if (!nonWs) {
            cookLen = mark;
        }
    }

    /**
     * Preserves CRLF, UTF-8 sequences and possible CDATA
     * terminators across a window refill.
     */
    private int safeCut(final int s, final int e) {
        if (s >= e) {
            return e;
        }
        int cut = e;
        if (b[cut - 1] == '\r') {
            cut--;
        }
        // Keep a possible text delimiter and an incomplete UTF-8 sequence intact.
        if (b[e - 1] == ']') {
            cut = Math.min(cut, e - 1);
            if (e - 2 >= s && b[e - 2] == ']') {
                cut = Math.min(cut, e - 2);
            }
        }
        int lead = e - 1;
        while (lead > s && (b[lead] & 0xC0) == 0x80 && e - lead < 4) {
            lead--;
        }
        final int leadByte = b[lead] & 0xFF;
        final int width = leadByte >= 0xF0 ? 4 : leadByte >= 0xE0 ? 3 : leadByte >= 0xC0 ? 2 : 1;
        if (e - lead < width) {
            cut = Math.min(cut, lead);
        }
        return cut;
    }

    private void appendCdata(final int s, final int e) {
        if (s >= e) {
            return;
        }
        countText(e - s, s);
        validateXmlBytes(s, e, false);
        final int mark = cookLen;
        ensureCook(cookLen + (e - s));
        int j = s;
        while (j < e) {
            final int c = b[j] & 0xFF;
            if (c == '\r') {
                cook[cookLen++] = '\n';
                j++;
                if (j < e && b[j] == '\n') {
                    j++;
                }
            } else {
                cook[cookLen++] = (byte) c;
                j++;
            }
        }
        if (allWs(cook, mark, cookLen)) {
            cookLen = mark;
        }
    }

    /**
     * Entity references and CR normalization for element text.
     */
    private void decodeText(final int s, final int e) {
        ensureCook(cookLen + (e - s));
        int j = s;
        while (j < e) {
            final int c = b[j] & 0xFF;
            if (c == '&') {
                j = entity(j, e);
            } else if (c == '\r') {
                cook[cookLen++] = '\n';
                j++;
                if (j < e && b[j] == '\n') {
                    j++;
                }
            } else {
                cook[cookLen++] = (byte) c;
                j++;
            }
        }
    }

    /**
     * Decodes one predefined or character entity reference starting at the
     * {@code &} and appends its expansion; returns the index past the
     * {@code ;}. Anything else — including DTD-declared entities — fails, as
     * DTDs are unsupported by design.
     */
    private int entity(final int amp, final int limit) {
        final int semi = Swar.memchr(b, amp + 1, limit, ';');
        if (semi < 0) {
            throw fail("Malformed entity reference", amp);
        }
        final int len = semi - amp - 1;
        if (len >= 2 && b[amp + 1] == '#') {
            int cp = 0;
            if (b[amp + 2] == 'x') {
                if (len < 3) {
                    throw fail("Malformed character reference", amp);
                }
                for (int j = amp + 3; j < semi; j++) {
                    final int d = hexDigit(b[j] & 0xFF);
                    if (d < 0) {
                        throw fail("Malformed character reference", amp);
                    }
                    cp = (cp << 4) | d;
                    if (cp > 0x10FFFF) {
                        throw fail("Invalid character reference", amp);
                    }
                }
            } else {
                for (int j = amp + 2; j < semi; j++) {
                    final int d = (b[j] & 0xFF) - '0';
                    if (d < 0 || d > 9) {
                        throw fail("Malformed character reference", amp);
                    }
                    cp = cp * 10 + d;
                    if (cp > 0x10FFFF) {
                        throw fail("Invalid character reference", amp);
                    }
                }
            }
            if (cp < 0x20 && cp != 0x9 && cp != 0xA && cp != 0xD
                    || (cp >= 0xD800 && cp <= 0xDFFF) || cp == 0xFFFE || cp == 0xFFFF) {
                throw fail("Invalid character reference", amp);
            }
            ensureCook(cookLen + Utf8.width(cp));
            cookLen = Utf8.write(cook, cookLen, cp);
            return semi + 1;
        }
        final byte c1 = len > 0 ? b[amp + 1] : 0;
        if (len == 2 && c1 == 'l' && b[amp + 2] == 't') {
            cook[cookLen++] = '<';
        } else if (len == 2 && c1 == 'g' && b[amp + 2] == 't') {
            cook[cookLen++] = '>';
        } else if (len == 3 && c1 == 'a' && b[amp + 2] == 'm' && b[amp + 3] == 'p') {
            cook[cookLen++] = '&';
        } else if (len == 4 && c1 == 'q' && b[amp + 2] == 'u' && b[amp + 3] == 'o' && b[amp + 4] == 't') {
            cook[cookLen++] = '"';
        } else if (len == 4 && c1 == 'a' && b[amp + 2] == 'p' && b[amp + 3] == 'o' && b[amp + 4] == 's') {
            cook[cookLen++] = '\'';
        } else {
            throw fail("Undeclared entity", amp);
        }
        return semi + 1;
    }

    /**
     * Grows the decoding buffer while preserving already assembled bytes.
     *
     * @param min required capacity in bytes
     * @throws XmlException if the requested capacity exceeds {@link #MAX_TEXT}
     */
    final void ensureCook(final int min) {
        if (min > MAX_TEXT) {
            throw new XmlException("Text value exceeds " + MAX_TEXT + " bytes");
        }
        if (cook.length < min) {
            cook = Arrays.copyOf(cook, Math.min(MAX_TEXT, Math.max(min, cook.length << 1)));
        }
    }

    /**
     * Checks a raw value's byte count before entity decoding or trimming.
     *
     * @param length UTF-8 content byte count
     * @param offset window index used for diagnostics
     * @throws XmlException if the value exceeds the configured text budget
     */
    final void checkTextSize(final int length, final int offset) {
        if (length > limits.maxTextBytes) {
            throw limit("Text value exceeds " + limits.maxTextBytes + " bytes", offset);
        }
    }

    /**
     * Checks a range of the current window for malformed UTF-8 or forbidden XML characters.
     *
     * @param start         inclusive window index
     * @param end           exclusive window index
     * @param characterData whether a literal {@code ]]>} must also be rejected
     * @throws XmlException if an invalid sequence occurs in the range
     */
    final void validateXmlBytes(final int start, final int end, final boolean characterData) {
        final int invalid = Utf8.invalidXml(b, start, end, characterData);
        if (invalid >= 0) {
            throw fail("Invalid UTF-8 or XML character data", invalid);
        }
    }

    private void countText(final int length, final int offset) {
        checkRemainingText(length, offset);
        textBytes += length;
    }

    // ------------------------------------------------------------------ attribute values

    private void checkRemainingText(final int length, final int offset) {
        if (length > limits.maxTextBytes - textBytes) {
            throw limit("Text value exceeds " + limits.maxTextBytes + " bytes", offset);
        }
    }

    /**
     * Compares a full raw name with a candidate in the active window.
     *
     * @param expected buffer containing the reference name
     * @param off      start of the reference name
     * @param len      reference length in bytes
     * @param s        first candidate byte
     * @param e        exclusive end of the candidate
     * @return whether both names have identical lengths and bytes
     */
    final boolean nameMatches(final byte[] expected, final int off, final int len, final int s, final int e) {
        return e - s == len && Arrays.equals(expected, off, off + len, b, s, e);
    }

    // ------------------------------------------------------------------ structural scanning

    /**
     * Buffered input keeps spans; streaming copies active names into one reusable arena.
     */
    private void pushName(final int depth, final int s, final int e) {
        final int at = depth << 1;
        if (at == nameSpans.length) {
            nameSpans = Arrays.copyOf(nameSpans, at << 1);
        }
        if (src == null) {
            nameSpans[at] = s;
            nameSpans[at + 1] = e;
            return;
        }
        final int start = depth == 0 ? 0 : nameSpans[at - 1];
        if (e - s > MAX_TEXT - start) {
            throw fail("Open element names exceed " + MAX_TEXT + " bytes", s);
        }
        final int end = start + e - s;
        if (nameBytes == null) {
            nameBytes = new byte[Math.max(256, end)];
        } else if (end > nameBytes.length) {
            nameBytes = Arrays.copyOf(nameBytes, Math.min(MAX_TEXT, Math.max(end, nameBytes.length << 1)));
        }
        System.arraycopy(b, s, nameBytes, start, e - s);
        nameSpans[at] = start;
        nameSpans[at + 1] = end;
    }

    private boolean stackNameMatches(final int depth, final int s, final int e) {
        final int at = depth << 1;
        final int start = nameSpans[at];
        return nameMatches(src == null ? b : nameBytes, start, nameSpans[at + 1] - start, s, e);
    }

    /**
     * True when a raw attribute value needs entity decoding or whitespace normalization.
     *
     * @param vs first attribute value byte after the quote
     * @param ve index of the closing quote
     * @return whether the value must pass through {@link #cookAttrValue}
     */
    final boolean attrDirty(final int vs, final int ve) {
        for (int j = vs; j < ve; j++) {
            final int c = b[j] & 0xFF;
            if (c == '&' || c == '\t' || c == '\n' || c == '\r') {
                return true;
            }
        }
        return false;
    }

    /**
     * Cooks a dirty attribute value (entities, whitespace normalization) into {@link #cook}.
     *
     * @param vs first attribute value byte after the quote
     * @param ve index of the closing quote
     * @throws XmlException if an entity reference is invalid or the decoded value is too large
     */
    final void cookAttrValue(final int vs, final int ve) {
        cookLen = 0;
        ensureCook(ve - vs);
        int j = vs;
        while (j < ve) {
            final int c = b[j] & 0xFF;
            if (c == '&') {
                j = entity(j, ve);
            } else if (c == '\t' || c == '\n') {
                cook[cookLen++] = ' ';
                j++;
            } else if (c == '\r') {
                cook[cookLen++] = ' ';
                j++;
                if (j < ve && b[j] == '\n') {
                    j++;
                }
            } else {
                cook[cookLen++] = (byte) c;
                j++;
            }
        }
    }

    /**
     * Crosses an unmatched subtree while checking structural budgets. The
     * default scan tracks nesting. Strict skipping and open fragment captures
     * also compare each closing name with its opening name.
     *
     * @param i         first byte after the opening tag
     * @param nameStart first byte of the opening name
     * @param nameEnd   exclusive end of the opening name
     * @param depth     depth of the element being crossed
     * @return window index immediately after the closing tag
     * @throws XmlException if the subtree ends prematurely, fails a structural check or exceeds a limit
     */
    final int skipSubtree(final int i, final int nameStart, final int nameEnd, final int depth) {
        return scanSubtree(i, nameStart, nameEnd, depth, strictSkip || fragmentStart >= 0);
    }

    /**
     * Advances past a non-empty element without decoding its text. When name
     * checks are enabled, open names survive window compaction in scratch storage.
     *
     * @param i         first byte after the opening tag
     * @param nameStart first byte of the opening name
     * @param nameEnd   exclusive end of the opening name
     * @param depth     depth of the element being crossed
     * @param verifyNames whether to verify the complete name of every end tag
     * @return window index immediately after the closing tag
     * @throws XmlException if the subtree ends prematurely, fails a structural check or exceeds a limit
     */
    final int scanSubtree(
            int i, final int nameStart, final int nameEnd, final int depth,
            final boolean verifyNames
    ) {
        int d = 1;
        if (verifyNames) {
            pushName(0, nameStart, nameEnd);
        }
        while (d > 0) {
            int lt;
            while ((lt = Swar.memchr(b, i, n, '<')) < 0) {
                final int sh = more(n);
                if (sh < 0) {
                    throw fail("Unexpected end of document", n);
                }
                i = 0;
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
                if (verifyNames || limits.maxNameBytes != Integer.MAX_VALUE) {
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
                    d--;
                    if (verifyNames && !stackNameMatches(d, s, e)) {
                        throw fail("Mismatched end tag", i);
                    }
                    i = nx;
                } else {
                    int j = i + 2;
                    int gt;
                    while ((gt = Swar.memchr(b, j, n, '>')) < 0) {
                        final int sh = more(n);       // balance mode: the name is irrelevant
                        if (sh < 0) {
                            throw fail("Unexpected end of document", j);
                        }
                        j = 0;
                    }
                    d--;
                    i = gt + 1;
                }
            } else if (c == '!') {
                i = bang(i);
            } else if (c == '?') {
                i = skipPi(i);
            } else {
                int s = i + 1;
                int e = nameEnd(s);
                int gt;
                while ((gt = tagEndOr(e)) < 0) {
                    final int sh = more(i);
                    if (sh < 0) {
                        throw fail("Unterminated start tag", i);
                    }
                    i -= sh;
                    s = i + 1;
                    e = nameEnd(s);
                }
                if (verifyNames && s == e) {
                    throw fail("Invalid markup", i);
                }
                checkElement(depth + d, i);
                if (b[gt - 1] != '/') {
                    if (verifyNames) {
                        pushName(d, s, e);
                    }
                    d++;
                }
                i = gt + 1;
            }
        }
        return i;
    }

    /**
     * Classifies {@code <!…} constructs: comments and CDATA sections are
     * crossed (their content discarded), {@code <!DOCTYPE} is rejected.
     *
     * @param i index of the opening {@code <}
     * @return first byte following the comment or CDATA section
     * @throws XmlException if the declaration is prohibited, malformed or incomplete
     */
    final int bang(int i) {
        while (n - i < 4) {
            final int sh = more(i);
            if (sh < 0) {
                throw fail("Invalid markup", i);
            }
            i -= sh;
        }
        if (b[i + 2] == '-' && b[i + 3] == '-') {
            return skipComment(i);
        }
        if (b[i + 2] == '[') {
            while (n - i < 9) {
                final int sh = more(i);
                if (sh < 0) {
                    throw fail("Invalid markup", i);
                }
                i -= sh;
            }
            checkCdataStart(i);
            return skipCdata(i + 9);
        }
        throw fail("DTD is not supported", i);
    }

    /**
     * Skips past {@code -->}, retaining only a two-byte tail across refills
     * so a terminator straddling a window boundary is still seen.
     */
    private int skipComment(final int i) {
        int j = i + 4;
        while (true) {
            final int dash = Swar.memchr(b, j, n, '-');
            if (dash >= 0 && dash + 2 < n) {
                if (b[dash + 1] == '-') {
                    if (b[dash + 2] != '>') {
                        throw fail("Double hyphen in comment", dash);
                    }
                    return dash + 3;
                }
                j = dash + 1;
                continue;
            }
            final int keep = dash >= 0 ? dash : n;
            final int sh = more(keep);
            if (sh < 0) {
                throw fail("Unterminated comment", j);
            }
            j = keep - sh;
        }
    }

    /**
     * Skips past {@code ]]>} with the same two-byte-tail strategy.
     */
    private int skipCdata(final int start) {
        int j = start;
        while (true) {
            final int gt = Swar.memchr(b, j, n, '>');
            if (gt >= 0) {
                if (gt >= 2 && b[gt - 1] == ']' && b[gt - 2] == ']') {
                    return gt + 1;
                }
                j = gt + 1;
                continue;
            }
            final int keep = Math.max(j, n - 2);
            final int sh = more(keep);
            if (sh < 0) {
                throw fail("Unterminated CDATA section", j);
            }
            j = keep - sh;
        }
    }

    private void checkCdataStart(final int i) {
        if (i + 9 > n || b[i + 3] != 'C' || b[i + 4] != 'D' || b[i + 5] != 'A'
                || b[i + 6] != 'T' || b[i + 7] != 'A' || b[i + 8] != '[') {
            throw fail("Invalid markup", i);
        }
    }

    /**
     * Returns the index of the first {@code ]} of a {@code ]]>} terminator
     * fully inside the window, or {@code -1} when the section extends past
     * it (the caller anchors and refills — this variant is for CDATA whose
     * content is wanted).
     */
    private int cdataEndOr(final int start) {
        int j = start;
        while (true) {
            final int gt = Swar.memchr(b, j, n, '>');
            if (gt < 0) {
                return -1;
            }
            if (gt - 2 >= start && b[gt - 1] == ']' && b[gt - 2] == ']') {
                return gt - 2;
            }
            j = gt + 1;
        }
    }

    /**
     * Skips past {@code ?>}, retaining a one-byte tail across refills.
     *
     * @param i index of the opening {@code <}
     * @return window index just past the processing instruction
     * @throws XmlException if the instruction is unterminated
     */
    final int skipPi(final int i) {
        int j = i + 2;
        while (true) {
            final int gt = Swar.memchr(b, j, n, '>');
            if (gt >= 0) {
                if (gt >= 1 && b[gt - 1] == '?') {
                    return gt + 1;
                }
                j = gt + 1;
                continue;
            }
            final int keep = Math.max(j, n - 1);
            final int sh = more(keep);
            if (sh < 0) {
                throw fail("Unterminated processing instruction", j);
            }
            j = keep - sh;
        }
    }

    /**
     * Scans an element name, resuming from the saved position after a short read.
     *
     * @param s initial name byte in the current window
     * @return first delimiter index, or {@link #n} when the name reaches the window boundary
     * @throws XmlException if the name exceeds its byte budget
     */
    final int nameEnd(final int s) {
        if (src == null) {
            return scanName(s, s);
        }
        final long absolute = base + s;
        int from = s;
        if (scannedNameStart == absolute) {
            from = (int) (scannedNameEnd - base);
            if (scannedNameComplete) {
                return from;
            }
        }
        final int end = scanName(s, from);
        scannedNameStart = absolute;
        scannedNameEnd = base + end;
        scannedNameComplete = end < n;
        return end;
    }

    private int scanName(final int s, int j) {
        while (j < n) {
            final int c = b[j] & 0xff;
            if (c == '>' || c == '/' || c == '=' || c <= ' ') {
                break;
            }
            j++;
        }
        if (j - s > limits.maxNameBytes) {
            throw limit("Name exceeds " + limits.maxNameBytes + " bytes", s);
        }
        return j;
    }

    /**
     * Finds the closing {@code >}, checking attribute syntax and duplicate
     * raw names. The caller supplies the end of the element name and anchors
     * the entire tag across refills; {@code -1} means more bytes are needed.
     * Attribute-less tags return immediately without touching scratch arrays.
     *
     * @param j index immediately after the element name
     * @return index of the closing angle bracket, or {@code -1} for an incomplete tag
     * @throws XmlException if attribute syntax, uniqueness or a resource check fails
     */
    final int tagEndOr(int j) {
        attributeEnd = 0;
        if (j < n && b[j] == '>') {
            return j;
        }
        if (j + 1 < n && b[j] == '/' && b[j + 1] == '>') {
            return j + 1;
        }
        final long absolute = base + j;
        int count = 0;
        int state = TAG_SPACE;
        int as = 0, ae = 0, vs = 0, quote = 0;
        boolean space = false;
        if (tagStart == absolute) {
            final int shift = (int) (base - tagBase);
            j = tagScan - shift;
            state = tagState;
            count = tagCount;
            as = tagAttrStart - shift;
            ae = tagAttrEnd - shift;
            vs = tagValueStart - shift;
            quote = tagQuote;
            space = tagSpace;
            if (shift != 0) {
                for (int k = 0; k < count; k++) {
                    attributeSpans[k] -= shift;
                    if (attributeValues != null) {
                        attributeValues[k] -= shift;
                    }
                }
            }
        }
        scan:
        while (true) {
            switch (state) {
                case TAG_SPACE:
                    while (j < n && xmlSpace(b[j])) {
                        j++;
                        space = true;
                    }
                    if (j >= n) {
                        break scan;
                    }
                    final int c = b[j] & 0xFF;
                    if (c == '>') {
                        tagStart = -1;
                        attributeEnd = count;
                        return j;
                    }
                    if (c == '/') {
                        if (j + 1 >= n) {
                            break scan;
                        }
                        if (b[j + 1] != '>') {
                            throw fail("Malformed empty-element tag", j);
                        }
                        tagStart = -1;
                        attributeEnd = count;
                        return j + 1;
                    }
                    if (!space) {
                        throw fail("Missing whitespace before attribute", j);
                    }
                    if (count == limits.maxAttributesPerElement * 2) {
                        throw limit("Element exceeds " + limits.maxAttributesPerElement + " attributes", j);
                    }
                    as = j;
                    state = TAG_NAME;
                    // Fall through: a complete attribute needs no saved scan state.
                case TAG_NAME:
                    j = scanName(as, j);
                    if (j >= n) {
                        break scan;
                    }
                    if (j == as) {
                        throw fail("Malformed attribute", as);
                    }
                    ae = j;
                    state = TAG_EQUALS;
                case TAG_EQUALS:
                    while (j < n && xmlSpace(b[j])) {
                        j++;
                    }
                    if (j >= n) {
                        break scan;
                    }
                    if (b[j++] != '=') {
                        throw fail("Malformed attribute", as);
                    }
                    state = TAG_QUOTE;
                case TAG_QUOTE:
                    while (j < n && xmlSpace(b[j])) {
                        j++;
                    }
                    if (j >= n) {
                        break scan;
                    }
                    quote = b[j++] & 0xFF;
                    if (quote != '"' && quote != '\'') {
                        throw fail("Unquoted attribute value", j - 1);
                    }
                    vs = j;
                    state = TAG_VALUE;
                case TAG_VALUE:
                    final int end = Swar.memchr2(b, j, n, quote, '<');
                    if (end < 0) {
                        checkTextSize(n - vs, vs);
                        j = n;
                        break scan;
                    }
                    if (b[end] == '<') {
                        throw fail("Less-than sign in attribute value", end);
                    }
                    checkTextSize(end - vs, vs);
                    if (attributeSpans == null) {
                        attributeSpans = new int[16];
                    }
                    if (count < 16) {
                        for (int k = 0; k < count; k += 2) {
                            if (nameMatches(b, attributeSpans[k], attributeSpans[k + 1] - attributeSpans[k], as, ae)) {
                                throw fail("Duplicate attribute", as);
                            }
                        }
                    } else {
                        checkAttributeDuplicate(as, ae, count);
                    }
                    if (count == attributeSpans.length) {
                        attributeSpans = Arrays.copyOf(attributeSpans, count << 1);
                    }
                    if (attributeValues != null) {
                        if (count == attributeValues.length) {
                            attributeValues = Arrays.copyOf(attributeValues, count << 1);
                        }
                        attributeValues[count] = vs;
                        attributeValues[count + 1] = end;
                    }
                    attributeSpans[count++] = as;
                    attributeSpans[count++] = ae;
                    j = end + 1;
                    space = false;
                    state = TAG_SPACE;
            }
        }
        tagStart = absolute;
        tagBase = base;
        tagScan = j;
        tagState = state;
        tagCount = count;
        tagAttrStart = as;
        tagAttrEnd = ae;
        tagValueStart = vs;
        tagQuote = quote;
        tagSpace = space;
        return -1;
    }

    /**
     * Keep the small-tag path allocation-free after its first use.
     */
    private void checkAttributeDuplicate(final int start, final int end, final int count) {
        // Restart at the ninth attribute of each tag, including after a failed parse.
        // Grow at half occupancy; count is the number of span ints, not attributes.
        if (count == 16 || count == attributeMask + 1) {
            attributeMask = (count << 1) - 1;
            if (attributeTable == null || attributeTable.length <= attributeMask) {
                attributeTable = new int[attributeMask + 1];
            } else {
                Arrays.fill(attributeTable, 0, attributeMask + 1, 0);
            }
            for (int k = 0; k < count; k += 2) {
                int slot = attributeSlot(attributeSpans[k], attributeSpans[k + 1]);
                while (attributeTable[slot] != 0) {
                    slot = (slot + 1) & attributeMask;
                }
                attributeTable[slot] = k + 1;
            }
        }
        int slot = attributeSlot(start, end);
        while (attributeTable[slot] != 0) {
            final int k = attributeTable[slot] - 1;
            if (nameMatches(b, attributeSpans[k], attributeSpans[k + 1] - attributeSpans[k], start, end)) {
                throw fail("Duplicate attribute", start);
            }
            slot = (slot + 1) & attributeMask;
        }
        attributeTable[slot] = count + 1;
    }

    private int attributeSlot(final int start, final int end) {
        long hash = Swar.hash(b, start, end - start);
        // Unlike mapping selection, this table also mixes the suffix of long names.
        // Full byte comparison above remains the authority on name equality.
        for (int i = start + 16; i < end; i++) {
            hash = (hash ^ (b[i] & 0xFF)) * 0x100000001B3L;
        }
        int folded = (int) (hash ^ (hash >>> 32));
        folded = (folded ^ (folded >>> 16)) * 0x85EBCA6B;
        return (folded ^ (folded >>> 13)) & attributeMask;
    }

    /**
     * Consumes optional whitespace and the {@code >} of an end tag,
     * returning the next position, or {@code -1} at the window limit.
     *
     * @param j index immediately after the end-tag name
     * @return index after the closing angle bracket, or {@code -1} if more input is needed
     * @throws XmlException if the next non-whitespace byte is not {@code >}
     */
    final int closeAngleOr(int j) {
        final long absolute = base + j;
        if (closingStart == absolute) {
            j = (int) (closingScan - base);
        }
        while (j < n && xmlSpace(b[j])) {
            j++;
        }
        if (j >= n) {
            closingStart = absolute;
            closingScan = base + j;
            return -1;
        }
        if (b[j] != '>') {
            throw fail("Malformed end tag", j);
        }
        closingStart = -1;
        return j + 1;
    }

    private void resetTokenScans() {
        scannedNameStart = -1;
        closingStart = -1;
        tagStart = -1;
    }

    /**
     * Builds a diagnostic at the absolute scanner byte position.
     *
     * @param message failure description
     * @param offset  window-relative byte offset
     * @return an exception classified as {@link XmlException.Reason#INVALID_XML}
     */
    final XmlException fail(final String message, final int offset) {
        return new XmlException(
                XmlException.Reason.INVALID_XML,
                message + " (byte offset " + (base + offset) + ")",
                null
        );
    }

    /**
     * Builds a diagnostic at the absolute scanner byte position.
     *
     * @param message failure description
     * @param offset  window-relative byte offset
     * @return an exception classified as {@link XmlException.Reason#LIMIT_EXCEEDED}
     */
    final XmlException limit(final String message, final int offset) {
        return new XmlException(
                XmlException.Reason.LIMIT_EXCEEDED,
                message + " (byte offset " + (base + offset) + ")",
                null
        );
    }
}
