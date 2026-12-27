/*
 * Copyright 2026 Robson Kades
 * Licensed under the Apache License, Version 2.0
 * https://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.robsonkades.fletch.security;

import java.math.BigInteger;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import javax.xml.crypto.dsig.CanonicalizationMethod;
import javax.xml.crypto.dsig.DigestMethod;
import javax.xml.crypto.dsig.SignatureMethod;
import javax.xml.crypto.dsig.XMLSignature;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMSignContext;
import javax.xml.crypto.dsig.dom.DOMValidateContext;
import javax.xml.crypto.dsig.spec.C14NMethodParameterSpec;
import javax.xml.crypto.dsig.spec.TransformParameterSpec;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import static io.github.robsonkades.fletch.security.ParserChecks.dom;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Extend in a JUnit test to apply the signed-envelope contract to another offline implementation.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class SignatureChecks {
    /**
     * Return the authenticated amount, or throw SecurityException on policy or signature failure.
     */
    protected abstract String readAmount(Document document, X509Certificate pin) throws Exception;

    private static final String NS = "urn:fixture:orders";
    private static final String DS = XMLSignature.XMLNS;
    private static final String C14N = CanonicalizationMethod.EXCLUSIVE;
    private static final String ID = "order-1";
    private static final String REF = "#" + ID;

    private record Identity(PrivateKey key, X509Certificate certificate) {
    }

    private Identity trusted;
    private Identity foreign;

    @BeforeAll
    protected final void ephemeralIdentities() throws Exception {
        trusted = generate(1);
        foreign = generate(2);
    }

    private static Identity generate(int serial) throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = generator.generateKeyPair();
        var name = new X500Name("CN=XML Fixture");
        var builder = new JcaX509v3CertificateBuilder(
                name, BigInteger.valueOf(serial),
                Date.from(Instant.parse("2020-01-01T00:00:00Z")), Date.from(Instant.parse("2099-01-01T00:00:00Z")),
                name, pair.getPublic()
        );
        var holder = builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(pair.getPrivate()));
        var certificate = new JcaX509CertificateConverter().getCertificate(holder);
        certificate.verify(pair.getPublic());
        return new Identity(pair.getPrivate(), certificate);
    }

    private static Document signed(Identity identity) throws Exception {
        var doc = dom("<envelope xmlns='" + NS + "'><amount Id='" + ID + "'>17</amount></envelope>");
        var factory = XMLSignatureFactory.getInstance("DOM");
        var context = new DOMSignContext(identity.key(), doc.getDocumentElement());
        context.setDefaultNamespacePrefix("ds");
        context.setIdAttributeNS(amount(doc), null, "Id");
        var transform = factory.newTransform(C14N, (TransformParameterSpec) null);
        var reference = factory.newReference(
                REF, factory.newDigestMethod(DigestMethod.SHA256, null),
                List.of(transform), null, null
        );
        var info = factory.newSignedInfo(
                factory.newCanonicalizationMethod(C14N, (C14NMethodParameterSpec) null),
                factory.newSignatureMethod(SignatureMethod.ECDSA_SHA256, null), List.of(reference)
        );
        var keys = factory.getKeyInfoFactory();
        var keyInfo = keys.newKeyInfo(List.of(keys.newX509Data(List.of(identity.certificate()))));
        factory.newXMLSignature(info, keyInfo).sign(context);
        return doc;
    }

    private static Element amount(Document doc) {
        return (Element) doc.getElementsByTagNameNS(NS, "amount").item(0);
    }

    private static Element ds(Document doc, String local) {
        var nodes = doc.getElementsByTagNameNS(DS, local);
        require(nodes.getLength() == 1, "signature structure");
        return (Element) nodes.item(0);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new SecurityException(reason);
        }
    }

    private static boolean authentic(Element signature, Element target, X509Certificate pin) throws Exception {
        var factory = XMLSignatureFactory.getInstance("DOM");
        var context = new DOMValidateContext(pin.getPublicKey(), signature);
        context.setProperty("org.jcp.xml.dsig.secureValidation", Boolean.TRUE);
        context.setIdAttributeNS(target, null, "Id");
        context.setURIDereferencer((reference, ctx) -> {
            if (!REF.equals(reference.getURI()) || context.getElementById(ID) != target) {
                throw new AssertionError("Reference escaped the selected node");
            }
            return factory.getURIDereferencer().dereference(reference, ctx);
        });
        var signatureObject = factory.unmarshalXMLSignature(context);
        return signatureObject.validate(context);
    }

    // A deliberately small signed-message profile. Return only the authenticated scalar.
    static String process(Document doc, X509Certificate pin) throws Exception {
        var root = doc.getDocumentElement();
        var signature = ds(doc, "Signature");
        var target = amount(doc);
        require(target != null, "business structure");
        var all = doc.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            var element = (Element) all.item(i);
            var attributes = element.getAttributes();
            for (int j = 0; j < attributes.getLength(); j++) {
                var attribute = attributes.item(j);
                if ("id".equalsIgnoreCase(attribute.getLocalName())) {
                    require(element == target && "Id".equals(attribute.getNodeName()), "ambiguous ID");
                }
            }
        }
        require(
                NS.equals(root.getNamespaceURI()) && "envelope".equals(root.getLocalName())
                        && root.getFirstChild() == target && root.getLastChild() == signature
                        && root.getChildNodes().getLength() == 2 && doc
                        .getElementsByTagNameNS(NS, "amount")
                        .getLength() == 1,
                "business structure"
        );
        require(
                target.getChildNodes().getLength() == 1 && target.getFirstChild().getNodeType() == Node.TEXT_NODE,
                "non-scalar content"
        );
        require(
                ID.equals(target.getAttribute("Id")) && REF.equals(ds(doc, "Reference").getAttribute("URI")),
                "reference"
        );
        require(
                SignatureMethod.ECDSA_SHA256.equals(ds(doc, "SignatureMethod").getAttribute("Algorithm"))
                        && DigestMethod.SHA256.equals(ds(doc, "DigestMethod").getAttribute("Algorithm"))
                        && C14N.equals(ds(doc, "CanonicalizationMethod").getAttribute("Algorithm"))
                        && C14N.equals(ds(doc, "Transform").getAttribute("Algorithm")), "algorithm"
        );
        require(authentic(signature, target, pin), "signature");
        return target.getTextContent();
    }

    private void rejected(Document doc, String reason) {
        var error = assertThrows(SecurityException.class, () -> readAmount(doc, trusted.certificate()), reason);
        verifyReason(reason, error);
    }

    void verifyReason(String reason, SecurityException failure) {
        // Only the reference implementation specifies diagnostic categories.
    }

    @Test
    void consumesOnlyAuthenticatedAmount() throws Exception {
        var doc = signed(trusted);
        assertEquals("17", readAmount(doc, trusted.certificate()));
        amount(doc).setTextContent("18");
        rejected(doc, "signature");
    }

    @Test
    void sameSubjectAndValidSelfSignatureDoNotEstablishTrust() throws Exception {
        var doc = signed(foreign);
        assertTrue(authentic(ds(doc, "Signature"), amount(doc), foreign.certificate()));
        rejected(doc, "signature");
    }

    @Test
    void intactSignatureCannotAuthorizeUnsignedSibling() throws Exception {
        var doc = signed(trusted);
        var original = amount(doc);
        var unsigned = doc.createElementNS(NS, "amount");
        unsigned.setTextContent("99");
        doc.getDocumentElement().appendChild(unsigned);
        assertTrue(authentic(ds(doc, "Signature"), original, trusted.certificate()));
        rejected(doc, "business structure");
    }

    @Test
    void movedTargetWithValidSignatureIsOutsideBusinessPath() throws Exception {
        var doc = signed(trusted);
        var original = amount(doc);
        var wrapper = doc.createElementNS(NS, "metadata");
        doc.getDocumentElement().replaceChild(wrapper, original);
        wrapper.appendChild(original);
        assertTrue(authentic(ds(doc, "Signature"), original, trusted.certificate()));
        rejected(doc, "business structure");
    }

    @Test
    void duplicateReferenceFailsBeforeAnyDereference() throws Exception {
        var doc = signed(trusted);
        var ref = ds(doc, "Reference");
        ref.getParentNode().appendChild(ref.cloneNode(true));
        rejected(doc, "signature structure");
    }

    @Test
    void duplicateIdentifiersFailBeforeDereference() throws Exception {
        var doc = signed(trusted);
        doc.getDocumentElement().setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:id", ID);
        rejected(doc, "ambiguous ID");
    }

    @Test
    void changedNamespaceCannotSelectAnAmount() throws Exception {
        var doc = signed(trusted);
        doc.renameNode(amount(doc), "urn:foreign", "amount");
        rejected(doc, "business structure");
    }

    @Test
    void unsignedCommentCannotSplitTheValueSeenByBusinessCode() throws Exception {
        var doc = signed(trusted);
        var target = amount(doc);
        target.setTextContent("1");
        target.appendChild(doc.createComment("ignored by canonicalization"));
        target.appendChild(doc.createTextNode("7"));
        assertTrue(authentic(ds(doc, "Signature"), target, trusted.certificate()));
        rejected(doc, "non-scalar content");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "#other", "urn:fixture:outside"})
    void ambiguousOrNonlocalReferenceIsNeverDereferenced(String ref) throws Exception {
        var doc = signed(trusted);
        ds(doc, "Reference").setAttribute("URI", ref);
        rejected(doc, "reference");
    }

    @ParameterizedTest
    @ValueSource(strings = {"SignatureMethod", "DigestMethod", "CanonicalizationMethod", "Transform"})
    void disallowedAlgorithmFailsBeforeCryptographicValidation(String name) throws Exception {
        var doc = signed(trusted);
        String algorithm = switch (name) {
            case "SignatureMethod" -> SignatureMethod.ECDSA_SHA1;
            case "DigestMethod" -> DigestMethod.SHA1;
            default -> CanonicalizationMethod.INCLUSIVE_WITH_COMMENTS;
        };
        ds(doc, name).setAttribute("Algorithm", algorithm);
        rejected(doc, "algorithm");
    }
}
