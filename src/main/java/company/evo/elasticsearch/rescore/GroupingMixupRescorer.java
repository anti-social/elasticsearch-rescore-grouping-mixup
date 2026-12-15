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

import com.carrotsearch.hppc.LongIntHashMap;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.SortedNumericDocValues;
import org.apache.lucene.index.SortedSetDocValues;
import org.apache.lucene.search.Explanation;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.BytesRefHash;
import org.apache.lucene.util.NumericUtils;
import org.elasticsearch.index.fielddata.IndexFieldData;
import org.elasticsearch.index.fielddata.IndexNumericFieldData;
import org.elasticsearch.index.fielddata.IndexOrdinalsFieldData;
import org.elasticsearch.index.fielddata.LeafNumericFieldData;
import org.elasticsearch.index.fielddata.LeafOrdinalsFieldData;
import org.elasticsearch.index.fielddata.SortedBinaryDocValues;
import org.elasticsearch.index.fielddata.SortedNumericDoubleValues;
import org.elasticsearch.script.ScoreScript;
import org.elasticsearch.search.rescore.RescoreContext;
import org.elasticsearch.search.rescore.Rescorer;

import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Rescores every hit of the window by its position inside its group:
 * {@code new score = score * decline_script(_pos)}, where {@code _pos} is the rank of the hit inside its group
 * ordered by the original score descending, then by doc id ascending.
 *
 * Group equality is the same as comparing the first value of the bytes view of the field
 * ({@code IndexFieldData.getBytesValues()}): the smallest value of a multi-valued field, and documents without a value
 * form one group with the empty term. See PERFORMANCE.md for how the implementation keeps that while avoiding the
 * bytes view.
 */
public class GroupingMixupRescorer implements Rescorer {
    public static final String POSITION_PARAMETER_NAME = "_pos";

    static final GroupingMixupRescorer INSTANCE = new GroupingMixupRescorer();

    /** Used only when a score is NaN, which a packed sort key cannot order the same way. */
    private static final Comparator<ScoreDoc> SCORE_DOC_COMPARATOR = (a, b) -> {
        if (a.score > b.score) {
            return -1;
        }
        else if (a.score < b.score) {
            return 1;
        }
        return a.doc - b.doc;
    };

    /** Boxed positions are immutable, so one cache is shared by all searches. */
    private static final Double[] BOXED_POSITIONS = new Double[1024];
    static {
        for (int i = 0; i < BOXED_POSITIONS.length; i++) {
            BOXED_POSITIONS[i] = (double) i;
        }
    }

    @Override
    public TopDocs rescore(TopDocs topDocs, IndexSearcher searcher, RescoreContext rescoreContext)
            throws IOException
    {
        assert rescoreContext != null;
        if (topDocs == null || topDocs.totalHits.value == 0 || topDocs.scoreDocs.length == 0) {
            return topDocs;
        }

        final Context rescoreCtx = (Context) rescoreContext;

        final ScoreDoc[] hits = topDocs.scoreDocs;
        final int windowSize = Math.min(rescoreCtx.getWindowSize(), hits.length);
        if (windowSize <= 0) {
            return topDocs;
        }
        final List<LeafReaderContext> leaves = searcher.getIndexReader().leaves();

        // The window in doc id order. The index in this order (`r` below) is used as a doc id substitute:
        // it is monotonic in doc id, so it breaks score ties the same way the doc id does.
        final long[] keys = new long[windowSize];
        for (int i = 0; i < windowSize; i++) {
            keys[i] = ((long) hits[i].doc << 32) | i;
        }
        Arrays.sort(keys);
        final ScoreDoc[] byDoc = new ScoreDoc[windowSize];
        for (int r = 0; r < windowSize; r++) {
            byDoc[r] = hits[(int) keys[r]];
        }

        // Dense group id for every hit
        final int[] groupIds = new int[windowSize];
        final int numGroups = assignGroups(byDoc, leaves, rescoreCtx.groupingField, groupIds, keys);

        // Position of every hit inside its group: visit hits by score descending, doc ascending
        final int[] positions = new int[windowSize];
        final int[] groupSizes = new int[numGroups];
        if (packScoreKeys(byDoc, keys)) {
            Arrays.sort(keys);
            for (int i = 0; i < windowSize; i++) {
                final int r = (int) keys[i];
                positions[r] = groupSizes[groupIds[r]]++;
            }
        } else {
            final Integer[] order = new Integer[windowSize];
            for (int r = 0; r < windowSize; r++) {
                order[r] = r;
            }
            Arrays.sort(order, (a, b) -> SCORE_DOC_COMPARATOR.compare(byDoc[a], byDoc[b]));
            for (final int r : order) {
                positions[r] = groupSizes[groupIds[r]]++;
            }
        }

        // Execute the decline script in doc id order: `setDocument` must be called with increasing doc ids
        int leafIx = -1;
        int leafEndDoc = 0;
        int docBase = 0;
        ScoreScript declineScript = null;
        for (int r = 0; r < windowSize; r++) {
            final ScoreDoc hit = byDoc[r];
            if (hit.doc >= leafEndDoc) {
                LeafReaderContext leaf;
                do {
                    leaf = leaves.get(++leafIx);
                    leafEndDoc = leaf.docBase + leaf.reader().maxDoc();
                } while (hit.doc >= leafEndDoc);
                docBase = leaf.docBase;
                declineScript = rescoreCtx.declineScript.newInstance(leaf);
            }
            declineScript.setDocument(hit.doc - docBase);
            declineScript.getParams().put(POSITION_PARAMETER_NAME, boxedPosition(positions[r]));
            hit.score = hit.score * (float) declineScript.execute(null);
        }

        // Finally sort hits by new scores: score descending, doc ascending
        if (packScoreKeys(byDoc, keys)) {
            Arrays.sort(keys);
            for (int i = 0; i < windowSize; i++) {
                hits[i] = byDoc[(int) keys[i]];
            }
        } else {
            System.arraycopy(byDoc, 0, hits, 0, windowSize);
            Arrays.sort(hits, 0, windowSize, SCORE_DOC_COMPARATOR);
        }
        float minRescoredScore = hits[windowSize - 1].score;

        // Decrease scores for hits that were not rescored.
        // We must do that to satisfy elasticsearch's assertion
        if (hits.length > windowSize) {
            float maxNonRescoredScore = hits[windowSize].score;
            float deltaScore = maxNonRescoredScore - minRescoredScore;
            for (int i = windowSize; i < hits.length; i++) {
                ScoreDoc hit = hits[i];
                hit.score -= deltaScore;
            }
        }

        return new TopDocs(topDocs.totalHits, hits);
    }

    private static Double boxedPosition(int position) {
        return position < BOXED_POSITIONS.length ? BOXED_POSITIONS[position] : Double.valueOf(position);
    }

    /**
     * Fills {@code keys[r]} with {@code (score descending, r ascending)} packed into one long.
     * {@code -0.0} is the same as {@code 0.0}, as in {@link #SCORE_DOC_COMPARATOR}.
     *
     * @return false if a score is NaN: the comparator treats NaN as equal to every score, which is not a total order
     */
    private static boolean packScoreKeys(ScoreDoc[] byDoc, long[] keys) {
        for (int r = 0; r < byDoc.length; r++) {
            final float score = byDoc[r].score;
            if (Float.isNaN(score)) {
                return false;
            }
            final int sortable = NumericUtils.floatToSortableInt(score == 0F ? 0F : score);
            keys[r] = ((long) ~sortable << 32) | r;
        }
        return true;
    }

    /**
     * Assigns a dense group id to every hit. Hits must be in doc id order.
     *
     * @param scratch a buffer of at least {@code byDoc.length} longs
     * @return the number of groups
     */
    static int assignGroups(
        ScoreDoc[] byDoc, List<LeafReaderContext> leaves, IndexFieldData<?> fieldData, int[] groupIds, long[] scratch
    ) throws IOException {
        if (fieldData instanceof IndexNumericFieldData && hasExactNumericKey((IndexNumericFieldData) fieldData)) {
            return assignNumericGroups(byDoc, leaves, (IndexNumericFieldData) fieldData, groupIds);
        }
        final BytesRefHash groups = new BytesRefHash();
        int from = 0;
        int leafIx = 0;
        while (from < byDoc.length) {
            LeafReaderContext leaf = leaves.get(leafIx);
            int leafEndDoc = leaf.docBase + leaf.reader().maxDoc();
            while (byDoc[from].doc >= leafEndDoc) {
                leaf = leaves.get(++leafIx);
                leafEndDoc = leaf.docBase + leaf.reader().maxDoc();
            }
            int to = from;
            while (to < byDoc.length && byDoc[to].doc < leafEndDoc) {
                to++;
            }
            if (fieldData instanceof IndexOrdinalsFieldData) {
                final SortedSetDocValues ordinals = ((LeafOrdinalsFieldData) fieldData.load(leaf)).getOrdinalsValues();
                if (ordinals.getValueCount() <= Integer.MAX_VALUE) {
                    assignOrdinalGroups(byDoc, from, to, leaf.docBase, ordinals, groups, groupIds, scratch);
                } else {
                    assignBytesGroups(byDoc, from, to, leaf.docBase, fieldData.load(leaf).getBytesValues(), groups, groupIds);
                }
            } else {
                assignBytesGroups(byDoc, from, to, leaf.docBase, fieldData.load(leaf).getBytesValues(), groups, groupIds);
            }
            from = to;
            leafIx++;
        }
        return groups.size();
    }

    /**
     * Numeric types whose bytes view is {@code Long.toString} or {@code Double.toString} of the same value that
     * {@code getLongValues()} / {@code getDoubleValues()} return, so equal keys mean equal strings and vice versa.
     * {@code date_nanos} and {@code boolean} keep the bytes path.
     */
    private static boolean hasExactNumericKey(IndexNumericFieldData fieldData) {
        switch (fieldData.getNumericType()) {
            case BYTE:
            case SHORT:
            case INT:
            case LONG:
            case DATE:
            case HALF_FLOAT:
            case FLOAT:
            case DOUBLE:
                return true;
            default:
                return false;
        }
    }

    private static int assignNumericGroups(
        ScoreDoc[] byDoc, List<LeafReaderContext> leaves, IndexNumericFieldData fieldData, int[] groupIds
    ) throws IOException {
        final boolean floatingPoint = fieldData.getNumericType().isFloatingPoint();
        final LongIntHashMap groups = new LongIntHashMap();
        int numGroups = 0;
        int missingGroup = -1;

        int leafIx = -1;
        int leafEndDoc = 0;
        int docBase = 0;
        SortedNumericDocValues longValues = null;
        SortedNumericDoubleValues doubleValues = null;
        for (int r = 0; r < byDoc.length; r++) {
            final int doc = byDoc[r].doc;
            if (doc >= leafEndDoc) {
                LeafReaderContext leaf;
                do {
                    leaf = leaves.get(++leafIx);
                    leafEndDoc = leaf.docBase + leaf.reader().maxDoc();
                } while (doc >= leafEndDoc);
                docBase = leaf.docBase;
                final LeafNumericFieldData leafData = fieldData.load(leaf);
                if (floatingPoint) {
                    doubleValues = leafData.getDoubleValues();
                } else {
                    longValues = leafData.getLongValues();
                }
            }
            final long key;
            final boolean exists;
            if (floatingPoint) {
                exists = doubleValues.advanceExact(doc - docBase);
                // doubleToLongBits makes all NaNs one key, as Double.toString makes them one string
                key = exists ? Double.doubleToLongBits(firstDoubleAsString(doubleValues)) : 0;
            } else {
                exists = longValues.advanceExact(doc - docBase);
                key = exists ? firstLongAsString(longValues) : 0;
            }
            if (!exists) {
                if (missingGroup < 0) {
                    missingGroup = numGroups++;
                }
                groupIds[r] = missingGroup;
                continue;
            }
            int group = groups.getOrDefault(key, -1);
            if (group < 0) {
                group = numGroups++;
                groups.put(key, group);
            }
            groupIds[r] = group;
        }
        return numGroups;
    }

    /**
     * The bytes view of a numeric field ({@code FieldData.toString}) sorts the values of a document as strings, so the
     * group of a multi-valued document is its lexicographically smallest value ({@code [9, 10]} gives {@code "10"}),
     * not the numeric minimum. Kept for compatibility; single-valued documents take the fast path.
     */
    private static long firstLongAsString(SortedNumericDocValues values) throws IOException {
        long first = values.nextValue();
        final int count = values.docValueCount();
        if (count > 1) {
            String firstString = Long.toString(first);
            for (int i = 1; i < count; i++) {
                final long value = values.nextValue();
                final String string = Long.toString(value);
                if (new BytesRef(string).compareTo(new BytesRef(firstString)) < 0) {
                    first = value;
                    firstString = string;
                }
            }
        }
        return first;
    }

    /** See {@link #firstLongAsString}. */
    private static double firstDoubleAsString(SortedNumericDoubleValues values) throws IOException {
        double first = values.nextValue();
        final int count = values.docValueCount();
        if (count > 1) {
            String firstString = Double.toString(first);
            for (int i = 1; i < count; i++) {
                final double value = values.nextValue();
                final String string = Double.toString(value);
                if (new BytesRef(string).compareTo(new BytesRef(firstString)) < 0) {
                    first = value;
                    firstString = string;
                }
            }
        }
        return first;
    }

    /**
     * Segment ordinals are visited in increasing order, so the terms dictionary decodes every block once
     * and every distinct term is hashed once, instead of a random {@code lookupOrd} for every hit.
     */
    private static void assignOrdinalGroups(
        ScoreDoc[] byDoc, int from, int to, int docBase, SortedSetDocValues ordinals,
        BytesRefHash groups, int[] groupIds, long[] scratch
    ) throws IOException {
        int n = 0;
        for (int r = from; r < to; r++) {
            if (ordinals.advanceExact(byDoc[r].doc - docBase)) {
                // ordinals of a document are returned in increasing order, the first one is the smallest term
                scratch[n++] = (ordinals.nextOrd() << 32) | r;
            } else {
                groupIds[r] = groupId(groups, new BytesRef());
            }
        }
        Arrays.sort(scratch, 0, n);
        long prevOrd = -1;
        int group = -1;
        for (int i = 0; i < n; i++) {
            final long ord = scratch[i] >>> 32;
            if (ord != prevOrd) {
                group = groupId(groups, ordinals.lookupOrd(ord));
                prevOrd = ord;
            }
            groupIds[(int) scratch[i]] = group;
        }
    }

    private static void assignBytesGroups(
        ScoreDoc[] byDoc, int from, int to, int docBase, SortedBinaryDocValues values,
        BytesRefHash groups, int[] groupIds
    ) throws IOException {
        final BytesRef missing = new BytesRef();
        for (int r = from; r < to; r++) {
            final BytesRef value = values.advanceExact(byDoc[r].doc - docBase) ? values.nextValue() : missing;
            groupIds[r] = groupId(groups, value);
        }
    }

    private static int groupId(BytesRefHash groups, BytesRef value) {
        final int id = groups.add(value);
        return id >= 0 ? id : -id - 1;
    }

    @Override
    public Explanation explain(int topLevelDocId, IndexSearcher searcher, RescoreContext rescoreContext,
                               Explanation sourceExplanation) {
        // We cannot explain new scores because we only have single document at this point
        return sourceExplanation;
    }

    static class Context extends RescoreContext {
        private final IndexFieldData<?> groupingField;
        private final ScoreScript.LeafFactory declineScript;

        Context(int windowSize, IndexFieldData<?> groupingField, ScoreScript.LeafFactory declineScript) {
            super(windowSize, GroupingMixupRescorer.INSTANCE);
            this.groupingField = groupingField;
            this.declineScript = declineScript;
        }

        IndexFieldData<?> groupingField() {
            return groupingField;
        }

        ScoreScript.LeafFactory declineScript() {
            return declineScript;
        }
    }
}
