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
 * Encodes Unicode scalar values and checks UTF-8 byte ranges against the
 * XML 1.0 character repertoire. Encoding assumes the caller has already
 * rejected unpaired surrogates. Validation operates on complete sequences.
 */
final class Utf8 {
    private Utf8() {
    }

    /**
     * Computes the exact space required by {@link #write}.
     *
     * @param cp validated Unicode scalar value
     * @return number of UTF-8 bytes, from one through four
     */
    static int width(final int cp) {
        return cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
    }

    /**
     * Encodes one scalar without allocating or checking the destination size.
     *
     * @param dst output buffer with at least {@link #width width(cp)} bytes available
     * @param pos first byte to write
     * @param cp  validated Unicode scalar value
     * @return position immediately after the encoded scalar
     */
    static int write(final byte[] dst, int pos, final int cp) {
        if (cp < 0x80) {
            dst[pos++] = (byte) cp;
            return pos;
        }
        if (cp < 0x800) {
            dst[pos++] = (byte) (0xC0 | (cp >> 6));
        } else {
            if (cp < 0x10000) {
                dst[pos++] = (byte) (0xE0 | (cp >> 12));
            } else {
                dst[pos++] = (byte) (0xF0 | (cp >> 18));
                dst[pos++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
            }
            dst[pos++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
        }
        dst[pos++] = (byte) (0x80 | (cp & 0x3F));
        return pos;
    }

    /**
     * Checks a complete span for malformed UTF-8 and characters forbidden in
     * XML 1.0. Ordinary character data also forbids the literal {@code ]]>}.
     *
     * @param a             buffer containing complete UTF-8 sequences
     * @param start         inclusive start index
     * @param end           exclusive end index
     * @param characterData whether to check for a literal CDATA terminator
     * @return index of the first detected error, or {@code -1} for a valid span
     */
    static int invalidXml(final byte[] a, final int start, final int end, final boolean characterData) {
        int i = start;
        while (i < end) {
            i = Swar.asciiEnd(a, i, end);
            if (i == end) {
                return -1;
            }
            final int c = a[i] & 0xFF;
            if (c < 0x80) {
                if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') {
                    return i;
                }
                if (characterData && c == ']' && i + 2 < end && a[i + 1] == ']' && a[i + 2] == '>') {
                    return i;
                }
                i++;
                continue;
            }
            final int count = c >= 0xC2 && c <= 0xDF ? 2
                    : c >= 0xE0 && c <= 0xEF ? 3
                    : c >= 0xF0 && c <= 0xF4 ? 4 : 0;
            if (count == 0 || end - i < count) {
                return i;
            }
            int cp = c & (0x7F >> count);
            for (int j = 1; j < count; j++) {
                final int next = a[i + j] & 0xFF;
                if ((next & 0xC0) != 0x80) {
                    return i + j;
                }
                cp = (cp << 6) | (next & 0x3F);
            }
            if ((count == 3 && cp < 0x800) || (count == 4 && cp < 0x10000)
                    || (cp >= 0xD800 && cp <= 0xDFFF) || cp == 0xFFFE || cp == 0xFFFF || cp > 0x10FFFF) {
                return i;
            }
            i += count;
        }
        return -1;
    }
}
