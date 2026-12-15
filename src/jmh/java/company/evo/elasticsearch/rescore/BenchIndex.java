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

import org.apache.lucene.document.Document;
import org.apache.lucene.document.SortedNumericDocValuesField;
import org.apache.lucene.document.SortedSetDocValuesField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TotalHits;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.index.Index;
import org.elasticsearch.indices.breaker.NoneCircuitBreakerService;
import org.elasticsearch.test.IndexSettingsModule;
import org.elasticsearch.index.fielddata.IndexFieldData;
import org.elasticsearch.index.fielddata.IndexFieldDataCache;
import org.elasticsearch.index.fielddata.IndexNumericFieldData;
import org.elasticsearch.index.fielddata.plain.AbstractLeafOrdinalsFieldData;
import org.elasticsearch.index.fielddata.plain.SortedNumericIndexFieldData;
import org.elasticsearch.index.fielddata.plain.SortedSetOrdinalsIndexFieldData;
import org.elasticsearch.search.aggregations.support.CoreValuesSourceType;

import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

/**
 * In-memory Lucene index shaped like a product index: many segments, a group field
 * (numeric or keyword) with a given number of distinct groups, and some documents without a group.
 *
 * Field data is built with the real Elasticsearch 7.9 classes, so the rescorer runs the same code paths
 * as on a data node.
 */
public final class BenchIndex implements AutoCloseable {
    public static final String GROUP_INT = "company_id_int";
    public static final String GROUP_KW = "company_id_kw";
    private static final Index INDEX = new Index("bench", "_na_");

    public final ByteBuffersDirectory dir;
    public final DirectoryReader reader;
    public final IndexSearcher searcher;
    /** Window in the order the query phase returns it: descending score, then ascending doc. */
    public final ScoreDoc[] window;
    private final ScoreDoc[] pool;
    private final ScoreDoc[] hits;

    public BenchIndex(int numDocs, int numSegments, int windowSize, int numGroups, double missingGroupRatio, long seed)
        throws IOException
    {
        final var random = new Random(seed);
        dir = new ByteBuffersDirectory();
        final var config = new IndexWriterConfig()
            .setMergePolicy(NoMergePolicy.INSTANCE)
            .setRAMBufferSizeMB(1024);
        final var docsPerSegment = Math.max(1, numDocs / numSegments);
        try (var writer = new IndexWriter(dir, config)) {
            for (int i = 0; i < numDocs; i++) {
                final var doc = new Document();
                if (random.nextDouble() >= missingGroupRatio) {
                    final long group = random.nextInt(numGroups);
                    doc.add(new SortedNumericDocValuesField(GROUP_INT, group));
                    doc.add(new SortedSetDocValuesField(GROUP_KW, new BytesRef(Long.toString(group))));
                }
                writer.addDocument(doc);
                if ((i + 1) % docsPerSegment == 0) {
                    writer.flush();
                }
            }
            writer.commit();
        }
        reader = DirectoryReader.open(dir);
        searcher = new IndexSearcher(reader);

        final var docIds = random.ints(0, reader.maxDoc()).distinct().limit(windowSize).toArray();
        window = new ScoreDoc[docIds.length];
        for (int i = 0; i < docIds.length; i++) {
            window[i] = new ScoreDoc(docIds[i], random.nextFloat() * 10F);
        }
        Arrays.sort(window, (a, b) -> {
            final int c = Float.compare(b.score, a.score);
            return c != 0 ? c : Integer.compare(a.doc, b.doc);
        });
        pool = new ScoreDoc[window.length];
        hits = new ScoreDoc[window.length];
        for (int i = 0; i < pool.length; i++) {
            pool[i] = new ScoreDoc(0, 0F);
        }
    }

    /**
     * Window for one op. ScoreDoc objects are reused between ops (the rescorer mutates their scores),
     * so the copy costs field writes, not allocation. Only the array order and the scores are reset.
     */
    public TopDocs topDocs() {
        for (int i = 0; i < window.length; i++) {
            final ScoreDoc src = window[i];
            final ScoreDoc hit = pool[i];
            hit.doc = src.doc;
            hit.score = src.score;
            hit.shardIndex = src.shardIndex;
            hits[i] = hit;
        }
        return new TopDocs(new TotalHits(hits.length, TotalHits.Relation.EQUAL_TO), hits);
    }

    /** Same field data class as {@code number} type `integer` in the mapping. */
    public static IndexFieldData<?> intGroupFieldData() {
        return new SortedNumericIndexFieldData(INDEX, GROUP_INT, IndexNumericFieldData.NumericType.INT);
    }

    /** Same field data class as a `keyword` mapping, without eager global ordinals (the plugin never uses them). */
    public static IndexFieldData<?> keywordGroupFieldData() {
        return new SortedSetOrdinalsIndexFieldData(
            IndexSettingsModule.newIndexSettings(INDEX, Settings.EMPTY),
            new IndexFieldDataCache.None(),
            GROUP_KW,
            CoreValuesSourceType.BYTES,
            new NoneCircuitBreakerService(),
            AbstractLeafOrdinalsFieldData.DEFAULT_SCRIPT_FUNCTION
        );
    }

    @Override
    public void close() throws IOException {
        reader.close();
        dir.close();
    }
}
