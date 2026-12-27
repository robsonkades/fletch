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
 * Maps a document or one selected element to an application value.
 *
 * <p>When passed directly to {@link Xml#extract(String, XmlExtractor)}, the
 * extractor receives an outer cursor positioned before the root. Extractors
 * passed to {@link XmlCursor#child}, {@link XmlCursor#children} or
 * {@link XmlMapping.Builder#element} receive a cursor on the selected element.
 * Read just the fields you need in any order. Fletch handles navigation back
 * to the parent after a nested extractor returns.
 *
 * <p>Use the cursor only inside the callback. Stateless extractors can be
 * shared across threads when their converters and other callbacks are also
 * safe to invoke concurrently.
 *
 * <pre>{@code
 * record Address(String city, String zip) {}
 * record Customer(String name, Address address) {}
 *
 * static final XmlExtractor<Address> ADDRESS = a -> new Address(
 *         a.value("city", String.class),
 *         a.value("zip", String.class));
 *
 * static final XmlExtractor<Customer> CUSTOMER = c -> new Customer(
 *         c.value("name", String.class),
 *         c.child("address", ADDRESS));
 * }</pre>
 *
 * @param <T> the type this extractor produces
 */
@FunctionalInterface
public interface XmlExtractor<T> {

    /**
     * Reads a value from the current scope. Application exceptions propagate to the caller.
     *
     * @param cursor document or element cursor valid for this invocation
     * @return the extracted value; {@code null} is a legal result
     */
    T extract(XmlCursor cursor);
}
