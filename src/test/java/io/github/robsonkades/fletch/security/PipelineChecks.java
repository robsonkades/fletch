/*
 * Copyright 2026 Robson Kades
 * Licensed under the Apache License, Version 2.0
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.robsonkades.fletch.security;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMResult;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.sax.SAXSource;
import javax.xml.transform.stream.StreamResult;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import javax.xml.validation.Validator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;

import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlException;

import static io.github.robsonkades.fletch.security.ParserChecks.dom;
import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.LIMITS;
import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.TEXT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD;
import static javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA;
import static javax.xml.XMLConstants.ACCESS_EXTERNAL_STYLESHEET;
import static javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING;
import static javax.xml.XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI;
import static javax.xml.XMLConstants.W3C_XML_SCHEMA_NS_URI;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PipelineChecks {
    private static final String RESOURCE = "urn:fixture:blocked";
    private static final String ENTITY = "<!DOCTYPE order SYSTEM 'urn:fixture:blocked'><order/>";
    private static final String GOOD = "<order><id>A</id><role>reader</role></order>";
    private static final String XSD = """
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema">
              <xs:element name="order"><xs:complexType><xs:sequence>
                <xs:element name="id"><xs:simpleType><xs:restriction base="xs:string">
                  <xs:pattern value="[A-Z]{1,4}"/>
                </xs:restriction></xs:simpleType></xs:element>
                <xs:element name="role" type="xs:string" fixed="reader"/>
              </xs:sequence></xs:complexType></xs:element>
            </xs:schema>
            """;
    private static final String SECOND = XSD.replace("reader", "author");
    private static final String STYLE = """
            <xsl:stylesheet xmlns:xsl="http://www.w3.org/1999/XSL/Transform" version="1.0">
            %s
            <xsl:template match="/"><out>%s</out></xsl:template>
            </xsl:stylesheet>
            """;
    private static final String COPY = STYLE.formatted("", "<xsl:value-of select='/order/id'/>");
    private static final String DOUBLE = STYLE.formatted("", "<xsl:value-of select='/order/id'/>".repeat(2));
    private final List<String> attempts = new ArrayList<>();
    private final Map<String, Schema> cache = new HashMap<>();

    private static StreamSource source(String xml) {
        return new StreamSource(new StringReader(xml), "urn:fixture:input");
    }

    private static final class Blocked extends RuntimeException {
    }

    private SchemaFactory schemas() throws Exception {
        var factory = SchemaFactory.newDefaultInstance();
        factory.setFeature(FEATURE_SECURE_PROCESSING, true);
        factory.setProperty(ACCESS_EXTERNAL_SCHEMA, "");
        factory.setProperty(ACCESS_EXTERNAL_DTD, "");
        factory.setResourceResolver((type, namespace, publicId, systemId, base) -> {
            attempts.add(systemId);
            throw new Blocked();
        });
        return factory;
    }

    private Schema pinned(String text) throws Exception {
        if (!XSD.equals(text) && !SECOND.equals(text)) {
            throw new Blocked();
        }
        if (!cache.containsKey(text)) {
            cache.put(text, schemas().newSchema(source(text)));
        }
        return cache.get(text);
    }

    private Validator validator(Schema schema) throws Exception {
        var validator = schema.newValidator();
        validator.setProperty(ACCESS_EXTERNAL_DTD, "");
        validator.setProperty(ACCESS_EXTERNAL_SCHEMA, "");
        validator.setResourceResolver((type, namespace, publicId, systemId, base) -> {
            attempts.add(systemId);
            throw new Blocked();
        });
        return validator;
    }

    private Document validate(String xml, Schema schema) throws Exception {
        Xml.validate(xml.getBytes(UTF_8), LIMITS);
        var document = dom(xml);
        validator(schema).validate(new DOMSource(document));
        return document;
    }

    @Test
    void cachedSchemasWithSameNamespaceStayDistinct() throws Exception {
        var first = pinned(XSD);
        var second = pinned(SECOND);
        assertSame(first, pinned(XSD));
        validate(GOOD, first);
        validate(GOOD.replace("reader", "author"), second);
        assertThrows(SAXParseException.class, () -> validate(GOOD, second));
        assertThrows(SAXParseException.class, () -> validate(GOOD.replace("reader", "author"), first));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<order><id>A</id><id>B</id><role>reader</role></order>",
            "<order><role>reader</role><id>A</id></order>",
            "<order><id>A</id><role>owner</role></order>",
            "<order><id xmlns='urn:other'>A</id><role>reader</role></order>",
            "<order><id>ABCDE</id><role>reader</role></order>"})
    void wellFormedInputCanStillViolateBusinessSchema(String xml) throws Exception {
        var schema = pinned(XSD);
        Xml.validate(xml.getBytes(UTF_8), LIMITS);
        assertThrows(SAXParseException.class, () -> validate(xml, schema));
    }

    @Test
    void schemaSuppliedValueIsAbsentFromTheOriginalBytes() throws Exception {
        String xml = GOOD.replace("<role>reader</role>", "<role/>");
        var schema = pinned(XSD);
        var input = validate(xml, schema);
        var result = new DOMResult();
        validator(schema).validate(new DOMSource(input), result);
        var augmented = (Document) result.getNode();
        assertEquals("reader", augmented.getElementsByTagName("role").item(0).getTextContent());
        String rawRole = Xml.extract(
                xml.getBytes(UTF_8),
                LIMITS,
                d -> d.child("order", r -> r.value("role", String.class))
        );
        assertNull(rawRole, "Reparsing original bytes must never imply a schema-provided permission");
    }

    @Test
    void instanceHintCannotChooseSchemaOrRedirectSelection() throws Exception {
        String xml = GOOD.replace(
                "<order>", "<order xmlns:xsi='" + W3C_XML_SCHEMA_INSTANCE_NS_URI
                        + "' xsi:noNamespaceSchemaLocation='" + RESOURCE + "'>"
        );
        var schema = pinned(XSD);
        var validated = validate(xml, schema);
        String id = Xml.extract(xml.getBytes(UTF_8), LIMITS, d -> d.child("order", r -> r.value("id", String.class)));
        assertEquals("A", id);
        assertEquals(validated.getElementsByTagName("id").item(0).getTextContent(), id);
        assertThrows(SAXParseException.class, () -> validate(xml.replace("reader", "author"), schema));
        assertEquals(List.of(), attempts);
    }

    @ParameterizedTest
    @ValueSource(strings = {"include", "import"})
    void schemaCompilerStopsAtFirstExternalReference(String directive) throws Exception {
        String namespace = directive.equals("import") ? " namespace='urn:other'" : "";
        String xsd = XSD.replace(
                "<xs:element name=\"order\">", "<xs:" + directive + namespace
                        + " schemaLocation='" + RESOURCE + "'/><xs:element name=\"order\">"
        );
        var factory = schemas();
        assertThrows(Blocked.class, () -> factory.newSchema(source(xsd)));
        assertEquals(List.of(RESOURCE), attempts);
    }

    @Test
    void recursiveIncludeCannotFollowEvenOneEdge() throws Exception {
        var factory = schemas();
        String recursive = "<xs:schema xmlns:xs='" + W3C_XML_SCHEMA_NS_URI
                + "'><xs:include schemaLocation='urn:fixture:loop'/></xs:schema>";
        var self = source(recursive);
        self.setSystemId("urn:fixture:loop");
        // A processor may recognize the cycle without invoking its resolver.
        assertThrows(Blocked.class, () -> pinned(recursive));
        try {
            factory.newSchema(self);
            assertEquals(List.of(), attempts);
        } catch (Blocked denied) {
            assertEquals(List.of("urn:fixture:loop"), attempts);
        }
    }

    @Test
    void complexityIsBoundedBeforeCompilationAndValidation() throws Exception {
        assertThrows(Blocked.class, () -> pinned(XSD.replace("[A-Z]{1,4}", "(A|AA){1,8}")));
        assertThrows(Blocked.class, () -> pinned(XSD.replace("<xs:sequence>", "<xs:sequence maxOccurs='32'>")));
        assertTrue(cache.isEmpty());
        var schema = pinned(XSD);
        String large = GOOD.replace(">A<", ">" + "A".repeat(TEXT + 1) + "<");
        assertEquals(
                XmlException.Reason.LIMIT_EXCEEDED,
                assertThrows(XmlException.class, () -> validate(large, schema)).reason()
        );
    }

    private TransformerFactory transformers() throws Exception {
        var factory = TransformerFactory.newDefaultInstance();
        factory.setFeature(FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://www.oracle.com/xml/jaxp/properties/enableExtensionFunctions", false);
        factory.setAttribute(ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(ACCESS_EXTERNAL_STYLESHEET, "");
        factory.setURIResolver((href, base) -> {
            attempts.add(href);
            throw new TransformerException("Denied fixture lookup");
        });
        return factory;
    }

    @ParameterizedTest
    @ValueSource(strings = {"include", "import"})
    void stylesheetCompilerDeniesExternalModules(String directive) throws Exception {
        var factory = transformers();
        String style = STYLE.formatted("<xsl:" + directive + " href='" + RESOURCE + "'/>", "");
        assertThrows(TransformerException.class, () -> factory.newTemplates(source(style)));
        assertEquals(List.of(RESOURCE), attempts);
    }

    @Test
    void documentFunctionCannotFetchSecondaryInput() throws Exception {
        var factory = transformers();
        var stylesheet = STYLE.formatted("", "<xsl:value-of select=\"document('" + RESOURCE + "')\"/>");
        var transformer = factory.newTransformer(source(stylesheet));
        transformer.setURIResolver(factory.getURIResolver());
        var input = new DOMSource(dom(GOOD));
        assertThrows(
                TransformerException.class,
                () -> transformer.transform(input, new StreamResult(new StringWriter()))
        );
        assertEquals(List.of(RESOURCE), attempts);
    }

    private static final class Output extends Writer {
        final StringBuilder value = new StringBuilder();
        boolean exceeded;

        @Override
        public void write(char[] c, int off, int len) throws IOException {
            if (len > TEXT - value.length()) {
                exceeded = true;
                throw new IOException("Output budget exceeded");
            }
            value.append(c, off, len);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    private void transform(String style, String xml, Output output) throws Exception {
        if (!COPY.equals(style) && !DOUBLE.equals(style)) {
            throw new Blocked();
        }
        Xml.validate(xml.getBytes(UTF_8), LIMITS);
        var factory = transformers();
        var transformer = factory.newTransformer(source(style));
        transformer.setURIResolver(factory.getURIResolver());
        transformer.transform(new DOMSource(dom(xml)), new StreamResult(output));
    }

    @Test
    void onlyTrustedStylesheetsRunAndExtensionsAreOff() throws Exception {
        var factory = transformers();
        assertFalse(factory.getFeature("http://www.oracle.com/xml/jaxp/properties/enableExtensionFunctions"));
        assertEquals("", factory.getAttribute(ACCESS_EXTERNAL_STYLESHEET));
        assertEquals("", factory.getAttribute(ACCESS_EXTERNAL_DTD));
        for (String instruction : List.of(
                "<xsl:apply-templates select='/'/>",
                "<xsl:value-of xmlns:f='urn:fixture:extension' select='f:inert()'/>",
                "<xsl:value-of select='/order/id' disable-output-escaping='yes'/>"
        )) {
            assertThrows(Blocked.class, () -> transform(STYLE.formatted("", instruction), GOOD, new Output()));
        }
    }

    @Test
    void escapedOutputRemainsTextAndStylesheetHintIsInert() throws Exception {
        var output = new Output();
        transform(
                COPY, "<?xml-stylesheet href='urn:fixture:other'?>"
                        + "<order><id>&lt;extra/&gt;</id></order>", output
        );
        var out = dom(output.value.toString()).getDocumentElement();
        assertEquals("out", out.getTagName());
        assertEquals("<extra/>", out.getTextContent());
        assertEquals(0, out.getElementsByTagName("*").getLength());
        assertEquals(List.of(), attempts);
    }

    @Test
    void outputCannotGrowPastWriterBudget() {
        var output = new Output();
        String xml = "<order><id>" + "a".repeat(TEXT) + "</id></order>";
        assertThrows(TransformerException.class, () -> transform(DOUBLE, xml, output));
        assertTrue(output.exceeded);
        assertTrue(output.value.length() <= TEXT);
    }

    @Test
    void streamingValidationAndTransformationAlsoEnforceTheParserPolicy() throws Exception {
        var guard = new ParserChecks.Guard();
        var validator = validator(pinned(XSD));
        var transformer = transformers().newTransformer(source(COPY));
        var validationInput = new SAXSource(
                ParserChecks.strictReader(guard),
                new InputSource(new StringReader(ENTITY))
        );
        var transformInput = new SAXSource(ParserChecks.strictReader(guard), new InputSource(new StringReader(ENTITY)));
        assertThrows(SAXParseException.class, () -> validator.validate(validationInput));
        assertThrows(
                TransformerException.class,
                () -> transformer.transform(transformInput, new StreamResult(new Output()))
        );
        assertTrue(guard.attempts.isEmpty());
        assertTrue(attempts.isEmpty());
    }

    @Test
    void validationAndTransformationRejectDtdAtInputGate() throws Exception {
        var schema = pinned(XSD);
        assertEquals(
                XmlException.Reason.FORBIDDEN_FEATURE,
                assertThrows(XmlException.class, () -> validate(ENTITY, schema)).reason()
        );
        assertEquals(
                XmlException.Reason.FORBIDDEN_FEATURE,
                assertThrows(XmlException.class, () -> transform(COPY, ENTITY, new Output())).reason()
        );
        assertEquals(List.of(), attempts);
    }
}
