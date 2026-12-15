/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package company.evo.elasticsearch.rescore;

import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.search.TopDocs;
import org.elasticsearch.index.fielddata.IndexFieldData;
import org.elasticsearch.script.ScoreScript;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * One {@code rescore()} call on a window of hits, as {@code grouping_mixup} runs it on each shard.
 * BASELINE returns the TopDocs unchanged, so the rescorer's own cost is the difference between the two.
 * The TopDocs copy is part of the measured op for both (the rescorer sorts the array in place).
 *
 * The decline script is the plugin's own {@code position_recip} script (the cheapest possible script).
 * Painless decline scripts are not run here; see PERFORMANCE.md.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g", "-XX:+UnlockDiagnosticVMOptions", "-XX:+DebugNonSafepoints"})
@State(Scope.Benchmark)
public class GroupingMixupRescorerBenchmark {

    /** BASELINE: no rescore; LEGACY: v0.4.1-es7.9.3 code ({@code GroupingMixupRescorerLegacy}); CURRENT: this checkout */
    public enum Impl { BASELINE, LEGACY, CURRENT }

    public enum GroupField { INT, KEYWORD }

    /** Typical rescore windows. */
    @Param({"5000", "10000"})
    public int windowSize;

    @Param({"1000", "100000"})
    public int numGroups;

    @Param({"INT", "KEYWORD"})
    public GroupField groupField;

    @Param({"BASELINE", "LEGACY", "CURRENT"})
    public Impl impl;

    /** Extra CPU work per script execution (Blackhole.consumeCPU tokens), to model Painless decline scripts */
    @Param({"0"})
    public int scriptCost;

    private BenchIndex index;
    private GroupingMixupRescorer.Context ctx;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        index = new BenchIndex(500_000, 10, windowSize, numGroups, 0.05, 42);
        final IndexFieldData<?> fieldData = groupField == GroupField.INT
            ? BenchIndex.intGroupFieldData()
            : BenchIndex.keywordGroupFieldData();
        final ScoreScript.LeafFactory declineScript = positionRecipLeafFactory(index, scriptCost);
        ctx = new GroupingMixupRescorer.Context(windowSize, fieldData, declineScript);
    }

    /**
     * Same formula as {@code PositionRecipScript} (m=1, a=1, b=1, c=0, i.e. {@code 1 / (_pos + 1)}), with the
     * default parameters. {@code PositionRecipScript} itself needs a {@code SearchLookup} from a search context
     * to call {@code setDocument}, so it cannot run here; the lookup-free copy below keeps the same
     * parameter map and boxing per execution.
     */
    static ScoreScript.LeafFactory positionRecipLeafFactory(BenchIndex index, int scriptCost) {
        return new ScoreScript.LeafFactory() {
            @Override
            public ScoreScript newInstance(LeafReaderContext context) {
                return new ScoreScript(null, null, null) {
                    private final Map<String, Object> params = new HashMap<>();

                    @Override
                    public Map<String, Object> getParams() {
                        return params;
                    }

                    @Override
                    public void setDocument(int docid) {
                        // no doc values needed by the formula
                    }

                    @Override
                    public double execute(ExplanationHolder explanation) {
                        // m / (a * _pos + b) + c
                        final double pos = (Double) params.get(GroupingMixupRescorer.POSITION_PARAMETER_NAME);
                        if (scriptCost > 0) {
                            org.openjdk.jmh.infra.Blackhole.consumeCPU(scriptCost);
                        }
                        return 1.0 / (1.0 * pos + 1.0) + 0.0;
                    }
                };
            }

            @Override
            public boolean needs_score() {
                return false;
            }
        };
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        index.close();
    }

    @Benchmark
    public TopDocs rescore() throws IOException {
        final TopDocs input = index.topDocs();
        switch (impl) {
            case BASELINE:
                return input;
            case LEGACY:
                return GroupingMixupRescorerLegacy.INSTANCE.rescore(input, index.searcher, ctx);
            default:
                return GroupingMixupRescorer.INSTANCE.rescore(input, index.searcher, ctx);
        }
    }
}
