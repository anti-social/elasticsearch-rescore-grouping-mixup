/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package company.evo.elasticsearch.rescore;

import org.apache.lucene.document.Document;
import org.apache.lucene.document.SortedNumericDocValuesField;
import org.apache.lucene.document.SortedSetDocValuesField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TotalHits;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.NumericUtils;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.index.Index;
import org.elasticsearch.indices.breaker.NoneCircuitBreakerService;
import org.elasticsearch.index.fielddata.IndexFieldData;
import org.elasticsearch.index.fielddata.IndexFieldDataCache;
import org.elasticsearch.index.fielddata.IndexNumericFieldData;
import org.elasticsearch.index.fielddata.plain.AbstractLeafOrdinalsFieldData;
import org.elasticsearch.index.fielddata.plain.SortedNumericIndexFieldData;
import org.elasticsearch.index.fielddata.plain.SortedSetOrdinalsIndexFieldData;
import org.elasticsearch.script.ScoreScript;
import org.elasticsearch.search.aggregations.support.CoreValuesSourceType;
import org.elasticsearch.test.ESTestCase;
import org.elasticsearch.test.IndexSettingsModule;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * The optimized {@link GroupingMixupRescorer} must return exactly what {@link GroupingMixupRescorerLegacy}
 * (the v0.4.1-es7.9.3 code) returns: the same documents in the same order with bit-identical scores.
 */
public class GroupingMixupRescorerTests extends ESTestCase {

    enum FieldKind { INT, LONG, DOUBLE, KEYWORD }

    private static final String FIELD = "group";
    private static final Index INDEX = new Index("test", "_na_");

    private static final double[] DOUBLE_POOL = {
        -0.0, 0.0, 1.5, 1.7, -2.25, Double.NaN, 1e300, 3.0, 0.1 + 0.2, 0.3
    };
    private static final String[] KEYWORD_POOL = {"", "a", "b", "ab", "10", "9", "z", "ü", "a b"};
    private static final float[] SCORE_POOL = {0F, -0F, 1F, 1F, 2.5F, 2.5F, 7F, 0.001F};

    public void testEquivalentToLegacyInt() throws IOException {
        checkRandom(FieldKind.INT);
    }

    public void testEquivalentToLegacyLong() throws IOException {
        checkRandom(FieldKind.LONG);
    }

    public void testEquivalentToLegacyDouble() throws IOException {
        checkRandom(FieldKind.DOUBLE);
    }

    public void testEquivalentToLegacyKeyword() throws IOException {
        checkRandom(FieldKind.KEYWORD);
    }

    /** Documents without a value and documents with the empty term are one group, as in the legacy code. */
    public void testMissingKeywordIsEmptyTermGroup() throws IOException {
        try (var dir = new ByteBuffersDirectory()) {
            try (var writer = new IndexWriter(dir, new IndexWriterConfig())) {
                for (int i = 0; i < 4; i++) {
                    final var doc = new Document();
                    if (i % 2 == 0) {
                        doc.add(new SortedSetDocValuesField(FIELD, new BytesRef("")));
                    }
                    writer.addDocument(doc);
                }
            }
            try (var reader = DirectoryReader.open(dir)) {
                final var searcher = new IndexSearcher(reader);
                final var ctx = new GroupingMixupRescorer.Context(10, fieldData(FieldKind.KEYWORD), positionScript(false));
                final ScoreDoc[] hits = {new ScoreDoc(0, 4F), new ScoreDoc(1, 3F), new ScoreDoc(2, 2F), new ScoreDoc(3, 1F)};
                final TopDocs result = GroupingMixupRescorer.INSTANCE.rescore(topDocs(hits), searcher, ctx);
                // positions 0, 1, 2, 3 in one group: 4/1, 3/2, 2/3, 1/4
                assertEquals(4F, result.scoreDocs[0].score, 0F);
                assertEquals(1.5F, result.scoreDocs[1].score, 0F);
                assertEquals(2F / 3F, result.scoreDocs[2].score, 1e-6F);
                assertEquals(0.25F, result.scoreDocs[3].score, 0F);
            }
        }
    }

    /** One group bigger than the cache of boxed positions (1024): positions past it must still be right. */
    public void testPositionsBeyondBoxedCache() throws IOException {
        for (FieldKind kind : new FieldKind[] {FieldKind.INT, FieldKind.KEYWORD}) {
            try (var dir = indexWithGroups(kind, 3000, 2, 7)) {
                try (var reader = DirectoryReader.open(dir)) {
                    final ScoreDoc[] hits = randomHits(reader.maxDoc(), reader.maxDoc(), new Random(random().nextLong()));
                    assertSameAsLegacy(kind + " big groups", reader, hits, hits.length, kind, positionScript(true));
                }
            }
        }
    }

    /** Window of one hit, exactly all hits, and much larger than the hits (the usual case on a small shard). */
    public void testWindowEdges() throws IOException {
        for (FieldKind kind : FieldKind.values()) {
            try (var dir = indexWithGroups(kind, 500, 13, 5)) {
                try (var reader = DirectoryReader.open(dir)) {
                    final ScoreDoc[] hits = randomHits(reader.maxDoc(), 400, new Random(random().nextLong()));
                    for (int window : new int[] {1, 2, 399, 400, 5000}) {
                        assertSameAsLegacy(kind + " window=" + window, reader, hits, window, kind, positionScript(true));
                    }
                }
            }
        }
    }

    /**
     * {@code stretch / _pos} gives +Infinity at position 0 (a decline script like {@code stretch / _pos + c}),
     * and a zero query score times infinity is NaN. Both must come out exactly as in the legacy code.
     */
    public void testInfiniteAndNaNScores() throws IOException {
        final ScoreScript.LeafFactory script = constScript(pos -> 2.312944 / pos + 0.01);
        for (FieldKind kind : new FieldKind[] {FieldKind.INT, FieldKind.KEYWORD}) {
            try (var dir = indexWithGroups(kind, 300, 20, 3)) {
                try (var reader = DirectoryReader.open(dir)) {
                    final Random random = new Random(random().nextLong());
                    final ScoreDoc[] hits = randomHits(reader.maxDoc(), 250, random);
                    for (int i = 0; i < hits.length; i += 4) {
                        hits[i].score = 0F;
                    }
                    java.util.Arrays.sort(hits, (a, b) -> Float.compare(b.score, a.score));
                    assertSameAsLegacy(kind + " inf/nan", reader, hits, 200, kind, script);
                }
            }
        }
    }

    /** The rescorer is a singleton shared by all search threads: parallel calls must not see each other. */
    public void testConcurrentRescore() throws Exception {
        try (var dir = indexWithGroups(FieldKind.KEYWORD, 4000, 300, 6)) {
            try (var reader = DirectoryReader.open(dir)) {
                final var searcher = new IndexSearcher(reader);
                final int threads = 8;
                final ScoreDoc[][] inputs = new ScoreDoc[threads][];
                final TopDocs[] expected = new TopDocs[threads];
                final GroupingMixupRescorer.Context[] contexts = new GroupingMixupRescorer.Context[threads];
                for (int t = 0; t < threads; t++) {
                    inputs[t] = randomHits(reader.maxDoc(), 1000 + t * 300, new Random(random().nextLong()));
                    contexts[t] = new GroupingMixupRescorer.Context(
                        inputs[t].length - t, fieldData(FieldKind.KEYWORD), positionScript(true));
                    expected[t] = GroupingMixupRescorerLegacy.INSTANCE.rescore(topDocs(copy(inputs[t])), searcher, contexts[t]);
                }
                final var failures = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
                final var start = new java.util.concurrent.CountDownLatch(1);
                final List<Thread> workers = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    final int id = t;
                    final Thread worker = new Thread(() -> {
                        try {
                            start.await();
                            for (int round = 0; round < 30; round++) {
                                final TopDocs actual = GroupingMixupRescorer.INSTANCE.rescore(
                                    topDocs(copy(inputs[id])), searcher, contexts[id]);
                                assertSameDocs("thread " + id + " round " + round, expected[id], actual);
                            }
                        } catch (Throwable e) {
                            failures.add(e);
                        }
                    });
                    workers.add(worker);
                    worker.start();
                }
                start.countDown();
                for (Thread worker : workers) {
                    worker.join();
                }
                if (!failures.isEmpty()) {
                    throw new AssertionError(failures.peek());
                }
            }
        }
    }

    /** {@code numDocs} documents spread over about {@code numSegments} segments, group = doc % numGroups. */
    private static ByteBuffersDirectory indexWithGroups(FieldKind kind, int numDocs, int numGroups, int numSegments)
        throws IOException
    {
        final var dir = new ByteBuffersDirectory();
        try (var writer = new IndexWriter(dir, new IndexWriterConfig().setMergePolicy(NoMergePolicy.INSTANCE))) {
            for (int i = 0; i < numDocs; i++) {
                final var doc = new Document();
                final int group = i % numGroups;
                if (kind == FieldKind.KEYWORD) {
                    doc.add(new SortedSetDocValuesField(FIELD, new BytesRef("g" + group)));
                } else if (kind == FieldKind.DOUBLE) {
                    doc.add(new SortedNumericDocValuesField(FIELD, NumericUtils.doubleToSortableLong(group / 2.0)));
                } else {
                    doc.add(new SortedNumericDocValuesField(FIELD, group));
                }
                writer.addDocument(doc);
                if ((i + 1) % Math.max(1, numDocs / numSegments) == 0) {
                    writer.flush();
                }
            }
        }
        return dir;
    }

    /** {@code numHits} distinct random docs sorted by score descending, as the query phase returns them. */
    private static ScoreDoc[] randomHits(int maxDoc, int numHits, Random random) {
        final List<Integer> docs = new ArrayList<>();
        for (int d = 0; d < maxDoc; d++) {
            docs.add(d);
        }
        Collections.shuffle(docs, random);
        final ScoreDoc[] hits = new ScoreDoc[numHits];
        for (int i = 0; i < numHits; i++) {
            hits[i] = new ScoreDoc(docs.get(i), random.nextInt(4) == 0 ? random.nextInt(5) : random.nextFloat() * 10F);
        }
        java.util.Arrays.sort(hits, (a, b) -> Float.compare(b.score, a.score));
        return hits;
    }

    private static void assertSameAsLegacy(
        String message, DirectoryReader reader, ScoreDoc[] hits, int window, FieldKind kind, ScoreScript.LeafFactory script
    ) throws IOException {
        final var searcher = new IndexSearcher(reader);
        final var ctx = new GroupingMixupRescorer.Context(window, fieldData(kind), script);
        final TopDocs expected = GroupingMixupRescorerLegacy.INSTANCE.rescore(topDocs(copy(hits)), searcher, ctx);
        final TopDocs actual = GroupingMixupRescorer.INSTANCE.rescore(topDocs(copy(hits)), searcher, ctx);
        assertSameDocs(message, expected, actual);
    }

    private static void assertSameDocs(String message, TopDocs expected, TopDocs actual) {
        assertEquals(message, expected.scoreDocs.length, actual.scoreDocs.length);
        for (int i = 0; i < expected.scoreDocs.length; i++) {
            assertEquals(message + " doc at " + i, expected.scoreDocs[i].doc, actual.scoreDocs[i].doc);
            assertEquals(
                message + " score at " + i,
                Float.floatToRawIntBits(expected.scoreDocs[i].score),
                Float.floatToRawIntBits(actual.scoreDocs[i].score)
            );
        }
    }

    /** A decline script that depends on the position only. */
    private static ScoreScript.LeafFactory constScript(java.util.function.DoubleUnaryOperator byPosition) {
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
                    }

                    @Override
                    public double execute(ExplanationHolder explanation) {
                        return byPosition.applyAsDouble((Double) params.get(GroupingMixupRescorer.POSITION_PARAMETER_NAME));
                    }
                };
            }

            @Override
            public boolean needs_score() {
                return false;
            }
        };
    }

    private void checkRandom(FieldKind kind) throws IOException {
        for (int iter = 0; iter < 30; iter++) {
            final Random random = new Random(random().nextLong());
            try (var dir = new ByteBuffersDirectory()) {
                final int numDocs = 1 + random.nextInt(random.nextBoolean() ? 50 : 3000);
                final int cardinality = 1 + random.nextInt(random.nextBoolean() ? 5 : 1000);
                final double missingRatio = random.nextBoolean() ? 0 : random.nextDouble() * 0.3;
                final double multiRatio = random.nextBoolean() ? 0 : 0.2;
                final double flushProbability = random.nextDouble() * 0.01;
                final var config = new IndexWriterConfig().setMergePolicy(NoMergePolicy.INSTANCE);
                try (var writer = new IndexWriter(dir, config)) {
                    for (int i = 0; i < numDocs; i++) {
                        final var doc = new Document();
                        if (random.nextDouble() >= missingRatio) {
                            final int numValues = random.nextDouble() < multiRatio ? 2 + random.nextInt(2) : 1;
                            for (int v = 0; v < numValues; v++) {
                                addValue(doc, kind, random, cardinality);
                            }
                        }
                        writer.addDocument(doc);
                        if (random.nextDouble() < flushProbability) {
                            writer.flush();
                        }
                    }
                }
                try (var reader = DirectoryReader.open(dir)) {
                    final var searcher = new IndexSearcher(reader);
                    final int numHits = 1 + random.nextInt(numDocs);
                    final List<Integer> docs = new ArrayList<>();
                    for (int d = 0; d < reader.maxDoc(); d++) {
                        docs.add(d);
                    }
                    Collections.shuffle(docs, random);
                    final ScoreDoc[] hits = new ScoreDoc[numHits];
                    for (int i = 0; i < numHits; i++) {
                        final float score = random.nextBoolean()
                            ? SCORE_POOL[random.nextInt(SCORE_POOL.length)]
                            : random.nextFloat() * 10F;
                        hits[i] = new ScoreDoc(docs.get(i), score);
                    }
                    // hits beyond the window must be sorted by score for the score fix-up to make sense
                    java.util.Arrays.sort(hits, (a, b) -> Float.compare(b.score, a.score));
                    final int windowSize = random.nextBoolean() ? numHits : 1 + random.nextInt(numHits);
                    final boolean shuffleWindow = random.nextBoolean();
                    if (shuffleWindow) {
                        Collections.shuffle(java.util.Arrays.asList(hits).subList(0, windowSize), random);
                    }

                    final IndexFieldData<?> fieldData = fieldData(kind);
                    final ScoreScript.LeafFactory script = positionScript(true);
                    final var ctx = new GroupingMixupRescorer.Context(windowSize, fieldData, script);

                    final TopDocs expected = GroupingMixupRescorerLegacy.INSTANCE.rescore(topDocs(copy(hits)), searcher, ctx);
                    final TopDocs actual = GroupingMixupRescorer.INSTANCE.rescore(topDocs(copy(hits)), searcher, ctx);
                    final String message = kind + " iter=" + iter + " docs=" + numDocs + " hits=" + numHits
                        + " window=" + windowSize + " cardinality=" + cardinality + " segments=" + reader.leaves().size();
                    assertEquals(message, expected.scoreDocs.length, actual.scoreDocs.length);
                    for (int i = 0; i < expected.scoreDocs.length; i++) {
                        assertEquals(message + " doc at " + i, expected.scoreDocs[i].doc, actual.scoreDocs[i].doc);
                        assertEquals(
                            message + " score at " + i,
                            Float.floatToRawIntBits(expected.scoreDocs[i].score),
                            Float.floatToRawIntBits(actual.scoreDocs[i].score)
                        );
                    }
                }
            }
        }
    }

    private static void addValue(Document doc, FieldKind kind, Random random, int cardinality) {
        switch (kind) {
            case INT:
                doc.add(new SortedNumericDocValuesField(FIELD, random.nextInt(cardinality) - 3));
                break;
            case LONG:
                doc.add(new SortedNumericDocValuesField(FIELD, (random.nextInt(cardinality) - 3) * 10_000_000_000L));
                break;
            case DOUBLE:
                final double value = random.nextBoolean()
                    ? DOUBLE_POOL[random.nextInt(DOUBLE_POOL.length)]
                    : random.nextInt(cardinality) / 4.0;
                doc.add(new SortedNumericDocValuesField(FIELD, NumericUtils.doubleToSortableLong(value)));
                break;
            case KEYWORD:
                final String term = random.nextBoolean()
                    ? KEYWORD_POOL[random.nextInt(KEYWORD_POOL.length)]
                    : Integer.toString(random.nextInt(cardinality));
                doc.add(new SortedSetDocValuesField(FIELD, new BytesRef(term)));
                break;
            default:
                throw new IllegalArgumentException(kind.toString());
        }
    }

    private static IndexFieldData<?> fieldData(FieldKind kind) {
        switch (kind) {
            case INT:
                return new SortedNumericIndexFieldData(INDEX, FIELD, IndexNumericFieldData.NumericType.INT);
            case LONG:
                return new SortedNumericIndexFieldData(INDEX, FIELD, IndexNumericFieldData.NumericType.LONG);
            case DOUBLE:
                return new SortedNumericIndexFieldData(INDEX, FIELD, IndexNumericFieldData.NumericType.DOUBLE);
            case KEYWORD:
                return new SortedSetOrdinalsIndexFieldData(
                    IndexSettingsModule.newIndexSettings(INDEX, Settings.EMPTY),
                    new IndexFieldDataCache.None(),
                    FIELD,
                    CoreValuesSourceType.BYTES,
                    new NoneCircuitBreakerService(),
                    AbstractLeafOrdinalsFieldData.DEFAULT_SCRIPT_FUNCTION
                );
            default:
                throw new IllegalArgumentException(kind.toString());
        }
    }

    /**
     * {@code 1 / (_pos + 1)}, with {@code docTerm} plus a doc dependent term (and 0 for every 7th doc). Fails if {@code setDocument} is not called with
     * increasing doc ids within a segment.
     */
    private static ScoreScript.LeafFactory positionScript(boolean docTerm) {
        return new ScoreScript.LeafFactory() {
            @Override
            public ScoreScript newInstance(LeafReaderContext context) {
                return new ScoreScript(null, null, null) {
                    private final Map<String, Object> params = new HashMap<>();
                    private int doc = -1;

                    @Override
                    public Map<String, Object> getParams() {
                        return params;
                    }

                    @Override
                    public void setDocument(int docid) {
                        assertTrue("setDocument must be called with increasing doc ids", docid > doc);
                        assertTrue(docid < context.reader().maxDoc());
                        doc = docid;
                    }

                    @Override
                    public double execute(ExplanationHolder explanation) {
                        final double pos = (Double) params.get(GroupingMixupRescorer.POSITION_PARAMETER_NAME);
                        if (!docTerm) {
                            return 1.0 / (pos + 1.0);
                        }
                        if ((context.docBase + doc) % 7 == 0) {
                            return 0.0;
                        }
                        return 1.0 / (pos + 1.0) + ((context.docBase + doc) % 3) * 0.01;
                    }
                };
            }

            @Override
            public boolean needs_score() {
                return false;
            }
        };
    }

    private static ScoreDoc[] copy(ScoreDoc[] hits) {
        final ScoreDoc[] copy = new ScoreDoc[hits.length];
        for (int i = 0; i < hits.length; i++) {
            copy[i] = new ScoreDoc(hits[i].doc, hits[i].score, hits[i].shardIndex);
        }
        return copy;
    }

    private static TopDocs topDocs(ScoreDoc[] hits) {
        return new TopDocs(new TotalHits(hits.length, TotalHits.Relation.EQUAL_TO), hits);
    }
}
