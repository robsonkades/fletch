/*
 * Copyright 2026 Robson Kades
 * Licensed under the Apache License, Version 2.0
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.robsonkades.fletch.security;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlException;

import static io.github.robsonkades.fletch.security.ParserChecks.dom;
import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.INPUT;
import static io.github.robsonkades.fletch.security.XmlSecurityTestSuite.LIMITS;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Narrow admission rules for synthetic inputs. No dispatch, rendering, decryption or archive extraction.
 */
class IntegrationChecks {
    private static final String SOAP = "http://www.w3.org/2003/05/soap-envelope";
    private static final String SAML = "urn:oasis:names:tc:SAML:2.0:assertion";
    private static final String WSSE = "http://docs.oasis-open.org/wss/2004/01/"
            + "oasis-200401-wss-wssecurity-secext-1.0.xsd";
    private static final String ENC = "http://www.w3.org/2001/04/xmlenc#";
    private static final String SVG = "http://www.w3.org/2000/svg";
    private static final String HTML = "http://www.w3.org/1999/xhtml";
    private static final String ATOM = "http://www.w3.org/2005/Atom";
    private static final String REL = "http://schemas.openxmlformats.org/package/2006/relationships";
    private static final String RELS = "_rels/.rels";

    private static boolean singleChild(Element parent, String ns, String name) {
        Node child = parent.getFirstChild();
        return child instanceof Element element && child.getNextSibling() == null
                && java.util.Objects.equals(ns, element.getNamespaceURI()) && name.equals(element.getLocalName());
    }

    private static boolean plainText(Element element) {
        return element.getChildNodes().getLength() == 1 && element.getFirstChild().getNodeType() == Node.TEXT_NODE;
    }

    private static Arguments profile(String label, String root, String good, String bad, Predicate<Element> rule) {
        return Arguments.of(label, root.formatted(good), root.formatted(bad), rule);
    }

    static Stream<Arguments> profiles() {
        return Stream.of(
                profile(
                        "SOAP body cardinality", "<Envelope xmlns='" + SOAP + "'>%s</Envelope>",
                        "<Body/>", "<Body/><Body/>", e -> singleChild(e, SOAP, "Body")
                ),
                profile(
                        "SAML assertion namespace",
                        "<s:Response xmlns:s='urn:oasis:names:tc:SAML:2.0:protocol'>%s</s:Response>",
                        "<Assertion xmlns='" + SAML + "'/>",
                        "<Assertion xmlns='urn:other'/>",
                        e -> singleChild(e, SAML, "Assertion")
                ),
                profile(
                        "WS-Security token reference",
                        "<SecurityTokenReference xmlns='" + WSSE + "'>%s</SecurityTokenReference>",
                        "<Reference URI='#token'/>",
                        "<Reference URI='urn:fixture:token'/>",
                        e -> singleChild(
                                e,
                                WSSE,
                                "Reference"
                        ) && "#token".equals(((Element) e.getFirstChild()).getAttribute("URI"))
                ),
                profile(
                        "XML-RPC method allowlist", "<methodCall><methodName>%s</methodName></methodCall>",
                        "read", "other", e -> singleChild(e, null, "methodName") && "read".equals(e.getTextContent())
                ),
                profile(
                        "XML Encryption inline data", "<CipherData xmlns='" + ENC + "'>%s</CipherData>",
                        "<CipherValue>QQ==</CipherValue>", "<CipherReference URI='urn:fixture:cipher'/>",
                        e -> singleChild(e, ENC, "CipherValue")
                ),
                profile(
                        "SVG no external images", "<svg xmlns='" + SVG + "'>%s</svg>",
                        "<title>title</title>", "<image href='urn:fixture:asset'/>", e -> singleChild(e, SVG, "title")
                ),
                profile(
                        "XHTML passive content", "<body xmlns='" + HTML + "'>%s</body>",
                        "<p>text</p>", "<script/>", e -> singleChild(e, HTML, "p")
                ),
                profile(
                        "RSS description as text only",
                        "<rss><channel><description>%s</description></channel></rss>",
                        "summary",
                        "<img src='urn:fixture:asset'/>",
                        e -> plainText((Element) e.getFirstChild().getFirstChild())
                ),
                profile(
                        "Atom inline content", "<entry xmlns='" + ATOM + "'>%s</entry>",
                        "<content>text</content>", "<content src='urn:fixture:asset'/>",
                        e -> singleChild(e, ATOM, "content") && !((Element) e.getFirstChild()).hasAttribute("src")
                )
        );
    }

    private static boolean admitted(String xml, Predicate<Element> rule) throws Exception {
        Xml.validate(xml.getBytes(UTF_8), LIMITS);
        return rule.test(dom(xml).getDocumentElement());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("profiles")
    void validXmlStillRequiresProtocolPolicy(
            String label,
            String good,
            String bad,
            Predicate<Element> rule
    ) throws Exception {
        assertTrue(admitted(good, rule));
        assertFalse(admitted(bad, rule));
    }

    private static byte[] archive(String... parts) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(buffer)) {
            for (int i = 0; i < parts.length; i += 2) {
                zip.putNextEntry(new ZipEntry(parts[i]));
                zip.write(parts[i + 1].getBytes(UTF_8));
                zip.closeEntry();
            }
        }
        return buffer.toByteArray();
    }

    private static Set<String> inspect(byte[] archive) throws Exception {
        if (archive.length > INPUT) {
            throw new SecurityException("compressed size");
        }
        int remaining = INPUT;
        var seen = new HashSet<String>();
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            ZipEntry part;
            while ((part = zip.getNextEntry()) != null) {
                String name = part.getName();
                if (!Set.of(RELS, "word/document.xml", "meta.xml").contains(name) || !seen.add(name)) {
                    throw new SecurityException("part name");
                }
                byte[] bytes = zip.readNBytes(remaining + 1);
                if (bytes.length > remaining) {
                    throw new SecurityException("expanded size");
                }
                remaining -= bytes.length;
                Xml.validate(bytes, LIMITS);
                if (RELS.equals(name)) {
                    var root = ParserChecks.dom(bytes, new ParserChecks.Guard()).getDocumentElement();
                    if (!singleChild(root, REL, "Relationship")) {
                        throw new SecurityException("relationship");
                    }
                    var relationship = (Element) root.getFirstChild();
                    if (relationship.hasAttribute("TargetMode")
                            || !"word/document.xml".equals(relationship.getAttribute("Target"))) {
                        throw new SecurityException("external relationship");
                    }
                }
            }
        }
        return seen;
    }

    @Test
    void ooxmlRelationshipMustIdentifyKnownInternalPart() throws Exception {
        String template = "<Relationships xmlns='" + REL + "'><Relationship Id='r1' %s/></Relationships>";
        byte[] ok = archive(RELS, template.formatted("Target='word/document.xml'"), "word/document.xml", "<doc/>");
        assertEquals(Set.of(RELS, "word/document.xml"), inspect(ok));
        byte[] other = archive(
                RELS, template.formatted("TargetMode='External' Target='urn:fixture:part'"),
                "word/document.xml", "<doc/>"
        );
        assertEquals("external relationship", assertThrows(SecurityException.class, () -> inspect(other)).getMessage());
    }

    @Test
    void expandedByteBudgetSpansPartsAndStopsAtFirstExcessByte() throws Exception {
        String first = "<doc/>";
        String second = "<m/><!--" + " ".repeat(INPUT - first.length() - 11) + "-->";
        byte[] exact = archive("word/document.xml", first, "meta.xml", second);
        assertEquals(2, inspect(exact).size());
        byte[] over = archive("word/document.xml", first, "meta.xml", second + " ");
        assertTrue(over.length < INPUT);
        assertEquals("expanded size", assertThrows(SecurityException.class, () -> inspect(over)).getMessage());
    }

    @Test
    void partNamesAndEmbeddedDocumentsAreCheckedWithoutExtractingFiles() throws Exception {
        var unexpected = archive("../meta.xml", "<meta/>");
        assertEquals("part name", assertThrows(SecurityException.class, () -> inspect(unexpected)).getMessage());
        var dtd = archive("meta.xml", "<!DOCTYPE meta SYSTEM 'urn:fixture:dtd'><meta/>");
        assertEquals(
                XmlException.Reason.FORBIDDEN_FEATURE,
                assertThrows(XmlException.class, () -> inspect(dtd)).reason()
        );
    }
}
