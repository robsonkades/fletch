[Fletch](../README.md) / Architecture and upgrades

# How Fletch reads XML

A cursor follows requests as your code makes them. A mapping knows the
requested paths at startup. This difference determines how much of a stream
each operation must keep. The public entry point is
[`Xml`](../src/main/java/io/github/robsonkades/fletch/Xml.java).

## Version availability

The [Maven Central release](https://central.sonatype.com/artifact/io.github.robsonkades/fletch/1.5.0)
is `1.5.0`. This checkout uses `1.6.0-SNAPSHOT`. Record the commit when
comparing [snapshot builds](../CONTRIBUTING.md#publishing-snapshots).

| Capability | Published 1.5.0 | This checkout |
| --- | --- | --- |
| Cursor, mappings, groups, sessions and typed conversions | Yes | Yes |
| `Xml.validate`, `XmlNamespacePolicy`, `XmlLimits.untrustedInput()` and `XmlException.reason()` | Yes | Yes |
| `Xml.elementXml()`, cursor and mapping fragment capture, `maxFragmentBytes` | Yes | Yes |
| `XmlMapping.Builder.element(path, extractor, binding)` | Unavailable | Yes |
| ISO-8859-1 and UTF-16 streams for mappings and validation | Fully buffered before the document scan | Transcoded incrementally |
| Optional build-time generator | Distributed as source | Built by the codegen reactor |

Check the [release tag](https://github.com/robsonkades/fletch/tree/v1.5.0)
when reproducing a released behavior. For the source-only features, follow
[Build from source](../CONTRIBUTING.md#build-from-source).

## Three paths through the reader

```mermaid
flowchart TD
    A["XML bytes or stream"] --> B["ByteScanner · encoding and resource limits"]
    S["Java String"] --> U["Encode as UTF-8 for extraction"]
    U --> C["Document cursor"]
    U --> M["Compiled mapping"]
    B --> C
    B --> M
    B --> V["Namespace-aware SAX validation"]
    C --> R["Read direct children and replay saved siblings"]
    R --> X["Extractor result"]
    M --> D["Bind fields to document and group drafts"]
    D --> F["Finish the document draft"]
    V --> P["Check optional namespace policy"]
```

The diagram shows separate calls. Validating and then extracting from the same
bytes makes two passes. Each operation enforces its own counters.

### Cursor

[`XmlCursorEngine`](../src/main/java/io/github/robsonkades/fletch/XmlCursorEngine.java)
keeps the document stable during the extraction. If your code asks for `total`
before `item`, the cursor can remember earlier items as byte ranges. A later
request replays a matching sibling with an independent position. In-order reads
can avoid pending siblings. A stream still needs to be buffered in full.

### Mapping

[`XmlMapping`](../src/main/java/io/github/robsonkades/fletch/XmlMapping.java)
compiles shared path prefixes into states. The engine compares complete name
bytes after filtering candidates by hash. It keeps the matched path and the
open group drafts on separate stacks. Attributes bind at the opening tag.
An element capture binds when complete, before any enclosing group commits.

For a UTF-8 stream, the window can discard processed input unless an active
token or open capture still needs it. Capturing the root can therefore retain
the entire root. This checkout also supports [a cursor per captured record](mappings.md#read-each-record-with-a-cursor).
The [generator](../codegen/README.md) specializes only element and attribute lookup.

### Validation

[`XmlValidator`](../src/main/java/io/github/robsonkades/fletch/XmlValidator.java)
checks lexical budgets before passing data to a namespace-aware SAX reader.
It checks through EOF and can enforce an expanded-name policy. It returns
normally on success or throws `XmlException` on rejection. See
[validation and error categories](validation.md).

## Public API and ownership

All core types live in `io.github.robsonkades.fletch`.
[Download the published Javadoc JAR](https://repo.maven.apache.org/maven2/io/github/robsonkades/fletch/1.5.0/fletch-1.5.0-javadoc.jar)
or [generate it from this checkout](../CONTRIBUTING.md#documentation-checks).

| Type | Responsibility and lifetime |
| --- | --- |
| `Xml` | Static entry points. Concurrent callers borrow separate engines during active extractions. |
| `XmlExtractor<T>` | Application callback. Share when its captures and converters are safe to invoke concurrently. |
| `XmlCursor` | Navigation in one active callback. Never retain the cursor. |
| `XmlMapping<T>` | Immutable definition. Shared callbacks must handle separate drafts concurrently. |
| `XmlMapping.Builder`, `GroupBuilder` | Mutable declarations. Build on one thread and share the compiled mapping. |
| `XmlBinding<D>`, `XmlValue` | A callback and a borrowed value. Retain the converted result on the draft. |
| `XmlMappingSession<T>` | Dedicated engine. Open, extract and close on the creating thread. |
| `XmlLimits`, `XmlNamespacePolicy` | Immutable configurations. Safe to reuse. |
| `XmlException`, `XmlException.Reason` | Diagnostics and machine-readable failure categories. |
| `XmlMappingCode` | Experimental protocol used by the optional generated lookup classes. |

Pooled engines and sessions release references to inputs and drafts after a
call. They can retain scratch buffers and cached strings across documents.
Releasing references does not erase the underlying bytes. Set timeouts on
the transport and manage callback blocking in your application.

## Upgrade notes

### From 1.4.1 to 1.5.0

- Use [`Xml.validate`](validation.md) when a complete, namespace-aware check
  is required. Existing extraction calls remain selective. Runtime images
  that use validation need `java.xml`.
- Use [`elementXml`](extraction.md#capture-literal-xml) to retain markup.
  Set `maxFragmentBytes` separately from `maxTextBytes`. External cursor
  implementations inherit a default method that throws `UnsupportedOperationException`
  until they implement fragment capture.
- Check that XML strings contain paired surrogates and that mappings receive
  one document root. Regenerate optional lookups when upgrading.

### Earlier releases

| Upgrade | What to review |
| --- | --- |
| 1.4.0 → 1.4.1 | Short stream reads retain progress and cursor replay unlinks pending siblings without copying later spans. |
| 1.3.0 → 1.4.0 | Added custom converters, lazy fallbacks, `exists`, additional JDK targets and primitive aliases. Results stay nullable. External cursors must implement `exists` to support probing. |
| 1.2.0 → 1.3.0 | Added limits and mapping sessions. Stricter checks can reject mismatched end tags, invalid selected characters and malformed or duplicate attributes. Review the 1,024-attribute and 16 MiB value ceilings. |

## Troubleshooting

| Symptom | What to check |
|---|---|
| Root extraction returns `null` | The outer cursor is before the root. Enter it with `doc.child("root", extractor)` and match the raw name |
| A prefixed field is absent | Include the literal prefix. Namespace URI aliases are not resolved |
| Repeated read returns the next value or `null` | Child reads consume occurrences. Attributes can be reread |
| `exists()` is true but conversion uses fallback | Empty and blank elements are present but have no usable text |
| Fallback did not run after a conversion error | Fallback handles missing/empty input, not exceptions or a converter's null result |
| Primitive assignment throws `NullPointerException` | An absent nullable result was unboxed. Use a wrapper or explicit fallback |
| Later mapped fields stay at defaults | Check `required()` early exit, actual paths, empty values and group scope |
| Declaring a text path and its descendants fails | Text consumes that element. Declare leaf paths or use cursor extraction for a different traversal |
| Large stream consumes substantial memory | Document cursors buffer fully. Check open fragments, result lists and selected values, or use a per-record mapping |
| Session throws `IllegalStateException` | Check creating thread, active recursion, close state and callback attempts to close |
| Generated mapping rejects its definition | Regenerate from the matching mapping layout and core/generator version |
| `element(...)` is unavailable | Use the source build or a group. The released `elementXml(...)` returns literal XML. |
| Validation succeeds but an expected field is missing | Compare actual prefixes, paths and cardinality. The namespace policy does not require listed descendants. |

**Next** · [Release notes](https://github.com/robsonkades/fletch/releases) · [Measure a workload](benchmarks.md) · [Report a bug](../CONTRIBUTING.md#reporting-bugs-and-proposing-changes)
