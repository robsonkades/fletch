# XML security regression guide

[XmlSecurityTestSuite](src/test/java/io/github/robsonkades/fletch/security/XmlSecurityTestSuite.java)
runs with the normal Maven test phase. It exercises Fletch validation and extraction directly.
JUnit also runs example application policies and JDK XML processors in the same test package.
A passing example describes only the code and providers it ran against.

## Run locally

With Maven dependencies already cached, run from the repository root.

```sh
mvn -o -Dtest=XmlSecurityTestSuite test
mvn -o -Dtest=XmlSecurityTestSuite -Dxml.security.scale=4 test
mvn -o test
```

The initial Maven dependency download is separate from the simulations. The suite uses
JUnit Jupiter, Woodstox and test-scoped Bouncy Castle PKIX for ephemeral X.509 certificates.
No provider is installed globally. The project retains its Java 17 compilation target.

The integer scale accepts 1 through 4. Invalid values abort setup before generation.
Each boundary test pairs an accepted document with one exceeding the limit by one unit.

| Budget                                                   | Default | Largest setting |
|----------------------------------------------------------|--------:|----------------:|
| Input bytes or combined uncompressed ZIP bytes           |   2,048 |           8,192 |
| Depth, including the root                                |       8 |              32 |
| Elements or XPath context elements                       |      24 |              96 |
| Attributes per element, including namespace declarations |       6 |              24 |
| UTF-8 bytes per name                                     |      32 |             128 |
| Raw text bytes or bytes per attribute value              |     128 |             512 |
| XSLT output characters                                   |     128 |             512 |

These budgets apply to their respective example pipelines. Comments and processing
instructions use the input limit. Fletch counts text and CDATA across the document.
ZIP tests admit three named parts at most and read at most the remaining budget plus
one byte. No entry is extracted. The signature and language fixtures have fixed shapes.
The miniature branching example represents eight characters and the quadratic example
represents 256. Both must stop at the DTD gate. CPU, memory, stack and symbol growth
are tested through limits on work and structure. The tests do not measure CPU or heap
usage or establish an operating-system resource ceiling.

## What fails a test

| Area                       | Evidence                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
|----------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Fletch                     | Both byte-array and stream validation must report the expected outcome. Configuration and I/O errors propagate. Whole-document checks include trailing content, unbound prefixes, XInclude and duplicate expanded attributes.                                                                                                                                                                                                                                                                              |
| Entity resolution          | External subsets, general and parameter entities, indirect references, blind callbacks, disclosure, SSRF and unknown protocols use opaque identifiers. Local and remote labels model intent only. The DOM, SAX and StAX guards fail on a resolver callback. StAX also rejects a reported DTD event. Fletch has no external resolver hook, so its public rejection category is checked separately.                                                                                                          |
| Amplification              | DTD rejection covers branching, repetition, cycles, declarations, replacements and linear chains. Independent limits cover depth, width, unique names, text, CDATA, whitespace, namespace URIs, comments, instructions, transformation output and ZIP expansion.                                                                                                                                                                                                                                           |
| Encoding and differentials | DOM, SAX, JDK StAX and Woodstox compare ordered expanded names and decoded text to a fixed expectation. Checks include BOMs, UTF-8, UTF-16, invalid sequences, NUL, character references, XML 1.0 and 1.1, normalization and visually similar identifiers.                                                                                                                                                                                                                                                 |
| Construction and XPath     | Serialized labels and text must round-trip exactly without extra markup, attributes or namespaces. A concatenation fault checks the assertion itself. The fixed XPath binds variables and checks both node identity and boolean visibility, including foreign owners and namespaces. The application refuses alternate expressions and oversized contexts before evaluation.                                                                                                                               |
| XSD and XSLT               | Only pinned schemas and stylesheets enter the example application. Schema caching uses exact schema text. Duplicate, reordered, foreign and unauthorized business fields fail validation. Separate compiler probes expect recorded and denied imports, includes and secondary document requests. A self-include may be deduplicated. Streaming adapters also reject DTDs. Unsafe patterns, excessive schema complexity, recursive templates, extensions and unescaped output are refused before execution. |
| Signed data                | A generated EC key signs one business element. Verification pins a separately supplied public key, uses secure validation, requires one local reference, checks identifier uniqueness, restricts algorithms and consumes the verified element. Controls cover an independently signed foreign certificate, changes to signed text, ambiguous references, wrapping, unsigned siblings, namespace changes and comment handling.                                                                              |
| Integrations               | Paired synthetic fragments exercise SOAP body cardinality, SAML assertion namespaces, WS-Security token references, XML-RPC method selection, inline XML Encryption data, SVG, XHTML, RSS and Atom content. Small OOXML-style ZIPs check relationships, part names, aggregate expansion and embedded XML.                                                                                                                                                                                                  |

The integration rules are deliberately narrow examples. They do not implement complete
protocols, authenticate SAML sessions, dispatch RPC, decrypt, render, or load office files.
The signature example uses certificate pinning and does not test PKIX path building,
revocation or production trust stores. The suite runs no external commands and uses no
network endpoints, file URLs, real keys, sensitive files or process-wide XML overrides.

### Three differences that matter to application code

* Namespace validation compares expanded names. Fletch extraction uses literal names.
  A prefix alias may pass validation and leave a required field absent. Reject missing
  fields before making an authorization decision.
* An XSD can supply a fixed value for an empty element. The validated result can contain
  that value while extracting from the original bytes returns null. Choose explicitly
  which representation supplies business data.
* A signature can remain valid when the signed node is moved, an unsigned sibling is
  added or an ignored comment splits the text. Require the expected location and
  scalar structure before consuming the authenticated node.

## Apply the checks to another implementation

Keep the test package on the test classpath. Supply trusted, offline adapters in a JUnit
test class. The following example assumes a local application method named
`validateLocally` with the `Validator` signature.

```java
@TestFactory
Stream<DynamicTest> applicationXmlPolicy() {
    return XmlSecurityTestSuite.validationCases("application", this::validateLocally);
}
```

* `validationCases` supplies a fresh byte array and immutable `XmlLimits`. Map only
  known policy outcomes to `ACCEPT`, `INVALID_XML`, `FORBIDDEN_FEATURE` or
  `LIMIT_EXCEEDED`. Keep unexpected exceptions visible.
* `constructionCases` takes a writer returning one unqualified `message` with the
  input as both its `label` attribute and sole text node.
* `lookupCases` supplies a directory DOM and an opaque ID. Return a `Selection` with
  the selected nodes and boolean answer. Only the unqualified entry owned by
  `self` may be observed.
* Extend [SignatureChecks](src/test/java/io/github/robsonkades/fletch/security/SignatureChecks.java)
  in a class ending in `Test`. Implement `readAmount(Document, X509Certificate)`
  for its small envelope profile, returning the authenticated text or throwing
  `SecurityException` for rejection.
* Adapt [PipelineChecks](src/test/java/io/github/robsonkades/fletch/security/PipelineChecks.java)
  and [IntegrationChecks](src/test/java/io/github/robsonkades/fletch/security/IntegrationChecks.java)
  to the actual schema, transformation and protocol boundaries before drawing
  conclusions about a deployed application.

Tests execute in the same JVM as their adapters. Use local code that enforces bounded
input and output and denies resource access. An adapter that ignores those controls
cannot be sandboxed by JUnit or Maven offline mode.

## Research basis

Reviewed through **13 December 2026**. This is a selection of public guidance and
regression patterns. It does not establish an exhaustive CVE inventory or attribute
a product advisory to Fletch.

| Classification                                | Source and design consequence                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
|-----------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Specification semantics                       | [XML 1.0](https://www.w3.org/TR/xml/), [XML 1.1](https://www.w3.org/TR/xml11/), [XInclude](https://www.w3.org/TR/xinclude/) and [XML Schema](https://www.w3.org/TR/xmlschema-1/) explain version-specific characters, inclusion and schema-provided data. Each consuming layer needs its own policy.                                                                                                                                                                                                                                                                                                               |
| Insecure configuration                        | [OWASP XXE prevention](https://cheatsheetseries.owasp.org/cheatsheets/XML_External_Entity_Prevention_Cheat_Sheet.html), [Oracle JAXP security](https://docs.oracle.com/en/java/javase/25/security/java-api-xml-processing-jaxp-security-guide.html) and [CWE-611](https://cwe.mitre.org/data/definitions/611.html) motivate disabling DTDs, restricting each factory and guarding resolvers.                                                                                                                                                                                                                       |
| Resource consumption                          | [CWE-776](https://cwe.mitre.org/data/definitions/776.html), [CWE-400](https://cwe.mitre.org/data/definitions/400.html) and [CWE-409](https://cwe.mitre.org/data/definitions/409.html) distinguish recursive entity processing, general resource consumption and decompression amplification.                                                                                                                                                                                                                                                                                                                       |
| Application injection                         | [OWASP WSTG on XML](https://wstg.owasp.org/stable/4-Web_Application_Security_Testing/07-Input_Validation_Testing/07-Testing_for_XML_Injection/), [CERT IDS53-J](https://wiki.sei.cmu.edu/confluence/spaces/flyingpdf/pdfpageexport.action?pageId=88487536), [CWE-91](https://cwe.mitre.org/data/definitions/91.html) and [CWE-643](https://cwe.mitre.org/data/definitions/643.html) motivate structural round trips and parameterized XPath. A [maintainer advisory on XMLBuilder](https://github.com/NaturalIntelligence/fast-xml-parser/security/advisories/GHSA-gh4j-gqv2-49f6) illustrates delimiter handling. |
| Identity and trust                            | [W3C signature best practices](https://www.w3.org/TR/xmldsig-bestpractices/), [Oracle XML signatures](https://docs.oracle.com/en/java/javase/25/security/java-xml-digital-signature-api-overview-and-tutorial.html), [OWASP SAML guidance](https://cheatsheetseries.owasp.org/cheatsheets/SAML_Security_Cheat_Sheet.html) and [Unicode security](https://www.unicode.org/reports/tr39/) inform node selection, key trust and identifier checks.                                                                                                                                                                    |
| Integration boundaries                        | [OWASP web services](https://cheatsheetseries.owasp.org/cheatsheets/Web_Service_Security_Cheat_Sheet.html), [XML Encryption](https://www.w3.org/TR/xmlenc-core1/), [SVG processing modes](https://www.w3.org/TR/SVG2/conform.html), [Atom](https://www.rfc-editor.org/rfc/rfc4287.html) and [Apache POI security](https://poi.apache.org/security.html) inform separate checks on content, references and containers.                                                                                                                                                                                              |
| Historical implementation defects             | [NVD CVE-2022-40152](https://nvd.nist.gov/vuln/detail/CVE-2022-40152) and the [Woodstox advisory](https://github.com/advisories/GHSA-3f7h-mf4q-vrm4) describe a DTD-related denial of service. The project's test-only Woodstox 7.1.1 is outside the listed affected ranges. [Apache Santuario](https://santuario.apache.org/secadv.html) records earlier signature validation issues. These tests exercise defensive invariants without reproducing those defects.                                                                                                                                                |
| Recent implementation and integration defects | [Apache XmlSchema CVE-2026-102495](https://ws.apache.org/xmlschema/security.html) concerns recursive schema resolution. [Apache CXF CVE-2026-100227](https://github.com/advisories/GHSA-m89p-3qw6-fh4r) concerns signed data reaching the application. [Apache Camel CVE-2026-112253](https://camel.apache.org/security/CVE-2026-112253.html) illustrates a separate transformation path missing restrictions. None of these products is required to run the fixtures.                                                                                                                                             |

Review the deployed JDK against [OpenJDK vulnerability advisories](https://openjdk.org/groups/vulnerability/advisories/)
and [Oracle security updates](https://www.oracle.com/security-alerts/) independently of test results.
Repeat the comparisons after provider changes,
including [Woodstox updates](https://github.com/FasterXML/woodstox/blob/main/release-notes/VERSION).
