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

/**
 * Receives one extracted value and stores it on the caller's draft object.
 *
 * <p>Register bindings on an {@link XmlMapping.Builder} or a
 * {@link XmlMapping.GroupBuilder}. A text binding runs for non-blank text
 * after trimming. An attribute binding runs for non-empty values, including
 * whitespace. A {@code firstOf} binding runs at most once per document or
 * group occurrence. Missing values leave the draft unchanged.
 *
 * <p>Read the {@link XmlValue} inside the callback and retain only the
 * converted result. Keep mutable state on the draft so that multiple workers
 * can share a mapping. A binding may run before a later parse or input error.
 * Side effects outside the draft are not rolled back.
 *
 * @param <D> the draft type the mapping accumulates into
 */
@FunctionalInterface
public interface XmlBinding<D> {

    /**
     * Applies this binding synchronously to the current draft. An exception
     * from the binding aborts extraction and propagates to the caller.
     *
     * @param draft the draft object being filled for the current document
     *              (or the current group instance for group-scoped bindings)
     * @param value the extracted value; valid only during this call
     */
    void bind(D draft, XmlValue value);
}
