<div align="center">

# Fletch

**Read XML into Java records, one field at a time.**

[![Build](https://github.com/robsonkades/fletch/actions/workflows/maven.yml/badge.svg)](https://github.com/robsonkades/fletch/actions/workflows/maven.yml)
[![License: Apache 2.0](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Java 17+](https://img.shields.io/badge/Java-17%2B-orange)](pom.xml)

[Quick start](#quick-start) · [Install](#install) · [Guides](#guides) · [Javadoc](docs/architecture.md#public-api-and-ownership) · [Maven Central](https://central.sonatype.com/artifact/io.github.robsonkades/fletch) · [Releases](https://github.com/robsonkades/fletch/releases)

</div>

Fletch extracts typed values from XML with **zero runtime dependencies**.
Use a cursor to read children in the order your Java code needs them, or compile
a mapping once and reuse it across a batch of orders, invoices or events.
Both work directly on XML bytes without building a DOM tree.

## Quick start

An order arrives with the total first. Your record takes the ID, the product
codes and then the total. You can read them in that order.

```java
import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlExtractor;
import java.math.BigDecimal;
import java.util.List;

public class OrderExample {
    record Order(String id, List<String> skus, BigDecimal total) {}

    static final XmlExtractor<Order> ORDER = order -> new Order(
            order.attribute("id", String.class),
            order.children("item", item -> item.attribute("sku", String.class)),
            order.value("total", BigDecimal.class));

    public static void main(String[] args) {
        String xml = """
                <order id="A-42">
                  <total>12.30</total>
                  <item sku="BOOK"/>
                  <item sku="PEN"/>
                </order>
                """;

        Order order = Xml.extract(xml, doc -> doc.child("order", ORDER));
        System.out.println(order);
    }
}
```

```text
Order[id=A-42, skus=[BOOK, PEN], total=12.30]
```

The outer cursor starts **before the root**. `doc.child("order", ORDER)` enters
the order. While finding the items, Fletch remembers the earlier `total` so the
last call can still read it.

## Install

Add [Fletch 1.5.0](https://central.sonatype.com/artifact/io.github.robsonkades/fletch/1.5.0)
to a Java 17+ project.

**Maven**

```xml
<dependency>
    <groupId>io.github.robsonkades</groupId>
    <artifactId>fletch</artifactId>
    <version>1.5.0</version>
</dependency>
```

**Gradle Kotlin DSL**

```kotlin
implementation("io.github.robsonkades:fletch:1.5.0")
```

To try it without a build tool, save the example as `OrderExample.java` next to
the [core JAR](https://repo.maven.apache.org/maven2/io/github/robsonkades/fletch/1.5.0/fletch-1.5.0.jar).
Run this command with a JDK 17 or later.

```sh
java --class-path fletch-1.5.0.jar OrderExample.java
```

## Choose how to read XML

| If you need to… | Start with | What happens on an `InputStream` |
| --- | --- | --- |
| Navigate by name or branch on a missing child | [Cursor](docs/extraction.md) | Buffers the document so earlier siblings stay available. |
| Collect known paths and repeated groups | [Mapping](docs/mappings.md) | Reads UTF-8 through a sliding window and calls your bindings. |
| Process a batch on one worker | [Session](docs/mappings.md#reusable-sessions) | Reuses mapping buffers with a fresh draft for each document. |
| Check a complete document and its namespaces | [Validation](docs/validation.md) | Reads through EOF on success and leaves the stream open. |

> [!IMPORTANT]
> Extraction checks selected content. To check the entire document before
> acting on it, use `Xml.validate` and then extract from the same unchanged
> bytes. [Choose limits and a namespace policy](docs/validation.md#validate-an-order).

## Guides

- **Read values** · [Types and whitespace](docs/extraction.md#value-types) · [Custom conversions](docs/extraction.md#custom-conversions) · [Capture XML](docs/extraction.md#capture-literal-xml)
- **Build a mapping** · [Nested groups](docs/mappings.md#map-an-order) · [Defaults](docs/mappings.md#mapping-values-and-defaults) · [Early exit](docs/mappings.md#early-exit)
- **Operate safely** · [Input budgets](docs/validation.md#resource-limits) · [Errors](docs/validation.md#failures) · [XML security tests](XML-SECURITY.md)
- **Explore the project** · [Architecture and upgrades](docs/architecture.md) · [Benchmarks](docs/benchmarks.md) · [Optional code generation](codegen/README.md) · [Build from source](CONTRIBUTING.md#build-from-source)

**Working from source?** This branch adds [per-record cursor bindings](docs/mappings.md#read-each-record-with-a-cursor)
and [incremental transcoding](docs/validation.md#inputs-and-encodings).
See [what ships in 1.5.0](docs/architecture.md#version-availability) before choosing an API.
Maintainers can follow the guides to [publish snapshots](CONTRIBUTING.md#publishing-snapshots)
and [prepare a release](CONTRIBUTING.md#preparing-a-release).

## Contributing

Read the [contribution guide](CONTRIBUTING.md) and [code of conduct](CODE_OF_CONDUCT.md),
or [open an issue](https://github.com/robsonkades/fletch/issues/new).
For suspected vulnerabilities, follow the [private reporting instructions](SECURITY.md#reporting-a-vulnerability).
