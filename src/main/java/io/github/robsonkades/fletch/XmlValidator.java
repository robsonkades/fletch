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

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.Locator2;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;

/** One validation run. The scanner applies lexical byte limits before SAX sees the corresponding token. */
final class XmlValidator extends ByteScanner {
    // Limits idle readers, never the number of concurrent validations.
    private static final ArrayBlockingQueue<XMLReader> IDLE_READERS = new ArrayBlockingQueue<>(8);
    private final XmlNamespacePolicy namespacePolicy;
    private int position;
    private int end;
    private int depth;
    private int textBytes;

    private enum Section {
        COMMENT("-->"), CDATA("]]>"), PI("?>");
        final byte[] terminator;
        Section(final String terminator) { this.terminator = terminator.getBytes(StandardCharsets.US_ASCII); }
    }

    private Section section;

    XmlValidator(final XmlLimits limits, final XmlNamespacePolicy namespacePolicy) {
        super(DEFAULT_WINDOW);
        this.limits = Objects.requireNonNull(limits, "limits");
        this.namespacePolicy = namespacePolicy;
    }

    void validate(final byte[] xml) {
        prepare(xml, xml.length, true);
        parse();
    }

    void validate(final InputStream input) {
        beginEncodedStream(input);
        parse();
    }

    private void parse() {
        position = scanFrom;
        end = position;
        final XMLReader idle = IDLE_READERS.poll();
        final XMLReader reader = idle == null ? secureReader() : idle;
        final Policy handler = new Policy();
        reader.setContentHandler(handler);
        reader.setErrorHandler(handler);
        reader.setEntityResolver(handler);
        // The scanner already checked the source declaration and normalized the encoding.
        final InputSource source = new InputSource(new InputStreamReader(new CheckedBytes(), StandardCharsets.UTF_8.newDecoder()));
        try {
            reader.parse(source);
        } catch (SAXParseException ex) {
            throw new XmlException(XmlException.Reason.INVALID_XML, "Invalid XML at line " + ex.getLineNumber() + ", column " + ex.getColumnNumber(), ex);
        } catch (CharacterCodingException ex) {
            throw new XmlException(XmlException.Reason.INVALID_XML, "Invalid UTF-8 in XML input", ex);
        } catch (IOException ex) {
            throw new XmlException(XmlException.Reason.IO, "Error reading XML input", ex);
        } catch (SAXException ex) {
            throw new XmlException(XmlException.Reason.INVALID_XML, "XML validation failed", ex);
        }
        // Keep only readers from successful small documents: SAX can retain enlarged buffers.
        if (base + n <= DEFAULT_WINDOW) {
            reader.setContentHandler(null);
            reader.setErrorHandler(null);
            reader.setEntityResolver(null);
            IDLE_READERS.offer(reader);
        }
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

    private final class Policy extends DefaultHandler {
        private Locator locator;
        private boolean root = true;

        @Override public void setDocumentLocator(final Locator locator) { this.locator = locator; }

        @Override public void startElement(final String uri, final String local, final String name, final Attributes attributes) {
            if (locator instanceof Locator2 version && "1.1".equals(version.getXMLVersion())) {
                throw forbidden("XML 1.1");
            }
            if ("http://www.w3.org/2001/XInclude".equals(uri) && ("include".equals(local) || "fallback".equals(local))) {
                throw forbidden("XInclude");
            }
            if (namespacePolicy != null && !namespacePolicy.accepts(root, uri, local)) {
                throw new XmlException(XmlException.Reason.NAMESPACE_MISMATCH,
                        "Element does not match the namespace policy" + location(), null);
            }
            root = false;
        }

        @Override public InputSource resolveEntity(final String publicId, final String systemId) {
            throw forbidden("External entity resolution");
        }

        private XmlException forbidden(final String feature) {
            return new XmlException(XmlException.Reason.FORBIDDEN_FEATURE, feature + " is prohibited" + location(), null);
        }

        private String location() {
            return locator == null ? "" : " at line " + locator.getLineNumber() + ", column " + locator.getColumnNumber();
        }

        @Override public void error(final SAXParseException ex) throws SAXException { throw ex; }
        @Override public void fatalError(final SAXParseException ex) throws SAXException { throw ex; }
    }

    /** Exposes checked slices without giving SAX ownership of the caller's stream. */
    private final class CheckedBytes extends InputStream {
        @Override public int read() {
            return availableSlice() ? b[position++] & 0xff : -1;
        }

        @Override public int read(final byte[] target, final int offset, final int length) {
            Objects.checkFromIndexSize(offset, length, target.length);
            if (length == 0) return 0;
            if (!availableSlice()) return -1;
            final int count = Math.min(length, end - position);
            System.arraycopy(b, position, target, offset, count);
            position += count;
            return count;
        }
    }

    private boolean refill() {
        final int shift = more(position);
        if (shift < 0) return false;
        position -= shift;
        end = position;
        return true;
    }

    private boolean ensure(final int count) {
        while (n - position < count) {
            if (!refill()) return false;
        }
        return true;
    }

    private boolean availableSlice() {
        if (position < end) return true;
        if (!ensure(1)) return false;
        if (section != null) {
            sectionContent();
        } else if (b[position] != '<') {
            final int lt = Swar.memchr(b, position, n, '<');
            end = lt < 0 ? n : lt;
            if (depth > 0) countText(end - position);
        } else {
            if (!ensure(2)) throw fail("Truncated markup", position);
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
        if (!closing) checkElement(depth + 1, position);
        while (true) {
            final int name = position + (closing ? 2 : 1);
            final int e = nameEnd(name);
            if (e < n) {
                if (e == name) throw fail("Missing element name", name);
                if (closing) {
                    end = closeAngleOr(e);
                    if (end >= 0) {
                        if (depth == 0) throw fail("Unexpected end tag", position);
                        depth--;
                        return;
                    }
                } else {
                    final int gt = tagEndOr(e);
                    if (gt >= 0) {
                        if (b[gt - 1] != '/') depth++;
                        end = gt + 1;
                        return;
                    }
                }
            }
            if (!refill()) throw fail("Unterminated element tag", position);
        }
    }

    private void declaration() {
        if (startsWith("<!--")) openSection(Section.COMMENT, 4);
        else if (startsWith("<![CDATA[")) openSection(Section.CDATA, 9);
        else if (startsWith("<!DOCTYPE")) {
            throw new XmlException(XmlException.Reason.FORBIDDEN_FEATURE, "DOCTYPE is prohibited (byte offset " + (base + position) + ")", null);
        } else throw fail("Invalid markup declaration", position);
    }

    private boolean startsWith(final String ascii) {
        if (!ensure(ascii.length())) return false;
        for (int i = 0; i < ascii.length(); i++) {
            if (b[position + i] != ascii.charAt(i)) return false;
        }
        return true;
    }

    private void openSection(final Section kind, final int prefixLength) {
        section = kind;
        end = position + prefixLength;
    }

    private void sectionContent() {
        final byte[] delimiter = section.terminator;
        if (!ensure(delimiter.length)) throw fail("Unterminated " + section, position);
        final int last = n - delimiter.length;
        int i = position;
        while (i <= last) {
            if (b[i] == delimiter[0]
                    && Arrays.equals(b, i, i + delimiter.length, delimiter, 0, delimiter.length)) break;
            i++;
        }
        if (section == Section.CDATA) countText(i - position);
        end = i;
        if (i <= last) {
            end += delimiter.length;
            section = null;
        }
    }

    private void countText(final int count) {
        if (count > limits.maxTextBytes - textBytes) {
            throw limit("Document text exceeds " + limits.maxTextBytes + " bytes", position);
        }
        textBytes += count;
    }
}
