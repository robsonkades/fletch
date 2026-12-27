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

import java.io.Serial;

/**
 * Reports XML scanning, validation, resource limit and stream failures.
 *
 * <p>Inspect {@link #reason()} to distinguish categories without parsing the
 * message. Unsupported conversion targets and invalid booleans also produce
 * this exception. Other conversions can expose exceptions such as
 * {@link NumberFormatException} or {@link java.time.format.DateTimeParseException}.
 * Exceptions from application callbacks propagate unchanged.
 *
 * <p>Scanner diagnostics include a byte offset when available. SAX diagnostics
 * can provide a line and column during whole-document validation. An input
 * failure preserves the original I/O exception as the
 * {@linkplain #getCause() cause}.
 */
public final class XmlException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = -6782883390043410247L;
    /**
     * Failure category recorded by the originating operation.
     */
    private final Reason reason;

    /**
     * Records the category at the point where a failure is detected.
     *
     * @param reason  category exposed by {@link #reason()}
     * @param message diagnostic with location when available
     * @param cause   underlying failure, or {@code null} for a scanner diagnostic
     */
    XmlException(final Reason reason, final String message, final Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /**
     * Wraps a failure with category {@link Reason#OTHER}.
     *
     * @param message description of the failed operation
     * @param cause   the underlying exception
     */
    public XmlException(String message, Throwable cause) {
        this(Reason.OTHER, message, cause);
    }

    /**
     * Creates an unclassified failure with category {@link Reason#OTHER}.
     *
     * @param message description of the failure
     */
    public XmlException(String message) {
        super(message);
        reason = Reason.OTHER;
    }

    /**
     * Identifies the failure without parsing the diagnostic message.
     *
     * @return the failure category, or {@link Reason#OTHER} for unclassified errors
     */
    public Reason reason() {
        return reason == null ? Reason.OTHER : reason;
    }

    /**
     * Machine-readable categories used by the scanner and whole-document validator.
     */
    public enum Reason {
        /**
         * Invalid XML, namespace or encoding.
         */
        INVALID_XML,
        /**
         * A document requested a prohibited feature.
         */
        FORBIDDEN_FEATURE,
        /**
         * An element did not match the caller's namespace policy.
         */
        NAMESPACE_MISMATCH,
        /**
         * A Fletch byte or structural limit was exceeded.
         */
        LIMIT_EXCEEDED,
        /**
         * Reading the input failed.
         */
        IO,
        /**
         * The validator could not enforce its configuration.
         */
        CONFIGURATION,
        /**
         * An unclassified extraction or application error.
         */
        OTHER
    }
}
