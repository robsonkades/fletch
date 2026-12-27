[Fletch](../README.md) / Benchmarks

# Measure an XML workload

The repository includes two JMH harnesses. The core suite covers extraction,
conversion and validation. The [codegen suite](../codegen/README.md#benchmarks)
compares a compiled mapping with generated lookups for the same paths.

Use a JDK 17+ and Maven. Run commands from the repository root. Run
[verification](../CONTRIBUTING.md#verification) before collecting numbers.
The packaging commands below skip tests. Choose a new `-rff` filename for
each run to preserve previous results.

## Build and list the core benchmarks

```sh
mvn -B -ntp -Pbenchmarks package '-DskipTests' '-Dgpg.skip=true'
java -jar target/benchmarks.jar -l
```

| Workload | Question it helps answer |
| --- | --- |
| `CorpusBenchmark` | How do cursor, pooled mapping and session compare on a rotating corpus? |
| `ExtractionBenchmark` | How do ordering, limits and strict skipping affect an NF-e projection? |
| `ConcurrentMappingBenchmark` | What happens when workers share a compiled mapping? |
| `ValueApiBenchmark` | How do typed and custom conversions compare? |
| `XmlTokenCostBenchmark` | What happens with short reads, large tokens or replayed siblings? |
| `AttributeValidationBenchmark` | How do attribute counts and long shared prefixes affect scanning? |
| `XmlValidationBenchmark` | What does namespace-aware validation cost on arrays and streams? |

Use `-lp` to inspect JMH parameters. Starting a whole suite with every
combination of parameters can take a long time.

## Compare equivalent results

This command holds the corpus shape, field count, source and limits constant
while changing only the extraction strategy.

```sh
java -jar target/benchmarks.jar '.*CorpusBenchmark.*' -p shape=PLAIN -p fanout=16 -p source=STREAM -p budget=DEFAULT -wi 3 -i 5 -w 1s -r 1s -f 2 -t 1 -prof gc -rf json -rff target/corpus-results.json
```

Vary one dimension at a time. Try `REORDERED` for cursor replay,
`UNICODE` for non-ASCII content or `ATTRIBUTES` for attribute selection.
Use `BYTES`, `STRING` or `STREAM` to match your application's input.

A raw event loop in `ExtractionBenchmark` counts different work from
constructing the complete invoice model. Compare complete outputs before
drawing conclusions about an extraction API.

## Isolate conversion and validation

Compare a typed cursor date with application parsing on present values.

```sh
java -jar target/benchmarks.jar '.*ValueApiBenchmark.(typedDate|manualDate)' -p presentPercent=100 -wi 3 -i 5 -w 1s -r 1s -f 2 -t 1 -prof gc -rf json -rff target/date-results.json
```

Measure the validator separately with one and 64 items. Both operations
apply the untrusted-input limits and an element namespace policy.

```sh
java -jar target/benchmarks.jar '.*XmlValidationBenchmark.*' -p items=1,64 -wi 3 -i 5 -w 1s -r 1s -f 2 -t 1 -prof gc -rf json -rff target/validation-results.json
```

## Check short reads and cursor replay

The token workload accepts `start`, `end`, `name`, `attribute` and `cdata`.
The second command compares replay with document-order reads.

```sh
java -jar target/benchmarks.jar '.*XmlTokenCostBenchmark.streamingToken' -p token=start -p size=2048,4096,8192 -p chunk=1,65536 -wi 3 -i 5 -w 1s -r 1s -f 2 -t 1 -prof gc -rf json -rff target/token-cost-results.json
java -jar target/benchmarks.jar '.*XmlTokenCostBenchmark.cursor.*' -p size=128,512,2048 -wi 3 -i 5 -w 1s -r 1s -f 2 -t 1 -prof gc -rf json -rff target/cursor-replay-results.json
```

## Interpret a comparison

1. Record the commits, uncommitted changes, JDK and VM flags, CPU, OS,
   exact command and input characteristics. Keep raw JSON and logs.
2. Verify equivalent output outside the timed loop. Include realistic
   failures, absence rates and repeated values when selecting fixtures.
3. Alternate baseline and candidate runs. Check warmup and iteration drift.
   Treat independent JVM forks as replicates and report uncertainty.
4. Compare both the reported time or throughput **with its units** and
   `gc.alloc.rate.norm` in bytes per operation. Keep regressions visible.
5. Measure the workload you deploy. Engine reuse, canonical strings,
   generated lookups and document-order reads have different trade-offs.

For a code review, follow the [performance checklist](../CONTRIBUTING.md#performance-changes).
Keep measurements outside build directories before running Maven `clean`.
