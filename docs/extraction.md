[Fletch](../README.md) / Reading values

# Read values with a cursor

Use this guide with [Fletch 1.5.0](../README.md#install). The
[order example](../README.md#quick-start) shows how to enter the root.
A cursor works on one scope at a time. To reach `order/customer/name`,
enter `order`, enter `customer`, then read `name`.

## Cursor navigation

| Call | What it reads | When absent |
| --- | --- | --- |
| `name()` | Current raw element name | `null` on the outer cursor |
| `child(name, extractor)` | Next matching direct child | `null` |
| `children(name, extractor)` | All remaining matches in document order, one entry per occurrence | Empty mutable list |
| `value(name, type)` | Next matching child's text | `null`, also for blank text |
| `attribute(name, type)` | Current element's attribute, repeatable | `null`, also for an empty value |
| `firstOf(type, names...)` | Earliest remaining match in document order | `null` |
| `exists(name)` | Whether a matching child remains, including empty elements | `false` |
| `elementXml()` | Current element or remaining document root, including tags | `null` on an exhausted outer cursor |
| `skip()` | Discards unread children and saved siblings in this scope | No return value |

Use literal names. `<order xmlns="urn:shop">` matches `order`, while
`<s:order>` matches `s:order`. Each step addresses direct children. Namespace
declarations are readable as raw attributes. See [namespace checks](validation.md#validate-an-order)
if the namespace URI matters.

**Child reads consume occurrences.** For `<r><a/><b>B</b><a>A</a></r>`,
the following calls on the same `r` cursor produce these results in sequence.

| Call | Result | Why |
| --- | --- | --- |
| `exists("a")` | `true` | The empty element is present and still available. |
| `firstOf(String.class, "b", "a")` | `null` | The first `a` comes before `b` and has no text. |
| `value("missing", String.class)` | `null` | The search reaches the end and remembers the two remaining siblings. |
| `value("a", String.class)` | `"A"` | The second `a` is still available. |
| `value("b", String.class)` | `"B"` | The earlier `b` can still be replayed. |
| `exists("a")` | `false` | Both occurrences were consumed. |

A mapping's [`firstOf`](mappings.md#paths-and-binding-rules) waits for the
first **non-blank** value. A cursor stops at the first **element**.

`exists` can scan ahead and retain siblings. It stops at the matching start
tag, so a later read can still discover a malformed subtree. Keep cursor calls
inside their extractor and finish a child callback before resuming the parent.
`skip()` leaves the current name and attributes available.

## Value types

Use these targets with `value`, `attribute`, `firstOf` and
[`XmlValue.as`](mappings.md#mapping-values-and-defaults).

| Java target | Accepted form |
| --- | --- |
| `String` | Decoded XML text |
| `Byte`, `Short`, `Integer`, `Long` | Signed decimal integer within the target range |
| `BigInteger`, `BigDecimal` | JDK integer or decimal syntax. Decimals preserve scale and accept exponent notation. |
| `Float`, `Double` | JDK floating-point syntax, including NaN, infinities and overflow behavior |
| `Boolean` | Case-insensitive `true` or `false`, or `1` or `0` |
| `Character` | One non-surrogate UTF-16 code unit |
| `UUID` | `UUID.fromString` |
| `Instant` | `2026-09-18T12:30:00Z` |
| `LocalDate`, `LocalTime`, `LocalDateTime` | `2026-09-18`, `12:30:00`, `2026-09-18T12:30:00` |
| `OffsetTime`, `OffsetDateTime` | `12:30:00-03:00`, `2026-09-18T12:30:00-03:00` |
| `ZonedDateTime` | `2026-09-18T12:30:00-03:00[America/Sao_Paulo]` |
| `Duration`, `Period` | ISO forms such as `PT15M` and `P2D` |
| Any enum | Exact, case-sensitive constant name |

Temporal conversions follow the corresponding JDK parser. Supply a custom
converter for localized dates. Primitive class tokens alias their wrappers.
Even `value("qty", int.class)` can return `null`. Keep a nullable `Integer`
or provide a fallback before unboxing.

## Text and whitespace

Element text combines ordinary text, CDATA and descendant text. Fletch
discards whitespace-only ordinary text runs between markup and trims the
assembled result. Literal tabs and line breaks in attributes normalize to
spaces. Attributes keep surrounding spaces. Whitespace introduced by
character references is preserved in attributes.

| XML | Cursor value as `String` | Mapping callback |
| --- | --- | --- |
| `<label>A<b>B</b><![CDATA[C]]></label>` | `"ABC"` | Runs once |
| `<label> A &amp; B </label>` | `"A & B"` | Runs once |
| `<label/>`, `<label> </label>` or no element | `null` | Skipped |
| `label=""` or no attribute | `null` | Skipped |
| `label="  "` | Two spaces | Runs once |

Selected text and attributes decode the five predefined XML entities
(`amp`, `lt`, `gt`, `apos`, `quot`) and numeric character references.
Use [literal XML](#capture-literal-xml) when spelling or markup matters.

## Custom conversions

Use `valueWith(name, converter)` for child text, `attributeWith(name, converter)`
for attributes and `firstOfWith(converter, names...)` for alternatives. The first
two methods also accept a lazy fallback supplier as the last argument.

Save this as `ConversionExample.java`. It reads a localized due date, checks
for an empty element and supplies a delivery date only when needed.

```java
import io.github.robsonkades.fletch.Xml;
import java.net.URI;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.function.Function;

public class ConversionExample {
    static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter
            .ofPattern("dd/MM/uuuu", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    static final Function<String, LocalDate> READ_DATE =
            text -> LocalDate.parse(text, DATE_FORMAT);

    record Result(boolean emptyPresent, LocalDate due, LocalDate created,
                  LocalDate delivery, URI link, String channel) {}

    public static void main(String[] args) {
        String xml = """
                <order>
                  <due>18/09/2026</due><created>2026-09-01</created>
                  <link>https://example.com/order/42</link><empty/>
                </order>
                """;
        Result result = Xml.extract(xml, doc -> doc.child("order", order -> {
            boolean emptyPresent = order.exists("empty");
            LocalDate due = order.valueWith("due", READ_DATE);
            LocalDate created = order.value("created", LocalDate.class);
            LocalDate delivery = order.valueWith("delivery", READ_DATE,
                    () -> due.plusDays(2));
            URI link = order.firstOfWith(URI::create, "link", "backupLink");
            String channel = order.attributeWith("channel",
                    text -> text.toUpperCase(Locale.ROOT), () -> "WEB");
            return new Result(emptyPresent, due, created, delivery, link, channel);
        }));
        System.out.println(result.emptyPresent() + " " + result.delivery()
                + " " + result.channel());
    }
}
```

```text
true 2026-09-20 WEB
```

A fallback runs only when there is no usable input. A converter that explicitly
returns `null` or throws an exception decides the result. Fletch never retries
with a fallback after a conversion failure. A selected child stays consumed.

Converters and suppliers must be non-null. They run synchronously. You may
retain the decoded string. Handle checked exceptions inside your function
and make shared functions safe for concurrent calls.

## Capture literal XML

Use `Xml.elementXml()` as an extractor to save markup for a later step.

```java
import io.github.robsonkades.fletch.Xml;
import java.util.List;

public class FragmentExample {
    public static void main(String[] args) {
        String xml = "<order><item id='1'/><item>A&amp;B</item></order>";
        List<String> items = Xml.extract(xml,
                doc -> doc.child("order", order -> order.children("item", Xml.elementXml())));
        items.forEach(System.out::println);
    }
}
```

```text
<item id='1'/>
<item>A&amp;B</item>
```

The independent string keeps the element's tags, comments, processing
instructions, CDATA delimiters, entity spellings and whitespace after input
decoding. Calling `elementXml()` after a partial read returns the entire current
element and consumes its remaining children. `Xml.extract(xml, Xml.elementXml())`
selects the root and excludes the declaration and surrounding comments.

A captured fragment omits namespace declarations inherited from ancestors.
It may need those declarations to parse independently. Each capture counts
against [`maxFragmentBytes`](validation.md#resource-limits).

**Next** · [Map repeated elements](mappings.md) · [Troubleshoot missing values](architecture.md#troubleshooting)
