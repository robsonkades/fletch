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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * Scans byte ranges using SIMD within a register (SWAR). The scanner reads
 * up to eight bytes at a time through a little-endian {@code long} view.
 * All search ranges include the first index and exclude the end index.
 *
 * <p>To find a delimiter, the scan XORs each word with a repeated target
 * byte. A zero byte then marks a match. Masking the final word prevents
 * bytes beyond the requested range from contributing a hit.
 */
final class Swar {

    private static final VarHandle LONGS =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private static final long ONES = 0x0101010101010101L;
    private static final long HIGHS = 0x8080808080808080L;

    private Swar() {
    }

    /**
     * Skips ASCII bytes that need no further XML character checks. A closing
     * bracket can start a forbidden {@code ]]>} sequence.
     *
     * @param b    input bytes
     * @param from inclusive start index
     * @param to   exclusive end index
     * @return index of the first control byte below space, non-ASCII byte or closing bracket,
     *         or {@code to} if none is present
     */
    static int asciiEnd(final byte[] b, int from, final int to) {
        for (; from + 8 <= to; from += 8) {
            final long w = (long) LONGS.get(b, from);
            final long brackets = w ^ (ONES * ']');
            final long sensitive = (w | ((w - ONES * 0x20) & ~w)
                    | ((brackets - ONES) & ~brackets)) & HIGHS;
            if (sensitive != 0) {
                return from + (Long.numberOfTrailingZeros(sensitive) >>> 3);
            }
        }
        final int remaining = to - from;
        if (remaining > 0 && from + 8 <= b.length) {
            final long w = (long) LONGS.get(b, from);
            final long brackets = w ^ (ONES * ']');
            final long sensitive = (w | ((w - ONES * 0x20) & ~w)
                    | ((brackets - ONES) & ~brackets)) & HIGHS & ((1L << (remaining << 3)) - 1);
            return sensitive == 0 ? to : from + (Long.numberOfTrailingZeros(sensitive) >>> 3);
        }
        while (from < to && b[from] >= 0x20 && b[from] != ']') {
            from++;
        }
        return from;
    }

    /**
     * Returns the index of the first occurrence of {@code target} in
     * {@code b[from, to)}, or {@code -1} when absent.
     *
     * <p>Short remainders load one whole word and mask the match bits down
     * to the range — bytes past {@code to} stay inside the array and can
     * never report a hit — so sub-word spans (short values, short names)
     * cost one load instead of a byte loop. The scalar loop remains as the
     * array-edge fallback.
     *
     * @param b      input bytes
     * @param from   inclusive start index
     * @param to     exclusive end index
     * @param target ASCII delimiter
     * @return first matching index, or {@code -1} if absent
     */
    static int memchr(final byte[] b, int from, final int to, final int target) {
        final long pat = ONES * (target & 0xFF);
        for (; from + 8 <= to; from += 8) {
            final long w = (long) LONGS.get(b, from) ^ pat;
            final long m = (w - ONES) & ~w & HIGHS;
            if (m != 0) {
                return from + (Long.numberOfTrailingZeros(m) >>> 3);
            }
        }
        final int rem = to - from;
        if (rem > 0 && from + 8 <= b.length) {
            final long w = (long) LONGS.get(b, from) ^ pat;
            final long m = (w - ONES) & ~w & HIGHS & ((1L << (rem << 3)) - 1);
            return m != 0 ? from + (Long.numberOfTrailingZeros(m) >>> 3) : -1;
        }
        for (; from < to; from++) {
            if (b[from] == target) {
                return from;
            }
        }
        return -1;
    }

    /**
     * Finds the earliest of two ASCII delimiters in one scan.
     *
     * @param b    input bytes
     * @param from inclusive start index
     * @param to   exclusive end index
     * @param t1   first delimiter
     * @param t2   second delimiter
     * @return first matching index, or {@code -1} if none is present
     */
    static int memchr2(final byte[] b, int from, final int to, final int t1, final int t2) {
        final long p1 = ONES * (t1 & 0xFF);
        final long p2 = ONES * (t2 & 0xFF);
        for (; from + 8 <= to; from += 8) {
            final long w = (long) LONGS.get(b, from);
            final long x1 = w ^ p1;
            final long x2 = w ^ p2;
            final long m = (((x1 - ONES) & ~x1) | ((x2 - ONES) & ~x2)) & HIGHS;
            if (m != 0) {
                return from + (Long.numberOfTrailingZeros(m) >>> 3);
            }
        }
        final int rem = to - from;
        if (rem > 0 && from + 8 <= b.length) {
            final long w = (long) LONGS.get(b, from);
            final long x1 = w ^ p1;
            final long x2 = w ^ p2;
            final long m = (((x1 - ONES) & ~x1) | ((x2 - ONES) & ~x2)) & HIGHS
                    & ((1L << (rem << 3)) - 1);
            return m != 0 ? from + (Long.numberOfTrailingZeros(m) >>> 3) : -1;
        }
        for (; from < to; from++) {
            if (b[from] == t1 || b[from] == t2) {
                return from;
            }
        }
        return -1;
    }

    /**
     * Finds the earliest of three ASCII delimiters in one scan.
     *
     * @param b    input bytes
     * @param from inclusive start index
     * @param to   exclusive end index
     * @param t1   first delimiter
     * @param t2   second delimiter
     * @param t3   third delimiter
     * @return first matching index, or {@code -1} if none is present
     */
    static int memchr3(final byte[] b, int from, final int to, final int t1, final int t2, final int t3) {
        final long p1 = ONES * (t1 & 0xFF);
        final long p2 = ONES * (t2 & 0xFF);
        final long p3 = ONES * (t3 & 0xFF);
        for (; from + 8 <= to; from += 8) {
            final long w = (long) LONGS.get(b, from);
            final long x1 = w ^ p1;
            final long x2 = w ^ p2;
            final long x3 = w ^ p3;
            final long m = (((x1 - ONES) & ~x1) | ((x2 - ONES) & ~x2) | ((x3 - ONES) & ~x3)) & HIGHS;
            if (m != 0) {
                return from + (Long.numberOfTrailingZeros(m) >>> 3);
            }
        }
        final int rem = to - from;
        if (rem > 0 && from + 8 <= b.length) {
            final long w = (long) LONGS.get(b, from);
            final long x1 = w ^ p1;
            final long x2 = w ^ p2;
            final long x3 = w ^ p3;
            final long m = (((x1 - ONES) & ~x1) | ((x2 - ONES) & ~x2) | ((x3 - ONES) & ~x3)) & HIGHS
                    & ((1L << (rem << 3)) - 1);
            return m != 0 ? from + (Long.numberOfTrailingZeros(m) >>> 3) : -1;
        }
        for (; from < to; from++) {
            final byte c = b[from];
            if (c == t1 || c == t2 || c == t3) {
                return from;
            }
        }
        return -1;
    }

    /**
     * 64-bit hash of a tag or attribute name. Mixes the length with up to the
     * first sixteen bytes. This is a selection filter, never proof of name
     * equality: callers reverify the complete bytes so collisions cannot
     * select a different name. End-tag checks compare complete names directly.
     *
     * <p>Away from the end of the array the words are read whole and masked
     * down to {@code len} — bytes past the name stay inside the array and the
     * mask keeps them out of the hash, so both paths produce identical values
     * for identical bytes. The byte loops remain as the array-edge fallback.
     *
     * @param b   buffer containing the name or value
     * @param off first byte of the range
     * @param len total number of bytes in the range
     * @return hash used to select candidates for a full comparison
     */
    static long hash(final byte[] b, final int off, final int len) {
        if (off + 16 <= b.length) {
            long w = (long) LONGS.get(b, off);
            if (len < 8) {
                w &= (1L << (len << 3)) - 1;
            }
            long h = (len * 0x9E3779B97F4A7C15L) ^ w;
            if (len > 8) {
                long w2 = (long) LONGS.get(b, off + 8);
                if (len < 16) {
                    w2 &= (1L << ((len - 8) << 3)) - 1;
                }
                h ^= w2 * 0xC2B2AE3D27D4EB4FL;
            }
            return h;
        }
        long w = 0;
        final int k = Math.min(len, 8);
        for (int j = 0; j < k; j++) {
            w |= (b[off + j] & 0xFFL) << (j << 3);
        }
        long h = (len * 0x9E3779B97F4A7C15L) ^ w;
        if (len > 8) {
            long w2 = 0;
            final int k2 = Math.min(len - 8, 8);
            for (int j = 0; j < k2; j++) {
                w2 |= (b[off + 8 + j] & 0xFFL) << (j << 3);
            }
            h ^= w2 * 0xC2B2AE3D27D4EB4FL;
        }
        return h;
    }
}
