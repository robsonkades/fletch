[Fletch](../README.md) / Mappings

# Map XML paths to Java values

Use a mapping when you know which paths you need before reading the document.
Build it once. Each call creates a new **draft**, fills it as matches arrive,
then runs a **finisher** to return the result.

The examples use [Fletch 1.5.0](../README.md#install), except for the
[per-record cursor example](#read-each-record-with-a-cursor), which needs this source branch.

## Map an order

Save as `MappingExample.java`. The order has one buyer, repeating items and
a separate list of adjustments per item. An item joins its order only after
its own adjustments have been collected.

```java
import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlMapping;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

public class MappingExample {
    record Item(String sku, Integer quantity, List<BigDecimal> adjustments) {}
    record Order(String id, String taxId, List<Item> items, BigDecimal total) {}

    static class OrderDraft {
        String id;
        String taxId;
        BigDecimal total;
        final List<Item> items = new ArrayList<>();
    }
    static class ItemDraft {
        String sku;
        Integer quantity;
        final List<BigDecimal> adjustments = new ArrayList<>();
    }
    static class AdjustmentDraft { BigDecimal amount; }

    static final XmlMapping<Order> ORDER = Xml.mapping(OrderDraft::new)
            .attr("/order@id", (d, v) -> d.id = v.asString())
            .firstOf((d, v) -> d.taxId = v.asString(),
                    "/order/buyer/companyId", "/order/buyer/personId")
            .text("/order/total", (d, v) -> d.total = v.asDecimal())
            .group("/order/item", ItemDraft::new, (order, item) ->
                    order.items.add(new Item(item.sku, item.quantity,
                            List.copyOf(item.adjustments))))
                .attr("@sku", (d, v) -> d.sku = v.asString())
                .text("quantity", (d, v) -> d.quantity = v.asInt())
                .group("adjustment", AdjustmentDraft::new,
                        (item, adjustment) -> item.adjustments.add(
                                java.util.Objects.requireNonNull(adjustment.amount, "Missing amount")))
                    .text("amount", (d, v) -> d.amount = v.asDecimal())
                .endGroup()
            .endGroup()
            .build(d -> new Order(d.id, d.taxId, List.copyOf(d.items), d.total));

    static final String XML = """
            <order id="A-42">
              <buyer><personId>123</personId></buyer>
              <item sku="BOOK"><quantity>2</quantity>
                <adjustment><amount>1.00</amount></adjustment>
              </item>
              <total>12.30</total>
            </order>
            """;

    public static void main(String[] args) {
        Order order = Xml.extract(XML, ORDER);
        System.out.println(order.total() + " " + order.items().size()
                + " " + order.items().get(0).adjustments());
    }
}
```

```text
12.30 1 [1.00]
```

Every `group` opens a new draft, including for an empty element. Its commit
callback receives the parent and child drafts. Here the adjustment commit
rejects a missing amount before adding it to the list. `List.copyOf` snapshots
the lists when constructing the result.

## Paths and binding rules

| Builder call | Effect |
| --- | --- |
| `.text("/order/total", binding)` | Bind each non-blank occurrence of the selected element's text. |
| `.attr("/order@id", binding)` | Bind a non-empty attribute. There is no slash before `@`. |
| `.firstOf(binding, path1, path2, ...)` | Bind the first non-blank text in document order. Supply at least two paths. |
| `.group(path, supplier, commit)` | Create a draft for each occurrence and commit it on close. Groups can nest. |
| `.text("product/sku", binding)` inside a group | Select a relative path starting at the group element. |
| `.attr("@sku", binding)` or `.attr("product@sku", binding)` inside a group | Read an attribute on the group or on its descendant. |
| `.endGroup()` | Resume the enclosing builder. |
| `.elementXml(path, binding)` | Capture each matching element, including empty ones, at an absolute or group-relative path. |
| `.elementXml(binding)` inside a group | Capture the group itself after descendant callbacks and before commit. |
| `.element(path, extractor, binding)` **source only** | Run a cursor on each complete matching element at an absolute path. |
| `.required(path)` | Allow early exit after the declared field binds. |
| `.strictSkip()` | Compare complete end-tag names in skipped subtrees. |
| `.build(finisher)` | Compile the definition and return a reusable mapping. |

Paths consist of literal raw names, including prefixes such as `soap:Body`.
Root paths start with `/` and group paths are relative. XPath predicates,
wildcards and descendant axes have no special interpretation.

- **Repetition.** Ordinary bindings run for every usable occurrence. Assigning
  to a scalar keeps the last value. Append to a collection to keep all values.
- **Choices.** Blank alternatives leave `firstOf` open. A choice resets for each
  group occurrence. Compare [cursor choices](extraction.md#cursor-navigation).
- **Scope.** Declare paths crossing a group on that group's builder. A text
  target consumes its element, so it cannot have mapped descendants. You can
  still bind its attributes.
- **Capacity.** A mapping accepts up to 64 fields across all scopes. A choice
  uses one field across all its paths. The group itself consumes no field.
  Invalid syntax, duplicate targets and inconsistent scope raise `XmlException`
  during declaration or compilation.

## Capture complete elements

For a list of fragments, call `.elementXml("/order/item", (d, xml) -> d.items.add(xml))`
on a draft with a `List<String> items`. Inside a group, use
`.elementXml((item, xml) -> item.xml = xml)` to keep the enclosing XML alongside
typed fields. [Literal capture](extraction.md#capture-literal-xml) preserves the
original spelling after decoding.

A capture can contain other bindings and captures. A given path can have only
one of `text`, `elementXml` or `element`. On streams, nested captures share
the retained bytes. Each capture must fit [its own limit](validation.md#resource-limits).
Keeping every returned string still requires memory for the entire result list.

## Read each record with a cursor

> [!NOTE]
> **Source only.** `XmlMapping.Builder.element` is absent from the published
> 1.5.0 JAR. [Build this checkout](../CONTRIBUTING.md#build-from-source) first.
> On 1.5.0, use a group for typed fields or `elementXml` for literal markup.

This example reuses an extractor on each item and keeps a running total.
Save as `RecordExample.java`.

```java
import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlExtractor;
import io.github.robsonkades.fletch.XmlMapping;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

public class RecordExample {
    static final XmlExtractor<Long> QUANTITY = item -> item.value("quantity", Long.class);

    static final XmlMapping<Long> TOTAL = Xml.mapping(() -> new long[1])
            .element("/order/item", QUANTITY, (sum, quantity) -> {
                if (quantity != null) {
                    sum[0] += quantity;
                }
            })
            .build(sum -> sum[0]);

    public static void main(String[] args) throws Exception {
        String xml = """
                <order>
                  <item><quantity>2</quantity></item>
                  <item/>
                  <item><quantity>5</quantity></item>
                </order>
                """;
        try (var input = new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))) {
            System.out.println(Xml.extract(input, TOTAL));
        }
    }
}
```

```text
7
```

The cursor is already on `item`. It can revisit children in any order inside
that record. The binding also receives `null` when the extractor returns it,
as it does for the empty item. A stream can deliver results before EOF.
The record must fit `maxFragmentBytes`. Keep the cursor inside the callback.

## Early exit

`required(path)` marks an existing binding outside groups. When every marked
field has bound, the engine can finish after the current scan step and any
open captures. Marking one alternative of `firstOf` marks the shared field.

For example, if `/order@id` is the only marked field, the mapping can return
before reaching `/order/total`. A missing ID still allows the finisher to run.
Check required business fields in the finisher. Avoid early exit when you need
all repetitions or later fields. [Stream consumption](validation.md#stream-ownership)
also depends on the encoding.

## Mapping values and defaults

Convert `XmlValue` inside the binding. The engine reuses the view, so retain
only the converted result.

| Accessor | Result |
| --- | --- |
| `asString()` | Decoded text |
| `asCanonical()` | A string from the engine's bounded cache when possible |
| `asInt()`, `asLong()`, `asDouble()`, `asBoolean()` | Primitive values |
| `asDecimal()`, `asInstant()` | `BigDecimal` or `Instant` |
| `asEnum(Status.class)` | Enum constant by exact name |
| `as(Type.class)` | Any [built-in target](extraction.md#value-types), including primitive aliases |
| `convert(function)` | An application conversion of the decoded string |

The canonical cache starts at 16 slots, grows to 1,024 and accepts up to
64 UTF-8 bytes per value. It can survive across documents on the same engine.
An oversized value or a full probe window can yield a fresh string. Compare
strings by value. Consider this accessor for repeating codes such as currencies.

Put an eager default in the draft or compute it lazily in the finisher.
To distinguish missing text from a converter returning `null`, store a flag.
Save as `MappingDefaultsExample.java`.

```java
import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlMapping;
import java.util.Locale;

public class MappingDefaultsExample {
    static class Draft { boolean present; String status; }

    static final XmlMapping<String> STATUS = Xml.mapping(Draft::new)
            .text("/order/status", (d, v) -> {
                d.present = true;
                d.status = v.convert(text -> "unknown".equals(text)
                        ? null : text.toUpperCase(Locale.ROOT));
            })
            .build(d -> d.present ? d.status : defaultStatus());

    static String defaultStatus() { return "NEW"; }

    public static void main(String[] args) {
        System.out.println(Xml.extract("<order/>", STATUS));
        System.out.println(Xml.extract("<order><status>unknown</status></order>", STATUS));
    }
}
```

```text
NEW
null
```

`present` records that non-blank text reached the binding. Use
[`exists`](extraction.md#cursor-navigation) to distinguish an empty element from a missing one.

## Reusable sessions

`Xml.extract` already borrows an engine from a pool. A session reserves one
engine for an entire batch. Create, use and close it **on the same thread**.

Save `SessionExample.java` beside `MappingExample.java`. The second document
has a mismatched end tag. The session can process another document afterwards.

```java
import io.github.robsonkades.fletch.XmlException;
import io.github.robsonkades.fletch.XmlLimits;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

public class SessionExample {
    public static void main(String[] args) throws Exception {
        XmlLimits limits = XmlLimits.builder()
                .maxInputBytes(1_048_576)
                .maxDepth(16)
                .maxElements(10_000)
                .maxNameBytes(128)
                .maxAttributesPerElement(32)
                .maxTextBytes(65_536)
                .build();

        try (var session = MappingExample.ORDER.openSession(limits)) {
            System.out.println(session.extract(MappingExample.XML).total());
            try {
                session.extract("<order><total>12.30</wrong></order>");
            } catch (XmlException expected) {
                System.out.println("Invalid document rejected");
            }
            byte[] bytes = MappingExample.XML.getBytes(StandardCharsets.UTF_8);
            System.out.println(session.extract(bytes).items().size());
            try (var input = new ByteArrayInputStream(bytes)) {
                System.out.println(session.extract(input).id());
            }
        }
    }
}
```

Compile both files together in the directory containing the
[published JAR](../README.md#install).

```sh
javac --release 17 -cp fletch-1.5.0.jar MappingExample.java SessionExample.java
```

Run `java -cp 'fletch-1.5.0.jar;.' SessionExample` in PowerShell on Windows
or `java -cp 'fletch-1.5.0.jar:.' SessionExample` in Bash on Linux or macOS.
The second line confirms that the session caught the malformed document.

```text
12.30
Invalid document rejected
1
A-42
```

- `openSession()` uses extraction defaults. `openSession(limits)` fixes the
  budgets for the session. Each input gets a fresh draft and counters.
- Parse, conversion, I/O and callback failures release input and draft references.
  The original failure propagates. Earlier callback effects remain visible.
- Access from another thread, recursive extraction on the same session,
  closing during extraction and extraction after close throw `IllegalStateException`.
  A separate session or an independent `Xml.extract` call can be used for nested work.
- Repeated close on the owner thread is harmless. Closing releases the engine.
  The caller owns any streams passed to the session.

**Next** · [Input limits and failures](validation.md) · [Generated lookups](../codegen/README.md) · [Measure a batch](benchmarks.md)
