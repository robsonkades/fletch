/*
 * Copyright 2026 Robson Kades
 * Licensed under the Apache License, Version 2.0
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.robsonkades.fletch.security;

import java.io.StringWriter;
import java.text.Normalizer;
import java.util.stream.Stream;
import javax.xml.XMLConstants;
import javax.xml.namespace.QName;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import static io.github.robsonkades.fletch.security.ParserChecks.dom;
import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.COUNT;
import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.Fixture;
import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.Selection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ApplicationChecks {
    static Stream<Fixture> values() {
        return Stream.of(
                new Fixture("plain text", "ordinary"),
                new Fixture("element", "<role>other</role>"),
                new Fixture("attribute", "\" flag=\"extra"),
                new Fixture("namespace", "' xmlns='urn:other"),
                new Fixture("CDATA terminator", "]]>"),
                new Fixture("comment delimiter", "-->"),
                new Fixture("processing instruction", "<?note test?>"),
                new Fixture("structure", "</message><message>"),
                new Fixture("literal references", "A&B &#65; &amp;")
        );
    }

    static String message(String value) throws Exception {
        var result = new StringWriter();
        var writer = XMLOutputFactory.newDefaultFactory().createXMLStreamWriter(result);
        try {
            writer.writeStartElement("message");
            writer.writeAttribute("label", value);
            writer.writeCharacters(value);
            writer.writeEndElement();
        } finally {
            writer.close();
        }
        return result.toString();
    }

    static void assertMessage(String xml, String value) throws Exception {
        var document = dom(xml);
        var root = document.getDocumentElement();
        assertEquals(1, document.getChildNodes().getLength());
        assertEquals("message", root.getTagName());
        assertNull(root.getNamespaceURI());
        assertEquals(1, root.getAttributes().getLength());
        assertEquals(value, root.getAttribute("label"));
        assertEquals(1, root.getChildNodes().getLength());
        assertEquals(Node.TEXT_NODE, root.getFirstChild().getNodeType());
        assertEquals(value, root.getTextContent());
    }

    @Test
    void roundTripOracleDetectsWellFormedConcatenationFault() throws Exception {
        String value = "<extra/>";
        String unsafe = "<message label='&lt;extra/&gt;'>" + value + "</message>";
        assertEquals(1, dom(unsafe).getElementsByTagName("extra").getLength());
        assertThrows(AssertionError.class, () -> assertMessage(unsafe, value));
    }

    static final String DIRECTORY = """
            <directory xmlns:f="urn:foreign">
                <entry owner="self" id="visible"/>
                <entry owner="other" id="private"/>
                <f:entry owner="self" id="foreign"/>
            </directory>
            """;
    private static final String QUERY = "/directory/entry[@owner=$owner and @id=$id]";
    private static final QName OWNER = new QName("owner");
    private static final QName ID = new QName("id");

    // No user expression reaches the compiler. Bound the context before evaluation.
    private static Selection select(Document document, String query, String id) throws Exception {
        if (!QUERY.equals(query) || document.getElementsByTagName("*").getLength() > COUNT) {
            throw new IllegalArgumentException("Query or input outside profile");
        }
        var factory = XPathFactory.newDefaultInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        var xpath = factory.newXPath();
        xpath.setXPathVariableResolver(name -> {
            if (OWNER.equals(name)) {
                return "self";
            }
            if (ID.equals(name)) {
                return id;
            }
            throw new IllegalArgumentException("Unexpected variable");
        });
        var expression = xpath.compile(query);
        return new Selection(
                (NodeList) expression.evaluate(document, XPathConstants.NODESET),
                (Boolean) expression.evaluate(document, XPathConstants.BOOLEAN)
        );
    }

    static Selection lookup(Document directory, String id) throws Exception {
        return select(directory, QUERY, id);
    }

    @Test
    void complexExpressionAndExcessiveContextAreRefusedBeforeEvaluation() throws Exception {
        var directory = dom(DIRECTORY);
        var large = dom("<directory>" + "<entry/>".repeat(COUNT) + "</directory>");
        assertThrows(IllegalArgumentException.class, () -> select(directory, "1+".repeat(32) + "1", "visible"));
        assertThrows(IllegalArgumentException.class, () -> select(large, QUERY, "visible"));
    }

    @Test
    void normalizationRequiresExplicitPolicyAndDoesNotFoldLookalikes() throws Exception {
        String composed = dom("<id>café</id>").getDocumentElement().getTextContent();
        String decomposed = dom("<id>cafe&#x301;</id>").getDocumentElement().getTextContent();
        assertNotEquals(composed, decomposed);
        assertEquals(composed, Normalizer.normalize(decomposed, Normalizer.Form.NFC));
        String otherScript = dom("<id>c&#x430;fé</id>").getDocumentElement().getTextContent();
        assertNotEquals(composed, Normalizer.normalize(otherScript, Normalizer.Form.NFC));
    }
}
