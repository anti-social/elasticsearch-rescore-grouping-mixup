/*
 * Licensed to Elasticsearch under one or more contributor
 * license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright
 * ownership. Elasticsearch licenses this file to you under
 * the Apache License, Version 2.0 (the "License"); you may
 * not use this file except in compliance with the License.
 * You may obtain a copy of the License at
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

import org.elasticsearch.action.bulk.BulkRequestBuilder;
import org.elasticsearch.action.search.SearchRequestBuilder;
import org.elasticsearch.action.search.SearchResponse;
import org.elasticsearch.action.support.WriteRequest;
import org.elasticsearch.common.lucene.search.function.FieldValueFactorFunction;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.index.query.functionscore.FieldValueFactorFunctionBuilder;
import org.elasticsearch.script.Script;
import org.elasticsearch.script.ScriptType;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.test.ESIntegTestCase;
import org.junit.Before;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.elasticsearch.cluster.metadata.IndexMetadata.SETTING_NUMBER_OF_REPLICAS;
import static org.elasticsearch.cluster.metadata.IndexMetadata.SETTING_NUMBER_OF_SHARDS;
import static org.elasticsearch.common.xcontent.XContentFactory.jsonBuilder;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertAcked;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertNoFailures;

/**
 * Runs the rescorer with Painless decline scripts on a real Elasticsearch 7.9.3 node, and checks every hit
 * against an independent model of the algorithm ({@link #expected}).
 *
 * <ul>
 *   <li>The decline scripts read doc values of every hit, so the rescorer must call {@code setDocument}
 *   in increasing doc order.</li>
 *   <li>Several shards, several segments per shard, a keyword group field with missing and empty values
 *   and a long one.</li>
 *   <li>Window bigger and smaller than the number of hits on a shard, and two rescorers in a chain
 *   (by seller, then by category).</li>
 * </ul>
 *
 * The rescorer runs per shard on that shard's top window, so each shard is checked separately
 * with {@code preference=_shards:N}. The request size never exceeds the window, as on the first result pages,
 * so the shard returns no hits below the window: the score shift for those hits can break Elasticsearch's
 * "topdocs should be sorted after rescore" assertion by one ulp (in v0.4.1 as well), and test nodes run with -ea.
 * That shift is checked against the v0.4.1 code in {@code GroupingMixupRescorerTests}. Scores must be bit-identical: the model does the same float and double
 * arithmetic as the rescorer and Painless.
 */
@ESIntegTestCase.ClusterScope(scope = ESIntegTestCase.Scope.SUITE)
public class GroupingMixupPainlessIT extends ESIntegTestCase {
    private static final String INDEX = "painless_rescore";
    private static final int NUM_SHARDS = 3;
    private static final int NUM_DOCS = 6000;
    private static final int NUM_SEGMENT_BATCHES = 6;

    private static final String KEEP_TOP_FLAGGED =
        "if (params._pos < params.keep_top) {\n" +
        "    def flag = doc[params.flag_field];\n" +
        "    if (flag.size() > 0 && Math.abs(flag.value) > 0) {\n" +
        "        return 1.0;\n" +
        "    }\n" +
        "}\n" +
        "return 0.5 + 1.0 / (params._pos + 2.0);";

    private static final String KEEP_FLAGGED_TOGETHER =
        "if (params._pos < params.keep_top) {\n" +
        "    def flag = doc[params.flag_field];\n" +
        "    if (flag.size() > 0 && Math.abs(flag.value) > 0) {\n" +
        "        return 1.0;\n" +
        "    }\n" +
        "    return params.slope_param * params._pos + 1.0;\n" +
        "}\n" +
        "return params.stretch_param / params._pos + 0.01;";

    private static final String SQUARE_DECLINE =
        "return 0.5 + 1.0 / (params._pos * params._pos + 2.0);";

    private static final double SLOPE = -0.102941;
    private static final double STRETCH = 2.312944;

    /** One indexed document, as the model sees it. */
    private static final class Doc {
        final String id;
        final String seller;    // null = missing
        final Long brand;       // null = missing
        final int category;
        final float flag;       // 0 = not flagged
        final float base;       // the query score

        Doc(String id, String seller, Long brand, int category, float flag, float base) {
            this.id = id;
            this.seller = seller;
            this.brand = brand;
            this.category = category;
            this.flag = flag;
            this.base = base;
        }
    }

    private interface Decline {
        double apply(Doc doc, int pos);
    }

    private static final class Step {
        final GroupingMixupRescorerBuilder builder;
        final int window;
        final java.util.function.Function<Doc, String> group;
        final Decline decline;

        Step(GroupingMixupRescorerBuilder builder, int window,
             java.util.function.Function<Doc, String> group, Decline decline) {
            this.builder = builder;
            this.window = window;
            this.group = group;
            this.decline = decline;
            builder.windowSize(window);
        }
    }

    private static Map<String, Doc> docs;

    @Before
    public void indexDocuments() throws Exception {
        if (docs != null && indexExists(INDEX)) {
            return;
        }
        docs = new HashMap<>();
        assertAcked(prepareCreate(INDEX)
            .setSettings(Settings.builder()
                .put(SETTING_NUMBER_OF_SHARDS, NUM_SHARDS)
                .put(SETTING_NUMBER_OF_REPLICAS, 0)
                .put("index.max_result_window", 20_000)
                // keep the segments: the rescorer walks leaves, merges would hide that
                .put("index.merge.policy.segments_per_tier", 100)
                .put("index.merge.policy.max_merge_at_once", 100))
            .addMapping("_doc", jsonBuilder()
                .startObject().startObject("_doc").startObject("properties")
                .startObject("seller_id").field("type", "keyword").endObject()
                .startObject("brand_id").field("type", "long").endObject()
                .startObject("category_id").field("type", "integer").endObject()
                .startObject("flag").field("type", "float").endObject()
                .startObject("base").field("type", "float").endObject()
                .endObject().endObject().endObject()));
        ensureGreen(INDEX);

        final Random random = new Random(0xC0FFEEL);
        final Set<Float> usedBases = new HashSet<>();
        int id = 0;
        for (int batch = 0; batch < NUM_SEGMENT_BATCHES; batch++) {
            final BulkRequestBuilder bulk = client().prepareBulk();
            for (int i = 0; i < NUM_DOCS / NUM_SEGMENT_BATCHES; i++, id++) {
                final double r = random.nextDouble();
                // a few big sellers and a long tail
                final String seller = r < 0.04 ? null
                    : r < 0.06 ? ""
                    : Integer.toString(random.nextDouble() < 0.5 ? random.nextInt(20) : random.nextInt(3000));
                final Long brand = random.nextDouble() < 0.05 ? null : (long) random.nextInt(400) * 1_000_000_007L;
                final int category = random.nextInt(60);
                final float flag = random.nextDouble() < 0.15 ? 0.5F + random.nextFloat() : 0F;
                float base;
                do {
                    base = 0.01F + random.nextFloat() * 100F;  // distinct, so the query order has no ties
                } while (!usedBases.add(base));
                final Doc doc = new Doc(Integer.toString(id), seller, brand, category, flag, base);
                docs.put(doc.id, doc);

                final var source = jsonBuilder().startObject();
                if (seller != null) {
                    source.field("seller_id", seller);
                }
                if (brand != null) {
                    source.field("brand_id", brand);
                }
                source.field("category_id", category).field("base", base);
                if (flag != 0F || random.nextBoolean()) {
                    source.field("flag", flag);  // flagged docs and some explicit zeros; the rest have no value
                }
                bulk.add(client().prepareIndex(INDEX, "_doc", doc.id).setSource(source.endObject()));
            }
            bulk.setRefreshPolicy(WriteRequest.RefreshPolicy.IMMEDIATE);
            assertNoFailures(bulk.get());
        }
    }

    public void testKeepTopFlaggedBySeller() {
        for (int window : new int[] {5000, 1000, 300, 1}) {
            check("keep_top window=" + window, List.of(keepTopStep(window, 5)));
        }
    }

    public void testKeepFlaggedTogether() {
        for (int window : new int[] {5000, 700}) {
            check("keep_together window=" + window, List.of(keepTogetherStep(window, 5)));
        }
    }

    public void testRescoreByNumericGroup() {
        final Map<String, Object> params = Map.of("keep_top", 3, "flag_field", "flag");
        final Step step = new Step(
            new GroupingMixupRescorerBuilder("brand_id", painless(KEEP_TOP_FLAGGED, params)),
            5000,
            d -> d.brand == null ? "" : Long.toString(d.brand),
            (d, pos) -> keepTopFlagged(d, pos, 3)
        );
        check("long group", List.of(step));
    }

    public void testChainedSellerThenCategory() {
        final Step category = new Step(
            new GroupingMixupRescorerBuilder("category_id", painless(SQUARE_DECLINE, Map.of())),
            5000,
            d -> Integer.toString(d.category),
            (d, pos) -> 0.5 + 1.0 / ((double) pos * pos + 2.0)
        );
        check("chain", List.of(keepTopStep(5000, 5), category));
        check("chain small windows", List.of(keepTopStep(400, 5), new Step(
            new GroupingMixupRescorerBuilder("category_id", painless(SQUARE_DECLINE, Map.of())),
            400,
            d -> Integer.toString(d.category),
            (d, pos) -> 0.5 + 1.0 / ((double) pos * pos + 2.0)
        )));
    }

    private static Step keepTopStep(int window, int count) {
        return new Step(
            new GroupingMixupRescorerBuilder("seller_id",
                painless(KEEP_TOP_FLAGGED, Map.of("keep_top", count, "flag_field", "flag"))),
            window,
            d -> d.seller == null ? "" : d.seller,
            (d, pos) -> keepTopFlagged(d, pos, count)
        );
    }

    private static Step keepTogetherStep(int window, int keepTop) {
        return new Step(
            new GroupingMixupRescorerBuilder("seller_id", painless(KEEP_FLAGGED_TOGETHER, Map.of(
                "keep_top", keepTop, "slope_param", SLOPE, "stretch_param", STRETCH, "flag_field", "flag"))),
            window,
            d -> d.seller == null ? "" : d.seller,
            (d, pos) -> {
                if (pos < keepTop) {
                    if (Math.abs(d.flag) > 0) {
                        return 1.0;
                    }
                    return SLOPE * pos + 1.0;
                }
                return STRETCH / pos + 0.01;
            }
        );
    }

    private static double keepTopFlagged(Doc d, int pos, int count) {
        if (pos < count && Math.abs(d.flag) > 0) {
            return 1.0;
        }
        return 0.5 + 1.0 / (pos + 2.0);
    }

    private static Script painless(String source, Map<String, Object> params) {
        return new Script(ScriptType.INLINE, "painless", source, params);
    }

    private SearchRequestBuilder baseSearch(int shard, int size) {
        return client().prepareSearch(INDEX)
            .setPreference("_shards:" + shard)
            .setSize(size)
            .setFetchSource(false)
            .setQuery(QueryBuilders.functionScoreQuery(
                QueryBuilders.matchAllQuery(),
                new FieldValueFactorFunctionBuilder("base").modifier(FieldValueFactorFunction.Modifier.NONE)
            ).boostMode(org.elasticsearch.common.lucene.search.function.CombineFunction.REPLACE));
    }

    private void check(String name, List<Step> steps) {
        int checkedHits = 0;
        for (int shard = 0; shard < NUM_SHARDS; shard++) {
            // the shard's documents in query order
            final SearchResponse plain = baseSearch(shard, 20_000).get();
            assertNoFailures(plain);
            final List<Doc> shardDocs = new ArrayList<>();
            final List<Float> scores = new ArrayList<>();
            for (SearchHit hit : plain.getHits().getHits()) {
                final Doc doc = docs.get(hit.getId());
                assertEquals("query score of " + hit.getId(), doc.base, hit.getScore(), 0F);
                shardDocs.add(doc);
                scores.add(hit.getScore());
            }
            assertTrue("shard " + shard + " is empty", shardDocs.size() > 100);

            // the shard collects max(size, window) hits; with size <= window every collected hit is rescored
            int size = shardDocs.size();
            for (Step step : steps) {
                size = Math.min(size, step.window);
            }
            final SearchRequestBuilder request = baseSearch(shard, size);
            for (Step step : steps) {
                request.addRescorer(step.builder);
            }
            final SearchResponse resp = request.get();
            assertNoFailures(resp);

            // QueryPhase collects max(size, every rescore window) hits on the shard
            int maxWindow = size;
            for (Step step : steps) {
                maxWindow = Math.max(maxWindow, step.window);
            }
            final int collected = Math.min(shardDocs.size(), maxWindow);
            final Map<String, Float> expectedScores = expected(
                shardDocs.subList(0, collected), scores.subList(0, collected), steps);
            final SearchHit[] hits = resp.getHits().getHits();
            assertEquals(name + " shard " + shard + " hit count", size, hits.length);
            float prev = Float.POSITIVE_INFINITY;
            for (int i = 0; i < hits.length; i++) {
                final SearchHit hit = hits[i];
                final Float wantBoxed = expectedScores.get(hit.getId());
                assertNotNull(name + " shard " + shard + " unexpected doc " + hit.getId() + " at " + i, wantBoxed);
                final float want = wantBoxed;
                assertEquals(
                    name + " shard " + shard + " doc " + hit.getId() + " at " + i + ": want " + want + " got " + hit.getScore(),
                    Float.floatToIntBits(want), Float.floatToIntBits(hit.getScore())
                );
                assertTrue(name + " hits must be sorted by score at " + i, hit.getScore() <= prev);
                prev = hit.getScore();
            }
            checkedHits += hits.length;
        }
        assertTrue(name + " no hits checked", checkedHits > 0);
    }

    /**
     * The model: for each rescorer in turn, take the top {@code window} hits, number the hits of every group by score
     * (descending), multiply each score by the decline script, re-sort, and shift the scores of the hits below the
     * window so they stay under the rescored ones. Query scores are distinct, so doc id tie-breaks never matter.
     */
    private static Map<String, Float> expected(List<Doc> shardDocs, List<Float> queryScores, List<Step> steps) {
        List<Doc> order = new ArrayList<>(shardDocs);
        final Map<String, Float> score = new HashMap<>();
        for (int i = 0; i < shardDocs.size(); i++) {
            score.put(shardDocs.get(i).id, queryScores.get(i));
        }
        for (Step step : steps) {
            final int window = Math.min(step.window, order.size());
            final Map<String, Integer> nextPos = new HashMap<>();
            final List<Doc> rescored = new ArrayList<>(order.subList(0, window));
            for (Doc d : rescored) {
                final int pos = nextPos.merge(step.group.apply(d), 1, Integer::sum) - 1;
                score.put(d.id, score.get(d.id) * (float) step.decline.apply(d, pos));
            }
            rescored.sort((a, b) -> Float.compare(score.get(b.id), score.get(a.id)));
            final List<Doc> rest = new ArrayList<>(order.subList(window, order.size()));
            if (!rest.isEmpty()) {
                final float delta = score.get(rest.get(0).id) - score.get(rescored.get(window - 1).id);
                for (Doc d : rest) {
                    score.put(d.id, score.get(d.id) - delta);
                }
            }
            order = new ArrayList<>(rescored);
            order.addAll(rest);
        }
        return score;
    }

}
