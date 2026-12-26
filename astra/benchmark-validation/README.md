# V2 benchmark validation status

**Both v2 suites are accepted.** The source checkout and the indexed inventory
agree on JavaParser commit `6b7c17ec4b97509f36a88e651f6c95272164227c`.
The commit exists in the upstream repository and is checked out with a clean
tracked working tree at `/tmp/javaparser-v2`.

The matched Lucene inventory is `data/sparse-index/jpAftGraphImpl`, generation
`gen_1797447600696_abe5fc6b9c5e4f4390bc7bd8190d9b64`, with 19,640 live
documents and the same recorded revision.

| Suite | Queries | Judgments | Source errors | Inventory errors | Accepted |
| --- | ---: | ---: | ---: | ---: | --- |
| default-v2 | 50 | 138 | 0 | 0 | Yes |
| structural-v2 | 30 | 204 | 0 | 0 | Yes |

The [machine-readable validation results](v2-validation-results.json) record both
suite results. The offline validator exited with status 0. Every active
judgment is source-valid and reachable in the matched inventory.

## Legacy pin and annotation corrections

The legacy SHA `d8c5f6e80b435b6dfaa79148db9d6d34bbf37c68` is unavailable
upstream. A Git fetch returned `not our ref` and the GitHub commit API returned
HTTP 422. The v1 JSON files, including their legacy revision metadata, are
byte-identical to the originals.

The v2 suites use repository-relative paths, declaration kinds, actual nested
owners, exact parser-emitted erased callable identity keys, and source line
ranges derived from the new pinned checkout. The source and index use the same
identity-key spelling. Types resolved through wildcard imports may retain a
simple type spelling in these keys.

- Q38 uses the production `com.github.javaparser.resolution.TypeSolver` interface,
  its type-resolution methods, and the CombinedTypeSolver delegation and cache
  implementation.
- S06 labels GenericVisitor as the anchor and all eight verified implementations
  as answers, including GenericListVisitorAdapter and GenericVisitorWithDefaults.
- S23 identifies `LexicalPreservingPrinter.Observer` by its actual nested owner
  and includes the concrete property, list-change, and list-replacement methods.
- Relationship targets use ANCHOR roles, and verified callers or implementations
  use ANSWER roles. Direct lookup and implementation evidence uses ANSWER.

[Legacy migration notes](legacy-migration-notes.json) explicitly record
source-valid legacy items without independent indexed chunks, including the
historical TypeSolver test snapshot and anonymous ParserConfiguration callbacks.
They also record replacements for generated or incorrect legacy declarations.
The anonymous callbacks are represented by their indexed enclosing constructor.

## Regression evidence

The JDK 21 Maven tests exercise canonical matching, evidence roles, ranking
cutoffs, failure-inclusive aggregation, candidate input caps, and parser/converter
fixtures. The stabilized benchmark validation test uses a constructed corpus.
Those fixture tests are regression evidence. The acceptance result above comes
from the actual pinned checkout and existing indexed generation.

`./mvnw -B clean verify` completed successfully under Temurin JDK 21.0.13.1
with 995 tests reported, 978 passed, 17 skipped, 0 failures and 0 errors.

## Offline validator usage

From the Maven module, after compiling with JDK 21:

```bash
./mvnw -q dependency:build-classpath -Dmdep.outputFile=target/benchmark-validation-classpath.txt
java -cp "target/classes:$(cat target/benchmark-validation-classpath.txt)" \
  com.shravan.jcode_intelligence.service.BenchmarkV2Validator \
  /tmp/javaparser-v2 data/sparse-index/jpAftGraphImpl \
  benchmark-validation/v2-validation-results.json \
  src/main/resources/benchmarks/default-v2.json \
  src/main/resources/benchmarks/structural-v2.json
```

The validator verifies the source checkout revision and indexed generation's
recorded revision before checking annotations. Pass a generation directory
directly to validate that immutable generation explicitly.
