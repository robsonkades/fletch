[Fletch](../README.md) / Input and validation

# Validate documents and bound resource use

In Fletch 1.5.0, `Xml.extract` reads selected data. `Xml.validate` checks a
complete XML 1.0 document, including namespaces and content after the root.
Choose the operation according to what a successful call needs to establish.

| Goal | Operation |
| --- | --- |
| Read selected fields | `Xml.extract(input, limits, extractor)` or `Xml.extract(input, limits, mapping)` |
| Compare end-tag names even in skipped subtrees | Add `.strictSkip()` to a mapping |
| Check well-formedness through EOF | `Xml.validate(bytes)` or `Xml.validate(stream)` |
| Enforce explicit budgets | `Xml.validate(input, limits)` |
| Also check root and selected element namespaces | `Xml.validate(input, limits, policy)` |

Validation accepts `byte[]` and `InputStream`. Use original bytes when possible
so an upstream decoder cannot hide malformed input. Extraction also accepts `String`.
Include the JDK `java.xml` module if your runtime image uses validation.

## Validate an order

Save as `ValidationExample.java`. This reads the same bytes twice. The first
pass checks namespaces and structural limits. The second extracts a typed
amount. The application rejects missing amounts before acting on the result.

```java
import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlLimits;
import io.github.robsonkades.fletch.XmlNamespacePolicy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import javax.xml.namespace.QName;

public class ValidationExample {
    public static void main(String[] args) {
        byte[] bytes = "<order xmlns='urn:shop'><total>12.30</total></order>"
                .getBytes(StandardCharsets.UTF_8);
        XmlLimits limits = XmlLimits.untrustedInput();
        XmlNamespacePolicy policy = XmlNamespacePolicy.of(
                new QName("urn:shop", "order"),
                new QName("urn:shop", "total"));

        Xml.validate(bytes, limits, policy);
        BigDecimal total = Xml.extract(bytes, limits,
                doc -> doc.child("order", order -> order.value("total", BigDecimal.class)));
        if (total == null) {
            throw new IllegalArgumentException("Missing order total");
        }
        System.out.println(total);
    }
}
```

```text
12.30
```

Try adding `xmlns="urn:other"` to the `total` element. The policy now rejects
it with `XmlException.Reason.NAMESPACE_MISMATCH`.

The root must have the specified local name and namespace URI. Each listed
local name, including the root's, is tied to one URI wherever it occurs.
Other element names and all attributes fall outside the extra policy. Listed
descendants may be absent or repeated. Conflicting URIs for one local name
or a qualified or empty local part cause `IllegalArgumentException`.

> [!WARNING]
> Validation compares expanded names. Extraction matches literal names.
> A document using `<s:order xmlns:s="urn:shop">` can pass this policy while
> `doc.child("order", ...)` misses the root. Check expected paths, cardinality
> and business fields before using a result.

The validator combines Fletch's byte checks with a namespace-aware SAX reader.
It checks namespace declarations and duplicate expanded attribute names,
rejects DOCTYPE and XInclude directives, and disables external entity and
schema access. Stylesheet instructions are inert. The JDK parser can apply
additional [JAXP processing limits](https://docs.oracle.com/en/java/javase/17/security/java-api-xml-processing-jaxp-security-guide.html).

XSD validation, cryptographic signature verification and application decisions
require their own checks. See [XML security regressions](../XML-SECURITY.md)
for examples of differences between the original and processed data.

## Inputs and encodings

| Source | Document cursor | Mapping, session or validation in 1.5.0 |
| --- | --- | --- |
| UTF-8 or US-ASCII `byte[]` | Scan caller bytes in place | Scan caller bytes in place |
| ISO-8859-1 or UTF-16 `byte[]` | Transcode to UTF-8 | Transcode to UTF-8 |
| `String` | Encode as UTF-8 | Encode as UTF-8 for extraction only |
| UTF-8 or US-ASCII stream | Buffer to EOF before the extractor runs | Scan a sliding window |
| ISO-8859-1 or UTF-16 stream | Buffer to EOF | Read the full stream and transcode before scanning the document |

**Source only.** In this checkout, mappings, sessions and validation also
transcode ISO-8859-1 and UTF-16 streams incrementally. Bindings can run
before a later encoding or I/O failure. Document cursors still buffer their
input. [Per-record cursors](mappings.md#read-each-record-with-a-cursor)
borrow only the captured element for their callback.

- UTF-8 is the default. Declared US-ASCII disallows high bytes, including
  bytes read ahead. ISO-8859-1 requires an encoding declaration.
- UTF-16 is detected from a byte-order mark or an initial `3C 00` or `00 3C`
  byte pair. Unsupported encodings and conflicting declarations are rejected.
- A byte input's XML declaration is limited to 4,096 bytes including `<?xml`
  and `?>` and excluding any BOM. For UTF-16 the scanner counts the UTF-8 form.
- A Java string is already decoded. Its encoding declaration is ignored.
  Unpaired surrogates raise `XmlException` before the extractor runs.

## Stream ownership

**The caller closes the stream.** Use try-with-resources. Supply one bounded
document per stream. The scanner may read beyond the last selected value,
so the stream position is unsuitable as a message boundary.

- A successful validation reads through EOF. For subsequent extraction, keep
  the same unchanged bytes or reopen a stable source. A failed validation
  can leave unread input.
- A [mapping with early exit](mappings.md#early-exit) can leave an unread
  UTF-8 or US-ASCII suffix. ISO-8859-1 and UTF-16 streams still undergo full
  input-size and encoding checks before a successful return, including when
  the source build finishes transcoding after the last match.
- Callbacks are synchronous. A later failure cannot undo external writes.
  Accumulate values in a draft and commit effects after all required checks
  and conversions succeed. Enforce transport deadlines in the application.

## Resource limits

`XmlLimits.builder()` starts with the extraction defaults. Each setting
has a builder method and a getter with the same name. `build()` produces
an immutable snapshot. Explicit limits replace the operation's default
profile. Limits are inclusive and reset for each input.

| Setting | `defaults()` for extraction | `untrustedInput()` for validation | Valid setting |
| --- | ---: | ---: | --- |
| `maxInputBytes` | `Long.MAX_VALUE` | 2 MiB | Positive `long` |
| `maxDepth` | `Integer.MAX_VALUE` | 64 | Positive `int` |
| `maxElements` | `Long.MAX_VALUE` | 20,000 | Positive `long` |
| `maxNameBytes` | `Integer.MAX_VALUE` | 256 | Positive `int` |
| `maxAttributesPerElement` | 1,024 | 64 | 0–1,024 |
| `maxTextBytes` | 16 MiB | 1 MiB | 0–16,777,216 |
| `maxFragmentBytes` | 16 MiB | 16 MiB, extraction only | Nonnegative `int` |

The [session example](mappings.md#reusable-sessions) builds an explicit profile.
When reducing one budget for untrusted documents, set the others deliberately.
A fresh builder starts with `defaults()` even when the result is passed to validation.

### What counts

- **Input.** Arrays and strings are checked in full. Count original bytes,
  including BOM and declaration, or UTF-8 bytes for a string. Stream budgets
  include read-ahead. At the exact limit a one-byte probe may distinguish EOF
  from an oversized input. Unread bytes after early exit are outside this budget.
- **Structure.** The root has depth one. Empty elements and scanned skipped
  subtrees count. A cursor replay does not count the same start tag twice.
  Name lengths include prefixes in UTF-8 and exclude processing-instruction
  targets and declaration pseudo-attributes. Namespace declarations count as attributes.
- **Text.** Extraction counts raw text, CDATA and descendant text together
  per selected value. Validation counts all such content within the root,
  including indentation. Each scanned attribute has its own text budget.
  Count UTF-8 bytes before normalization, entity expansion or trimming.
  For example, `&amp;` uses five bytes. Markup and comments are excluded.
- **Fragments.** Each selected element includes its tags and nested markup,
  measured after transcoding to UTF-8. Nested captures can share backing storage.
  Validation alone creates no fragments.

The scanner has separate ceilings for buffered arrays, stream token windows
and copied open names. A streaming start tag or anchored CDATA section must
fit a 16 MiB window. Open-name scratch space is also capped at 16 MiB.
Drafts, result lists, caches and application allocations add to memory use.
For arbitrary-precision numbers, constrain digit counts before conversion
or choose a small text budget. Bound concurrency and execution time separately.

## Selective checks

| Region reached during extraction | Checks |
| --- | --- |
| Traversed elements and selected mixed text | Complete closing names |
| Scanned start tags | Attribute quotes, separators, duplicate raw names and literal `<` inside values |
| Selected text and attribute values | UTF-8, XML characters and supported references |
| Selected CDATA | UTF-8 and XML characters, with reference spelling kept literal |
| Unselected subtrees | Tag balance by default. `strictSkip()` also compares closing names. |
| Captured markup | Closing names and character bytes. Literal capture preserves reference spelling. |
| Scanned comments and DTDs | Comment terminators and double hyphens are checked. Encountered DTDs are rejected. |

A mapping reaching a second root rejects it. A cursor may return before reaching
that point. Even strict skipping leaves ignored text and XML following an early
exit unchecked for well-formedness. Use validation for complete coverage.

## Failures

`XmlException.reason()` exposes a category. Use it for control flow instead of
matching diagnostic messages. Some extraction errors are unclassified.

| Reason | Meaning |
| --- | --- |
| `INVALID_XML` | Invalid XML, namespace syntax or encoding |
| `FORBIDDEN_FEATURE` | A prohibited feature encountered during validation |
| `NAMESPACE_MISMATCH` | The document violates the supplied element policy |
| `LIMIT_EXCEEDED` | A categorized Fletch resource limit failure |
| `IO` | Input read failure, with the underlying `IOException` as cause |
| `CONFIGURATION` | The validator could not enforce its parser settings |
| `OTHER` | Unclassified failures, including unsupported conversion targets and invalid booleans |

Invalid builder settings throw `IllegalArgumentException`. A null configuration
throws `NullPointerException`. Invalid numeric input can raise `NumberFormatException`,
temporal conversion can raise `DateTimeParseException`, and invalid UUIDs, characters
or enum values raise `IllegalArgumentException`. Session misuse raises
`IllegalStateException`. Exceptions from application callbacks propagate unchanged.

Scanner positions can refer to the transcoded UTF-8 bytes. SAX diagnostics may
include a line and column. In application logs prefer the operation and category.
Conversion and callback exceptions may contain document data.

**Next** · [Troubleshooting](architecture.md#troubleshooting) · [Run the regression suite](../XML-SECURITY.md#run-locally)
