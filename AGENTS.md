# Engineering guide for ASTra

## Strict Git and workflow guardrails

- **Never create, switch, or delete branches** on your own. This includes `git checkout -b`, `git switch -c`, and branch creation or deletion with `git branch`. Work strictly on the currently checked-out branch unless the user explicitly instructs otherwise.
- **Never commit** (`git commit`, `git commit --amend`) unless the user explicitly asks. Leave verified changes in the working tree for review.
- **Never push** (`git push`, including force-push), unless the user explicitly instructs you to push in the current turn.
- **Never run remote or history-rewriting Git commands** such as `git fetch`, `git pull`, `git rebase`, or `git reset --hard` unless explicitly requested.
- **Never start external services unless explicitly requested.** If live tests need them, ask the author for a preferred environment or explicit permission first. This includes starting Docker, pulling images, launching containers, starting PostgreSQL, enabling pgvector, starting Ollama, downloading or loading `nomic-embed-text`, and running the full Spring Boot server.
- **Never edit or commit local untracked files** in `astra/data/`, `.idea/`, or at `astra/src/main/resources/application.properties`. Put shareable defaults in `astra/src/main/resources/application-example.properties` and keep secrets out of fixtures and logs.

## Project and local workflow

ASTra indexes Java repositories, retrieves code and call evidence, and answers questions with source citations. The Spring Boot API and terminal client share a Maven module. PostgreSQL with pgvector stores vectors and relational state. Lucene backs sparse retrieval. JavaParser supplies syntax and symbol analysis. Python tools compare exported benchmark runs offline.

Check `astra/pom.xml` before changing dependencies. The build targets Java 21, Spring Boot 4.2.1, Spring AI 2.1.1, Lucene 10.6.1, and JavaParser symbol solver 3.29.0. CI uses JDK 21. Use the Maven wrapper with a populated local cache for offline work.

Run from the repository root. The first command uses the local offline selection. CI generates duration-balanced includes with SurefireTestShardGenerator and runs Maven verify for each shard on Ubuntu and Windows. It has no literal three-class exclusion flag.

```bash
./astra/mvnw -B -o -Daether.syncContext.named.factory=noop -f astra/pom.xml clean test -Dtest='!AstraApplicationTests,!CloneInstrumentTest,!EndToEndVerificationTest'
./astra/mvnw -B -o -Daether.syncContext.named.factory=noop -f astra/pom.xml test -Dtest=IndexControllerTest
./astra/mvnw -B -o -Daether.syncContext.named.factory=noop -f astra/pom.xml test -Dtest=OpenApiSpecSyncTest
(cd astra && ./mvnw -B -o -Daether.syncContext.named.factory=noop test -Dtest=OpenApiSpecSyncTest)
bash -n bin/astra.sh
python3 -m compileall eval
python3 -m unittest discover -s eval -p 'test_*.py' -v
```

Use `bin/astra.sh` or `bin\astra.bat` to launch the CLI against a configured backend. The wrapper forwards arguments to the module launcher. See [local setup](docs/local-setup.md) for prerequisites.

## Directory contract

- `astra/` owns the Maven build, wrapper, application sources, resources and tests. Keep Java changes within its existing source sets.
- `bin/` contains user-facing launchers. Resolve the checkout from the script directory, preserve argument boundaries and retain executable shell modes.
- `docs/openapi.yaml` is the generated API contract. Maintain design and lifecycle explanations in `docs/implementation.md`. Keep benchmark definitions, provenance and inventory exclusions under `docs/benchmarks/`. Preserve pinned dataset revisions and relative links.
- `eval/` holds Python analysis, manifest verification and tests. BenchmarkCommand searches here from the repository or module working directory.
- `.github/` owns workflow definitions. Update path filters, discovery and shard inputs when relocating files.

## Where does my new class go?

Begin under `astra/src/main/java/com/shravan/astra`. Identify the boundary the code owns, then check its imports against neighboring types. Use the narrowest existing package. Consult the corresponding test tree before creating a directory.

1. Does it cross HTTP? Put binding types in DTO packages and transport logic in controllers. Is it a terminal command? Use the CLI packages.
2. Does it persist or hydrate data? Choose the repository for relational work or the existing sparse store for Lucene.
3. Does it describe data independent of orchestration? Choose the domain model. Does it coordinate work? Choose the relevant service subpackage.
4. Does it parse Java, build a graph, or assemble a model prompt? Follow the subsystem map below. Extract a shared utility only when both callers can depend on it without a cycle.

### Application boundaries

- Keep the root for AstraApplication and bootstrapping. Use `config` for bean wiring, configuration properties, CORS and OpenAPI configuration. Keep JDBC, SQL, schema setup and index initializers in `repository`, including startup runners and bulk writers. Keep SQL out of services and configuration.
- `controller` maps routes, validates inputs and delegates. Put request bodies and input options in `dto/request`, output payloads and reports in `dto/response`. Keep service packages free of HTTP payload declarations. Never add imports from `service.*` to `dto.*`. AblationReport and existing benchmark DTOs have legacy service references. Do not expand those dependencies. Preserve existing serialized fields, null handling, defaults and simple schema names.
- `converter` translates representations such as chunks to Spring AI documents. `exception` owns domain exceptions and GlobalExceptionHandler. Map failures explicitly to the established HTTP status and error body.
- Reserve the `model/` root for CodeChunk and ChunkType, shared across layers. Put architecture context and component roles in `model/architecture`, benchmark definitions and judgments in `model/benchmark`, call sites and call targets in `model/calls`, metadata projections in `model/enrichment`, and graph values and traversal results in `model/graph`.
- Use `model/indexing` for embedded records and indexing statistics. Use `model/retrieval` for intent, strategy, structural plans, qualified query targets and attribution from retrieved chunks to supporting citations. Keep extraction and orchestration in graph and service packages.
- `parser` owns parsing, workspace fingerprints, chunking, metadata, budgets and summaries. `parser/spi` defines extension contracts. `graph` extracts graphs and coordinates staging and publication. `llm` owns prompt construction, model communication and response formatting. `util` holds shared helpers such as RepoPathUtils and build utilities.

### Services

The `service` root contains ChatService, GitService, IndexingService, RepositoryManagementService and RetrievalService. Keep their concrete orchestration in `service/impl`.

- `architecture` analyzes structure and builds architecture context. `calls` resolves call targets and coordinates call lookup. `classification` owns classification workflows.
- `embedding` handles batch workers, submission queues and settlement. `indexing` owns repository concurrency and parser runs. `streaming` coordinates bounded streaming pipelines. `enrichment` owns recovery, provenance reconciliation and enrichment workflows.
- `evaluation` owns dataset providers, suite validation, benchmark execution and metrics. Use `evaluation/ablation` for experiment arms and runners, `evaluation/citation` for citation and location validation and `evaluation/generation` for generated-answer assessment.
- `retrieval` handles intent, strategy selection, symbols, graph evidence, structural planning and ranking. Keep StructuralEvidenceAssessment package-private. `reranking` owns reusable reranking strategies and model-specific implementations.

### Sparse search and terminal client

Use `sparse/analyzer` for token analysis, `sparse/fusion` for rank fusion, `sparse/mapper` for document mapping, `sparse/query` for query construction and `sparse/store` for Lucene generations and call-site indexes.

Keep CLI startup in `cli`, HTTP calls in `cli/client`, command handlers in `cli/commands`, input parsing and dispatch in `cli/shell`, display in `cli/ui` and terminal-specific helpers in `cli/util`. Never import CLI classes from server code, including controllers, services, repositories, graph, LLM, parser and sparse packages. Share path normalization through RepoPathUtils. Remove empty placeholders after checking references. Never add stub classes to reserve names.

## Implementation conventions

Read a production neighbor, its test and a caller before editing. Match local four-space indentation, import groups, explicit constructors and naming. Inject dependencies through constructors into private final fields. Avoid field injection and introducing Lombok for generated boilerplate. Use records for immutable payloads and values where siblings do. Defensively copy mutable components when ownership changes. Preserve Jackson annotations, compact constructor checks and overload defaults. Follow the existing mix of Spring and Jackson types in the file.

Use names such as IndexController, ChatService and ChatServiceImpl, CodeGraphStore, PgVectorBulkWriter, Stage1ChunkHydrator, ChatRequest, ChatResponse, QueryBenchmarkResultDTO, EmbeddingQueueConfig and BenchmarkCommand. Use the specific operation in a method name. Keep exception handling consistent with GlobalExceptionHandler. Preserve user-facing messages and distinguish validation failures, conflicts and unavailable dependencies.

Guard concurrent repository changes with RepositoryConcurrencyManager. Bound queues, fan-out and retry work. Preserve job settlement barriers before cleanup, propagate cancellation and restore interrupt status where applicable. Close streams and workers on every exit. Respect repository and generation boundaries. Publish complete generations atomically and discard failed staging work. Maintain deterministic tie breakers for equal scores. Report degraded search and fallback reasons explicitly. Never silently swallow an exception.

For Python, follow the adjacent module's imports, snake_case, argparse options and deterministic ordering. Resolve checkout-relative paths with `Path(__file__).resolve()`. For a file directly in `eval/tests/`, `Path(__file__).resolve().parents[1]` is `eval/` and `parents[2]` is the repository root. Honor caller-provided input paths. Use temporary directories in unittest fixtures. Keep logs, CLI output, code, documentation and commit messages concise, technical and free of emojis.

## Documentation and API contracts

Write Javadoc for every new public class, interface, record and nontrivial public method. State who owns the operation, valid inputs, invariants, thread-safety assumptions and observable effects. Describe empty results, failure modes and cleanup responsibility when relevant. Explain why a limit or fence exists. Skip comments that repeat assignments and getters. Give every new Python module and function a docstring covering inputs, outputs and material effects.

Whenever editing a class, method, controller, DTO or script, inspect its Javadoc, docstrings and inline comments and update them in the same change. Check parameter names, defaults, return semantics, exceptions, links and examples against the resulting code.

For an intentional endpoint, status, validation, default or field change, update the affected `@Tag`, `@Operation`, `@ApiResponses` and `@Schema` declarations. Cover success and error behavior in controller tests. Regenerate with the following command, review every contract change and rerun both sync checks above without the update flag.

```bash
./astra/mvnw -B -o -Daether.syncContext.named.factory=noop -f astra/pom.xml test -Dtest=OpenApiSpecSyncTest -DupdateOpenApi=true
```

For internal refactors require an empty diff against the starting commit for `docs/openapi.yaml`. Investigate unexpected changes before regenerating anything.

## Tests and review

Mirror each production class's exact package under `astra/src/test/java/com/shravan/astra` for every unit test, including regression cases. Keep package-private tests beside the implementation. Reserve root tests for application-wide scenarios. Use JUnit Jupiter, Mockito and existing controller slices. Exercise boundary values and degraded paths alongside successful cases. Keep offline tests independent of live databases and model servers. Preserve explicit environment gates on integration tests.

### Tests that need live services

Keep live integration tests in scope. Identify the affected tests and the dependencies they need. Ask the author whether they have a preferred test environment or can authorize the specific setup steps. Name the target database or containers and mention any downloads, database changes, and cleanup the tests require.

Run independent offline checks while awaiting a reply. Once authorized, use the agreed setup, run the affected tests, and report their results. If approval is pending or declined, list the unrun tests and the missing prerequisites. Silence does not grant permission.

### Before finishing a task

- Record the starting SHA and inspect the working tree. Preserve unrelated edits. Use `git mv` for relocations. Update imports, reflection strings, documentation links, logger names and historical test FQNs in `astra/src/test/resources/test-durations.csv`.
- Run targeted tests, the clean offline suite, both API drift checks and the shell and Python commands above. Report failures and environment-gated skips separately.
- Check `git diff --check`, `git diff --cached --check`, the base-to-HEAD diff and `git status -s`. Verify script modes and remove generated artifacts from the change.
- Stop with verified changes in the working tree for user review. Never create branches, commit, or push autonomously. Use Conventional Commits only when the user explicitly requests a commit. A push requires separate explicit instructions in the current turn.
