/*
 * Copyright 2026 Robson Kades
 * Licensed under the Apache License, Version 2.0
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.robsonkades.fletch.security;

import java.io.ByteArrayInputStream;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlException;
import io.github.robsonkades.fletch.XmlLimits;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/**
 * Offline JUnit contracts. See XML-SECURITY.md for adapter obligations and test boundaries.
 */
public class XmlSecurityTestSuite {
    static final int SCALE = scale(System.getProperty("xml.security.scale", "1"));
    static final int INPUT = 2048 * SCALE;
    static final int TEXT = 128 * SCALE;
    static final int COUNT = 24 * SCALE;
    static final int WIDTH = 6 * SCALE;
    static final int NAME = 32 * SCALE;
    static final int DEPTH = 8 * SCALE;
    static final XmlLimits LIMITS = XmlLimits.builder().maxInputBytes(INPUT).maxTextBytes(TEXT)
            .maxDepth(DEPTH).maxElements(COUNT).maxNameBytes(NAME).maxAttributesPerElement(WIDTH).build();

    private static int scale(String value) {
        int scale = Integer.parseInt(value);
        if (scale < 1 || scale > 4) {
            throw new IllegalArgumentException("xml.security.scale must be 1..4");
        }
        return scale;
    }

    public enum Outcome {ACCEPT, INVALID_XML, FORBIDDEN_FEATURE, LIMIT_EXCEEDED}

    /**
     * Return only policy outcomes. Configuration failures, I/O and unexpected failures must escape.
     */
    @FunctionalInterface
    public interface Validator {
        Outcome validate(byte[] bytes, XmlLimits limits) throws Exception;
    }

    private static Validator fletch(boolean stream) {
        return (bytes, limits) -> {
            try {
                if (stream) {
                    Xml.validate(new ByteArrayInputStream(bytes), limits);
                } else {
                    Xml.validate(bytes, limits);
                }
                return Outcome.ACCEPT;
            } catch (XmlException failure) {
                return switch (failure.reason()) {
                    case INVALID_XML -> Outcome.INVALID_XML;
                    case FORBIDDEN_FEATURE -> Outcome.FORBIDDEN_FEATURE;
                    case LIMIT_EXCEEDED -> Outcome.LIMIT_EXCEEDED;
                    default -> throw failure;
                };
            }
        };
    }

    @TestFactory
    Stream<DynamicTest> wholeDocumentPolicy() {
        return Stream.concat(validationCases("array", fletch(false)), validationCases("stream", fletch(true)));
    }

    @Test
    void fixtureGeneratorHasHardCeilings() {
        assertThrows(IllegalArgumentException.class, () -> scale("0"));
        assertThrows(IllegalArgumentException.class, () -> scale("5"));
    }

    /**
     * Reuse from another JUnit test factory with a trusted, offline validator adapter.
     */
    public static Stream<DynamicTest> validationCases(String label, Validator target) {
        List<DynamicTest> cases = new ArrayList<>();
        class Corpus {
            void check(String name, String xml, Outcome expected) {
                cases.add(dynamicTest(
                        label + " / " + name, () ->
                                assertEquals(
                                        expected,
                                        target.validate(xml.getBytes(UTF_8), LIMITS),
                                        label + " / " + name
                                )
                ));
            }

            void boundary(String name, int limit, IntFunction<String> generate) {
                check(name + " at limit", generate.apply(limit), Outcome.ACCEPT);
                check(name + " over limit", generate.apply(limit + 1), Outcome.LIMIT_EXCEEDED);
            }
        }
        Corpus corpus = new Corpus();
        forbiddenDocuments().forEach(f -> corpus.check(f.name(), f.xml(), Outcome.FORBIDDEN_FEATURE));
        corpus.check(
                "inert metadata and literal delimiters",
                "<?xml-stylesheet href='urn:fixture:style'?><r><![CDATA[<!DOCTYPE r>]]></r>", Outcome.ACCEPT
        );
        corpus.check("bad trailing content after selected value", "<r><v>ok</v></r><r/>", Outcome.INVALID_XML);
        corpus.check(
                "duplicate expanded attribute",
                "<r xmlns:a='u' xmlns:b='u' a:i='1' b:i='2'/>",
                Outcome.INVALID_XML
        );
        corpus.check("unbound prefix", "<a:r/>", Outcome.INVALID_XML);
        corpus.check("XML 1.1 outside profile", "<?xml version='1.1'?><r/>", Outcome.FORBIDDEN_FEATURE);
        corpus.check(
                "XInclude", "<r xmlns:x='http://www.w3.org/2001/XInclude'>"
                        + "<x:include href='urn:fixture:part'/></r>", Outcome.FORBIDDEN_FEATURE
        );
        corpus.boundary("depth / stack", DEPTH, n -> "<r>".repeat(n) + "</r>".repeat(n));
        corpus.boundary("attributes", WIDTH, n -> "<r" + sequence(n, i -> " a" + i + "='v'") + "/>");
        corpus.boundary(
                "namespace declarations", WIDTH,
                n -> "<r" + sequence(n, i -> " xmlns:n" + i + "='urn:" + i + "'") + "/>"
        );
        corpus.boundary("element count", COUNT, n -> "<r>" + "<i/>".repeat(n - 1) + "</r>");
        corpus.boundary("distinct symbols", COUNT, n -> "<r>" + sequence(n - 1, i -> "<n" + i + "/>") + "</r>");
        corpus.boundary("element name", NAME, n -> "<" + "n".repeat(n) + "/>");
        corpus.boundary("attribute name", NAME, n -> "<r " + "a".repeat(n) + "='x'/>");
        corpus.boundary("namespace URI", TEXT, n -> "<r xmlns='urn:" + "x".repeat(n - 4) + "'/>");
        corpus.boundary("text", TEXT, n -> "<r>" + "a".repeat(n) + "</r>");
        corpus.boundary("CDATA", TEXT, n -> "<r><![CDATA[" + "x".repeat(n) + "]]></r>");
        corpus.boundary("whitespace", TEXT, n -> "<r>" + " ".repeat(n) + "</r>");
        corpus.boundary("aggregate mixed text", TEXT, n -> "<r>a<i><![CDATA[" + "b".repeat(n - 1) + "]]></i></r>");
        corpus.boundary("comment / input", INPUT, n -> "<r/><!--" + "a".repeat(n - 11) + "-->");
        corpus.boundary("processing instruction / input", INPUT, n -> "<r/><?p " + "a".repeat(n - 10) + "?>");
        return cases.stream();
    }

    private static String sequence(int count, IntFunction<String> item) {
        return IntStream.range(0, count).mapToObj(item).collect(Collectors.joining());
    }

    record Fixture(String name, String xml) {
        @Override
        public String toString() {
            return name;
        }
    }

    // All identifiers are opaque. Even the local/remote scenarios have no file or network target.
    static Stream<Fixture> forbiddenDocuments() {
        return Stream.of(
                new Fixture("external DTD / blind callback", "<!DOCTYPE r SYSTEM 'urn:fixture:dtd'><r/>"),
                dtd("general entity / local disclosure", "<!ENTITY e SYSTEM 'urn:fixture:local'>", "&e;"),
                dtd("SSRF", "<!ENTITY e SYSTEM 'urn:fixture:remote'>", "&e;"),
                dtd("parameter entity / out-of-band", "<!ENTITY % p SYSTEM 'urn:fixture:callback'>%p;", ""),
                dtd("indirect resolution", "<!ENTITY e SYSTEM 'urn:fixture:part'><!ENTITY i '&e;'>", "&i;"),
                dtd("unexpected scheme", "<!ENTITY e SYSTEM 'fixture-only:opaque'>", "&e;"),
                dtd("miniature Billion Laughs", "<!ENTITY a 'x'><!ENTITY b '&a;&a;'><!ENTITY c '&b;&b;'>", "&c;&c;"),
                dtd("quadratic replacement", "<!ENTITY a '" + "a".repeat(16) + "'>", "&a;".repeat(16)),
                dtd("cyclic declaration", "<!ENTITY a '&a;'>", "&a;"),
                dtd("declaration count", sequence(COUNT + 1, i -> "<!ENTITY e" + i + " 'x'>"), ""),
                dtd("replacement count", "<!ENTITY a '<i/>'>", "&a;".repeat(COUNT + 1)),
                dtd(
                        "linear entity nesting", "<!ENTITY a0 'x'>" + sequence(
                                DEPTH,
                                i -> "<!ENTITY a" + (i + 1) + " '&a" + i + ";'>"
                        ), "&a" + DEPTH + ";"
                )
        );
    }

    private static Fixture dtd(String name, String declarations, String body) {
        return new Fixture(name, "<!DOCTYPE r [" + declarations + "]><r>" + body + "</r>");
    }

    public record Selection(NodeList nodes, boolean exists) {
    }

    @FunctionalInterface
    public interface DirectoryLookup {
        Selection lookup(Document directory, String id) throws Exception;
    }

    /**
     * Only the unqualified entry owned by "self" may be observed, including via a boolean lookup.
     */
    public static Stream<DynamicTest> lookupCases(DirectoryLookup target) {
        return Stream
                .of("visible", "private", "foreign", "visible'", "visible\" or true()", "count(*)", "*", "v\u0456sible")
                .map(id -> dynamicTest(
                        "directory / " + id, () -> {
                            Document doc = ParserChecks.dom(ApplicationChecks.DIRECTORY);
                            var authorized = doc.getElementsByTagName("entry").item(0);
                            var result = target.lookup(doc, id);
                            boolean visible = "visible".equals(id);
                            assertEquals(visible, result.exists(), id);
                            assertEquals(visible ? 1 : 0, result.nodes().getLength(), id);
                            assertSame(visible ? authorized : null, result.nodes().item(0), id);
                        }
                ));
    }

    @TestFactory
    Stream<DynamicTest> xpathSelection() {
        return lookupCases(ApplicationChecks::lookup);
    }

    @Nested
    class Parsers extends ParserChecks {
    }

    @FunctionalInterface
    public interface MessageWriter {
        String write(String value) throws Exception;
    }

    /**
     * The value must round-trip as both the label and the sole text of a message.
     */
    public static Stream<DynamicTest> constructionCases(MessageWriter writer) {
        return ApplicationChecks.values().map(f -> dynamicTest(
                f.name(),
                () -> ApplicationChecks.assertMessage(writer.write(f.xml()), f.xml())
        ));
    }

    @TestFactory
    Stream<DynamicTest> messageConstruction() {
        return constructionCases(ApplicationChecks::message);
    }

    @Nested
    class Application extends ApplicationChecks {
    }

    @Nested
    class SchemaAndStylesheets extends PipelineChecks {
    }

    @Nested
    class Signatures extends SignatureChecks {
        @Override
        protected String readAmount(Document document, X509Certificate pin) throws Exception {
            return process(document, pin);
        }

        @Override
        void verifyReason(String reason, SecurityException failure) {
            assertEquals(reason, failure.getMessage());
        }
    }

    @Nested
    class Integrations extends IntegrationChecks {
    }
}
