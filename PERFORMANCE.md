# GroupingMixupRescorer performance (es7.9 branch)

Port of the optimized rescorer from opensearch-grouping-mixup-rescorer to v0.4.1-es7.9.3.
Only `GroupingMixupRescorer.java` changed; builder, plugin and `Context` constructor are the same.

What changed: packed `long` sort keys instead of object comparators over `HashMap<Integer, ...>`,
dense int group ids (hppc `LongIntHashMap` for numbers, segment ordinals + `BytesRefHash` for keyword),
positions in one pass, cached boxed `_pos` values.

## Correctness

- `GroupingMixupRescorerTests` (unit, compares with `GroupingMixupRescorerLegacy`, a verbatim v0.4.1 copy,
  doc by doc with bit-identical scores): random indexes (int, long, double, keyword; missing, empty and
  multi-valued values; many segments; tied, zero and -0.0 scores); a group of 3000 hits (positions past the
  1024 boxed-position cache); windows 1, 2, n-1, n and > n; +Infinity from the script and NaN from 0 * Infinity;
  8 threads sharing the singleton rescorer.
- `GroupingMixupPainlessIT` (real Elasticsearch OSS 7.9.3 node): Painless decline scripts that read doc values
  of every hit (keep the top flagged hits, keep flagged hits together, square decline), 6000 docs, 3 shards,
  6 segments, keyword group with missing and empty values and a long group, windows 5000/1000/700/300/1,
  two rescorers in a chain. Every hit of every shard is checked bit-exactly against an
  independent model of the algorithm.
- Old `GroupingMixupRescorerIT` and `GroupingMixupExtFilterIT` still pass.
- Mutation check: four deliberate bugs (boxed-position cache cut at 1024, ascending score order, missing
  value as its own group, numeric first value instead of first-as-string) each fail at least two tests.

Run: `JAVA_HOME=<jdk 15> ./gradlew test integTest -Dtests.iters=3`.

### Known issue, also in v0.4.1

When the window is smaller than the collected hits, the hits below the window get `score -= delta`. In float
the first of them can end one ulp above the last rescored hit, which trips Elasticsearch's
`topdocs should be sorted after rescore` assertion (85 of 200 random runs, same count for v0.4.1 and the new
code). Production nodes run without `-ea`, so the effect there is a one-ulp misorder at the window edge.
`GroupingMixupPainlessIT` therefore keeps `size <= window`. Fix (not applied): clamp
`hit.score = Math.min(hit.score - deltaScore, minRescoredScore)`.

## JMH (JDK 15.0.10, 500k docs, 10 segments, `-prof gc`, cheapest decline script)

`./gradlew jmh -Pjmh.args="-prof gc"`; rescorer cost = impl - BASELINE, µs per rescore call (one shard).

| field | window | groups | v0.4.1 | new | speedup | alloc B/hit |
|---|---|---|---|---|---|---|
| int | 5000 | 1k | 3088 | 486 | 6.4x | 663 -> 51 |
| int | 5000 | 100k | 3121 | 576 | 5.5x | 694 -> 81 |
| int | 10000 | 1k | 6926 | 1065 | 6.6x | 680 -> 35 |
| int | 10000 | 100k | 7300 | 1233 | 6.0x | 716 -> 72 |
| keyword | 5000 | 1k | 3534 | 890 | 4.0x | 635 -> 77 |
| keyword | 5000 | 100k | 3855 | 999 | 3.9x | 1124 -> 133 |
| keyword | 10000 | 1k | 8139 | 1814 | 4.5x | 1097 -> 49 |
| keyword | 10000 | 100k | 7890 | 2110 | 3.8x | 682 -> 113 |

With a keyword group field and window 5000 the rescorer overhead drops by about 2.6..2.9 ms per shard.
A Painless decline script runs for every hit in both versions and is not part of this benchmark.
