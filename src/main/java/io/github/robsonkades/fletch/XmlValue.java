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

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.function.Function;

/**
 * A lazily-decoded XML text or attribute value handed to an {@link XmlBinding}.
 *
 * <p>The instance is a <em>flyweight view</em> over the parse buffer owned by
 * the {@link XmlMappingEngine}: no {@code String} or boxed object exists until an
 * accessor that needs one is called. Integer, boolean, common decimal and common
 * instant forms parse the underlying bytes directly. Additional types and custom
 * text conversions materialise a String only when requested.
 *
 * <p><b>Lifecycle</b>: the value is only valid for the duration of the
 * {@link XmlBinding#bind} call that receives it. Bindings must extract what
 * they need immediately (typically into the draft object); retaining the
 * {@code XmlValue} itself is a programming error.
 *
 * <p><b>Content contract</b>: bindings are only invoked for values that are
 * non-empty after the same whitespace handling the cursor API applies —
 * element text is trimmed and blank text never reaches a binding, so every
 * accessor operates on at least one byte. Absent or blank elements simply
 * leave the draft untouched, preserving the {@code null}-for-absent
 * convention of {@link XmlCursor}.
 *
 * <p>Conversion failures propagate exactly like the cursor API's converters:
 * malformed numbers throw {@link NumberFormatException}, malformed instants
 * throw {@link java.time.format.DateTimeParseException}, unknown enum
 * constants throw {@link IllegalArgumentException}, and invalid booleans
 * throw {@link XmlException}.
 */
public interface XmlValue {

    /**
     * Decodes the value as a {@code String}. This accessor always allocates;
     * prefer the typed accessors for numeric targets and
     * {@link #asCanonical()} for low-cardinality codes.
     *
     * @return the decoded text, never empty
     */
    String asString();

    /**
     * Converts to any built-in target supported by
     * {@link XmlCursor#value(String, Class)}, including primitive class tokens.
     * Existing typed accessors are used where available, preserving their byte
     * parsers; additional JDK targets parse decoded text.
     *
     * <pre>{@code
     * .text("/order/date", (draft, value) -> draft.date = value.as(LocalDate.class))
     * }</pre>
     *
     * @param <T>  target type
     * @param type non-null target class
     * @return the converted value
     * @throws NullPointerException                    if type is null
     * @throws XmlException                            if the target type is unsupported or a boolean is invalid
     * @throws IllegalArgumentException                if a number, UUID, character or enum is invalid
     * @throws java.time.format.DateTimeParseException if a temporal value is invalid
     */
    default <T> T as(final Class<T> type) {
        return TypeConverter.convert(this, type);
    }

    /**
     * Applies a custom function to this value's decoded text. The function runs
     * immediately, may return null, and any exception propagates unchanged.
     * Text has the same entity decoding and whitespace handling as
     * {@link #asString()}: element text is trimmed, attribute whitespace is
     * normalized without trimming. Missing or empty values never reach a binding.
     * Reused functions must be safe for concurrent calls if the mapping is shared.
     * The String may be retained; the {@code XmlValue} itself may not.
     *
     * @param <T>       result type
     * @param converter non-null application conversion, for example {@code URI::create}
     * @return the converter's result, possibly null
     * @throws NullPointerException if converter is null
     */
    default <T> T convert(final Function<? super String, ? extends T> converter) {
        return Objects.requireNonNull(converter, "converter").apply(asString());
    }

    /**
     * Decodes the value as a {@code String}, deduplicated through the
     * engine's canonicalization cache: repeated occurrences of the same
     * cached bytes return the same instance for the lifetime of the engine.
     *
     * <p>Intended for low-cardinality fields — state codes, units, currency
     * and status codes — where it removes recurring {@code String} churn
     * across large document batches. The cache is bounded (values up to 64
     * bytes, initially 16 slots growing to at most 1,024); an oversized value
     * or an exhausted probe window falls back to a fresh {@code String}, so
     * correctness never depends on cache hits. Growth preserves cached
     * instances. The cache belongs to one engine and is reused across documents.
     *
     * @return the decoded text, canonicalized per engine
     */
    String asCanonical();

    /**
     * Parses the value as a signed decimal {@code long} directly from the
     * underlying bytes.
     *
     * @return the parsed value
     * @throws NumberFormatException if the text is not a valid long
     */
    long asLong();

    /**
     * Parses the value as a signed decimal {@code int} directly from the
     * underlying bytes.
     *
     * @return the parsed value
     * @throws NumberFormatException if the text is not a valid int
     */
    int asInt();

    /**
     * Parses the value as a {@code double}.
     *
     * @return the parsed value
     * @throws NumberFormatException if the text is not a valid double
     */
    double asDouble();

    /**
     * Parses the value as a {@link BigDecimal}. Plain decimal notation with up
     * to eighteen significant digits is built without any intermediate
     * {@code String} or {@code BigInteger}; longer or exponent forms fall back
     * to the exact {@code BigDecimal} constructor.
     *
     * @return the parsed value
     * @throws NumberFormatException if the text is not a valid decimal
     */
    BigDecimal asDecimal();

    /**
     * Parses the value as a boolean: {@code true}/{@code false}
     * (case-insensitive) or {@code 1}/{@code 0} — the same alphabet the
     * cursor API accepts.
     *
     * @return the parsed value
     * @throws XmlException if the text is not a recognised boolean
     */
    boolean asBoolean();

    /**
     * Parses the value as an ISO-8601 {@link Instant}. The common layouts
     * ({@code 2024-06-20T11:27:22Z}, offset and fractional-second variants)
     * are parsed arithmetically from the bytes; anything else delegates to
     * {@link Instant#parse} for an authoritative result or error.
     *
     * @return the parsed instant
     * @throws java.time.format.DateTimeParseException if the text is not a
     *                                                 valid instant
     */
    Instant asInstant();

    /**
     * Matches the value against an enum's constant names.
     *
     * @param <E>  the enum type
     * @param type the enum class
     * @return the matching constant
     * @throws IllegalArgumentException if no constant matches
     */
    <E extends Enum<E>> E asEnum(Class<E> type);
}
