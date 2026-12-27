/*
 * Copyright 2026 Robson Kades
 * Licensed under the Apache License, Version 2.0
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.robsonkades.fletch.security;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import javax.xml.XMLConstants;
import javax.xml.namespace.QName;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.SAXParserFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;

import com.ctc.wstx.stax.WstxInputFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlException;
import io.github.robsonkades.fletch.XmlNamespacePolicy;

import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.Fixture;
import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.LIMITS;
import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.forbiddenDocuments;
import static java.nio.charset.StandardCharsets.UTF_16;
import static java.nio.charset.StandardCharsets.UTF_16BE;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ParserChecks {
    private static final String DISALLOW = "http://apache.org/xml/features/disallow-doctype-decl";

    static final class Guard extends DefaultHandler {
        final List<String> attempts = new ArrayList<>();

        AssertionError unexpected(String id) {
            attempts.add(id);
            return new AssertionError("Unexpected resolver invocation " + attempts);
        }

        @Override
        public InputSource resolveEntity(String publicId, String systemId) {
            throw unexpected(systemId);
        }

        @Override
        public void error(SAXParseException e) throws SAXException {
            throw e;
        }

        @Override
        public void fatalError(SAXParseException e) throws SAXException {
            throw e;
        }
    }

    static Document dom(String xml) throws Exception {
        return dom(xml.getBytes(UTF_8), new Guard());
    }

    static Document dom(byte[] bytes, Guard guard) throws Exception {
        var factory = DocumentBuilderFactory.newDefaultNSInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature(DISALLOW, true);
        factory.setXIncludeAware(false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var builder = factory.newDocumentBuilder();
        builder.setEntityResolver(guard);
        builder.setErrorHandler(guard);
        return builder.parse(new ByteArrayInputStream(bytes));
    }

    static Stream<Fixture> declarations() {
        return forbiddenDocuments();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("declarations")
    void declarationsStopBeforeLookup(Fixture f) throws Exception {
        byte[] bytes = f.xml().getBytes(UTF_8);
        Guard guard = new Guard();
        assertThrows(SAXParseException.class, () -> dom(bytes, guard));
        assertThrows(SAXParseException.class, () -> sax(bytes, guard));
        for (var factory : List.of(XMLInputFactory.newDefaultFactory(), new WstxInputFactory())) {
            assertThrows(ForbiddenDtd.class, () -> stax(factory, bytes, guard), factory.getClass().getName());
        }
        assertEquals(List.of(), guard.attempts);
    }

    private record View(List<QName> names, String content) {
    }

    static XMLReader strictReader(Guard guard) throws Exception {
        var factory = SAXParserFactory.newDefaultNSInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature(DISALLOW, true);
        factory.setXIncludeAware(false);
        var reader = factory.newSAXParser().getXMLReader();
        reader.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        reader.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        reader.setEntityResolver(guard);
        reader.setErrorHandler(guard);
        return reader;
    }

    private static View sax(byte[] bytes, Guard guard) throws Exception {
        var reader = strictReader(guard);
        var names = new ArrayList<QName>();
        var content = new StringBuilder();
        reader.setContentHandler(new DefaultHandler() {
            @Override
            public void startElement(String uri, String local, String qName, Attributes attrs) {
                names.add(new QName(uri, local));
            }

            @Override
            public void characters(char[] ch, int start, int length) {
                content.append(ch, start, length);
            }
        });
        reader.parse(new InputSource(new ByteArrayInputStream(bytes)));
        return new View(names, content.toString());
    }

    private static final class ForbiddenDtd extends RuntimeException {
    }

    private static View stax(XMLInputFactory factory, byte[] bytes, Guard guard) throws Exception {
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setXMLResolver((publicId, id, base, namespace) -> {throw guard.unexpected(id);});
        var reader = factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
        var names = new ArrayList<QName>();
        var content = new StringBuilder();
        try {
            while (reader.hasNext()) {
                switch (reader.next()) {
                    case XMLStreamConstants.DTD -> throw new ForbiddenDtd();
                    case XMLStreamConstants.START_ELEMENT -> names.add(reader.getName());
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> content.append(reader.getText());
                }
            }
            return new View(names, content.toString());
        } finally {
            reader.close();
        }
    }

    static Stream<Arguments> equivalent() {
        return Stream.of(UTF_8, UTF_16, UTF_16BE, UTF_16LE).flatMap(charset -> {
            String xml = "<?xml version='1.0' encoding='" + charset.name() + "'?>"
                    + "<r xmlns='urn:r'><p:v xmlns:p='urn:v'>é&#x41;&#65;<![CDATA[&]]><!--skip-->z</p:v></r>";
            var standard = Arguments.of(charset.name(), xml.getBytes(charset));
            if (charset == UTF_16) {
                return Stream.of(standard); // Already includes a BOM.
            }
            return Stream.of(standard, Arguments.of(charset.name() + " with BOM", ("\ufeff" + xml).getBytes(charset)));
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("equivalent")
    void sameExpandedNamesAndBusinessValue(String encoding, byte[] bytes) throws Exception {
        var guard = new Guard();
        var expected = new View(List.of(new QName("urn:r", "r"), new QName("urn:v", "v")), "éAA&z");
        var doc = dom(bytes, guard);
        var elements = doc.getElementsByTagName("*");
        var names = new ArrayList<QName>();
        for (int i = 0; i < elements.getLength(); i++) {
            var node = elements.item(i);
            names.add(new QName(node.getNamespaceURI(), node.getLocalName()));
        }
        assertEquals(expected, new View(names, doc.getDocumentElement().getTextContent()), "DOM");
        assertEquals(expected, sax(bytes, guard), "SAX");
        assertEquals(expected, stax(XMLInputFactory.newDefaultFactory(), bytes, guard), "JDK StAX");
        assertEquals(expected, stax(new WstxInputFactory(), bytes, guard), "Woodstox");
        Xml.validate(bytes, LIMITS, XmlNamespacePolicy.of(expected.names.get(0), expected.names.get(1)));
        String value = Xml.extract(
                bytes, LIMITS, docCursor ->
                        docCursor.child("r", r -> r.value("p:v", String.class))
        );
        assertEquals(expected.content, value, "Fletch");
    }

    static Stream<Arguments> malformed() {
        byte[] invalid = "<r>ab</r>".getBytes(UTF_8);
        invalid[3] = (byte) 0xc0;
        invalid[4] = (byte) 0x80;
        return Stream.of(
                Arguments.of("overlong UTF-8", invalid),
                Arguments.of(
                        "BOM vs declaration",
                        "\ufeff<?xml version='1.0' encoding='ISO-8859-1'?><r/>".getBytes(UTF_8)
                ),
                Arguments.of("UTF-16 vs declaration", "<?xml version='1.0' encoding='UTF-8'?><r/>".getBytes(UTF_16)),
                Arguments.of("raw NUL", "<r>\0</r>".getBytes(UTF_8)),
                Arguments.of("NUL reference", "<r>&#0;</r>".getBytes(UTF_8)),
                Arguments.of("surrogate reference", "<r>&#xD800;</r>".getBytes(UTF_8)),
                Arguments.of("XML 1.0 control", "<r>&#x1;</r>".getBytes(UTF_8))
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformed")
    void malformedBytesNeverReachBusinessCode(String name, byte[] bytes) {
        assertEquals(
                XmlException.Reason.INVALID_XML, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(bytes, LIMITS)
                ).reason()
        );
        assertEquals(
                XmlException.Reason.INVALID_XML, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(new ByteArrayInputStream(bytes), LIMITS)
                ).reason()
        );
    }

    @Test
    void referenceAndLiteralProduceTheSameAuthorizedValue() throws Exception {
        String literal = "<id>reader</id>";
        String encoded = "<id>read&#x65;r</id>";
        assertFalse(encoded.contains("reader"));
        for (String xml : List.of(literal, encoded)) {
            var bytes = xml.getBytes(UTF_8);
            Xml.validate(bytes, LIMITS);
            String value = Xml.extract(bytes, LIMITS, d -> d.value("id", String.class));
            assertEquals("reader", value);
            assertEquals(dom(xml).getDocumentElement().getTextContent(), value);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"<r>&#0;</r>", "<r>&#xD800;</r>", "<r><u:v/></r>", "<r/>tail"})
    void allReadersRejectMalformedDocumentsAtOrBeforeEof(String xml) {
        var bytes = xml.getBytes(UTF_8);
        var guard = new Guard();
        assertThrows(SAXParseException.class, () -> dom(bytes, guard));
        assertThrows(SAXParseException.class, () -> sax(bytes, guard));
        assertThrows(XMLStreamException.class, () -> stax(XMLInputFactory.newDefaultFactory(), bytes, guard));
        assertThrows(XMLStreamException.class, () -> stax(new WstxInputFactory(), bytes, guard));
        assertEquals(
                XmlException.Reason.INVALID_XML, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(bytes, LIMITS)
                ).reason()
        );
    }

    @Test
    void xml11ControlIsLegalForDomButOutsideApplicationProfile() throws Exception {
        String xml = "<?xml version='1.1'?><r>&#x1;</r>";
        assertEquals("\1", dom(xml).getDocumentElement().getTextContent());
        assertEquals(
                XmlException.Reason.FORBIDDEN_FEATURE, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(xml.getBytes(UTF_8), LIMITS)
                ).reason()
        );
    }

    @Test
    void filterMustNotTreatAPrefixAliasAsAnAbsentField() {
        byte[] bytes = "<r><q:v xmlns:q='urn:v'>ok</q:v></r>".getBytes(UTF_8);
        Xml.validate(bytes, LIMITS, XmlNamespacePolicy.of(new QName("r"), new QName("urn:v", "v")));
        String wrong = Xml.extract(bytes, LIMITS, d -> d.child("r", r -> r.value("p:v", String.class)));
        String exact = Xml.extract(bytes, LIMITS, d -> d.child("r", r -> r.value("q:v", String.class)));
        assertNull(wrong);
        assertEquals("ok", exact);
    }

    @Test
    void namespaceGatePrecedesRawNameExtraction() {
        byte[] bytes = "<r><v xmlns='urn:other'>foreign</v></r>".getBytes(UTF_8);
        String unguarded = Xml.extract(bytes, LIMITS, d -> d.child("r", r -> r.value("v", String.class)));
        assertEquals("foreign", unguarded);
        var names = XmlNamespacePolicy.of(new QName("r"), new QName("v"));
        assertEquals(
                XmlException.Reason.NAMESPACE_MISMATCH, assertThrows(
                        XmlException.class,
                        () -> Xml.validate(bytes, LIMITS, names)
                ).reason()
        );
    }
}
