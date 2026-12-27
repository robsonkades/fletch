[Fletch](../README.md) / Code generation

# Generate lookup code for a mapping

**Experimental · Java 17+ · built from source**

Fletch can turn the element and attribute lookups of an existing
[`XmlMapping`](../docs/mappings.md) into Java source. Your application keeps
its draft suppliers, bindings, group commits and finisher. The core still
handles scanning, conversion, validation, limits and sessions.

The release workflow publishes the core. Build the generator and consumer
from the same checkout and keep their versions aligned. These commands run
from the repository root with Maven and a JDK 17 or later.

## Run the example

```sh
mvn -B -ntp -f codegen/pom.xml compile
```

The [example POM](example/pom.xml) compiles the factories, runs
[`XmlCodegen`](generator/src/main/java/io/github/robsonkades/fletch/XmlCodegen.java)
and compiles the generated classes together with [`demo.Main`](example/src/main/java/demo/Main.java).
You can now run the consumer with only the core and example classes.

**PowerShell on Windows**

```powershell
java --limit-modules java.base -cp 'target/classes;codegen/example/target/classes' demo.Main
```

**Bash on Linux or macOS**

```sh
java --limit-modules java.base -cp 'target/classes:codegen/example/target/classes' demo.Main
```

```text
Order[id=42, total=12.30]
```

The example checks pooled extraction and a dedicated session before printing
the result. This extraction path needs neither the generator nor a compiler
at runtime. Include `java.xml` if your application also calls `Xml.validate`.

## Define the mapping

Put a public static no-argument factory on a public class. It must return
`XmlMapping<T>` and compile independently of generated classes. For example,
this method belongs to [`demo.Definitions`](example/src/main/java/demo/Definitions.java).

```java
public static XmlMapping<Order> order() {
    return Xml.mapping(Draft::new)
            .attr("/order@id", (d, v) -> d.id = v.asString())
            .text("/order/total", (d, v) -> d.total = v.asDecimal())
            .build(d -> new Order(d.id, d.total));
}
```

The factory executes application code at build time. Only run trusted
factories. Keep layout decisions independent of the clock, environment and
external services. The generator inspects the definition without invoking
the extraction callbacks.

## Generate and compile

The command accepts three arguments in order.

| Argument | Example | Contract |
| --- | --- | --- |
| Factory | `demo.Definitions#order` | Fully qualified class and no-argument method, separated by `#` |
| Output class | `demo.generated.OrderCode` | Qualified Java 17 class name in an application package, outside `java.*` and the core package |
| Source root | `codegen/example/target/generated-sources/fletch` | Build-controlled directory where the generator creates the package path |

The Maven example performs these steps automatically. To reproduce generation
manually after `compile`, run the command for your platform.

```powershell
java -cp 'target/classes;codegen/generator/target/classes;codegen/example/target/classes' io.github.robsonkades.fletch.XmlCodegen 'demo.Definitions#order' demo.generated.OrderCode codegen/example/target/generated-sources/fletch
```

```sh
java -cp 'target/classes:codegen/generator/target/classes:codegen/example/target/classes' io.github.robsonkades.fletch.XmlCodegen 'demo.Definitions#order' demo.generated.OrderCode codegen/example/target/generated-sources/fletch
```

Look for `demo/generated/OrderCode.java` beneath the source root. Identical
output leaves the file untouched. The generator replaces a changed file
only if it bears its generated header. Keep the output root and its ancestors,
including symlink destinations, under trusted build control.

For a Maven application, follow the order in the [example build](example/pom.xml).

1. Compile factory sources and their dependencies before generation. The
   example uses a compiler execution during `generate-sources` for
   `Definitions.java` and `NfeDefinition.java`. A separate module also works.
2. Put the generator on the build classpath. The example uses `provided` scope
   and runs `exec-maven-plugin` once per output class during `generate-sources`.
3. Register the generated source directory and compile the application and
   generated classes together. Keep hand-written code outside this directory.

## Use the generated mapping

After [building the example](#run-the-example), save `GeneratedExample.java`
in the repository root.

```java
import demo.Definitions;
import demo.generated.OrderCode;
import io.github.robsonkades.fletch.Xml;
import io.github.robsonkades.fletch.XmlMapping;

public class GeneratedExample {
    static final XmlMapping<Definitions.Order> ORDER =
            OrderCode.mapping(Definitions.order());

    public static void main(String[] args) {
        System.out.println(Xml.extract(
                "<order id='42'><total>12.30</total></order>", ORDER));
    }
}
```

Run the source file with the compiled example and core on the classpath.

```powershell
java -cp 'target/classes;codegen/example/target/classes' GeneratedExample.java
```

```sh
java -cp 'target/classes:codegen/example/target/classes' GeneratedExample.java
```

This prints `Order[id=42, total=12.30]`. Create the mapping once and share it
when callbacks are safe for concurrent calls on separate drafts. A
[session](../docs/mappings.md#reusable-sessions) belongs to its creating thread.

## Generation contract

- At setup, `OrderCode.mapping(definition)` checks a SHA-256 fingerprint of
  the lookup layout. The returned mapping has its own pool. Callback captures
  remain those of the supplied definition. A stale layout raises
  `IllegalArgumentException`. Regenerate after changing paths or versions.
- A name match checks the entire byte sequence after the hash, including
  bytes beyond the sampled prefix. Mapping tables are still constructed.
  Generated classes and packed names add to the application footprint.
- The prototype accepts up to 1,024 states including the document state,
  256 child transitions and 256 attribute entries per state, and 1 MiB of
  encoded names. The [64-field mapping limit](../docs/mappings.md#paths-and-binding-rules)
  applies independently.
- `XmlMappingCode` is the generator protocol. Use matching core and generator
  builds on the classpath. JPMS integration has not been validated.

## Verification

```sh
mvn -B -ntp -f codegen/pom.xml verify '-Dgpg.skip=true'
```

The reactor compiles generated code and compares it with the corresponding
mapping. Tests cover name collisions, field order, groups, encoding, malformed
input, limits, session recovery and concurrent use. The example's
[fixture check](example/src/test/java/demo/NfeCodegenTest.java) also verifies
the exact bytes of the repository NF-e file. See [verification help](../CONTRIBUTING.md#verification).

## Benchmarks

```sh
mvn -B -ntp -f codegen/pom.xml -Pbenchmarks package '-DskipTests' '-Dgpg.skip=true'
java -jar codegen/example/target/benchmarks.jar -l
```

Compare generated and dynamic lookups on 16 rotating, shuffled documents.
Choose `ELEMENTS_4`, `ELEMENTS_48` or `ATTRIBUTES_48`.

```sh
java -jar codegen/example/target/benchmarks.jar 'demo.CodegenBenchmark.*' -p scenario=ATTRIBUTES_48 -wi 3 -i 5 -w 1s -r 1s -f 2 -t 1 -prof gc -rf json -rff codegen/example/target/lookup-results.json
```

The [NF-e mapping](example/src/main/java/demo/NfeDefinition.java) combines
dates, decimals, alternative fields and repeated product lines. It uses the
repository fixture for one item and a synthetic expansion for 50. A separate
DOM reader checks the complete result before timing.

```sh
java -jar codegen/example/target/benchmarks.jar 'demo.NfeCodegenBenchmark.*' -p items=1,50 -wi 3 -i 5 -w 1s -r 1s -f 2 -t 1 -prof gc -rf json -rff codegen/example/target/nfe-results.json
```

The benchmark JAR excludes the generator. Compare equivalent results and
measure allocation as well as throughput. See [benchmark methodology](../docs/benchmarks.md#interpret-a-comparison).
