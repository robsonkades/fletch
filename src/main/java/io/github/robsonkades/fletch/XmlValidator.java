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
import java.io.InputStreamReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.Locator2;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Checks one complete XML 1.0 document. The scanner enforces byte budgets
 * before passing normalized UTF-8 slices to a namespace-aware SAX reader.
 * The reader checks well-formedness and delivers expanded element names to
 * the optional namespace policy.
 *
 * <p>Only an idle reader and its small input window can be reused. Input,
 * token positions, text counts and policy callbacks belong to this run.
 */
final class XmlValidator extends ByteScanner {
    private static final int INPUT_WINDOW = 4096;
    /** Bounds idle readers only. A busy pool never blocks a new validation. */
    private static final ArrayBlockingQueue<ReaderSlot> IDLE_READERS = new ArrayBlockingQueue<>(8);

    /** A configured reader and optional stream window lent to one validation at a time. */
    private static final class ReaderSlot {
        final XMLReader reader = secureReader();
        byte[] window;
    }

    private final XmlNamespacePolicy namespacePolicy;
    private int position;
    private int end;
    private int depth;
    private int textBytes;
    private Section section;
    private long sectionStart;
    private boolean oversized;

    /**
     * Initializes fresh counters for one validation.
     *
     * @param limits          input, structure and text budgets
     * @param namespacePolicy optional expanded-name rules, or {@code null} for standard namespace checks
     * @throws NullPointerException if limits is null
     */
    XmlValidator(final XmlLimits limits, final XmlNamespacePolicy namespacePolicy) {
        super(INPUT_WINDOW);
        this.limits = Objects.requireNonNull(limits, "limits");
        this.namespacePolicy = namespacePolicy;
    }

    private static XMLReader secureReader() {
        final SAXParserFactory factory = SAXParserFactory.newDefaultNSInstance();
        try {
            factory.setXIncludeAware(false);
            factory.setValidating(false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            final XMLReader reader = factory.newSAXParser().getXMLReader();
            reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            reader.setFeature("http://xml.org/sax/features/external-general-entities", false);
            reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            reader.setFeature("jdk.xml.resetSymbolTable", true);
            reader.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            reader.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return reader;
        } catch (ParserConfigurationException | SAXException | UnsupportedOperationException ex) {
            throw new XmlException(XmlException.Reason.CONFIGURATION, "Cannot configure secure XML validation", ex);
        }
    }

    /**
     * Checks the input size and encoding before parsing the complete array.
     *
     * @param xml encoded document, held stable by the caller
     * @throws XmlException if the document, resource limits or namespace policy fail validation
     */
    void validate(final byte[] xml) {
        prepare(xml, xml.length, true);
        parse(IDLE_READERS.poll());
    }

    /**
     * Validates through EOF, transcoding successive windows as necessary.
     *
     * @param input caller-owned stream, left open on both success and failure
     * @throws XmlException if validation or an input operation fails
     */
    void validate(final InputStream input) {
        final ReaderSlot idle = IDLE_READERS.poll();
        if (idle != null) {
            io = idle.window;
        }
        beginEncodedStream(input);
        parse(idle);
    }

    private void parse(final ReaderSlot idle) {
        position = scanFrom;
        end = position;
        final ReaderSlot slot = idle == null ? new ReaderSlot() : idle;
        final XMLReader reader = slot.reader;
        final Policy handler = new Policy();
        reader.setContentHandler(handler);
        reader.setErrorHandler(handler);
        reader.setEntityResolver(handler);
        // The scanner already checked the source declaration and normalized the encoding.
        final InputSource source = new InputSource(new InputStreamReader(
                new CheckedBytes(),
                StandardCharsets.UTF_8.newDecoder()
        ));
        try {
            reader.parse(source);
        } catch (SAXParseException ex) {
            throw new XmlException(
                    XmlException.Reason.INVALID_XML,
                    "Invalid XML at line " + ex.getLineNumber() + ", column " + ex.getColumnNumber(),
                    ex
            );
        } catch (CharacterCodingException ex) {
            throw new XmlException(XmlException.Reason.INVALID_XML, "Invalid UTF-8 in XML input", ex);
        } catch (IOException ex) {
            throw new XmlException(XmlException.Reason.IO, "Error reading XML input", ex);
        } catch (SAXException ex) {
            throw new XmlException(XmlException.Reason.INVALID_XML, "XML validation failed", ex);
        }
        // A long series of small tags does not require a large SAX token buffer.
        // Drop readers after large tokens, deep nesting, failures or huge documents.
        if (!oversized && base + n <= XmlLimits.untrustedInput().maxInputBytes) {
            reader.setContentHandler(null);
            reader.setErrorHandler(null);
            reader.setEntityResolver(null);
            if (io != null && io.length <= INPUT_WINDOW) {
                slot.window = io;
            }
            IDLE_READERS.offer(slot);
        }
    }

    private boolean refill() {
        final int shift = more(position);
        if (shift < 0) {
            return false;
        }
        position -= shift;
        end = position;
        return true;
    }

    private boolean ensure(final int count) {
        while (n - position < count) {
            if (!refill()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Exposes the next checked byte range to the decoder. A long text run or
     * delimited section can supply multiple ranges without retaining its full content.
     *
     * @return whether a non-empty slice is ready at the current position
     */
    private boolean availableSlice() {
        if (position < end) {
            return true;
        }
        if (!ensure(1)) {
            return false;
        }
        if (section != null) {
            sectionContent();
        } else if (b[position] != '<') {
            final int lt = Swar.memchr(b, position, n, '<');
            end = lt < 0 ? n : lt;
            if (depth > 0) {
                countText(end - position);
            }
        } else {
            if (!ensure(2)) {
                throw fail("Truncated markup", position);
            }
            switch (b[position + 1]) {
                case '?' -> openSection(Section.PI, 2);
                case '!' -> declaration();
                default -> elementTag();
            }
        }
        return true;
    }

    private void elementTag() {
        final boolean closing = b[position + 1] == '/';
        if (!closing) {
            checkElement(depth + 1, position);
        }
        while (true) {
            final int name = position + (closing ? 2 : 1);
            final int e = nameEnd(name);
            if (e < n) {
                if (e == name) {
                    throw fail("Missing element name", name);
                }
                if (closing) {
                    end = closeAngleOr(e);
                    if (end >= 0) {
                        if (depth == 0) {
                            throw fail("Unexpected end tag", position);
                        }
                        depth--;
                        return;
                    }
                } else {
                    final int gt = tagEndOr(e);
                    if (gt >= 0) {
                        if (gt - position >= INPUT_WINDOW || depth >= XmlLimits.untrustedInput().maxDepth) {
                            oversized = true;
                        }
                        if (b[gt - 1] != '/') {
                            depth++;
                        }
                        end = gt + 1;
                        return;
                    }
                }
            }
            if (!refill()) {
                throw fail("Unterminated element tag", position);
            }
        }
    }

    private void declaration() {
        if (startsWith("<!--")) {
            openSection(Section.COMMENT, 4);
        } else if (startsWith("<![CDATA[")) {
            openSection(Section.CDATA, 9);
        } else if (startsWith("<!DOCTYPE")) {
            throw new XmlException(
                    XmlException.Reason.FORBIDDEN_FEATURE,
                    "DOCTYPE is prohibited (byte offset " + (base + position) + ")",
                    null
            );
        } else {
            throw fail("Invalid markup declaration", position);
        }
    }

    private boolean startsWith(final String ascii) {
        if (!ensure(ascii.length())) {
            return false;
        }
        for (int i = 0; i < ascii.length(); i++) {
            if (b[position + i] != ascii.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private void openSection(final Section kind, final int prefixLength) {
        section = kind;
        sectionStart = base + position;
        end = position + prefixLength;
    }

    private void sectionContent() {
        final byte[] delimiter = section.terminator;
        if (!ensure(delimiter.length)) {
            throw fail("Unterminated " + section, position);
        }
        final int last = n - delimiter.length;
        int i = position;
        while (i <= last) {
            if (b[i] == delimiter[0] && Arrays.equals(b, i, i + delimiter.length, delimiter, 0, delimiter.length)) {
                break;
            }
            i++;
        }
        if (section == Section.CDATA) {
            countText(i - position);
        }
        end = i;
        if (i <= last) {
            end += delimiter.length;
            if (base + end - sectionStart > INPUT_WINDOW) {
                oversized = true;
            }
            section = null;
        }
    }

    private void countText(final int count) {
        if (count > limits.maxTextBytes - textBytes) {
            throw limit("Document text exceeds " + limits.maxTextBytes + " bytes", position);
        }
        textBytes += count;
    }

    /** Markup whose terminator may straddle windows. Only CDATA contributes to the text budget. */
    private enum Section {
        COMMENT("-->"), CDATA("]]>"), PI("?>");
        final byte[] terminator;

        Section(final String terminator) {
            this.terminator = terminator.getBytes(StandardCharsets.US_ASCII);
        }
    }

    /** Checks SAX events against XML version, feature and namespace restrictions. */
    private final class Policy extends DefaultHandler {
        private Locator locator;
        private boolean root = true;

        @Override
        public void setDocumentLocator(final Locator locator) {
            this.locator = locator;
        }

        @Override
        public void startElement(final String uri, final String local, final String name, final Attributes attributes) {
            if (locator instanceof Locator2 version && "1.1".equals(version.getXMLVersion())) {
                throw forbidden("XML 1.1");
            }
            if ("http://www.w3.org/2001/XInclude".equals(uri) && ("include".equals(local) || "fallback".equals(local))) {
                throw forbidden("XInclude");
            }
            if (namespacePolicy != null && !namespacePolicy.accepts(root, uri, local)) {
                throw new XmlException(
                        XmlException.Reason.NAMESPACE_MISMATCH,
                        "Element does not match the namespace policy" + location(),
                        null
                );
            }
            root = false;
        }

        @Override
        public InputSource resolveEntity(final String publicId, final String systemId) {
            throw forbidden("External entity resolution");
        }

        private XmlException forbidden(final String feature) {
            return new XmlException(
                    XmlException.Reason.FORBIDDEN_FEATURE,
                    feature + " is prohibited" + location(),
                    null
            );
        }

        private String location() {
            return locator == null ? "" : " at line " + locator.getLineNumber() + ", column " + locator.getColumnNumber();
        }

        @Override
        public void error(final SAXParseException ex) throws SAXException {
            throw ex;
        }
    }

    /**
     * Exposes checked slices without giving SAX ownership of the caller's stream.
     */
    private final class CheckedBytes extends InputStream {
        @Override
        public int read() {
            return availableSlice() ? b[position++] & 0xff : -1;
        }

        @Override
        public int read(final byte[] target, final int offset, final int length) {
            Objects.checkFromIndexSize(offset, length, target.length);
            if (length == 0) {
                return 0;
            }
            if (!availableSlice()) {
                return -1;
            }
            int copied = 0;
            do {
                final int count = Math.min(length - copied, end - position);
                System.arraycopy(b, position, target, offset + copied, count);
                position += count;
                copied += count;
                // Return checked bytes before asking the source for another window.
            } while (copied < length && position < n && availableSlice());
            return copied;
        }
    }
}
