/*
 * Copyright 2026 Robson Kades
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.robsonkades.fletch;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import javax.xml.namespace.QName;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Whole-document validation of independent requests sharing limits and namespace policy.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@Threads(4)
@State(Scope.Benchmark)
public class XmlValidationBenchmark {
    @Param({"1", "64"})
    public int items;

    private byte[] document;
    private final XmlLimits limits = XmlLimits.untrustedInput();
    private final XmlNamespacePolicy names = XmlNamespacePolicy.of(
            new QName("urn:shop", "order"), new QName("urn:shop", "item"));

    @Setup
    public void setup() {
        final String item = "<item sku='123'><quantity>2</quantity></item>";
        document = ("<order xmlns='urn:shop'>" + item.repeat(items) + "</order>").getBytes(StandardCharsets.UTF_8);
    }

    @Benchmark
    public void array() {
        Xml.validate(document, limits, names);
    }

    @Benchmark
    public void stream() {
        Xml.validate(new ByteArrayInputStream(document), limits, names);
    }
}
