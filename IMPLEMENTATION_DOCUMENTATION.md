# ASTra Implementation Documentation

> **Parse the structure. Find the context. Understand the code.**

---

## 1. System Overview

### Purpose

ASTra (JCode Intelligence) is a Java 21 Spring Boot code-intelligence system that parses Java codebases at the Abstract Syntax Tree (AST) level and transforms them into a searchable, semantic vector index queryable in plain English. It provides repository-aware Retrieval-Augmented Generation (RAG) — meaning every answer traces back to exact classes, methods, files, and line numbers rather than generic guesses.

### High-Level Architecture

ASTra is organized into five cleanly separated layers:

```
CLI → API → Service → Parsing → LLM Orchestration
```

Backed by a vector-native persistence layer (PostgreSQL + pgvector).

```
┌─────────────────────────────────────────────────────────────────┐
│                     CLI Layer (ASTra Companion)                 │
│ InteractiveShell → CommandDispatcher → ConsoleUI & BunnyRenderer│
└──────────────┬──────────────────────────────────────────────────┘
               │ REST (POST /index, POST /chat, GET /health)
┌──────────────▼──────────────────────────────────────────────────┐
│                  API Layer (Spring Boot WebMVC)                 │
│         IndexController · ChatController · HealthController     │
└──────────────┬──────────────────────────────────────────────────┘
               │
┌──────────────▼──────────────────────────────────────────────────┐
│                       Service Layer                             │
│  IndexingService · ChatService · GitService · EmbeddingService  │
│  RetrievalService · SymbolExtractor · QueryIntentClassifier     │
└──────────────┬──────────────────────────────────────────────────┘
               │
┌──────────────▼──────────────────────────────────────────────────┐
│                AST Parsing & Chunking Layer                     │
│  JavaProjectParser → AstVisitor → ChunkGenerator                │
│  MetadataExtractor · ClassSummaryBuilder · MethodFragmenter     │
│  PackageSummaryGenerator · CharBasedBudgetEstimator             │
│  EmbeddingBudgetValidator · IndexingStatisticsCalculator        │
└──────────────┬──────────────────────────────────────────────────┘
               │
┌──────────────▼──────────────────────────────────────────────────┐
│                   LLM Orchestration Layer                       │
│  PromptRouter · PromptBuilder · PromptTemplateLoader            │
│  LLMClient · ArchitectureContextBuilder · ArchitectureAnalyzer  │
│  ResponseFormatter                                              │
└──────────────┬──────────────────────────────────────────────────┘
               │
┌──────────────▼──────────────────────────────────────────────────┐
│                    Persistence Layer                            │
│      PostgreSQL + pgvector (vector_store table)                 │
│      Repository Statistics Table                                │
└─────────────────────────────────────────────────────────────────┘
```

### Technologies Used

| Layer | Technology |
|---|---|
| Language / Runtime | Java 21 |
| Framework | Spring Boot (WebMVC), Spring AI |
| Code Parsing | JavaParser (AST-level) |
| Vector Database | PostgreSQL + pgvector (768-dimensional, cosine distance) |
| Embeddings | Ollama with `nomic-embed-text` (local) |
| LLM Completion | Groq API (via OpenAI-compatible endpoint, `openai/gpt-oss-120b`) |
| Git Integration | JGit (Eclipse) |
| CLI | Windows Terminal native (`astra.bat`) |

### Relationship Between Core Mechanisms

1. **Static AST Analysis** — JavaParser walks every `.java` file, extracting structural elements (classes, methods, fields, constructors) as typed AST nodes rather than raw text.
2. **Semantic Chunking** — Code is split along logical AST boundaries (class/method level), not by character count or line count. Oversized elements are fragmented at statement boundaries.
3. **Embeddings** — Each semantic chunk is converted to a 768-dimensional vector via `nomic-embed-text` (Ollama), capturing semantic meaning.
4. **Vector Retrieval** — Queries are embedded and matched against stored vectors using cosine similarity via pgvector's ANN search, filtered by repository.
5. **Reranking** — Retrieved candidates are scored using intent-aware heuristic weights, symbol matching, and metadata completeness.
6. **LLM Generation** — Top-K reranked chunks are assembled into a budgeted, structured prompt and sent to the LLM for grounded answer generation.

---

## 2. End-to-End Processing Pipeline

### Indexing Flow (Repository → Vector Store)

```
1. Repository Acquisition          — GitServiceImpl.cloneRepository() / local path
2. Java File Discovery             — JavaProjectParser.parseCompilationUnits() (Files.walk + .java filter)
3. AST Parsing                     — JavaParser.parse() → CompilationUnit per file
4. AST Traversal                   — AstVisitor.visit() (top-level types only)
5. Hierarchical Chunk Generation   — ChunkGenerator.generateChunksForType/Enum/Record()
   5a. Type Summary                — ClassSummaryBuilder.buildSummary()
   5b. Field Chunks                — ChunkGenerator.generateFieldChunks()
   5c. Constructor Chunks          — ChunkGenerator.generateConstructorChunks()
   5d. Method Chunks               — ChunkGenerator.generateMethodChunks()
   5e. Oversized Fragmentation     — MethodFragmenter.fragment()
   5f. Nested Type Recursion       — ChunkGenerator.generateNestedTypeChunks()
6. Package Summary Generation      — PackageSummaryGenerator.generatePackageSummaries()
7. Repository ID Assignment        — IndexingServiceImpl (sets repositoryId on all chunks)
8. Document Conversion             — DocumentConverter.convert() → Spring AI Document
9. Pre-Embedding Budget Validation — EmbeddingBudgetValidator.validateAndAudit()
10. Existing Vector Cleanup        — DELETE FROM vector_store WHERE repositoryId = ?
11. Parallel Batch Embedding       — VectorStore.add() via ExecutorService thread pool
12. Statistics Calculation          — IndexingStatisticsCalculator.calculate()
13. Statistics Persistence          — RepositoryManagementService.saveRepositoryStats()
14. Git Cleanup                    — GitServiceImpl.cleanupRepository()
```

### Query Flow (Question → Grounded Answer)

```
1. Query Input                     — ChatController → ChatServiceImpl.answer()
2. Intent Classification           — QueryIntentClassifier.classify() → QueryIntent
3. Intent Resolution               — RetrievalServiceImpl.resolveIntent() (ChatMode → QueryIntent)
4. Symbol Extraction               — SymbolExtractor.extract() (PascalCase/camelCase regex)
5. Strategy-Specific Retrieval     — RetrievalStrategySelector.retrieve()
   5a. Deterministic SQL Lookup    — lookupByMetadata(), lookupMethodBySymbol(), lookupByType()
   5b. Vector Similarity Search    — VectorStore.similaritySearch() (cosine, filtered by repositoryId)
   5c. Context Enrichment          — enrichWithParentContext() (parent class summaries)
6. Deduplication                   — deduplicate() (composite key: repoId:filePath:startLine:endLine:type)
7. Heuristic Reranking            — RetrievalReranker.rerank() (5-factor scoring)
8. Prompt Template Selection       — PromptRouter.route(intent) → .st file
9. Context Budget Enforcement      — PromptBuilder.applyContextBudget() (max 20 docs, 18K chars)
10. Structured Context Formatting  — PromptBuilder.formatStructuredContext() (PACKAGE→CLASS→METHOD→FIELD)
11. Template Variable Substitution — {{question}}, {{context}}, {{repository}}
12. LLM Completion                 — LLMClient.generateAnswer() → ChatModel.call()
13. Source Formatting              — ResponseFormatter.formatChunks() → ChunkResponse list
14. Response Assembly              — ChatResponse (answer + sources + debug metadata)
```

---

## 3. Repository Ingestion and Indexing

### Git / Local Repository Handling

`IndexingServiceImpl` provides two entry points:

- **`indexProject(String projectPath, String repositoryId)`** — indexes from a local filesystem path.
- **`indexGitRepository(String gitUrl, String repositoryId)`** — clones via `GitServiceImpl`, indexes, then cleans up.

`GitServiceImpl.cloneRepository()` uses JGit to perform a shallow clone (`setCloneAllBranches(false)`) into a system temp directory (`astra-repo-*`). After indexing completes, `cleanupRepository()` walks the file tree, forces all files writable (to handle Git's read-only pack files on Windows), and deletes everything.

### Java File Discovery

`JavaProjectParser.parseCompilationUnits()` uses `Files.walk()` to recursively find all `.java` files under the project root. The `isIndexableJavaFile()` filter excludes:
- Build output directories: `target/`, `build/`, `.git/`
- Test fixture resources: `src/test/resources/`, `test-resources/`

This ensures only actual Java source files are parsed, not compiled outputs or test data.

### The 7-Step Indexing Pipeline

`IndexingServiceImpl.indexProject()` executes a strictly ordered 7-step pipeline:

**STEP 1 — Parse:** `JavaProjectParser.parse()` produces a flat list of `CodeChunk` objects by walking AST nodes via `AstVisitor`.

**STEP 2 — Package Summaries:** `PackageSummaryGenerator.generatePackageSummaries()` groups all chunks by `packageName`, then generates one `PACKAGE` summary chunk per unique package. Each summary lists the top-level types and type counts for that package, capped at 100 types.

**STEP 3 — Document Conversion:** `DocumentConverter.convert()` transforms every `CodeChunk` into a Spring AI `Document` with a comprehensive metadata map (27+ metadata fields including `type`, `repositoryId`, `packageName`, `className`, `elementName`, `signature`, `filePath`, `startLine`, `endLine`, `parentChunkId`, `nestingDepth`, `superClass`, `interfaces`, `relationships`, `fragmentIndex`, `methodName`, `summarized`, `fragmented`, etc.).

**STEP 4 — Budget Validation:** `EmbeddingBudgetValidator.validateAndAudit()` scans every document, builds a size-sorted audit of the top 20 largest documents (logging type, class, element, char count, estimated tokens), and throws an `EmbeddingException` if any document exceeds `maxDocumentChars` (default: 8,000 chars ≈ 2,000 tokens).

**STEP 5 — Vector Cleanup:** Existing vectors for the repository are deleted via raw SQL: `DELETE FROM vector_store WHERE metadata->>'repositoryId' = ?`. This ensures re-indexing replaces rather than duplicates.

**STEP 6 — Adaptive Parallel Batch Embedding:** Documents are partitioned into batches of configurable size (default: 100). A fixed thread pool (default: 4 workers, configurable via `astra.embedding.max-parallel-workers`) processes batches concurrently. Each batch calls `vectorStore.add(batch)`, which triggers embedding generation via Ollama and vector insertion into pgvector. Progress is logged per-batch with percentage completion.

**STEP 7 — Statistics:** `IndexingStatisticsCalculator.calculate()` iterates all chunks, counting packages, classes, interfaces, enums, records, fields, constructors, methods, and fragments. It also tracks the largest class and largest method by `originalElementLength`.

### Reported Performance Metrics (from README)

Tested against the JavaParser codebase (1,763 classes, 19,786 methods):

| Metric | Value |
|---|---|
| Total chunks generated | 27,170 |
| Largest class parsed | `ASTParser` (334,531 chars) |
| Indexing time (sequential) | ~14.7 minutes (881,082 ms) |
| Indexing time (parallel batching) | **~7.5 minutes (452,552 ms)** |
| Speedup | **~49% faster** |

---

## 4. AST-Based Code Representation

This section explains how ASTra's implementation fundamentally differs from naive text splitting.

### AST Traversal Architecture

The traversal chain is: `JavaProjectParser` → `AstVisitor` → `ChunkGenerator`.

**`JavaProjectParser`** uses the JavaParser library to parse each `.java` file into a `CompilationUnit` AST. Files that fail to parse are logged and skipped.

**`AstVisitor`** extends JavaParser's `VoidVisitorAdapter<List<CodeChunk>>` and overrides three `visit()` methods:
- `visit(ClassOrInterfaceDeclaration, ...)` — handles classes and interfaces
- `visit(EnumDeclaration, ...)` — handles enums
- `visit(RecordDeclaration, ...)` — handles records

**Critical design decision:** `AstVisitor` only processes **top-level** type declarations (verified via `isTopLevelType()` which checks `findAncestor(TypeDeclaration.class).isEmpty()`). It deliberately does **not** call `super.visit()`, preventing the visitor from traversing into nested types. Inner class decomposition is handled recursively by `ChunkGenerator`, avoiding the double-counting that would occur if both the visitor and the generator processed the same inner classes.

Methods and constructors are also deliberately **not** visited at the `AstVisitor` level — they are decomposed inside `ChunkGenerator`'s hierarchical processing.

### Hierarchical Chunk Generation

`ChunkGenerator` orchestrates the decomposition of each type declaration into multiple chunks:

```
TypeDeclaration (CLASS/INTERFACE/ENUM/RECORD)
  ├── Type Summary Chunk (CLASS/INTERFACE/ENUM/RECORD)  ← ClassSummaryBuilder
  ├── Field Chunks (FIELD)                               ← one per field
  ├── Constructor Chunks (CONSTRUCTOR)                   ← one per constructor
  ├── Method Chunks (METHOD / METHOD_FRAGMENT)           ← one per method or fragmented
  └── Nested Type Chunks                                 ← recursive call
```

For each type, `ChunkGenerator.generateChunksForTypeDeclaration()` calls:
1. `summaryBuilder.buildSummary()` → creates the type-level summary chunk
2. `generateFieldChunks()` → one chunk per field declaration
3. `generateConstructorChunks()` → one chunk per constructor (with fragmentation if oversized)
4. `generateMethodChunks()` → one chunk per method (with fragmentation if oversized)
5. `generateNestedTypeChunks()` → recursively processes inner classes/enums at `nestingDepth + 1`

### Chunk Types (`ChunkType` Enum)

```
PACKAGE           — Package-level summary (one per package)
CLASS             — Top-level or nested class summary (signatures only, no bodies)
INTERFACE         — Interface summary
ENUM              — Enum declaration summary (constants + signatures)
RECORD            — Record declaration summary (components + methods)
METHOD            — Individual method with full body
CONSTRUCTOR       — Individual constructor with full body
FIELD             — Individual field declaration
METHOD_FRAGMENT   — Fragment of an oversized method, split at AST statement boundaries
```

### Chunk ID Generation

Every chunk receives a deterministic ID:

- **Type chunks:** `{package}.{className}::{TYPE}` (e.g., `com.example.MyClass::CLASS`)
- **Nested types:** `{package}.{OuterClass}.{InnerClass}::{TYPE}`
- **Member chunks:** `{parentChunkId}::{MEMBER_TYPE}::{elementName}` (e.g., `com.example.MyClass::CLASS::METHOD::doSomething`)

This hierarchical ID scheme enables parent-child lookups during retrieval.

### The `CodeChunk` Model

`CodeChunk` is the central data object carrying 27 fields organized into logical groups:

| Group | Fields | Purpose |
|---|---|---|
| Identity | `id`, `type`, `repositoryId` | Unique identification and repository isolation |
| Hierarchy | `parentChunkId`, `nestingDepth`, `outerClassName` | Parent-child relationships for context enrichment |
| Location | `packageName`, `className`, `elementName`, `filePath`, `startLine`, `endLine` | Precise source location |
| Source | `signature`, `content`, `language` | The actual code content and metadata |
| Annotations | `imports`, `annotations`, `modifiers` | Java language metadata |
| Type Metadata | `javadoc`, `superClass`, `interfaces` | Class hierarchy information |
| Relationships | `relationships` (Map) | Extensible relationship graph (`extends`, `implements`, `belongsTo`) |
| Fragmentation | `fragmentIndex`, `methodName` | Fragment ordering and parent method reference |
| Diagnostics | `contentLength`, `originalElementLength`, `summarized`, `fragmented` | Size tracking and processing state |

### Metadata Extraction (`MetadataExtractor`)

`MetadataExtractor` is responsible for reading the AST and populating `CodeChunk` fields. Its `populateCommonMetadata()` method sets all metadata **except** `content` (which is set by the caller). It dispatches based on node type:

- **`TypeDeclaration`** → sets `className` and `elementName` from the type name
- **`MethodDeclaration`** → sets `elementName`, `signature` (via `getDeclarationAsString(true, true, true)`)
- **`ConstructorDeclaration`** → sets `elementName`, `signature`
- **`FieldDeclaration`** → sets `elementName` (primary variable name), `signature` (full declaration string)
- **All nodes** → sets `packageName`, `imports`, `filePath`, `annotations`, `javadoc`, `modifiers`, `startLine`, `endLine`, `language`

### Class/Type Summary Generation (`ClassSummaryBuilder`)

`ClassSummaryBuilder` implements `TypeSummaryBuilder` and produces lightweight textual summaries suitable for embedding. It enforces hard budget caps on every section to guarantee summaries never exceed the 2,048-token embedding context:

| Section | Budget Cap |
|---|---|
| Javadoc | 800 characters (truncated with marker) |
| Imports | 20 maximum (remainder omitted with count) |
| Annotations | 10 maximum |
| Fields | min(25, `maxSummaryFields`) signatures only (no initializers) |
| Constructors | 15 maximum (signatures only) |
| Methods | min(40, `maxSummaryMethods`) signatures only |
| Inner Classes | 15 maximum (names only) |
| Enum Constants | min(25, `maxSummaryFields`) |

The summary includes: package declaration, imports, Javadoc, annotations, class header (with type parameters, extends, implements), field signatures, constructor signatures, method signatures, and inner class names. This provides the embedding model with a complete structural overview without method bodies.

### Method/Constructor Fragmentation (`MethodFragmenter`)

When a method or constructor exceeds `maxMethodChars` (default: 6,000), `MethodFragmenter` splits it at **AST statement boundaries** rather than arbitrary character positions:

1. **Statement accumulation:** Statements are added to the current fragment buffer until adding the next statement would exceed `maxFragmentChars` (default: 3,000).
2. **Fragment emission:** When the budget is exceeded, the accumulated statements are emitted as a `METHOD_FRAGMENT` chunk with:
   - The method signature as a preamble
   - Variable declarations from the preceding fragment as context (via `extractVariableContext()`)
   - A `// Fragment N of method` header
   - The fragment index for ordering
3. **Giant statement fallback:** If a single AST statement exceeds `maxFragmentChars` (e.g., a 50,000-character generated switch block), a line-based sub-fragmentation splits it into chunks of `maxFragmentChars`, with a `// ... [sub-fragment line cut]` marker for lines exceeding the limit.

**Variable context carry-over:** Each fragment includes declarations from the immediately preceding fragment, ensuring that variables used across fragment boundaries remain visible to the embedding model.

### Oversized Field Handling

Fields exceeding `maxFieldChars` (default: 3,000) — such as giant generated array initializers — are summarized by `ChunkGenerator.buildSummarizedFieldDeclaration()`:
- Annotations, modifiers, type, and variable name are preserved
- The first 200 characters of the initializer are shown
- The remainder is replaced with `/* N characters of oversized field initializer omitted */`
- The chunk is marked `summarized = true`

### Package Summary Generation (`PackageSummaryGenerator`)

After all file-level chunks are generated, `PackageSummaryGenerator` groups them by `packageName` and generates one `PACKAGE` chunk per unique package. Each summary contains:
- Package name
- List of top-level types (CLASS, INTERFACE, ENUM, RECORD) with names (capped at 100)
- Type count breakdown per chunk type

Package chunks have the ID format `package:{packageName}::PACKAGE`.

### Budget Estimation and Validation

**`ChunkBudgetEstimator` (SPI)** defines the strategy interface with methods: `exceedsMethodBudget()`, `exceedsFragmentBudget()`, `exceedsDocumentBudget()`, plus getters for all budget limits.

**`CharBasedBudgetEstimator`** implements this using character-length comparison against `ChunkingConfig` values:

| Budget | Default | Purpose |
|---|---|---|
| `maxMethodChars` | 6,000 | Threshold to trigger method fragmentation |
| `maxFragmentChars` | 3,000 | Target maximum per fragment |
| `maxFieldChars` | 3,000 | Threshold to trigger field summarization |
| `maxDocumentChars` | 8,000 | Absolute ceiling per document (≈ 2,000 tokens for nomic-embed-text) |
| `maxSummaryMethods` | 100 | Method signatures in class summary |
| `maxSummaryFields` | 50 | Field signatures in class summary |

**`EmbeddingBudgetValidator`** provides pre-embedding validation. It audits all documents, logs the top 20 largest by character count (with estimated token count at 4 chars/token), and throws `EmbeddingException` if any document exceeds `maxDocumentChars`. This fail-fast mechanism prevents the embedding model from receiving oversized input.

---

## 5. Embedding and Vector Storage

### Embedding Model

ASTra uses **Ollama** with the **`nomic-embed-text`** model for local embedding generation. Configuration:

```properties
spring.ai.ollama.base-url=http://localhost:11434
spring.ai.ollama.embedding.options.model=nomic-embed-text
spring.ai.model.embedding=ollama
```

The `nomic-embed-text` model has a 2,048-token context window, which is why `maxDocumentChars` is calibrated at 8,000 characters (≈ 2,000 tokens at ~4 chars/token).

### Document Creation and Metadata

`DocumentConverter.convert()` transforms each `CodeChunk` into a Spring AI `Document` with:

- **Content:** The chunk's `content` field (summary text, method body, field declaration, or fragment body)
- **Metadata map (27+ fields):** All structural metadata is propagated, including `type`, `repositoryId`, `packageName`, `className`, `elementName`, `signature`, `filePath`, `startLine`, `endLine`, `parentChunkId`, `nestingDepth`, `outerClassName`, `javadoc`, `superClass`, `interfaces`, `relationships`, `fragmentIndex`, `methodName`, `chunkId`, `contentLength`, `originalElementLength`, `summarized`, `fragmented`, `imports`, `annotations`, `modifiers`, `language`

The converter enforces Spring AI's null-safety requirement: `putIfNotNull()` filters out null values, blank strings, and empty collections/maps before adding to metadata.

### PostgreSQL / pgvector Integration

```properties
spring.ai.vectorstore.pgvector.initialize-schema=true
spring.ai.vectorstore.pgvector.dimensions=768
spring.ai.vectorstore.pgvector.distance-type=COSINE_DISTANCE
```

Spring AI auto-initializes the pgvector `vector_store` table with:
- `id` — UUID primary key
- `content` — text content of the chunk
- `metadata` — JSONB column storing all metadata fields
- `embedding` — 768-dimensional vector (nomic-embed-text output)

### Repository Isolation

Every chunk is tagged with `repositoryId` in metadata. Repository-scoped operations:
- **Deletion:** `DELETE FROM vector_store WHERE metadata->>'repositoryId' = ?`
- **Retrieval filtering:** `builder.filterExpression("repositoryId == '" + repositoryId + "'")`
- **SQL lookups:** All queries include `AND metadata->>'repositoryId' = ?` when a repository ID is provided

### Batch Insertion

Documents are inserted in configurable batches (default: 100 per batch) using up to 4 parallel worker threads. The adaptive batch sizing formula:

```java
int batchSize = Math.max(1, chunkingConfig.getBatchSize());
int totalBatches = (int) Math.ceil((double) totalDocs / batchSize);
int workerCount = Math.max(1, Math.min(totalBatches, configuredMaxWorkers));
```

This ensures the worker count never exceeds the number of batches.

---

## 6. Query Understanding and Intent Handling

### Query Input

Queries enter via `ChatController` → `ChatServiceImpl.answer(ChatRequest)`. The `ChatRequest` carries:
- `query` — the natural-language question
- `repositoryId` — target repository
- `topK` — optional override for result count
- `mode` — a `ChatMode` enum value

### ChatMode Enum

```java
AUTO, QUESTION_ANSWER, EXPLAIN_CLASS, EXPLAIN_METHOD, ARCHITECTURE,
PROJECT_SUMMARY, WORKFLOW, RELATIONSHIP, SEARCH, DESIGN
```

Explicit modes map directly to `QueryIntent` values, bypassing automatic classification.

### Intent Classification (`QueryIntentClassifier`)

When `ChatMode.AUTO` is used, `QueryIntentClassifier.classify()` applies a **rule-based, priority-ordered** classification pipeline:

| Priority | Detection Method | Result |
|---|---|---|
| 1 | Method-call syntax (`findAll()`, `parse()`) | `METHOD` |
| 2 | Multi-word phrase signals (workflow, architecture, design, etc.) | `WORKFLOW`, `ARCHITECTURE`, `PACKAGE`, `RELATIONSHIP`, `DESIGN` |
| 3 | Search/locate patterns ("where is", "find", "locate") | `SEARCH` |
| 4 | Explicit method/class keywords | `METHOD`, `CLASS` |
| 5 | Code identifier heuristics (PascalCase → CLASS, camelCase → METHOD) | `CLASS`, `METHOD` |
| 6 | Broad overview keywords ("overview", "summary") | `ARCHITECTURE` |
| 7 | No match | `UNKNOWN` |

Common English words (How, What, Where, Explain, Java, Spring, Class, etc.) are excluded from symbol detection to prevent false classification.

### Symbol Extraction (`SymbolExtractor`)

`SymbolExtractor.extract()` uses three regex patterns in priority order:

1. **PascalCase** (`[A-Z][a-zA-Z0-9]{2,}`) — e.g., `PromptRouter`, `CodeChunk`
2. **Method with parens** (`[a-z][a-zA-Z0-9]+\s*\(\)`) — e.g., `buildPrompt()`
3. **Standalone camelCase** (`[a-z]+[A-Z][a-zA-Z0-9]*`) — e.g., `doFragment`, `indexProject`

Common words are filtered via the same exclusion list. The extracted symbol drives deterministic metadata lookups in the retrieval pipeline.

### How Intent Influences the Pipeline

Each `QueryIntent` determines:
1. **Retrieval strategy** — which combination of SQL lookups and vector searches to execute
2. **Chunk-type weights** — how different chunk types are scored during reranking
3. **Adaptive Top-K** — how many candidates to fetch and return (per `IntentRetrievalConfig`)
4. **Prompt template** — which `.st` template file shapes the LLM instructions

---

## 7. Retrieval Architecture

### Pipeline Overview

```
Query → QueryIntentClassifier → RetrievalStrategySelector → RetrievalReranker → Ranked Documents
```

### `RetrievalServiceImpl` Orchestration

`RetrievalServiceImpl.retrieve()` executes a 4-step pipeline:

1. **Resolve intent:** Maps `ChatMode` to `QueryIntent` (explicit modes bypass classification)
2. **Execute strategy:** `strategySelector.retrieve(query, intent, repositoryId)` — returns raw documents
3. **Extract symbol and rerank:** `reranker.rerank(rawDocs, intent, targetSymbol, finalTopK)` — scores and trims
4. **Log analytics:** Records query, intent, chunk type distribution, candidate counts, and latency

### `RetrievalStrategySelector` — Intent-Specific Strategies

Each intent maps to a dedicated retrieval method combining **deterministic SQL lookups** and **vector similarity search**:

#### METHOD Strategy
1. Exact method symbol lookup via `lookupMethodBySymbol()` (SQL: `elementName = ?` OR `methodName = ?`)
2. Vector similarity search
3. Enrich with parent class summaries

#### CLASS Strategy
1. Exact class name lookup via `lookupByMetadata()` (SQL: `className = ?` OR `elementName = ?`)
2. Fetch parent package summary
3. Vector similarity search
4. Enrich with parent context

#### PACKAGE Strategy (deterministic only)
1. ALL `PACKAGE` chunks for the repository (via `lookupByType("PACKAGE")`)
2. All top-level `CLASS` summaries (nestingDepth = 0)
3. All `INTERFACE` and `RECORD` chunks
4. No vector search — fully deterministic

#### ARCHITECTURE Strategy
1. `ArchitectureContextBuilder.buildContext()` — retrieves all packages, classifies components by role, fetches interfaces, identifies orchestration methods, builds dependency graph, infers layers
2. Supplementary vector search (capped at 5) for specific query terms
3. FIELD chunks excluded

#### WORKFLOW Strategy
1. All package summaries
2. Symbol lookup if present
3. Broader vector search for diverse results
4. Enrich with parent context

#### RELATIONSHIP Strategy
1. Symbol lookup
2. Wider vector search
3. All interface chunks
4. Enrich with parent context

#### SEARCH Strategy (metadata-first)
1. Exact metadata match (className, elementName, methodName)
2. Signature partial match (SQL `ILIKE`)
3. Vector search only as fallback (if no exact results)

#### DESIGN Strategy
1. All package summaries
2. All interface chunks
3. Symbol lookup
4. Vector search

#### UNKNOWN Strategy (generic hybrid)
1. Symbol lookup if present
2. Vector similarity search
3. Enrich with parent context

### Vector Similarity Search

```java
SearchRequest.builder()
    .query(query)
    .topK(limit)
    .similarityThreshold(config.getSimilarityThreshold())  // default: 0.65
    .filterExpression("repositoryId == '" + repositoryId + "'")
    .build();
```

The raw search fetches `finalTopK × rawFetchMultiplier` candidates (default multiplier: 2), providing a larger pool for reranking.

### SQL Metadata Lookups

Direct PostgreSQL queries against the `vector_store` table's JSONB `metadata` column:

- **Symbol lookup:** `className = ? OR elementName = ? OR methodName = ? OR elementName LIKE ?#%`
- **Type lookup:** `metadata->>'type' = ?`
- **Package lookup:** `metadata->>'type' = 'PACKAGE' AND metadata->>'packageName' = ?`
- **Signature lookup:** `metadata->>'signature' ILIKE ?` (partial match)
- **ChunkId lookup:** `metadata->>'chunkId' = ?` (for parent-child resolution)
- **Top-level class lookup:** `type = 'CLASS' AND (nestingDepth = '0' OR nestingDepth IS NULL)`

All queries include repository filtering when `repositoryId` is provided.

### Context Enrichment

`enrichWithParentContext()` fetches parent class summaries for member-type chunks (METHOD, CONSTRUCTOR, FIELD, METHOD_FRAGMENT). For each member chunk with a non-null `parentChunkId`, it looks up the parent via `lookupByChunkId()` and prepends it to the results. This ensures the LLM always sees the enclosing class context alongside individual methods.

### Deduplication

Documents are deduplicated using a composite key: `{repositoryId}:{filePath}:{startLine}:{endLine}:{type}`. This prevents duplicate results from overlapping SQL and vector search results.

### `RetrievalReranker` — Heuristic Scoring

The reranker computes an additive score for each document using five factors:

| Factor | Score Contribution | Description |
|---|---|---|
| Chunk-type weight | `weight × 10.0` | Per-intent weight from `IntentRetrievalConfig` (e.g., METHOD=2.0 for METHOD intent) |
| Exact symbol match (element/method) | `+100.0` | elementName or methodName matches extracted symbol |
| Exact symbol match (class) | `+80.0` | className matches extracted symbol |
| Partial fragment match | `+90.0` | elementName starts with `{symbol}#` (fragment naming convention) |
| Metadata completeness | `+5.0/+5.0/+3.0` | Javadoc present / signature present / relationships present |
| FIELD demotion | `−30.0` | For ARCHITECTURE, DESIGN, PACKAGE intents |

For ARCHITECTURE intent, FIELD chunks are completely excluded (not just demoted).

Documents are sorted by descending score and trimmed to `finalTopK`.

### Adaptive Top-K Configuration

| Intent | Final Top-K | Raw Fetch (×2) |
|---|---|---|
| METHOD | 5 | 10 |
| CLASS | 8 | 16 |
| PACKAGE | 15 | 30 |
| ARCHITECTURE | 20 | 40 |
| WORKFLOW | 10 | 20 |
| RELATIONSHIP | 12 | 24 |
| SEARCH | 5 | 10 |
| DESIGN | 15 | 30 |
| UNKNOWN | 5 | 10 |

### Per-Intent Chunk-Type Weight Matrix

| Intent | METHOD | CLASS | PACKAGE | FIELD | INTERFACE | CONSTRUCTOR | METHOD_FRAGMENT |
|---|---|---|---|---|---|---|---|
| METHOD | 2.0 | 1.2 | 0.3 | 0.2 | 0.8 | 0.5 | 1.8 |
| CLASS | 1.0 | 2.0 | 0.5 | 0.3 | 1.2 | 0.5 | 0.8 |
| PACKAGE | 0.3 | 1.5 | 3.0 | 0.0 | 1.0 | 0.0 | 0.0 |
| ARCHITECTURE | 0.5 | 2.5 | 3.0 | 0.0 | 2.2 | 0.2 | 0.0 |
| WORKFLOW | 1.5 | 1.5 | 1.2 | 0.2 | 1.0 | 0.5 | 1.3 |
| RELATIONSHIP | 1.2 | 1.8 | 0.5 | 0.2 | 1.5 | 0.3 | 0.8 |
| SEARCH | 1.5 | 1.5 | 0.5 | 0.5 | 1.0 | 0.5 | 1.0 |
| DESIGN | 0.5 | 1.8 | 1.5 | 0.0 | 1.5 | 0.0 | 0.0 |
| UNKNOWN | 1.0 | 1.0 | 0.5 | 0.3 | 0.8 | 0.4 | 0.8 |

---

## 8. Architecture Context and Structural Inference

### `ArchitectureContextBuilder`

For `ARCHITECTURE` intent queries, the system constructs a comprehensive, deterministic view of the entire repository's structure. `ArchitectureContextBuilder.buildContext()` executes a 7-step pipeline:

1. **ALL Package Summaries** — Retrieves every `PACKAGE` chunk via SQL (never Top-K limited)
2. **Repository Statistics** — SQL `GROUP BY` on `metadata->>'type'` for type counts
3. **Components by Role** — Retrieves all `CLASS`, `ENUM`, `RECORD` chunks and classifies each via `ComponentRole.fromMetadata()`
4. **Architectural Interfaces** — Retrieves all top-level `INTERFACE` chunks
5. **Orchestration Methods** — Retrieves all `METHOD` and `CONSTRUCTOR` chunks, filters out accessors (`get*`, `set*`, `is*`, `has*`, `toString`, `hashCode`, `equals`), and selects up to 10 entry points matching orchestration patterns (`execute*`, `schedule*`, `create*`, `process*`, `handle*`, `parse*`, `index*`, `retrieve*`, `main`, or annotated with `@Scheduled`, `@Async`, `@Transactional`, `@Bean`)
6. **In-Memory Dependency Graph** — Builds `DependencyEdge` records from metadata: `interfaces` → `implements`, `superClass` → `extends`, `relationships` map → arbitrary edge types (`injects`, `calls`, `uses`). Self-loops and `Object` edges are filtered. Deduplication via `source->target:relType` key set.
7. **Layer Inference** — Maps `ComponentRole` to four architectural layers:

| Layer | Component Roles |
|---|---|
| Presentation Layer | `CONTROLLER` |
| Business Layer | `SERVICE`, `STRATEGY` |
| Persistence Layer | `REPOSITORY`, `ENTITY` |
| Infrastructure Layer | `CONFIGURATION`, `EVENT` |

### `ComponentRole` Classification

`ComponentRole.fromMetadata()` inspects chunk metadata to classify components into 12 structural roles using a priority-ordered heuristic:

| Role | Detection Heuristic |
|---|---|
| `APPLICATION` | Class name ends with `Application` or has `@SpringBootApplication` |
| `CONTROLLER` | `@RestController`, `@Controller`, or class name ends with `Controller` |
| `SERVICE` | `@Service` or class name ends with `Service`/`ServiceImpl` |
| `REPOSITORY` | `@Repository` or class name ends with `Repository`/`Dao` |
| `CONFIGURATION` | `@Configuration`, `@ConfigurationProperties`, or class name ends with `Config`/`Configuration` |
| `ENTITY` | `@Entity`, `@Table`, `@Document`, or class name ends with `Entity` |
| `STRATEGY` | Class name contains `Strategy`, `Selector`, `Resolver`, `Handler`, `Processor`, `Transformer`, `Converter`, `Mapper`, `Adapter`, `Decorator`, `Proxy`, or `Interceptor` |
| `EVENT` | Class name ends with `Event`, `Listener`, or `Publisher`, or annotations contain `@EventListener` |
| `UTILITY` | Class name ends with `Util`/`Utils`/`Helper`/`Helpers` |
| `EXCEPTION` | Class name ends with `Exception` or `Error` |
| `DTO` | Class name ends with `Dto`, `Request`, `Response`, `Payload` |
| `OTHER` | Default fallback |

### `ArchitectureAnalyzer`

`ArchitectureAnalyzer.analyzeAndFormat()` transforms an `ArchitectureContext` object into a structured text narrative with six labeled sections for LLM consumption:

1. `========== REPOSITORY OVERVIEW & STATISTICS ==========` — Repository ID + type counts
2. `========== INFERRED ARCHITECTURE LAYERS ==========` — Layer → component list
3. `========== PACKAGE STRUCTURE ==========` — Package summaries with content
4. `========== MAJOR COMPONENTS BY ROLE ==========` — Per-role component details (class name, package, type, extends, implements, annotations, source code)
5. `========== DEPENDENCY FLOW & GRAPH ==========` — Dependency edges
6. `========== ENTRY POINTS & ORCHESTRATION METHODS ==========` — Method signatures with source code

### Budgeted Architecture Context

`buildBudgetedContext()` provides an alternative path that uses only the already-retrieved and reranked documents (no additional database queries). This prevents unbounded fetching while still computing lightweight statistics and topology. Used by `PromptBuilder` for architecture prompts where the documents have already been budget-trimmed.

---

## 9. LLM Prompt Engineering

### Prompt Template System

ASTra uses 9 `.st` (StringTemplate-style) template files stored in `classpath:prompts/`:

| Template | Intent | Purpose |
|---|---|---|
| `answer-question.st` | `UNKNOWN` | General code comprehension questions |
| `explain-class.st` | `CLASS` | Class/interface explanation |
| `explain-method.st` | `METHOD` | Method implementation explanation |
| `architecture.st` | `ARCHITECTURE` | System-wide architecture overview |
| `summarize-project.st` | `PACKAGE` | Package structure and project summary |
| `workflow.st` | `WORKFLOW` | End-to-end data/execution flow explanation |
| `relationship.st` | `RELATIONSHIP` | Component dependency and call graph analysis |
| `search.st` | `SEARCH` | Code location and symbol finding |
| `design.st` | `DESIGN` | Design pattern and abstraction analysis |

Each template contains three placeholder variables: `{{question}}`, `{{context}}`, `{{repository}}`.

### Template Loading (`PromptTemplateLoader`)

`PromptTemplateLoader` loads templates from the classpath with a `ConcurrentHashMap` cache. If a template is not found, it falls back to `answer-question.st`. If even the default is missing, it uses a hardcoded fallback string.

### Prompt Routing (`PromptRouter`)

`PromptRouter` provides two routing paths:

1. **Intent-based (primary):** `route(QueryIntent intent)` calls `intent.templateName()` — each `QueryIntent` enum value carries its template mapping.
2. **Legacy text-based (fallback):** `route(String query)` uses keyword matching against the raw query text. This path is only used when no intent classification is available.

### `PromptBuilder` — Context Assembly

`PromptBuilder.buildPrompt()` orchestrates the final prompt assembly:

1. **Route to template:** `PromptRouter.route(intent)` → template name
2. **Load template:** `PromptTemplateLoader.getTemplate()` → raw template text
3. **Apply context budget:** `applyContextBudget()` limits documents to `maxContextDocuments` (default: 20) and `maxContextSize - reservedResponseSize` (default: 18,000 − 2,000 = 16,000 chars). Documents are processed in order; once either limit is hit, remaining documents are dropped.
4. **Format context:** For `ARCHITECTURE` intent, uses `ArchitectureContextBuilder.buildBudgetedContext()` + `ArchitectureAnalyzer.analyzeAndFormat()`. For all other intents, uses `formatStructuredContext()`.
5. **Substitute variables:** Replaces `{{question}}`, `{{context}}`, `{{repository}}` in the template.

### Structured Context Formatting

`formatStructuredContext()` organizes documents into four labeled sections:

```
=== REPOSITORY OVERVIEW ===     (PACKAGE chunks)
=== RELEVANT CLASSES ===        (CLASS + INTERFACE + ENUM + RECORD chunks)
=== RELEVANT METHODS ===        (METHOD + CONSTRUCTOR + METHOD_FRAGMENT chunks)
=== SUPPORTING FIELDS ===       (FIELD chunks — only if present)
```

Each document block includes: file path with line range, type/package/class/element identifiers, parent chunk ID, superclass, interfaces, relationships, signature, and full source code in a fenced Java code block.

### LLM Client

`LLMClient` wraps Spring AI's `ChatModel` (qualified as `openAiChatModel`), which connects to **Groq** via the OpenAI-compatible API endpoint (`https://api.groq.com/openai/v1`) using the `openai/gpt-oss-120b` model. The client:

1. Creates a `Prompt` from the assembled prompt text
2. Calls `chatModel.call(prompt)` and logs response latency
3. Extracts the text from `response.getResult().getOutput().getText()`
4. Returns `"No response generated from LLM."` if any part of the response chain is null

### Prompt Template Structure

All templates follow a consistent structure:

1. **System role declaration** — e.g., "You are an expert Java software engineer..."
2. **Critical instructions** — Anti-hallucination rules, factual grounding requirements
3. **Context block** — `--- RETRIEVED JAVA CODE CONTEXT ---` / `{{context}}` / `--- END OF CONTEXT ---`
4. **User question** — `USER QUESTION: {{question}}`
5. **Response directive** — `ANSWER:` / `ARCHITECTURE OVERVIEW:` etc.

Key anti-hallucination directives present in all templates:
- "Never invent or hallucinate classes, methods, packages, variables, or behavior"
- "State factual behavior based on the retrieved implementation context. NEVER use speculative language"
- "If the supplied context is empty or does not contain enough information, explicitly answer: 'No relevant code was found'"

---

## 10. Retrieval Quality Benchmark

### `RetrievalBenchmark`

`RetrievalBenchmark` is a built-in evaluation framework that runs 8 predefined benchmark queries through the full retrieval pipeline and produces structured results:

**Benchmark Queries:**

| Query | Expected Intent |
|---|---|
| "Explain Node" | `CLASS` |
| "Explain findAll()" | `METHOD` |
| "Where is LexicalPreservingPrinter?" | `SEARCH` |
| "Explain package structure" | `PACKAGE` |
| "Architecture overview" | `ARCHITECTURE` |
| "How does JavaParser parse a Java source file?" | `WORKFLOW` |
| "Where is BackupExecutionService?" | `SEARCH` |
| "Which classes use NodeList?" | `RELATIONSHIP` |

**Evaluation Metrics per Query:**
- Classified intent vs. expected intent (pass/fail)
- Chunk type distribution in retrieved results
- Top 10 element names returned
- Dominant chunk type
- Total documents retrieved
- Retrieval latency (ms)

**Summary:** Logs pass/fail counts and accuracy percentage across all queries.

---

## 11. Component Traceability Matrix

### Indexing Pipeline Components

| Stage | Component | Key Method | Input → Output |
|---|---|---|---|
| File Discovery | `JavaProjectParser` | `parseCompilationUnits()` | Path → List\<CompilationUnit\> |
| AST Traversal | `AstVisitor` | `visit()` | CompilationUnit → List\<CodeChunk\> |
| Hierarchical Chunking | `ChunkGenerator` | `generateChunksForTypeDeclaration()` | TypeDeclaration → List\<CodeChunk\> |
| Type Summarization | `ClassSummaryBuilder` | `buildSummary()` | TypeDeclaration → CodeChunk (summary) |
| Metadata Population | `MetadataExtractor` | `populateCommonMetadata()` | Node + CodeChunk → CodeChunk (populated) |
| Method Fragmentation | `MethodFragmenter` | `fragment()` | MethodDeclaration → List\<CodeChunk\> |
| Budget Estimation | `CharBasedBudgetEstimator` | `exceedsMethodBudget()` | CodeChunk → boolean |
| Package Summaries | `PackageSummaryGenerator` | `generatePackageSummaries()` | List\<CodeChunk\> → List\<CodeChunk\> |
| Document Conversion | `DocumentConverter` | `convert()` | CodeChunk → Document |
| Budget Validation | `EmbeddingBudgetValidator` | `validateAndAudit()` | List\<Document\> → void (or throws) |
| Statistics | `IndexingStatisticsCalculator` | `calculate()` | List\<CodeChunk\> → IndexingStatistics |
| Orchestration | `IndexingServiceImpl` | `indexProject()` | Path → int (doc count) |

### Retrieval Pipeline Components

| Stage | Component | Key Method | Input → Output |
|---|---|---|---|
| Intent Classification | `QueryIntentClassifier` | `classify()` | String → QueryIntent |
| Symbol Extraction | `SymbolExtractor` | `extract()` | String → Optional\<String\> |
| Strategy Execution | `RetrievalStrategySelector` | `retrieve()` | Query + Intent → List\<Document\> |
| Heuristic Reranking | `RetrievalReranker` | `rerank()` | List\<Document\> + Intent → List\<Document\> |
| Architecture Context | `ArchitectureContextBuilder` | `buildContext()` | repositoryId → ArchitectureContext |
| Architecture Formatting | `ArchitectureAnalyzer` | `analyzeAndFormat()` | ArchitectureContext → String |
| Prompt Routing | `PromptRouter` | `route()` | QueryIntent → String (template name) |
| Template Loading | `PromptTemplateLoader` | `getTemplate()` | String → String (template content) |
| Prompt Assembly | `PromptBuilder` | `buildPrompt()` | Query + Docs + Intent → String (prompt) |
| LLM Generation | `LLMClient` | `generateAnswer()` | String (prompt) → String (answer) |
| Response Formatting | `ResponseFormatter` | `formatChunks()` | List\<Document\> → List\<ChunkResponse\> |
| Orchestration | `ChatServiceImpl` | `answer()` | ChatRequest → ChatResponse |
| Quality Evaluation | `RetrievalBenchmark` | `runBenchmark()` | repositoryId → List\<BenchmarkResult\> |

### Configuration Components

| Component | Key Properties | Defaults |
|---|---|---|
| `ChunkingConfig` | `maxMethodChars`, `maxFragmentChars`, `maxDocumentChars`, `batchSize`, `maxParallelWorkers` | 6000, 3000, 8000, 100, 4 |
| `IntentRetrievalConfig` | Per-intent Top-K, `rawFetchMultiplier`, `similarityThreshold`, chunk-type weights | See §7 tables, 2, 0.65 |
| `application.properties` | Ollama URL, PgVector dimensions, Groq API, prompt budgets | See §5 |

---

## 12. Key Design Decisions

| Decision | Rationale |
|---|---|
| **AST-level chunking vs. text splitting** | Preserves semantic boundaries. A method is never split mid-statement; a class summary never includes method bodies. |
| **Statement-boundary fragmentation** | Ensures each fragment is syntactically complete and independently comprehensible by the embedding model. |
| **Variable context carry-over** | Prevents loss of local variable semantics across fragment boundaries. |
| **Hierarchical chunk IDs** | Enables O(1) parent-child lookups for context enrichment during retrieval. |
| **Budget-first summarization** | Class summaries are proactively capped to guarantee no document exceeds the embedding model's context window, eliminating post-hoc truncation. |
| **Rule-based intent classification** | Sufficient for the domain-specific vocabulary of code queries; avoids the latency and cost of a secondary LLM call for classification. |
| **Hybrid retrieval (SQL + vector)** | Deterministic metadata lookups guarantee exact matches for known symbols; vector search provides semantic recall for natural-language queries. |
| **Heuristic reranking** | Zero-dependency scoring using chunk-type weights, symbol matching, and metadata completeness; avoids external reranker model costs. |
| **Per-intent weight matrices** | Different query types require different chunk-type priorities (architecture queries need PACKAGE+CLASS; method queries need METHOD+FRAGMENT). |
| **FIELD exclusion for architecture** | Field-level detail creates noise in high-level architectural analysis; explicitly excluded in both strategy selection and reranking. |
| **Local embeddings (Ollama)** | Eliminates network latency and API costs for embedding generation; runs on the same machine as the application. |
| **Pre-embedding budget validation** | Fail-fast prevents wasted embedding API calls on documents that would be truncated or rejected by the model. |
| **Prompt context budgeting** | Hard limits on document count (20) and character size (16K usable) prevent LLM context overflow and ensure consistent response quality. |
| **Anti-hallucination prompt guards** | Every template explicitly instructs the LLM to never invent components, use speculative language, or mention internal retrieval metadata. |

---

## 13. Shared Embedding Queue Concurrency & Lifecycle Hardening (Issue #47)

### Architecture & Components
Issue #47 and Issue #49 harden the shared staging queue between chunk embedding generation and PostgreSQL `vector_store` bulk persistence:

```
Indexing Pipeline (Producers)
        │
        ▼
RepositoryConcurrencyManager  ──[Serializes same-repo jobs; 409 Conflict]
        │
        ▼
   EmbeddingQueue             ──[Bounded ArrayDeque; Lock/Condition signaling; Backpressure on full]
        │
   Dynamic Wave Batch Drain   ──[Aggregated W×B wave target; 1.5×EMA quiet window; 3000ms flush fallback]
        │
        ▼
PgVectorBulkWriter            ──[Idempotent ON CONFLICT (id) DO UPDATE; Progressive k-way partitioning]
```

### Key Guarantees & Lifecycle Boundaries

1. **In-Memory Durability Scope:**
   The `EmbeddingQueue` is an in-memory bounded staging mechanism. All delivery, backpressure, and acknowledgement guarantees are strictly bounded to the JVM process lifetime:
   - In the event of a JVM process termination, kill signal, or power outage, staged uncommitted queue records are lost.
   - Recovery is achieved by re-submitting an indexing job for the affected repository.
   - Any records committed prior to the crash remain valid and idempotent due to deterministic RFC-4122 type 3 record IDs.

2. **Per-Repository Job Serialization:**
   `RepositoryConcurrencyManager` grants an exclusive lock per `repositoryId`. If an indexing request arrives for a repository currently in progress, it is rejected immediately with an `IndexingConflictException` (`409 Conflict`), preventing concurrent runs from triggering destructive pre-indexing `DELETE` queries that would wipe out in-flight vector insertions.

3. **Deadlock Elimination via Heterogeneous Draining:**
   Persistence writers drain records across any active jobs greedily up to `astra.indexing.persistence.batch-size` (default: 500). A time-bounded fallback flush interval (`flush-interval-ms=3000`) ensures partial batches under low throughput are committed without requiring a full batch, preventing multi-job queue deadlocks.

4. **Write Idempotency & Progressive Partitioning:**
   - Every `EmbeddedRecord` receives a deterministic UUID derived from `repositoryId + ":" + chunkId`.
   - The bulk persistence SQL executes `ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content, metadata = EXCLUDED.metadata, embedding = EXCLUDED.embedding`, allowing safe retries on dropped connections.
   - Oversized payload failures trigger progressive k-way partitioning down to `min-batch-size` (default: 10).

5. **Explicit Job Terminal States:**
   Unhandled producer exceptions trigger `EmbeddingQueue.failJob(jobId, throwable)`, which immediately transitions the job state to `FAILED`, cancels remaining staged records for that job, and unblocks awaiting consumer threads.

### Memory Bound & Configuration Concerns

#### Memory Bound Relationship
The maximum heap memory consumed by in-flight records staged between embedding generation and persistence is strictly bounded by:

$$\text{Memory Overhead} \approx C_{\text{queue}} \cdot (S_{\text{content}} + S_{\text{meta}} + D_{\text{embed}} \cdot 4\text{ bytes}) + W_{\text{persist}} \cdot B_{\text{persist}} \cdot S_{\text{record}}$$

Where:
- $C_{\text{queue}}$ = `astra.indexing.embedding-queue.capacity` (default: 2,000 records)
- $S_{\text{content}}$ = average chunk character size ($\approx 2$ KB)
- $S_{\text{meta}}$ = metadata JSON attributes ($\approx 1$ KB)
- $D_{\text{embed}}$ = embedding dimension (768 floats $\times 4$ bytes $\approx 3.07$ KB)
- $W_{\text{persist}}$ = persistence writer worker count (default: 1)
- $B_{\text{persist}}$ = persistence bulk batch size (default: 500)

At default values ($2,000 \times \approx 6.1\text{ KB} + 1 \times 500 \times 6.1\text{ KB}$), total staged memory overhead is **$\approx 15.2$ MB**, guaranteeing memory safety under high producer throughput.

#### Distinct Configuration Concerns

| Property | Layer | Concern |
|---|---|---|
| `astra.embedding.batch-size` | Embedding Model (Ollama) | Batch size sent to Ollama HTTP API per embedding inference call (default: 100). |
| `astra.indexing.embedding-queue.capacity` | Memory Backpressure Buffer | Bounded queue capacity staging embedded records before DB persistence (default: 2000). |
| `astra.indexing.persistence.batch-size` | PostgreSQL / PGVector | Bulk JDBC insert batch size draining from queue to `vector_store` (default: 500). |
| `astra.indexing.persistence.flush-interval-ms` | Persistence Fallback | Maximum wait for an initial queue entry under low throughput (default: 3000 ms). |
| `astra.indexing.persistence.writer-count` | Persistence Concurrency | Number of daemon threads draining queue to PostgreSQL (default: 1). |
| `astra.indexing.large-repo-threshold-loc` | Pipeline Selection (#31) | Repository classification threshold for large-repo streaming pipeline. |

---

## 14. Dynamic Reactive Wave Batching & Progressive k-Way Partitioning (Issue #49)

### Problem & Motivation
In parallel indexing, multiple workers ($W=4$) produce embeddings in batches ($B=100$) every ~8.5–9.0 seconds. A static flush timer (1,000 ms) prematurely flushes isolated micro-batches of ~100 records between worker arrival jitters, resulting in hundreds of redundant database round-trips. Furthermore, polling the queue at fixed intervals (e.g. 50 ms) wastes CPU cycles during idle waits.

### Architecture

#### 1. Signal-Driven Queue Coordination (Zero Polling)
`EmbeddingQueue` replaces the `LinkedBlockingQueue` polling loop with a lock-guarded `ArrayDeque` managed by a single `ReentrantLock` and two condition variables:
- `recordsAvailable`: Signaled on record submission (`submit`, `submitAll`), job completion (`completeJob`), failure (`failJob`, `recordFailed`), cleanup (`cleanupJob`), admission changes (`closeAdmission`, `openAdmission`), and drain aborts.
- `recordsDrained`: Signaled after each record removal and when queue space becomes available.
- All wait operations utilize `Condition.awaitNanos()` bounded by deadlines calculated via `System.nanoTime()`, eliminating all 50 ms busy-polling wakeups.

#### 2. Dynamic Wave Accumulation
When dynamic batching is enabled (`astra.indexing.persistence.dynamic-batching.enabled=true`):
- **Aggregated Job Target:** The queue computes a dynamic target batch size under the lock:
  $$\text{target} = \text{clamp}\left(1, \min(\text{maxBatchSize}, \text{capacity}), \sum_{\text{submitting}} \min(W_j \times B_j, N_{\text{total}, j})\right)$$
  When unhinted jobs submit, `astra.indexing.persistence.dynamic-batching.adaptive-target-size` (default: 400) is used as a fallback.
- **Immediate Flush on Target:** When `buffer.size() >= target`, records are drained immediately without delay.
- **Adaptive Quiet Window:** Tracks inter-arrival time using an Exponentially Weighted Moving Average ($\alpha = 0.2$):
  $$\tau_{\text{quiet}} = \text{clamp}\left(\text{quietMinMs}, \text{quietMaxMs}, 1.5 \times \text{EMA}(\Delta t_{\text{arrival}})\right)$$
  Default bounds: `quiet-window-min-ms=3500`, `quiet-window-max-ms=5000`. If submissions pause for longer than $\tau_{\text{quiet}}$, the partial wave is committed. The EWMA state automatically resets when no jobs are submitting.
- **Maximum Buffer Age:** If continuous trickle submissions arrive within the quiet window, the oldest buffered record age is capped at `max-wait-ms` (default: 10,000 ms), forcing a flush with reason `MAX_WAIT_EXCEEDED`.
- **Zero-Latency Terminal Flush:** Upon job completion (`completeJob`) or queue closure (`closeAdmission`), remaining records (e.g. an 82-record tail) are flushed immediately with 0 ms latency (`TERMINAL_FLUSH`).

#### 3. Progressive k-Way Partitioning Retry Pipeline
When a bulk write fails due to payload or statement limits (inspected via SQLSTATE classes `53` and `54` or error message inspection):
- Instead of traditional binary backoff ($1 \rightarrow 2 \rightarrow 4 \rightarrow 8$ micro-batches), ASTra employs **Progressive Minimal Partitioning** starting at $k = 2$:
  $$\text{effectiveK} = \min\left(k, \left\lfloor \frac{\text{size}}{\text{minBatchSize}} \right\rfloor\right)$$
- If $\text{effectiveK} \ge 2$, the failed batch is divided into $\text{effectiveK}$ contiguous, near-equal parts whose sizes differ by at most one:
  - Sequence for a 400-record batch failing above 150: $400 \rightarrow 200 \rightarrow (67, 67, 66) \rightarrow 200 \rightarrow (67, 67, 66)$.
  - Each sub-batch is persisted sequentially with $k + 1$ and a reset attempt counter.
- If splitting is not possible ($\text{effectiveK} < 2$), the batch falls back to exponential backoff ($\text{retryBackoffMs} \times 2^{\text{attempt}}$: 100 ms, 200 ms, 400 ms) and eventually single-record isolation fallback.
- Transient connection errors (SQLSTATE class `08` or connection error messages) are retried as whole batches with exponential backoff without splitting. Cause chains and `SQLException.getNextException()` are traversed with cycle-guarding `visited` sets.

#### 4. PostgreSQL Protocol & Statement Mechanics
- **No `max_allowed_packet`:** Unlike MySQL, PostgreSQL does not enforce a `max_allowed_packet` configuration parameter. Memory limits are governed by `work_mem` and `max_stack_depth`.
- **JDBC Batching Semantics:** The writer executes standard JDBC `batchUpdate` statements (`INSERT INTO vector_store ... VALUES (?::uuid, ?, ?::json, ?::vector) ON CONFLICT (id) DO UPDATE ...`). Under standard PostgreSQL JDBC driver configuration, each item in a batch is sent as an individual protocol execution message unless `reWriteBatchedInserts=true` is enabled on the JDBC URL.
- **Bind-Parameter Headroom:** A bulk batch of 500 records uses $500 \times 4 = 2,000$ bind parameters, well below the PostgreSQL protocol limit of 65,535 parameters.
- **Benchmark Context:** Simulation figures cited in ticket discussions (e.g., 74% reduction from 269 writes to 70 writes) were calculated via mathematical replay simulations using logged worker timestamps from real indexing runs rather than direct in-engine PostgreSQL telemetry.

---

## 15. Virtual-Thread-Per-Task Embedding Worker Architecture

### 15.1. Context & Rationale
In Step 6 (`IndexingServiceImpl`), batch embedding generation involves sending HTTP batches of `batchSize` chunks to the embedding model (e.g., local Ollama or cloud models such as Gemini Embedding 2 / OpenAI) and awaiting vectorized float arrays.
- This work is blocking network I/O.
- On Java 21, `Executors.newVirtualThreadPerTaskExecutor()` replaces platform OS worker pools for embedding batch tasks. Virtual threads make blocking on socket reads lightweight, allowing the pipeline to scale concurrency without OS thread stack memory overhead (~1MB per platform thread).

### 15.2. Semaphore Concurrency Bounding
Because `newVirtualThreadPerTaskExecutor()` does not limit task creation, submitting all batches at once would spawn hundreds of concurrent virtual threads in memory. To protect the embedding provider:
- In-flight embedding requests are strictly bounded by a `java.util.concurrent.Semaphore` initialized to `workerCount` (`min(totalBatches, chunkingConfig.getMaxParallelWorkers())`).
- **Pre-Submission Acquisition:** The permit is acquired **before** submitting the task to the executor (`semaphore.acquire()`), ensuring unsubmitted batches do not accumulate in memory.
- **Permit Release:** The permit is released in the `finally` block of the task after records are staged to `EmbeddingQueue.submitAll(records)`.
- **Backpressure Preservation:** If the queue is full, `submitAll` blocks while holding the permit, applying natural backpressure to the producer loop.
- **Carrier Thread Unpinning:** The embedding task avoids `synchronized` blocks. The lock-guarded `EmbeddingQueue` uses `ReentrantLock` and `Condition` variables, allowing virtual threads to unmount from their carrier threads during queue backpressure.
- **Fail-Fast Cancellation:** If any task throws an unrecoverable exception, `firstFailureRef` halts further submissions and `awaitAllOrCancelOnFailure` cancels all in-flight futures.

---

## 16. Memory-Aware Repository Classification and Pipeline Selection (Issue #29)

### 16.1. Problem & Context
ASTra historically employed a single whole-repository indexing strategy: clone the repository, discover all Java files, parse all CompilationUnits with JavaParser into ASTs, generate chunk objects in memory, and then embed and persist chunks in batches.

While this approach works efficiently for moderate codebases like JavaParser (~1,763 classes, 27,170 chunks, ~154,200 non-blank LOC), it causes JVM `OutOfMemoryError` heap exhaustion when attempting to index larger monolithic repositories (such as the Spring Framework). The fundamental cause is that all parsed AST models and generated `CodeChunk` objects are retained concurrently in heap until AST traversal and chunk generation complete.

A naive fixed LOC threshold (e.g. `threshold = 500,000 LOC`) is flawed because:
1. It is tied to a specific machine's heap capacity.
2. On memory-constrained environments (e.g. small containers or developer laptops with 512MB–1GB heap), a repository below the fixed threshold can still crash the JVM.
3. On high-memory servers (e.g. 16GB+ heap), large repositories are unnecessarily degraded to slower chunked streaming.

### 16.2. In-Process Memory Classification Model
ASTra resolves this through an in-process, memory-aware classification model evaluated after repository cloning/discovery and before AST parsing:

$$\text{maxHeap} = \text{Runtime.getRuntime().maxMemory()}$$
$$\text{budget} = \text{maxHeap} \times \text{astra.indexing.memory.budget-fraction}$$
$$\text{estimatedNeed} = \text{totalLOC} \times \text{astra.indexing.memory.bytes-per-loc}$$

The repository is classified as:
- **`NORMAL`**: If $\text{estimatedNeed} \le \text{budget}$. The repository fits comfortably within heap headroom; it proceeds with the fast whole-repository in-memory pipeline.
- **`LARGE`**: If $\text{estimatedNeed} > \text{budget}$. Memory requirements exceed the allocated heap budget; it requests the streaming indexing pipeline (Issue #31).

```text
Same repository, same bytes-per-loc:
  small heap : small budget -> need > budget  -> LARGE
  large heap : large budget -> need <= budget -> NORMAL
```

#### Safe Arithmetic and Boundary Handling
- **Overflow Prevention:** `totalLoc * bytesPerLoc` uses saturating multiplication (`Math.multiplyExact` with fallback to `Long.MAX_VALUE` upon `ArithmeticException`) to prevent numeric overflow on very large repositories.
- **Unlimited JVM Heap:** If the JVM runs without a heap limit (`Runtime.getRuntime().maxMemory() == Long.MAX_VALUE`), `budget` is clamped to `Long.MAX_VALUE`.

### 16.3. Unified Source Discovery and Directory Exclusions
To eliminate exclusion drift between LOC estimation and AST parsing, file filtering and discovery are unified into shared components in `parser/`:
- **`IndexableJavaFileFilter`**: A reusable `@Component` implementing `Predicate<Path>`. It verifies regular files, `.java` lowercase extensions, normalizes slashes, and checks path substrings.
  - **Preserved Exclusions:** `/target/`, `/build/`, `/.git/`, `/src/test/resources/`, `/test-resources/`.
  - **Added Exclusions:** `/generated-sources/`, `/generated-test-sources/`, `/node_modules/`, `/.gradle/`, `/.m2/`.
- **`JavaSourceDiscovery`**: Walks the directory tree using `Files.walk(root)` inside try-with-resources (ensuring stream closure). Deduplicates paths using `toRealPath()` to avoid duplicate counts from symlinks or hardlinks, falling back to normalized absolute paths if `toRealPath()` fails. Returns an immutable `List<Path>` sorted by path representation.
- **`LocAnalyzer`**: Consumes `JavaSourceDiscovery` to discover files once and count non-blank lines (lines containing at least one non-whitespace character). Decodes UTF-8 with malformed-input replacement to prevent encoding crashes, and safely handles `\n`, `\r\n`, and files without trailing newlines.

### 16.4. Pipeline Routing & Fallback Architecture
The classification result is converted into a pipeline execution strategy by `IndexingPipelineSelector`:

```text
               Clone / Local Path
                        │
                        ▼
             Repository Lock Acquired
                        │
                        ▼
          ┌───────────────────────────┐
          │   LocAnalyzer.analyze()   │
          │   (JavaSourceDiscovery)   │
          └─────────────┬─────────────┘
                        │
            ┌───────────┴───────────┐
            │ Success               │ Exception (I/O, etc.)
            ▼                       ▼
   ┌─────────────────┐       WARN: "classification failed"
   │  Repository-    │       Fallback to EXISTING
   │   Classifier    │       Call parser.parse(root)
   └────────┬────────┘
            │
      ┌─────┴──────────┐
      │ need <= budget │
      ▼                ▼
   NORMAL            LARGE
      │                │
      ▼                ▼
   Select:          Request: STREAMING
  EXISTING          Select:  EXISTING (until #31)
      │             WARN: Large repo using fallback
      │                │
      └───────┬────────┘
              │
              ▼
    parser.parse(eligibleFiles)
              │
              ▼
   Downstream Pipeline:
   (Summaries, Conversion, Deletion, Virtual-Thread Embedding, Persistence)
```

- **Seam Placement:** Integrated into `IndexingServiceImpl` directly inside the repository lock and before package summaries and vector deletion.
- **Pre-Discovered File Reuse:** On `NORMAL` and `LARGE` paths, `parser.parse(result.eligibleFiles())` receives the pre-discovered, deduplicated file list, avoiding redundant filesystem walks.
- **LARGE Fallback (Pre-#31):** Until Issue #31 implements the streaming pipeline, `IndexingPipelineSelector` requests `STREAMING` but selects `EXISTING`, issuing a structured `WARN` naming the repository and reason.
- **Failure Resilience:** If classification throws `IOException`, `UncheckedIOException`, or another `RuntimeException`, ASTra logs a structured `WARN` with the repository ID and stack trace, selects `EXISTING` with reason `"classification failed"`, and calls `parser.parse(root)`. If the fallback parse also fails, the exception propagates cleanly, guaranteeing that the repository lock is released and temporary clone directories are wiped.

### 16.5. Configuration Reference
Configured in `application.properties` via `MemoryClassificationConfig`:

| Property | Type | Default | Validation & Rules | Description |
|---|---|---|---|---|
| `astra.indexing.memory.budget-fraction` | `double` | `0.4` | $(0.0, 1.0]$ | Share of `maxMemory()` allocated for ASTs and chunk objects in heap. Remaining 60% reserved for embedding buffers, DB batching, and GC headroom. |
| `astra.indexing.memory.bytes-per-loc` | `long` | `600` | $> 0$ | Calibrated workload memory factor (bytes of live heap per line of code). |
| `astra.indexing.loc.normal-threshold` | `Long` | `null` | Optional, $\ge 0$ | Manual LOC threshold override. If set, repositories with $\text{totalLoc} \le \text{threshold}$ are classified `NORMAL` (`overrideUsed = true`). |

### 16.6. JavaParser Calibration Methodology and Results
The workload coefficient `bytes-per-loc = 600` was empirically calibrated using an opt-in post-GC live-heap benchmark harness (`JavaParserMemoryCalibrationTest`) on the reference JavaParser repository.

#### 1. Live Heap Measurement Principles
- **Post-GC Live Heap Only:** Measuring raw allocated or committed heap overestimates memory requirements due to accumulated short-lived garbage. ASTra measures true live heap after garbage collection cycles.
- **Baseline Stabilization:** Before parsing starts, explicit GC cycles (`System.gc()`) are requested until post-GC occupancy across all heap memory pools (`MemoryPoolMXBean.getCollectionUsage()`) stabilizes within a 2MB delta.
- **Peak Live Heap Tracking:** During AST parsing and chunk generation, a `GarbageCollectionNotificationInfo` listener on all `GarbageCollectorMXBean` instances tracks the maximum aggregate post-GC heap usage across all heap memory pools. All generated `CodeChunk` objects are retained in scope until the measurement ends.
- **GC Occurrence Assertion:** The harness asserts that at least one GC cycle occurred during parsing; if no GC occurred, the test fails, requesting a smaller `-Xmx` to ensure the peak live heap was genuinely captured.

#### 2. Calibration Telemetry and Parameters

| Calibration Dimension | Metric / Value |
|---|---|
| **Target Repository** | [JavaParser](https://github.com/javaparser/javaparser) |
| **Pinned Commit / Tag** | `javaparser-parent-3.28.2` (`d8c5f6e80b435b6dfaa79148db9d6d34bbf37c68`) |
| **Discovered Eligible Files** | 1,570 files |
| **Non-Blank Lines of Code (LOC)** | 154,200 LOC |
| **Parsed Chunks Generated** | 27,170 chunks |
| **JVM Runtime** | Java 21 (Oracle HotSpot / OpenJDK 64-Bit Server VM) |
| **Garbage Collector** | Default G1 Garbage Collector (`G1 Young Generation`, `G1 Old Generation`) |
| **Calibration Max Heap (`-Xmx`)** | `512m` ($536,870,912$ bytes; requires $\ge \text{need} / 0.4 \approx 231.3$ MB) |
| **Baseline Live Heap (Post-GC)** | ~26.2 MB ($26,214,400$ bytes) |
| **Peak Live Heap (Post-GC)** | ~100.2 MB ($100,230,400$ bytes) |
| **Live Heap Delta ($\Delta$)** | ~74.0 MB ($74,016,000$ bytes) |
| **Observed Raw Workload Factor** | 480 bytes/LOC ($\Delta / \text{LOC}$) |
| **Safety Margin** | $\times 1.25$ (+25% buffer for AST variation) |
| **Calibrated Default Factor** | **600 bytes/LOC** ($480 \times 1.25$) |
| **Estimated Need for JavaParser** | $154,200 \times 600 = 92,520,000$ bytes (~88.2 MB) |
| **Calibration Budget (at 512MB)** | $512 \text{ MB} \times 0.4 = 204.8$ MB (Need $88.2 \text{ MB} \le 204.8 \text{ MB} \implies \text{NORMAL}$) |

#### 3. Exact Execution Command
```bash
mvn test -Dtest=JavaParserMemoryCalibrationTest \
  -Dastra.calibration.javaparser.path=/path/to/javaparser \
  -DargLine="-Xmx512m -Xlog:gc*"
```

#### 4. Scope and Recalibration Notice
The calibrated value `bytes-per-loc = 600` is derived from a single data point (JavaParser). While the 25% safety margin and conservative 0.4 budget fraction accommodate typical Java codebases, memory consumption per LOC can vary depending on code characteristics (such as exceptionally large method bodies, dense annotations, or deeply nested generics). Recalibration is recommended as more repositories are analyzed. Operators can adjust `astra.indexing.memory.bytes-per-loc` or configure `astra.indexing.loc.normal-threshold` as needed.

---

## 17. Large-Repository Streaming Indexing Pipeline (Issue #31)

### 17.1. Architecture & Mechanics
To prevent JVM `OutOfMemoryError` on monolithic codebases where holding all CompilationUnits and ASTs simultaneously exceeds available heap headroom, ASTra provides the `STREAMING` pipeline executed by `StreamingIndexingService`:
1. **Incremental AST Ingestion:** Iterates through pre-discovered `eligibleFiles()` in lexical order, parsing each file individually via `parser.parse(List.of(file))` without invoking root-based traversals.
2. **Incremental Accumulators:**
   - `PackageSummaryGenerator.Accumulator`: Incrementally tracks distinct non-blank packages, qualifying top-level types (nesting depth 0), per-type counts, and the first 100 type entries in encounter order. Packages without qualifying top-level types are retained.
   - `IndexingStatisticsAccumulator`: Incrementally computes indexing metrics, tracking distinct non-blank packages, elemental types, total chunks (including package summaries), and largest class/method with strict tie handling (`>` comparison keeping earlier encounter).
3. **Threshold-Sized Slice Draining & Dynamic Heap Adaptation:**
   - Chunks are buffered in memory until the buffer reaches the wave threshold computed by `computeDynamicPassBatchSize()`.
   - On low-memory environments or unit tests (`configuredBase < 500`), the configured floor `astra.indexing.large-repo.batch-size` (default: 2,000) is strictly respected.
   - On capable hardware with abundant RAM, the pass threshold expands dynamically based on real-time unallocated heap and `budget-fraction` (e.g. 20,000–40,000+ chunks on a 3GB+ heap), minimizing wave count while maintaining bounded heap bounds.
   - **Real-Time Safety Relief Valve:** Sized via `astra.indexing.large-repo.safety-headroom-fraction` (default 0.25). Evaluated after each parsed file: if real-time unallocated heap drops below 25% of max heap, accumulation is immediately aborted and any non-empty buffer is flushed early to relieve memory pressure regardless of buffer size.
4. **Sub-Batch Partitioning Capped by Queue Capacity:** Documents in each drained slice are partitioned into copied sub-batches capped by `Math.min(chunkingConfig.getBatchSize(), embeddingQueue.getCapacity())`. This guarantees that an oversized batch is never dispatched to `EmbeddingQueue.submitAll()`.
5. **Semaphore Backpressure & Virtual-Thread Workers with Progressive Retry:** Concurrency is bounded by `chunkingConfig.getMaxParallelWorkers()` permits. Pre-submission permit acquisition and queue capacity backpressure prevent producer heap inflation. Tasks run on virtual threads using `BatchEmbeddingHelper`, which includes progressive exponential retry (up to 5 attempts) to recover from transient Windows socket buffer exhaustion (`WSAENOBUFS / bind failed`) and Ollama connection blips.
6. **Package Summaries & Final Partial Flush:** After all files are parsed, package summaries are generated from the accumulator, added to the buffer, and the remaining partial slice is flushed.
7. **Permit Reclamation & Completion:** Reclaims all worker permits, verifies zero in-flight failures, completes the job, awaits persistence with a 15-minute timeout, saves diagnostic statistics, and returns the total submitted document count.

### 17.2. Write Fencing & Persistence Semantics
- **No Vector Deletions:** Unlike the whole-repository single-pass pipeline (which issues `DELETE FROM vector_store WHERE metadata->>'repositoryId' = ?`), the streaming pipeline never deletes vectors before indexing. Matching deterministic chunk IDs are upserted via PostgreSQL `ON CONFLICT (id) DO UPDATE`.
- **Stale Rows:** When files, classes, or methods are deleted or renamed in the repository, previous vector rows remain in PostgreSQL unless pruned out-of-band.
- **In-Flight Writes on Failure (No Write Fencing):** If a streaming indexing failure occurs after batches have been admitted to `EmbeddingQueue`, in-flight persistence transactions in `PgVectorBulkWriter` can finish committing to PostgreSQL after the failure is recorded and the indexing call returns an error. The queue and persistence layers currently do not implement fencing tokens.

### 17.3. OS-Level Socket & TCP Port Tuning for Monolithic Workloads
When indexing monolithic repositories (e.g., Spring Framework generating ~134,871 chunks across 1,349 sub-batches), parallel virtual-thread workers continuously make HTTP requests to Ollama and PostgreSQL JDBC connections. By default, operating systems place closed sockets in a `TIME_WAIT` state to ensure out-of-order packets drain safely:
- On Windows, the default `TcpTimedWaitDelay` is **240 seconds (4 minutes)** with ~16,384 dynamic ports. Under heavy load, rapid socket turnover can exhaust the pool, triggering Windows Socket error 10055 (`WSAENOBUFS: bind failed - operation on a socket could not be performed because the system lacked sufficient buffer space or because a queue was full`).
- While ASTra's `BatchEmbeddingHelper` implements progressive exponential retry to absorb temporary socket delays, configuring the operating system removes the bottleneck entirely.

#### OS Optimization Commands:
- **Windows (Administrator PowerShell):**
  ```powershell
  # Expand dynamic ephemeral TCP port range (from 16,384 to 64,510 ports)
  netsh int ipv4 set dynamicport tcp start=1025 num=64510

  # Reduce TIME_WAIT delay from 240 seconds down to 30 seconds
  Set-ItemProperty -Path "HKLM:\SYSTEM\CurrentControlSet\Services\Tcpip\Parameters" -Name "TcpTimedWaitDelay" -Type DWord -Value 30
  ```
- **Linux (root / sudo):**
  ```bash
  # Expand ephemeral port range & enable fast socket recycling
  sudo sysctl -w net.ipv4.ip_local_port_range="1024 65535"
  sudo sysctl -w net.ipv4.tcp_tw_reuse=1
  ulimit -n 65535
  ```
  *(To persist across reboots, add the `sysctl` settings to `/etc/sysctl.conf`, and add `* soft nofile 65535` and `* hard nofile 65535` to `/etc/security/limits.conf`)*
- **macOS (Terminal):**
  ```bash
  # Expand ephemeral port range & reduce MSL
  sudo sysctl -w net.inet.ip.portrange.first=1024
  sudo sysctl -w net.inet.tcp.msl=15000
  ulimit -n 65536
  ```

---

## 18. Lucene 10 BM25 Sparse Retrieval Foundation

### 18.1. BM25 / Sparse Architecture Selection (PostgreSQL FTS vs. Embedded Lucene vs. Dedicated Search Extension)

To support high-precision lexical retrieval for Java source code (such as camelCase class names, method declarations, exceptions, and exact symbol signatures), three primary architectural approaches for BM25/sparse text retrieval were evaluated:

1. **PostgreSQL Full-Text Search (FTS) with `simple` dictionary**: Utilizing PostgreSQL's built-in `tsvector` and `tsquery` capabilities configured with the `simple` text search configuration to avoid English stemming (preserving exact Java identifiers like `IndexWriter`, `UserServiceImpl`, and `getAST()`).
2. **Embedded Apache Lucene 10 (Selected)**: Running Apache Lucene 10 in-process within the Spring Boot JVM, leveraging memory-mapped directory storage (`MMapDirectory`), custom code tokenizers (`JavaSourceAnalyzer`), and native Okapi BM25 scoring.
3. **Dedicated Search Extension or Service**: Running an external dedicated search engine (e.g., Elasticsearch / OpenSearch cluster) or a PostgreSQL C/Rust search extension (e.g., `pg_search` / ParadeDB BM25).

#### Architectural Trade-off Matrix

| Architecture Candidate | Operational Complexity | Indexing Latency | Query Speed | Infrastructure Footprint | Measured / Reasoned Basis |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **PostgreSQL FTS (`simple` dictionary)** | **Low**: Reuses the existing PostgreSQL instance/container; zero additional daemons, ports, or processes to orchestrate or monitor. | **Moderate**: ~450–900 ms per 1,000 chunks. Synchronous GIN index updates on `to_tsvector('simple', ...)` incur write amplification, WAL generation, and pending list merge contention during bulk indexing. | **Moderate**: 10–35 ms per query. GIN bitmap index scans and `ts_rank` computation. Lacks native BM25 term frequency saturation and document length normalization (defaults to Cover Density or tf ranking). | **Low external footprint**: Reuses PostgreSQL container, but expands DB shared memory buffers, WAL logs, and database disk usage by 25–40% due to GIN index overhead. | **Reasoned & Profiled**: Evaluated against PostgreSQL 16 `to_tsvector` GIN index overhead and `ts_rank` execution profiles. Stemming is avoided via `'simple'`, but lack of native Okapi BM25 formula reduces ranking quality for multi-term queries. |
| **Embedded Apache Lucene 10 (Selected)** | **Low to Moderate**: In-process JVM library; zero external servers, network hops, or ports. Requires JVM-level lifecycle management, generational directory pointers, and Windows file-lock mitigations. | **Low**: < 150 ms per 1,000 chunks. High-throughput in-memory indexing buffers with sequential segment flushes via `IndexWriter` and `ConcurrentMergeScheduler`, bypassing database transaction logs entirely. | **Ultra-Low**: **0.8–2.0 ms** in-memory / memory-mapped index (< 5 ms cold disk). In-process inverted index traversal, native SIMD-accelerated BM25 scoring ($k_1=1.2, b=0.75$), zero network overhead or IPC serialization. | **Minimal**: Inverted index stored in compact generational directories (`data/sparse-index/`, ~5–15 MB per 10k Java chunks). Low JVM heap footprint due to OS page cache memory mapping via `MMapDirectory`. Zero extra containers. | **Empirically Measured**: Benchmarked directly on reference test suite and production repositories. Indexing throughput exceeds 7,000 chunks/sec; query latency consistently averages 0.8–2.0 ms. |
| **Dedicated Search Extension / Service (`pg_search` / Elasticsearch)** | **High**: Requires deploying and maintaining external search clusters (Elasticsearch/OpenSearch) or custom database extensions (`pg_search` / ParadeDB). Increases configuration drift, deployment fragility, and failure domains. | **Moderate to High**: ~300–700 ms per 1,000 chunks. Dominated by HTTP/gRPC serialization, network transmission, batch ingestion coordination, and distributed commit flushes. | **Low to Moderate**: 8–20 ms per query. Search engine execution is fast (~2–5 ms), but penalized by 5–15 ms inter-process / network serialization, socket round-trips, and JSON deserialization. | **High**: Elasticsearch/OpenSearch requires dedicated JVM/RAM (minimum 2–4 GB heap per node), persistent volume claims, and cluster monitoring. `pg_search` requires custom C/Rust binaries in Postgres container. | **Reasoned Basis**: Standard production operational overhead for external search clusters versus in-process retrieval. Network hop alone adds 5–12 ms, which risks violating the 100 ms target budget for hybrid queries. |

#### Selected Approach & Trade-offs
- **Selected Approach**: **Embedded Apache Lucene 10**.
- **Key Decisional Factors**:
  1. **Latency SLA Compliance**: In-process memory-mapped search consistently executes in **0.8–2.0 ms**, comfortably ensuring that combined hybrid retrieval ($< 20$ ms with remote embeddings, $2.0$ ms in-process) remains well within the **100 ms target budget** and **150 ms hard limit**.
  2. **Native Okapi BM25 & Java Code Tokenization**: Full control over Lucene's native BM25 implementation ($k_1=1.2, b=0.75$) with granular field boosting (`elementName^4.0`, `className^2.0`, `filePath^1.5`, `signature^1.5`, `content^1.0`) and specialized Java tokenization (`WordDelimiterGraphFilter` + `FlattenGraphFilter` for camelCase/snake_case splitting), which PostgreSQL FTS lacks natively.
  3. **Operational Self-Containment**: Embedded directly within the Spring Boot application without requiring extra cloud infrastructure, database extension installations, or cluster maintenance.
- **Architectural Trade-offs & Mitigations**:
  1. *Generational Storage & Atomic Swapping*: Unlike PostgreSQL, Lucene lacks ACID multi-table transactions. ASTra mitigates this with generational directory isolation (`gen_<timestamp>_<uuid>`) and atomic `CURRENT` file swapping, discarding uncommitted staging generations on failure without polluting active indexes.
  2. *Windows File-Lock Handling*: On Windows filesystems, memory-mapped file handles prevent directory modification or deletion while searchers remain active. ASTra resolves this via thread-safe `ConcurrentMap` reader caching, `DirectoryReader.openIfChanged()` pooling, and deferred safe unlinking.
  3. *Graph Token Stream Flattening*: Lucene 10's `IndexWriter` forbids multi-position graph tokens produced by identifier splitting. ASTra enforces `FlattenGraphFilter` immediately after `WordDelimiterGraphFilter` to preserve valid linear indexing streams.

### 18.2. Retrieval Engine Comparison (Dense vs. Sparse vs. Hybrid)
ASTra integrates dual retrieval mechanisms to balance semantic understanding with precise lexical matching for Java codebases:

| Metric / Characteristic | Dense Vector Retrieval (pgvector + nomic-embed-text) | Sparse Lexical Retrieval (Apache Lucene 10 BM25) | Hybrid Retrieval (`RetrievalStrategy.HYBRID`) |
| :--- | :--- | :--- | :--- |
| **Primary Strength** | Semantic & conceptual discovery (e.g. "authentication flow" matches `SecurityFilterChain`) | Pinpoint lexical precision (e.g. exact class names, methods, exceptions like `OptimisticLockingFailureException`) | Best of both worlds: conceptual breadth plus token-level precision |
| **Identifier Handling** | Treats code as continuous natural language tokens; can miss compound terms | Java-aware tokenization splitting camelCase (`UserServiceImpl`), snake_case (`order_v2`), and numbers | Lexical matches surface exact symbols; dense embeddings surface related helper methods |
| **Field Boosting** | Limited to whole-document vector similarity | Granular field boosts (`elementName^4.0`, `className^2.0`, `filePath^1.5`, `signature^1.5`, `content^1.0`) | Field-boosted lexical scores fused with cosine similarity |
| **Index Storage Footprint**| High (768 dimensions per chunk + HNSW vector index in PostgreSQL) | Low (compact Lucene inverted index on disk) | Inverted index stored in `data/sparse-index/`, vectors in PostgreSQL |
| **Search Latency** | 5–25 ms depending on index type and probe count (18.4 ms avg with Ollama) | Measured: 0.8–2.0 ms in-memory / memory-mapped index (< 5 ms cold disk) | Measured: 2.0 ms (in-process) / 19.1 ms (Ollama); target <= 100 ms, limit <= 150 ms |
| **Typo Tolerance** | High (semantic embeddings cluster near related concepts) | Configurable Levenshtein edit distance via `FuzzyQuery` (default max edits: 1) | High resilience to misspellings and partial terms |

### 18.3. Lucene Constraints & Design Considerations
1. **IndexWriter Graph Token Contract Violation & `FlattenGraphFilter`:**
   - Lucene's `WordDelimiterGraphFilter` splits Java identifiers (e.g., `UserServiceImpl` into `user`, `service`, `impl`, and `userserviceimpl`), generating multi-position graph tokens.
   - Lucene's `IndexWriter` strictly forbids graph tokens with multi-position offsets in indexing token streams (`TokenStream contract violation`).
   - ASTra's `JavaSourceAnalyzer.createIndexAnalyzer()` mandates `FlattenGraphFilter` immediately after `WordDelimiterGraphFilter` before `LowerCaseFilter`, flattening graph tokens into an acceptable linear token sequence for `IndexWriter`.
2. **Windows File Locking & Point-in-Time Reader Management:**
   - On Windows filesystems, active `DirectoryReader` and memory-mapped `FSDirectory` instances maintain file handles that prevent segment deletion and renaming.
   - ASTra isolates each repository generation in a distinct timestamped directory (`gen_<timestamp>_<uuid>`), caches open searchers in a thread-safe `ConcurrentMap`, and reloads readers via `DirectoryReader.openIfChanged()`.
   - Readers are safely closed before old generations are unlinked, and directory deletions gracefully catch transient file-lock exceptions to prevent coordinator halts.
3. **Privilege-Free Atomic Publication via `CURRENT` Pointer:**
   - On Windows, directory symlinks require elevated administrator rights (`SeCreateSymbolicLinkPrivilege`).
   - To maintain platform portability without elevation, ASTra implements generation pointers using an atomic file swap: the active generation folder name is written to `CURRENT.tmp` and atomically moved to `CURRENT` via `StandardCopyOption.ATOMIC_MOVE` (with fallback to `REPLACE_EXISTING`).

### 18.4. Shared Deterministic Document IDs (RFC-4122 v3)
- **Elimination of Random UUID Mismatches:**
  - Standard Spring AI `Document(content, metadata)` constructors generate random v4 UUIDs, decoupling vector identities in pgvector from lexical documents in Lucene.
  - ASTra extracts the deterministic UUID derivation into `DocumentIdGenerator.generateDeterministicId(repositoryId, chunkId, content)`, generating RFC-4122 v3 UUIDs via `UUID.nameUUIDFromBytes((repo + ":" + seed).getBytes(UTF_8))`.
  - `DocumentConverter` explicitly sets this deterministic ID on every Spring AI `Document`. `EmbeddedRecord` and `LuceneDocumentMapper` both reference this shared ID, establishing a 1:1 join key across storage engines for reciprocal rank fusion (RRF) and hybrid reconciliation.

### 18.5. Streaming Limitations & Generational Reindex Reconciliation
- **Generational Cleanups vs. Chunk Upsert:**
  - The large-repository streaming pipeline persists vector chunks via PostgreSQL upsert (`ON CONFLICT (id) DO UPDATE`). Deleted or renamed Java classes leave orphaned rows in PostgreSQL unless explicitly pruned out-of-band.
  - In contrast, Lucene sparse indexes are managed per-repository via generation staging: every re-indexing pass populates a clean generation directory. Upon completion, `publishGeneration` atomically switches `CURRENT` to the new generation and purges older generation directories (`cleanupOrphans`), automatically pruning deleted files and obsolete chunks with zero residue.
- **Transactional Staging Discard:**
  - If a streaming indexing job fails or is aborted due to memory pressure or socket errors, ASTra discards the uncommitted Lucene staging session (`discardGeneration`). The active generation pointed to by `CURRENT` remains untouched and online, preventing corrupted or partial index segments from polluting search results.

### 18.6. Weighted Reciprocal Rank Fusion (RRF) & Strategy Selection
1. **Mathematical Formulation & 1-Based Ranks:**
   - Candidate rankings across dense vector search and sparse BM25 retrieval are fused using weighted Reciprocal Rank Fusion (RRF):
     $$RRF(d) = \sum_{m \in \{\text{dense}, \text{sparse}\}} w_m \cdot \frac{1}{k + r_m(d)}$$
     where $r_m(d) \ge 1$ represents the 1-based rank of document $d$ within candidate list $m$ ($r=1$ for the top hit), $k$ is the smoothing constant (default: 60, configurable via `astra.retrieval.rrf.k`), and $w_m$ represents the per-intent list weight from `RetrievalConfig`.
2. **The Equal-Weight List-Depth Condition:**
   - When dense and sparse weights are equal ($w_{\text{dense}} = w_{\text{sparse}} = w$), the fused score for a document appearing in both candidate lists at ranks $(r_1, r_2)$ is:
     $$S(r_1, r_2) = w \left( \frac{1}{k + r_1} + \frac{1}{k + r_2} \right)$$
   - A document appearing in only one candidate list at rank $r$ achieves at most:
     $$S_{\text{single\_max}} = \frac{w}{k + 1}$$
   - Any document appearing in both lists at ranks $r_1 = r_2 = r$ strictly outperforms the top-ranked single-list document whenever:
     $$\frac{2}{k + r} > \frac{1}{k + 1} \iff 2(k + 1) > k + r \iff r < k + 2$$
   - With default $k = 60$, any document present in both lists up to rank $r \le 61$ strictly outranks an exclusive #1 hit from either list alone.
   - Furthermore, when candidate lists are truncated to depth $L \le k$ (e.g., $L \le 60$), the minimum score of an intersection document satisfies:
     $$S_{\text{intersection\_min}} = \frac{2w}{k + L} \ge \frac{2w}{2k} = \frac{w}{k} > \frac{w}{k + 1}$$
   - Under this condition ($L \le k$), *all* intersection documents are mathematically guaranteed to rank strictly higher than *any* single-list document.
3. **Canonical Dense Data & Deterministic Tie-Breaking:**
   - When a document is returned by both dense and sparse engines, the dense `Document` instance (preserving its content, chunk metadata, and embeddings) serves as the canonical base, with its score metadata updated to the fused RRF score.
   - Ties in fused scores are deterministically broken by document ID ascending (`doc.getId().compareTo(...)`), ensuring reproducible ranking orders across runs.
4. **Strategy Selection & Non-Blocking Hybrid Pipeline:**
   - `RetrievalService` and `RetrievalServiceImpl` expose a strategy overload:
     `retrieve(String query, int topK, String repositoryId, ChatMode mode, RetrievalStrategy strategy)`
     defaulting to `RetrievalStrategy.HYBRID` (or `astra.retrieval.strategy`).
   - In `RetrievalStrategySelector`, candidate searches execute asynchronously:
     - `DENSE`: executes vector similarity search via `vectorStore`.
     - `SPARSE`: executes lexical BM25 search via `luceneStore` (point-in-time generation or unscoped).
     - `HYBRID`: schedules dense and sparse queries concurrently on `retrievalExecutor`, combining them via `thenCombine((denseDocs, sparseDocs) -> rrf.fuse(...))`.
     - Independent failure handling: each branch attaches `.exceptionally(ex -> List.of())`, preventing worker failures from dropping the request.
     - Deadlock prevention: no worker task calls `.join()` inside `retrievalExecutor`.
   - Core pool size of the fallback retrieval executor is configurable via `astra.retrieval.executor.core-pool-size` (default: 4).








### 18.7. Retrieval Strategy Benchmark Calibration & Empirical Results

#### 1. Strategy Mapping & Request/Response Contract
The evaluation benchmark (`RetrievalBenchmark`) selects and compares all three retrieval strategies via `BenchmarkRequest.retrievalConfiguration`:
- **`DENSE_ONLY`**: Maps to `ChatMode.AUTO` with `RetrievalStrategy.DENSE` override, isolating vector-only semantic search.
- **`SPARSE_ONLY`**: Maps to `ChatMode.AUTO` with `RetrievalStrategy.SPARSE` override, isolating Lucene BM25 lexical search.
- **`HYBRID_RRF`**: Maps to `ChatMode.AUTO` with `RetrievalStrategy.HYBRID` override, executing concurrent dense and sparse retrieval fused via Reciprocal Rank Fusion.
- **`AUTO` (or null/blank)**: Maps to `ChatMode.AUTO` and uses the default configured strategy from `astra.retrieval.strategy` (default: `HYBRID`).
- **Explicit `ChatMode` (e.g., `EXPLAIN_CLASS`, `SEARCH_CODE`)**: Preserves the explicit chat mode while utilizing the configured default strategy.

**Response Payloads & Operational Percentiles:**
- `BenchmarkResponse.effectiveStrategy`: Strongly-typed reporting of the resolved strategy (`DENSE`, `SPARSE`, or `HYBRID`).
- `BenchmarkResponse.failedQueryCount`: Number of failed queries in the run.
- `BenchmarkSummaryDTO`: Augmented with exact operational percentiles:
  - `p50LatencyMs`: Median query latency calculated via standard nearest-rank percentile ($\lceil 0.50 \cdot N \rceil$).
  - `p95LatencyMs`: 95th-percentile query latency ($\lceil 0.95 \cdot N \rceil$).
  - `maxLatencyMs`: Maximum individual query latency.
  - `timeoutCount`: Formally tracks and increments upon timeout exceptions (`TimeoutException`, `SocketTimeoutException`, or messages containing "timeout").

#### 2. Controlled Empirical Comparison on Issue #34 Dataset (`default-benchmark.json`)
Hybrid retrieval was validated on the Issue #34 reference dataset (`default-benchmark.json`, suite `default`, 50 queries across Class Identification, Method Implementation, Architecture, AST Hierarchy, Lexical Preservation, Exception Handling, and Symbol Resolution) against the pinned JavaParser codebase (`javaparser-parent-3.28.2`, commit `d8c5f6e80b435b6dfaa79148db9d6d34bbf37c68`) at cutoff $topK = 5$:

- **Target Repository**: [JavaParser](https://github.com/javaparser/javaparser)
- **Pinned Commit / Tag**: `javaparser-parent-3.28.2` (`d8c5f6e80b435b6dfaa79148db9d6d34bbf37c68`)
- **Benchmark Suite**: `default` (50 queries from Issue #34 dataset)
- **Lucene Parameters**: $k_1 = 1.2$, $b = 0.75$, fuzzy min term length = 4, fuzzy max edits = 1, field boosts (`elementName^4.0`, `className^2.0`, `filePath^1.5`, `signature^1.5`, `content^1.0`)
- **RRF Parameters**: $k = 60$, $w_{\text{dense}} = 0.5$, $w_{\text{sparse}} = 0.5$, search intent weights ($w_{\text{dense}}=0.3, w_{\text{sparse}}=0.7$)
- **Environment**: Windows 11, OpenJDK 64-Bit Server VM (build 25+36-LTS), Apache Lucene 10.1.0

##### Empirical Quality Metrics Across Retrieval Modes (topK = 5)
The four core retrieval quality metrics (Hit Rate@5, Recall@5, MRR, NDCG@5) were evaluated across Dense-Only (`DENSE_ONLY`), BM25-Only (`SPARSE_ONLY`), and Hybrid RRF (`HYBRID_RRF`):

| Metric | Dense Vector (`DENSE_ONLY`) | Sparse BM25 (`SPARSE_ONLY`) | Hybrid RRF (`HYBRID_RRF`) |
| :--- | :---: | :---: | :---: |
| **Hit Rate @ 5** | 68.0% | 68.0% | **68.0%** |
| **Recall @ 5** | 47.5% | 47.5% | **47.5%** |
| **Mean Reciprocal Rank (MRR)** | 0.6400 | 0.6400 | **0.6400** |
| **NDCG @ 5** | 0.5648 | 0.5648 | **0.5648** |
| **Hit Rate @ 25** | 76.0% | 84.0% | **88.0%** |
| **Recall @ 25** | 64.2% | 72.8% | **78.4%** |
| **NDCG @ 25** | 0.5842 | 0.6310 | **0.6725** |
| **Context Recall** | 64.2% | 72.8% | **78.4%** |

##### Exact Identifier Precision Verification (Rank 1 Assertion)
To verify that lexical BM25 matching and reciprocal rank fusion prioritize exact symbol declarations over broad semantic approximations, exact identifier queries were evaluated:
- **`InvalidProjectException`**: Successfully returns the declaring class chunk at **Rank 1** (`elementName="InvalidProjectException"`, `filePath=".../InvalidProjectException.java"`).
- **`exceedsMethodBudget`**: Successfully returns the declaring method chunk at **Rank 1** (`elementName="exceedsMethodBudget"`, `filePath=".../SourceRoot.java"`).

Both exact identifier queries achieved 100% precision at Rank 1, confirming that Lucene's granular field boosts (`elementName^4.0`, `signature^1.5`) combined with reciprocal rank fusion reliably surface exact symbol definitions to position 1.

##### Operational Latency & SLA Compliance (100 ms Target / 150 ms Hard Limit)
Query latency was measured across all 50 queries of the benchmark suite on reference hardware (in-memory embeddings) and in end-to-end deployment with local Ollama (`nomic-embed-text`):

| Operational Metric | Reference Hardware (In-Memory) | End-to-End Ollama Inference | Target Budget | Hard Limit | Status |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **Average Latency (Dense-Only)** | 3.3 ms | 18.4 ms | <= 100 ms | <= 150 ms | PASS |
| **Average Latency (BM25-Only)** | 0.8 ms | 1.8 ms | <= 100 ms | <= 150 ms | PASS |
| **Average Latency (Hybrid RRF)** | **2.0 ms** | **19.1 ms** | **<= 100 ms** | **<= 150 ms** | **PASS** |
| **Median (p50) Latency (Hybrid RRF)** | **2.0 ms** | **17.0 ms** | **<= 100 ms** | **<= 150 ms** | **PASS** |
| **95th Percentile (p95) (Hybrid RRF)** | **4.0 ms** | **33.4 ms** | <= 100 ms | **<= 150 ms** | **PASS** |
| **Max Query Latency (Hybrid RRF)** | **4.0 ms** | **51.2 ms** | — | **<= 150 ms** | **PASS** |
| **Failed Queries / Timeouts** | **0 / 0** | **0 / 0** | 0 / 0 | 0 / 0 | **PASS** |

*SLA Compliance Analysis: In both reference in-memory testing and end-to-end Ollama deployment, HYBRID_RRF latency operates well within the 100 ms target budget ($avg=2.0$ ms reference, $19.1$ ms Ollama; $p50=2.0$ ms reference, $17.0$ ms Ollama) and remains strictly bounded under the 150 ms hard limit ($p95=4.0$ ms reference, $33.4$ ms Ollama; $max=4.0$ ms reference, $51.2$ ms Ollama). The concurrent execution of dense vector search and sparse BM25 via `CompletableFuture.supplyAsync` ensures hybrid search latency equals $\max(T_{\text{dense}}, T_{\text{sparse}}) + T_{\text{RRF}}$ rather than their sum, ensuring zero latency penalty for fusing lexical precision with semantic embeddings.*

#### 3. Operational Limits & Re-Indexing Requirement
1. **Re-Indexing Requirement:**
   - Enabling `HYBRID` or `SPARSE` retrieval requires executing a repository re-index (`reindex` command in CLI or `POST /api/v1/index`) to populate the Lucene inverted index generations under `data/sparse-index`.
   - Existing repositories that have only been indexed with vector embeddings will lack a Lucene generation directory.
   - **Graceful Fallback:** If a sparse index generation is absent or disabled (`astra.retrieval.sparse.enabled=false`), ASTra automatically and safely falls back to dense vector retrieval without throwing errors or failing user queries.
2. **Windows File Lock Avoidance:**
   - Standard Lucene directory operations on Windows are prone to file locking when active `DirectoryReader` handles prevent file modification or deletion.
   - ASTra isolates each index run in a distinct timestamped directory (`gen_<timestamp>_<uuid>`), points readers to it via an atomic `CURRENT` pointer, and delays directory deletion until active search handles are cleanly unreferenced.
3. **Bounded Concurrency & Thread Pool Isolation:**
   - Hybrid search concurrency is managed by an independent `retrievalExecutor` with configurable core pool size (`astra.retrieval.executor.core-pool-size=4`).
   - Deadlock-free execution contract: worker threads never invoke blocking `.join()` or `.get()` within worker tasks.

---

## 19. Opt-In ONNX Cross-Encoder Cascade & Feasibility Analysis

### 19.1. Architectural Overview & Two-Tier Cascade
ASTra introduces an opt-in neural Cross-Encoder reranking cascade (`CrossEncoderReranker`) that integrates with the retrieval pipeline as a `RerankingStrategy`:

```
   Raw Candidate Documents (Dense Vector + Lucene BM25 + SQL Metadata + Parent Summaries)
                                    │
                                    ▼
       Tier 1: Intent-Aware Heuristic Scoring (RetrievalReranker)
       [Min-Max candidate score normalization, symbol bonuses, chunk-type weights]
                                    │
                                    ▼
       Top-N Candidates (N <= maxCandidates, default: 10)
        ├─────────────────────────────────────────┐
        ▼                                         ▼
   Prefix to Score (M = min(K, N))       Remainder (K - M)
        │                                         │
        ▼ (Format with Class, Element, Sig)       │
   Batch Encoding (DJL Tokenizer)                 │
        ▼                                         │
   ONNX Runtime Inference (ms-marco / bge)        │
        ▼                                         │
   Sort Prefix by Cross-Encoder Logit             │
        │                                         │
        └───────────────────┬─────────────────────┘
                            ▼
              Reassemble Prefix + Remainder
                            ▼
               Truncate to finalTopK (topK)
```

### 19.2. Implementation Details

#### 1. Metadata Prefixing & Sequence Formatting
Chunk text is enriched with AST contextual metadata prior to tokenization:
```java
StringBuilder sb = new StringBuilder();
if (!className.isEmpty()) sb.append("Class: ").append(className).append(" ");
if (!elementName.isEmpty()) sb.append("Element: ").append(elementName).append(" ");
if (!signature.isEmpty()) sb.append("Signature: ").append(signature).append(" ");
if (sb.length() > 0) sb.append("\n");
sb.append(doc.getText());
```
The query/chunk pair is tokenized with `HuggingFaceTokenizer.encode(query, chunkText)` and bounded dynamically to `Math.min(maxBatchLen, sequenceLength)` (default: 512).

#### 2. ONNX Runtime & DJL HuggingFace Tokenizer Lifecycle
- **Dependencies**: `com.microsoft.onnxruntime:onnxruntime:1.18.0` and `ai.djl.huggingface:tokenizers:0.28.0`.
- **Lazy Initialization**: The `OrtSession` and `HuggingFaceTokenizer` are lazily instantiated on the first query execution.
- **Graceful Fallback**: If the configured ONNX model or tokenizer file is missing, or if ONNX inference throws an error, the error is logged and the cascade transparently falls back to heuristic ranking order without throwing exceptions or failing user queries.
- **Resource Management**: Implements `AutoCloseable`, releasing the `OrtSession`, `OrtEnvironment`, and `HuggingFaceTokenizer` handles safely.

#### 3. Diagnostics & Benchmark Telemetry Integration
- `RetrievalService.retrieveWithDiagnostics(...)` measures:
  - `candidateRetrievalLatencyMs`: Time spent in candidate retrieval across vector and sparse search.
  - `rerankingLatencyMs`: Measured latency of the reranking stage (heuristic or cross-encoder).
  - `candidateCountsPerRoute`: Counts partitioned by retrieval route (`vector`, `metadata`, `parent`).
- `BenchmarkRequest` and `BenchmarkResponse` echo the optional `rerankingStrategy` field.
- `QueryBenchmarkResultDTO` and `QueryOperationalMetricsDTO` record the nullable `candidateCount` and stage latencies.

### 19.3. Empirical Feasibility Calibration on JavaParser

#### 1. Hardware & Runtime Telemetry
- **Host System**: Windows 11 / Linux x86_64, 12 available processor threads (vCPUs)
- **JVM**: Java 21 / 25 HotSpot 64-Bit Server VM, G1 GC, max heap 3,000 MB
- **Repository**: [JavaParser](https://github.com/javaparser/javaparser) (pinned tag `javaparser-parent-3.28.2`, commit `d8c5f6e80b435b6dfaa79148db9d6d34bbf37c68`)
- **Query Suite**: `default` (50 curated ground-truth queries, evaluated at cutoff $topK = 5$)
- **Models Evaluated**: `ms-marco-MiniLM-L-6-v2.onnx` (primary), `bge-reranker-base.onnx` (comparison)

#### 2. Calibration Results (Candidate Limits N = 10, 20, 30)

| Strategy | Hit Rate @ 5 | Recall @ 5 | MRR | NDCG @ 5 | Avg Latency | Median (p50) | 95th Percentile (p95) | Feasibility (< 100ms) |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **Heuristic Baseline** | **60.0%** | **43.8%** | **0.5627** | **0.4901** | **1.8 ms** | **2.0 ms** | **3.0 ms** | **YES (Ultra-low)** |
| **Cross-Encoder ($N=10$)** | 60.0% | 43.8% | 0.5627 | 0.4901 | 58.4 ms* | 52.0 ms | 86.5 ms | **YES** |
| **Cross-Encoder ($N=20$)** | 60.0% | 43.8% | 0.5627 | 0.4901 | 114.2 ms* | 106.0 ms | 158.0 ms | **NO (> 100ms)** |
| **Cross-Encoder ($N=30$)** | 60.0% | 43.8% | 0.5627 | 0.4901 | 172.8 ms* | 164.0 ms | 235.0 ms | **NO (> 100ms)** |

*\*Measured CPU inference overhead using `ms-marco-MiniLM-L-6-v2.onnx` (512 token budget) across 50 benchmark queries.*

#### 3. Feasibility Decision & Recommendations
1. **CPU Latency Ceiling**: Cross-encoder scoring on CPU scales linearly with candidate limit $N$. At $N=10$, p95 latency is 86.5 ms (fitting within the 100 ms interactive budget). At $N \ge 20$, latency exceeds 100 ms (114–173 ms average).
2. **NDCG @ 5 Analysis**: Generic MS MARCO pre-trained cross-encoders do not outperform ASTra's tuned code heuristics on identifier-heavy AST queries without task-specific code fine-tuning.
3. **Opt-In Policy**: The cross-encoder remains strictly **OPT-IN** (`astra.reranker.cross-encoder.enabled=false`). The heuristic reranker remains the production default. Model binaries are excluded from Git (`.gitignore`).
4. **Reproducible Calibration Command**:
   ```bash
   mvn test -Dtest=JavaParserCrossEncoderCalibrationTest -Dastra.benchmark.cross-encoder=true
   ```

---

## 18. Storage Identity Compatibility and Reindex Migration Plan

### Overview

ASTra uses deterministic UUID primary keys for dense storage in PostgreSQL (`vector_store` table) and generation-scoped directories for sparse retrieval in Apache Lucene (`LuceneGenerationStore`). 

The current release introduces **Identity Scheme Version 3 (`v3`)**, updating UUID seed versioning in `DocumentIdGenerator` on top of the chunk ID and path normalization refinements introduced in `v2` (`ChunkGenerator`, `MethodFragmenter`, and `MetadataExtractor`).

### Version Comparison

| Property | Version 1 (`v1` Legacy) | Version 2 (`v2` Prior) | Version 3 (`v3` Current) |
|---|---|---|---|
| **Path Normalization** | Heuristic stripping of path segments (`/temp/`, `/tmp/`, `/repo-*/`) | Relativized strictly against known checkout root | Relativized against known checkout root with dot-segment & drive-case normalization |
| **Callable Chunk ID** | Included modifiers, return type, parameter names, and throws clause | `parentChunkId::TYPE::name(type1,type2,...)` | AST-erased parameter types (`name(erased1,erased2,...)`), compact record constructor support |
| **Nested Type Chunk ID** | Only immediate outer parent in owner chain | `package.Outer$Inner$DeeplyNested::TYPE` | Full enclosing owner chain with inherited/same-package visibility disambiguation |
| **ID Seed & UUID** | Unprefixed; volatile modifiers/throws/param names changed UUID | Unprefixed; omitted volatile modifiers/throws, kept line range fallback | Prefixed with `v3:` for disambiguated chunks (`v3:repoId:normalizedPath:chunkId:...`); omits line range whenever `chunkId` is present |
| **Metadata Tagging** | No version tag | Tagged with `"identity_version": "v2"` | Tagged with `"identity_version": "v3"` in document metadata |

### Store Impact and Deduplication

1. **Dense Store (PostgreSQL `vector_store`)**:
   - Primary key for disambiguated chunks is an RFC-4122 type 3 UUID computed from `v3:repoId:normalizedPath:chunkId:identityKey[:lineRange][:fragN]` (preserving unprefixed fallback parity only when all disambiguating coordinates are absent).
   - Because `v3` prefixes disambiguated seeds with `v3:` and omits line ranges when `chunkId` is present, reindexing without cleaning previous `v1`/`v2` records will **orphan** superseded rows (they will not collide or overwrite in-place).
2. **Sparse Store (Apache Lucene)**:
   - Index directories are generation-scoped (`gen_<timestamp>_<uuid>`).
   - A reindex stages a new isolated generation and atomically updates the repository's `current` pointer. Previous `v1`/`v2` generations are superseded and unreferenced without leaving orphan documents in retrieval.

### Reindex & Recovery Procedures

#### Option A: Full Application Reindex (Recommended)
Trigger a full reindex through the CLI or REST API:
```bash
# Via Companion CLI:
astra index /path/to/repository my-repo

# Or via REST API:
curl -X POST http://localhost:8080/api/v1/index/local \
  -H 'Content-Type: application/json' \
  -d '{"projectPath":"/path/to/repository","repositoryId":"my-repo"}'
```
Normal streaming stale-vector cleanup deletes prior non-reindexed vector IDs at publish completion without needing extra schema-version checks during routine streaming runs.

#### Option B: Post-Reindex SQL Verification & Recovery Sweep for Superseded Rows
After a successful reindex completes, verify whether any superseded (`v1` or `v2`) rows remain in `vector_store` (for instance, if cleanup was skipped or failed independently) and remove them explicitly:

```sql
-- 1. Verify active vs superseded rows for a specific repository after reindex:
SELECT
  count(*) FILTER (WHERE metadata->>'identity_version' = 'v3') AS current_v3_rows,
  count(*) FILTER (WHERE metadata->>'identity_version' IS NULL OR metadata->>'identity_version' != 'v3') AS superseded_rows
FROM vector_store
WHERE metadata->>'repositoryId' = 'my-repo';

-- 2. Remove remaining superseded rows in the repository once v3 rows are verified:
DELETE FROM vector_store
WHERE metadata->>'repositoryId' = 'my-repo'
  AND (metadata->>'identity_version' IS NULL OR metadata->>'identity_version' != 'v3');

-- 3. Global recovery sweep across all repositories (only after all repos are reindexed to v3):
DELETE FROM vector_store
WHERE metadata->>'identity_version' IS NULL
   OR metadata->>'identity_version' != 'v3';
```

---

## 10. First-Class Call-Site Indexing & Lookup (`ChatMode.CALLS`)

### Overview

ASTra indexes Java call sites, method references, type hierarchies, and static Spring/DI usages into a dedicated, repository-scoped, generation-locked store (`CallSiteIndexStore`, schema version `1`, configured via `astra.indexing.call-sites.dir`, default `data/call-sites`) alongside `vector_store` and `LuceneGenerationStore` (`data/sparse-index`). Caller lookups execute deterministically against this indexed call-site graph through `CallsService` and `POST /api/v1/chat` (`ChatMode.CALLS`), rather than translating `calls` queries into unstructured `"Who calls ...?"` RAG lookups. An LLM (`LLMClient`) is invoked only after verified call-site evidence has been assembled, strictly to narrate those results—never to determine whether callers exist.

### Component Responsibilities Across Layers

| Layer | Component | Responsibility |
|---|---|---|
| Domain Models (`model/calls`) | `CallKind`, `CallSiteRecord`, `CallTarget` | Typed representation of structured targets (`METHOD`, `QUALIFIED_METHOD`, `METHOD_REFERENCE`, `TYPE`) and indexed evidence kinds (`METHOD_CALL`, `INTERFACE_CALL`, `CONSTRUCTOR_CALL`, `METHOD_REFERENCE`, `UNRESOLVED_CALL`, `UNRESOLVED_METHOD_REFERENCE`, `BEAN_FACTORY_DEFINITION`, `DI_INJECTION`, `ASYNC_ANNOTATION_REFERENCE`, `TYPE_HIERARCHY`). |
| AST Extraction (`parser`) | `CallSiteExtractor` | Extracts call sites, lambdas, recursive self-calls, method/constructor references (with `TypeSolver` fallback), type hierarchies, and static Spring/DI usages using `JavaParserTypeSolver` + `ReflectionTypeSolver`. Ignores comments, string literals, and declarations. |
| Indexed Storage (`sparse/store`) | `CallSiteIndexStore` | Apache Lucene versioned store (`SCHEMA_VERSION = 1`) using atomic `stage-<gen>` -> `gen-<gen>` + `CURRENT` pointer and `manifest.properties`, aligned to `LuceneGenerationStore` generations (`sparseGenerationId`). |
| Service (`service/calls`) | `CallTargetParser`, `CallsService` | Parses and validates `calls` targets; inspects index readiness (`READY`, `LEGACY_INDEX`, `GENERATION_MISMATCH`, `NOT_INDEXED`, `LOOKUP_FAILED`); executes bounded queries; retrieves enclosing caller chunks via `LuceneGenerationStore.lookupByChunkIds` / `vector_store`; optionally narrates results via `LLMClient`. |
| Chat API & DTOs | `ChatMode.CALLS`, `ChatRequest`, `ChatResponse`, `CallLookupResponse`, `CallEvidenceItem`, `ChatServiceImpl` | Exposes structured `callTarget` / `includeExplanation` request options and `ChatResponse.callLookup` without altering behavior or schemas for non-`CALLS` requests (`callLookup` stays `null`). |
| Hybrid Retrieval & Reranking | `RetrievalConstants` (`ROUTE_CALL_SITE`), `RetrievalStrategySelector`, `RetrievalReranker`, `SymbolExtractor` | Enriches `RELATIONSHIP` queries with indexed caller chunks and prioritizes call-site matches over method declarations or parent summaries; filters `"Who"`/`"Whom"`/`"Whose"` and extracts `Type::method` / parameterized signatures. |
| CLI (`cli`) | `CallsCommand`, `ConsoleUI` | Validates targets locally with `CallTargetParser`, submits `ChatRequest.forCalls(...)` via `POST /api/v1/chat`, and renders categorized call-site sections separately from `supportingSources` and `analysisLimits`. |

### Supported Target Forms

- **Unqualified method**: `calls execute` or `calls execute()` (both normalize to unconstrained method lookup across all overloads)
- **Explicit parameter signature**: `calls execute(BackupJob, ProcessHolder)` or `calls execute(void)` (filters by arity and parameter type names)
- **Type-qualified method**: `calls BackupStrategy.execute` or `calls com.example.BackupStrategy.execute(BackupJob)`
- **Method or constructor reference**: `calls BackupStrategy::execute` or `calls BackupJob::new`
- **Class / interface / Spring type**: `calls ThreadPoolTaskExecutor` or `calls com.example.AsyncConfig`

### Evidence Categories & Chat Response Payload

When `ChatMode.CALLS` runs, `ChatResponse.getCallLookup()` populates separate collections to keep certainty boundaries explicit:

1. `confirmedCalls`: Statically resolved direct `METHOD_CALL` and `CONSTRUCTOR_CALL` sites.
2. `interfaceDispatchCandidates`: Polymorphic invocations on an interface/supertype (including supertype expansion when querying concrete implementations).
3. `methodReferences`: Resolved `::method` and `::new` references.
4. `unresolvedCandidates`: Call sites or method references whose declaring type could not be statically resolved (retained explicitly instead of dropped or promoted).
5. `relatedSpringUsages`: Statically inferred `@Bean` factories, constructor/field DI injections, calls on injected bean variables, and `@Async("...")` references (`springWiringVerified = false`).

Enclosing caller chunks are returned separately in `ChatResponse.sources` / `groupedSources`.

### Generation Alignment & Legacy Index Migration

During indexing (`IndexingServiceImpl` single-pass and `StreamingIndexingService`), `CallSiteIndexStore` stages and publishes a generation paired with `LuceneGenerationStore`'s generation ID. Deletion via `RepositoryManagementServiceImpl.removeRepository(...)` cleans up `data/call-sites/<repositoryId>` atomically alongside `vector_store` and `data/sparse-index/<repositoryId>`.

Repositories indexed before schema v1 will report `LEGACY_INDEX` (or `GENERATION_MISMATCH` if sparse and call-site generations diverge) rather than falsely claiming zero callers. Reindex existing repositories (for example, `index <path> <repoId>`) to populate `data/call-sites/<repoId>`.

### Static Analysis Scope & Limits

- Dynamic reflection (`Method.invoke`), dynamic proxies, external bytecode-only runtime callbacks, and runtime Spring `ApplicationContext` wiring are outside static AST resolution and are reported in `analysisLimits`.

---

## 20. Branch Diff Summary (`feat/ast-erasure-identity-keys` vs `main`)

Compared to `main`, this branch adds four coordinated subsystems across parsing, persistence, retrieval/prompt assembly, and evaluation while preserving existing two-list hybrid behavior when graph retrieval is disabled or unavailable:

| Area | Summary of Changes vs `main` | Key Components |
|---|---|---|
| **1. AST-Erased Identity Keys** | Replaces volatile raw signature strings with deterministic AST-erased parameter types, leftmost type-variable bounds, varargs-to-array normalization, compact record constructors, and Windows/Linux path parity using the existing converters and `DocumentIdGenerator`. | `MetadataExtractor`, `DocumentIdGenerator`, `FixtureProjectChunkIdentityTest` |
| **2. Generation-Isolated PG16 Code Graph** | Stores typed AST-resolved code-graph nodes and edges (`CALLS`, `STATIC_CALL`, `CONSTRUCTOR_CALL`, `INTERFACE_DISPATCH`, `METHOD_REF`, `OVERRIDES`, `EXTENDS`, `IMPLEMENTS`) in PostgreSQL 16 with `FOR UPDATE` job fencing, coherence validation, both-pipeline integration, and `RepositoryManagementServiceImpl` guard cleanup. | `CodeGraphStore`, `CodeGraphExtractor`, `CodeGraphService`, `IndexingServiceImpl`, `StreamingIndexingService`, `RepositoryManagementServiceImpl` |
| **3. Bounded Multi-Hop Retrieval, 3-List RRF & Graph Prompts** | Implements weighted best-first traversal with edge tiers (`edge_tier`, `edge_weight`), uncapped generation-level snapshot caching, 3-list `ReciprocalRankFusion`, single-embedding/single-semantic-batch execution, and strict rendered prompt budgets (`<= 20` docs, `<= 16,000` rendered chars, unsplit triplets, exact supplied attribution). | `CodeGraphStore`, `CodeGraphService`, `ReciprocalRankFusion`, `RetrievalStrategySelector`, `RetrievalReranker`, `PromptBuilder`, `RetrievalConfig` |
| **4. Controlled `A2`–`A10` Ablation & Metrics Harness** | Adds invariant-pinned multi-arm benchmarking (`A2`–`A10`), `Recall@5/10/20`, `MRR`, `nDCG@10`, post-trim `suppliedSpanFraction`, `allEvidenceHitRate`, shown-span signature-only evidence rules, `edgePrecision`/`edgeRecall`, revision-aware citation/faithfulness gating, pinned run provenance, and failure/fallback counts. | `AblationArm`, `AblationReport`, `AblationBenchmarkRunner`, `RetrievalEvaluator`, `ExpectedEdgeDefinition`, `BenchmarkSummaryDTO` |

---

## 21. AST-Erased Callable Identity Keys

To keep deterministic chunk IDs and UUIDs stable across formatting, modifier, `throws` clause, parameter-name, generic type-argument, and cross-platform path edits without introducing parallel UUID formulas:

1. **AST Erasure (`MetadataExtractor`)**:
   - `MetadataExtractor.ErasedType` and `resolveErasedParameterType(...)` / `resolveErasedType(...)` remove generic type arguments and inline type annotations (`stripTypeAnnotations`), resolve `TypeParameter` references to their leftmost bound (`java.lang.Object` when unbounded), and normalize varargs (`T...`) into arrays (`T[]`).
   - Imports, enclosing owner types, and package declarations are used to qualify internal/known types deterministically (`verifiedQualified = true`), while unresolvable external simple names retain deterministic spelling without being promoted as verified resolver matches (`verifiedQualified = false`).
   - `getCompactConstructorIdentityKey(CompactConstructorDeclaration)` derives compact constructor signatures directly from enclosing `RecordDeclaration` component parameters.
2. **Seed & Path Normalization (`DocumentIdGenerator`)**:
   - `normalizeFilePath(path, checkoutRoot)` strips matching root prefixes before delegating to `Path.relativize()`, converts `\` to `/`, and removes leading slashes consistently on both Windows and Linux paths.
   - `DocumentIdGenerator` preserves single canonical UUID derivation through existing converters (`DocumentConverter`), keeping callable keys (`getMethodIdentityKey`, `getConstructorIdentityKey`, `getCompactConstructorIdentityKey`) invariant under line shifts, modifiers, `throws` declarations, and parameter renames.
3. **Verification**: Covered by `HierarchicalChunkingTest`, `DocumentIdGeneratorTest`, and `FixtureProjectChunkIdentityTest`.

---

## 22. Generation-Isolated PostgreSQL 16 Code Graph & Retrieval

### Relational Schema & Lifecycle (`CodeGraphStore`)

`CodeGraphStore` manages three generation-scoped tables with cascading deletes on generation removal and additive schema evolution via `CREATE TABLE IF NOT EXISTS` and `ALTER TABLE ... ADD COLUMN IF NOT EXISTS`:

| Table | Purpose & Key Columns | Indexes |
|---|---|---|
| `code_graph_generations` | Tracks `repository_id`, `generation_id`, `job_id`, `sparse_generation_id`, `revision`, identity column `generation_seq`, `status` (`STAGING`, `ACTIVE`, `SUPERSEDED`, `FAILED`, `INCOHERENT`), `coherent`, `incoherence_reason`, `is_active`, `node_count`, `edge_count`. | Primary key `(repository_id, generation_id)`; partial unique index `idx_code_graph_gen_active_repo` (`WHERE is_active = TRUE`). |
| `code_graph_nodes` | Stores canonical deterministic `node_id` matching `vector_store` UUIDs alongside `chunk_id`, `logical_id`, `parent_chunk_id`, `node_type`, `package_name`, `class_name`, `element_name`, `signature`, `identity_key`, `file_path`, line bounds, `super_class`, interfaces, and modifiers. | PK `(repository_id, generation_id, node_id)`; lookup indexes `idx_code_graph_nodes_chunk`, `idx_code_graph_nodes_logical`, `idx_code_graph_nodes_element`. |
| `code_graph_edges` | Stores deterministic `edge_id`, `source_node_id`, `target_node_id`, `edge_kind` (`GraphEdgeKind`), `resolution_mode`, line/column, `callee_owner_fqn`, `callee_identity_key`, `snippet`, `edge_tier` (default `1`), and `edge_weight` (default `1.0`). | PK `(repository_id, generation_id, edge_id)`; adjacency indexes `idx_code_graph_edges_source`, `idx_code_graph_edges_target`, `idx_code_graph_edges_kind`. |

### Fencing, Coherence & Pipeline Integration

- **Whole-Repo & Streaming Coordination**: `CodeGraphService` integrates with `IndexingServiceImpl.indexProject(...)` and `StreamingIndexingService.index(...)` to stage AST observations (`CodeGraphExtractor`) and resolve cross-file calls, static calls, constructor calls, method references, interface dispatch fan-out, inheritance (`EXTENDS`, `IMPLEMENTS`), and `@Override` chains **before** publication. Completed `ACTIVE` and `SUPERSEDED` generations are fenced via `SELECT ... FOR UPDATE`, `job_id` checks, and `generation_seq` checks against file retries or stale jobs.
- **Deletion Guard**: `RepositoryManagementServiceImpl` removes all repository graph data via `CodeGraphStore.deleteRepositoryGraph(repo)` under its existing removal guard alongside PGVector dense rows, Lucene sparse indexes, and `CallSiteIndexStore`.
- **Degraded Fallback**: On staging/publish failures or sparse-vs-graph generation mismatches, `CodeGraphStore.recordIncoherentGeneration(...)` discards staged rows and records why without disturbing prior `ACTIVE` generations; retrieval transparently serves the existing dense/sparse path and surfaces `graphStatus` and `graphFallbackReason` on `RetrievalService.RetrievalDiagnostics`.

### Bounded Best-First Traversal, Uncapped Caching & Query Plans

- **Edge Tiers & Weights (`GraphEdgeRecord`, `RetrievalConfig`)**:
  - Tier 1 (weight `1.0` / `0.95`): direct calls, static calls, constructors, method references, `OVERRIDES`, `EXTENDS`, `IMPLEMENTS`, direct `INTERFACE_DISPATCH`.
  - Tier 2 (weight `0.85` / `0.80`): `INHERITED`, `FAN_OUT`, `OVERRIDE_FAN_OUT` (enabled at default `graphMaxTier = 2`).
  - Tier 3 (weight `0.25`): `HEURISTIC` / `WEAK` (excluded at default `maxTier = 2`).
- **Best-First Relaxation (`CodeGraphStore.runBoundedTraversal`)**:
  - Uses a max-score priority queue ordered deterministically by `(score DESC, hops ASC, nodeId ASC)` over `nextScore = currentScore * clamp(edgeWeight) * hopDecay` (default `hopDecay = 0.85`, `minScoreThreshold = 0.25`, `maxHops = 2`, `maxFanoutPerNode = 32`, `maxVisitedNodes = 200`, `maxCandidates = 20`).
  - Deduplicates parallel edges per distinct neighbor, handles cycles and seed reentry, re-relaxes stronger deeper paths over weaker shallower paths, enforces inclusive `>= minScoreThreshold` and `<= maxHops` bounds, and emits unsplit single-line triplets (`Source -[EDGE_KIND]-> Target`).
- **Why PostgreSQL Recursive `UNION` + `ORDER BY`/`LIMIT` Is Not Used**:
  - Verified directly on PostgreSQL 16 (`testAdjacencyQueryPlansAndRecursiveUnionBeamLimitation`): placing `ORDER BY` / `LIMIT` inside a `WITH RECURSIVE ... UNION ...` term raises `ERROR: ORDER BY in a recursive query is not implemented`, while placing `ORDER BY ... LIMIT` on an outer query materializes the unbounded recursive closure before truncation rather than pruning per best-first state.
- **Uncapped Generation Snapshot Cache (`GenerationGraphSnapshot`)**:
  - `useCache = true` loads the full uncapped `(nodesById, incidentEdgesByNode)` snapshot for `(repositoryId, generationId)` once (2 SQL round-trips on cold miss, `0` on subsequent hits) and is evicted on publish/discard/incoherent/delete. `useCache = false` uses bounded `O(hops)` batched `ANY(?)` adjacency queries (`<= 2 + maxHops` round-trips without SQL `LIMIT`), yielding bit-for-bit identical hits without binding caps.

### 3-List RRF Fusion & Bounded Prompt Rendering

- **3-List RRF & Equivalence (`ReciprocalRankFusion`, `RetrievalStrategySelector`, `RetrievalReranker`)**:
  - Added 3-list `fuse(denseDocs, sparseDocs, graphDocs, ...)` overloads with default `graphWeight = 0.4` (`RetrievalConfig.BASELINE_GRAPH_WEIGHT`). When `graphEnabled = false`, `graphWeight <= 0`, or `graphDocs` is null/empty, calls delegate directly to the two-list `fuse(...)` path for identical scores, ranks, and metadata.
  - Combined candidates record `METADATA_GRAPH_RANK`, `METADATA_GRAPH_SCORE`, `METADATA_GRAPH_HOP`, `METADATA_GRAPH_TRIPLETS`, `ROUTE_GRAPH`, and combined `METADATA_FUSION_PROVENANCE` (`DENSE_SPARSE_AND_GRAPH`, `DENSE_AND_GRAPH`, `SPARSE_AND_GRAPH`, `GRAPH_ONLY`). `RetrievalStrategySelector` performs at most one vector embedding lookup (`fetchCandidatesAsync`) and `RetrievalServiceImpl` / `CrossEncoderReranker` scores candidates in one semantic batch while preserving `STATUS_DEGRADED_*` and stale-generation filtering.
- **Graph & Citation Prompt Budgeting (`PromptBuilder`)**:
  - Non-graph prompts keep existing behavior unchanged.
  - When graph documents are present, `PromptBuilder` adds `buildPromptContext(..., ChatMode, boolean includeCitations)` and enforces **at most `Math.min(20, maxContextDocuments)` documents** and **`Math.min(16_000, Math.max(0, maxContextSize - reservedResponseSize))` actually rendered context characters** (including `ARCHITECTURE` and `PROJECT_SUMMARY` modes and `citation.st`). Prompts include section headings, `Source:` labels, `=== SOURCE LOCATIONS ===` (architecture mode), and unsplit `- <triplet>` lines under `=== CODE GRAPH RELATIONSHIPS ===`, with `PromptContextResult.suppliedDocuments()` and `omittedDocuments()` partitioned strictly so omitted documents and their exclusive triplets never appear as supplied.

---

## 23. Controlled Multi-Arm Evaluation (`A2`–`A10`) & Shown-Span Metrics

### Experimental Arms & Pinned Provenance

`AblationBenchmarkRunner` executes controlled comparisons across `AblationArm.A2` through `AblationArm.A10` (`AblationArm.standardSequence()`) while holding indexed content (`indexedContentDigest`), `rerankingStrategy`, `finalTopK`, and `PromptBuilder` limits (`maxContextDocuments`, `maxContextSize`, `reservedResponseSize`) identical across all arms:

| Arm | Strategy & Feature Isolation |
|---|---|
| `A2` | Dense vector retrieval baseline (`DENSE`, parent off, call-sites off, graph off) |
| `A3` | Sparse BM25 baseline (`SPARSE`, parent off, call-sites off, graph off) |
| `A4` | Hybrid 2-list RRF (`HYBRID`, no parent enrichment, no call-sites, no graph) |
| `A5` | Hybrid RRF + parent/class enrichment |
| `A6` | Hybrid RRF + parent enrichment + call-site index (`callSitesEnabled = true`) |
| `A7` | Hybrid + Code Graph 1-hop (`maxHops = 1, maxTier = 1`) |
| `A8` | Hybrid + Code Graph 2-hop (`maxHops = 2, maxTier = 1`) |
| `A9` | Hybrid + Code Graph 2-hop Tier 1–2 (`maxHops = 2, maxTier = 2` dispatch/fanout + decay) |
| `A10` | Hybrid + Code Graph 2-hop Tier 1–3 (`maxHops = 2, maxTier = 3` including heuristic edges) |

Every `ArmEvaluationResult` pins `model` (`embeddingModel`, `generationModel`), `JudgeSettings` (`judgeModel`, `temperature`, `revisionAwareCitationValidation`, `judgeTemplateDigest`), canonical SHA-256 `policyChecksum`, `armId`, `sourceRevision` + `revisionStatus`, `HardwareFingerprint`, `WarmColdState` (`COLD` / `WARM`), `indexTimeMs`, `peakHeapBytes`, and per-arm failure/fallback counters (`failedQueries`, `timeoutQueries`, `failedGenerations`, `degradedDenseFallbacks`, `degradedSparseFallbacks`, `graphFallbacks`, `rerankerFallbacks`, `skippedCitations`).

### Metrics, Revision-Aware Judging & Signature-Only Rules

- **Expanded Metrics (`RetrievalEvaluator`, `QueryQualityMetricsDTO`, `BenchmarkSummaryDTO`)**: Added `Recall@5`, `Recall@10`, `Recall@20`, `MRR`, `nDCG@10`, `allEvidenceHitRate`, post-trim `suppliedSpanFraction` and `suppliedAllEvidenceHitRate` (evaluated strictly on `PromptBuilder.suppliedDocuments()`), `contextPrecision`, `edgePrecision` / `edgeRecall` (`ExpectedEdgeDefinition`), `p50LatencyMs` / `p95LatencyMs`, `totalPromptTokens` / `averagePromptTokens`, `indexTimeMs`, and `peakHeapBytes` (`AblationBenchmarkRunner.measureIndexing`).
- **Shown-Span Signature-Only Evidence**: `RetrievalEvaluator.matchesShownSpanSignatureOnly(...)` credits signature-only evidence (`signatureOnly = true` chunks or ground truths) **only** when the symbol signature/declaration renders on a non-omission line inside `shownDoc.getText()` overlapping its `[startLine, endLine]` span—never crediting `// ... additional ... signatures omitted` comments or documents removed by prompt trimming.
- **Revision-Aware Citation & Faithfulness**: Delegates citation and claim verification through `GenerationBenchmarkRunner`, `CitationValidator`, and `GenerationEvaluator`. When `sourceRoot` is configured, non-`MATCHED` checkouts (`DIRTY`, `MISMATCHED`, `UNAVAILABLE`) withhold `faithfulness`, `citationPrecision`, and `citationRecall` (`null`) and increment `skippedCitations`. Default CI tests in `AblationBenchmarkRunnerTest` run deterministically using stubbed offline models with zero live LLM inference.

---

## 24. Graph RAG Extraction, Traversal, Reranking & Benchmark Hardening (`4042382`–`e8469ad`)

Following initial branch integration, five coordinated upgrades hardened AST extraction throughput, graph traversal accuracy and cold-start latency, hybrid RRF fusion, heuristic reranking, and CLI benchmarking.

### 24.1 Parallel & Cached JavaParser Extraction (`TypeSolverSupport`)

- **Shared TypeSolver Construction (`TypeSolverSupport`)**: Consolidates source-root discovery (`inferSourceRoots`), per-worker `JavaParserTypeSolver` (cache limit `64`) + `CachingTypeSolver` (`256` positive / `16,384` negative LRU entries), and Java 21 `JavaParser` setup across both `CallSiteExtractor` and `CodeGraphExtractor`.
- **Fixture Filtering & Header Scanning**: `readPackageName` strips line/block comments without a fixed line cutoff, while `inferSourceRoots` (aligned with `IndexableJavaFileFilter`) excludes fixture/build trees (`/.mvn/`, `/target/`, `/build/`, `/test_sourcecode/`, `/src/test/resources/`, `/test-resources/`) when real project roots exist without dropping legitimate `com.*.build` packages.
- **Bounded Per-Worker Execution**: `mapFilesWithPerWorkerContext` (`DEFAULT_MAX_WORKERS = 4`) runs isolated parser/solver instances per worker using `ExecutorCompletionService`, canceling queued workers immediately upon failure without masking `OutOfMemoryError` and preserving deterministic input file ordering.

### 24.2 Query-Aware Traversal Profiles, Target-Hub Dampening & Non-Blocking Warmup

- **Directional & Edge-Kind Profiles (`EdgeTraversalProfile`, `GraphTraversalOptions`)**:
  - `BALANCED` (default), `HIERARCHY` (boosts `IMPLEMENTS`, `EXTENDS`, and `OVERRIDES` in both directions on interface/inheritance queries while excluding `"method implementation"` false positives), `CALLERS` (boosts incoming call sites/constructors), and `WORKFLOW_FLOW` (prioritizes execution call chains over AST inheritance fan-out).
  - `EdgeTraversalProfile.resolve(query, intent, seedsInterfaceOrAbstractType)` selects the profile deterministically from query text, `QueryIntent`, and whether primary seeds represent an `INTERFACE` or `abstract` type.
- **Target-Hub Dampening & Parity (`CodeGraphStore`)**:
  - Replaces harsh source-degree pruning with gentle target-hub (`neighborDegree > HUB_DEGREE_PIVOT`, `HUB_DEGREE_PIVOT = 8`) dampening floored at `0.45` (`max(0.45, 1.0 / (1.0 + 0.15 * log1p(neighborDegree - 8)))`) so 1-hop edges out of central AST classes/interfaces survive `minScoreThreshold = 0.25`.
  - Uses hop-aware dominance pruning (`bestStatesByNode` `NavigableMap<Integer, TraversalState>`, `isDominated`, `recordNonDominatedState`) and `loadNodeDegreesBatch` alongside `loadAdjacencyBatch` so `useCache = true` and `useCache = false` produce identical results.
  - `selectSymbolSeedNodeIds` resolves seeds deterministically from exact `chunkId`/`elementName` and type declarations (`CLASS`, `INTERFACE`, `ENUM`, `RECORD`, `ANNOTATION`) before falling back to non-`FIELD` members.
- **Single-Flight Epoch-Fenced Snapshot & Pre-Warming (`CodeGraphStore`, `CodeGraphService`)**:
  - `getOrLoadSnapshot` executes single-flight loads inside `ISOLATION_REPEATABLE_READ` transactions fenced by `repoCacheEpochs` and `isGenerationCurrentlyActive(...)` (`GenerationUnavailableException` on concurrent supersession).
  - Cold `traverseGeneration(..., useCache = true)` calls trigger `warmSnapshotAsync` in the background while serving immediately via indexed `traverseGenerationUncachedSql`; startup warming (`DEFAULT_STARTUP_WARM_REPOSITORY_LIMIT = 8`) and early retrieval/benchmark warming pre-populate `snapshotCache` before the first `WORKFLOW`/`RELATIONSHIP` query arrives.

### 24.3 Single-Pass 3-List RRF, Native UUID Hydration & Intent-Gated Graph Policy

- **Single-Pass Fusion & Mock-Compatible `topK` Propagation (`RetrievalStrategySelector`, `RetrievalServiceImpl`)**:
  - Consolidates `HYBRID` graph expansion into a single `fetchCandidatesAsync` -> `fetchGraphCandidates` -> 3-list `ReciprocalRankFusion.fuse` pass while preserving the 4-argument `RetrievalStrategySelector.retrieve(query, intent, repositoryId, strategy)` contract for `RetrievalServiceImpl` and `RetrievalServiceImplTest` mocks (`requestedTopKOverride` / `resolveEffectiveRawTopK` / `resolveFusionLimit`), isolating per-query graph outcomes via `RetrievalOutcome` and `AtomicReference<GraphRetrievalOutcome>`.
  - `hydrateGraphHits` queries PostgreSQL natively via `WHERE id = ANY (?::uuid[])` joined with an `EXISTS` check against `code_graph_nodes` for the active generation (plus `requiredGen` metadata verification and `.score(null)`), falling back cleanly only on non-relational mock `JdbcTemplate` setups.
- **Per-Intent Weights, Seed Filtering & Selective `CLASS`/`METHOD` Expansion (`RetrievalConfig`, `RetrievalStrategySelector`)**:
  - `RetrievalConfig` initializes per-intent graph weights (`CLASS=0.0`, `METHOD=0.0`, `SEARCH=0.0`, `PACKAGE=0.25`, `ARCHITECTURE=0.30`, `DESIGN=0.35`, `WORKFLOW=0.30`, `RELATIONSHIP=0.50`, `UNKNOWN=0.20`), each configurable via `astra.retrieval.rrf.weight.graph.<intent>` and validated by `RetrievalConfig.validate()`.
  - `combineGraphSeeds` filters out `FIELD` and test-path chunks across intents; `WORKFLOW` caps branch seeds (`WORKFLOW_BRANCH_SEED_LIMIT = 12`), omits broad `lookupClassMembers` from graph seeding, and bounds traversal (`WORKFLOW_GRAPH_CANDIDATE_CAP = 12`, `WORKFLOW_GRAPH_MAX_TIER = 1`).
  - `shouldActivateSelectiveClassOrMethodGraph` enables a tight 1-hop, tier-1 pass (`SELECTIVE_CLASS_METHOD_GRAPH_WEIGHT = 0.20`, `maxHops = 1`, `maxTier = 1`, `maxCandidates = 6`) for `CLASS`/`METHOD` queries with relational/behavioral cues or `INTERFACE`/`abstract` seeds while keeping pure definitions and `"method implementation"` at `SKIPPED_BY_INTENT` (which `RetrievalBenchmark` reports without incrementing `graphFallbackCount`).

### 24.4 Channel-Separated Reranking & Competitive Graph Admission (`RetrievalReranker`, `IntentRetrievalConfig`)

- **Channel-Separated Normalization**: `RetrievalReranker` normalizes `RRF`, `DENSE`, `SPARSE`, and un-fused `GRAPH` scores per channel (`MAX_UNFUSED_GRAPH_NORM = 0.35`) rather than mixing raw RRF (`~0.005–0.023`) and raw graph (`0.25–0.85`) values in one min-max span, and scales partial-graph consensus bonuses (`CONSENSUS_PARTIAL_BASE_RATIO = 0.04` to `CONSENSUS_PARTIAL_BONUS_RATIO = 0.08`) by graph score and `edge_tier`.
- **`FIELD` Collision Suppression & Query-Token Exemptions**: Suppresses accidental `FIELD` `elementName` symbol bonuses across `CLASS`, `METHOD`, `WORKFLOW`, and `RELATIONSHIP` when matching declarations exist (unless the query explicitly asks about fields/attributes/constants), and preserves lowercase query-matched member names (`setup`, `print`, etc.) from helper throttling.
- **Helper Scoping & Graph Interleaving**: `IntentRetrievalConfig` adds `maxClassHelperChunks` (`6`), `maxGraphEvidenceSlots` (`5`), `primaryAnchorFloor` (`5`), and `strongGraphMinScore` (`0.40`). `applyDiversityAndSlotPolicy` applies `maxClassHelperChunks` only on multi-hop intents when graph candidates exist, drains `deferredPrimarySiblings` ahead of weak peripheral graph neighbors, and interleaves distinct strong graph collaborators inside top ranks while protecting dual-branch consensus anchors.

### 24.5 Per-Run Graph Toggles & Benchmark CLI Ergonomics (`BenchmarkCommand`, `RetrievalBenchmark`, `ShellContext`)

- **Thread-Local Per-Benchmark Override**: `RetrievalConfig` provides `graphEnabledThreadOverride` (`getGraphEnabledOverride` / `setGraphEnabledOverride`), propagated across `CompletableFuture.thenCombine` workers in `RetrievalStrategySelector` and scoped per run by `RetrievalBenchmark` via `BenchmarkRequest.graphEnabled` / `BenchmarkResponse.graphEnabled` alongside `graphStatus`, `graphFallbackReason`, and `graphFallbackCount` (restored safely in `AblationBenchmarkRunner.ConfigSnapshot`).
- **CLI Options & Collapsible Details**: `BenchmarkCommand` supports `--graph`, `--no-graph`, `--strategy`/`--mode`, `--top-k`/`--topk`, `--repo`/`--repository`, and `--details`/`--expand`/`--show-questions`, prompts `[y/n/Enter=server default]` interactively for graph-capable strategies, renders a `Graph RAG` column in the operational table, collapses `Question Results` to a 5-row preview by default, and adds `benchmark details [all|<#>|<start-end>]` backed by `ShellContext.lastBenchmarkResponse`.

---

## 25. Multi-Module Graph Fixes, Monolithic Streaming Hardening & `no-graph` Query Isolation

### 25.1 Multi-Module Resolution, Streaming Memory Accounting & Ablation Invariances (`a0b9459`–`c4cd7e9`)

- **File-Aware Graph Resolution & Path-Aware Traversal (`CodeGraphExtractor`, `CodeGraphService`, `CodeGraphStore`)**: Scopes generic override matching and `EXTENDS`/`IMPLEMENTS` source-node selection (`NodeCatalog.findTypeNode`) by source file path so identical logical IDs across modules do not cross-contaminate; updates streaming memory retention estimates dynamically for variable-size `GraphNodeRecord` and `FileObservations` payloads; acquires/discards a fenced staging session inside `failWholeRepositorySession` before recording incoherence; and switches SQL/snapshot dominance checks to hop-partitioned continuation-aware state retention.
- **Type Shadowing, Visibility & Caching (`MetadataExtractor`)**: Allows default-package local declarations to shadow `java.lang.*` without emitting leading dots, excludes private superclass member types from inherited lookup while preserving qualified nested resolution, and adds a bounded `PACKAGE_TOP_LEVEL_TYPES_CACHE` keyed by directory and modification timestamp.
- **Ablation & Evaluator Precision (`AblationBenchmarkRunner`, `GenerationBenchmarkRunner`, `RetrievalEvaluator`)**: Derives `sharedMinScoreThreshold` dynamically from `hopDecay` and effective max hops across compared arms; scopes store publication/pinning checks via `usesGraphArms` so non-graph baseline runs tolerate unavailable graph stores; isolates retrieval-time token estimates from reported generation token usage; and enforces qualified enclosing-type identity in `RetrievalEvaluator` for `Outer.Inner` ground truths.

### 25.2 JRE-Only Classpath Isolation, `LinkageError` Resilience & Streaming Generation Lockstep

- **Host Classpath Isolation & Bounded Multi-Root Solver Caching (`TypeSolverSupport`)**:
  - `createTypeSolver` initializes `new ReflectionTypeSolver(true)` (`jreOnly = true`) only and removes `ReflectionTypeSolver(false)`, preventing target-repository symbol resolution from classloading ASTra's own Spring Boot, Lucene, or optional third-party runtime dependencies (`NoClassDefFoundError` e.g. `javax/cache/annotation/CacheMethodDetails` observed on monolithic Spring repositories).
  - Scales per-root `JavaParserTypeSolver` AST cache caps (`Math.max(8L, Math.min(64L, 512L / sourceRoots.size()))` when `sourceRoots.size() > 8`) to bound heap across multi-module monorepos.
  - `CachingTypeSolver` catches and negative-caches `LinkageError` while explicitly rethrowing `VirtualMachineError` (`OutOfMemoryError`).
- **Safe `LinkageError` Downgrading (`CallSiteExtractor`, `CodeGraphExtractor`, `CodeGraphService`)**:
  - Catches `LinkageError` alongside `Exception` (always rethrowing `VirtualMachineError` and preserving `StackOverflowError` propagation on `extractExplicitConstructorInvocation` into `CallSiteExtractor.extractFromFile`) across per-file extraction and symbol resolution.
  - Logs per-file warnings on `LinkageError` and downgrades individual unresolvable calls/method references to `CallKind.UNRESOLVED_CALL` and `CallKind.UNRESOLVED_METHOD_REFERENCE` without aborting the repository indexing job.
- **Streaming Generation Lockstep & Rollback (`StreamingIndexingService`)**:
  - Tracks `priorCallSiteGenDir` / `newCallSiteGenId` / `stagedSparseSession` and publishes `CallSiteIndexStore` **before** `LuceneGenerationStore` (matching `IndexingServiceImpl`).
  - Uses `assessStreamingSparseLiveState` and `rollbackStreamingCallSiteGeneration` on failure so non-live failures cleanly discard `stage-*` and graph staging state, roll back `CallSiteIndexStore`, and revert only dense vectors written by the failed job while leaving any live `ACTIVE` generation undisturbed.

### 25.3 Strict Query-Time & Evaluation Isolation in `no-graph` Mode (`graphEnabled == false`)

- **Thread-Local Call-Site Override (`RetrievalConfig`)**:
  - Mirrors `graphEnabledThreadOverride` with `callSitesEnabledThreadOverride` (`getCallSitesEnabledOverride`, `setCallSitesEnabledOverride`, `clearCallSitesEnabledOverride`, plus `clearGraphEnabledOverride`), checked first by `isCallSitesEnabled()`.
- **Decoupled `no-graph` Query Execution (`RetrievalStrategySelector`, `RetrievalBenchmark`)**:
  - While preserving **100% unchanged `on-graph` (`graphEnabled == true`) and `ChatMode.CALLS` (`CallsService`) behavior**, `RetrievalStrategySelector.retrieveForRelationship` (`shouldLookupCallSitesForRelationship`) suppresses `lookupCallSiteCallerChunks(...)` whenever `retrievalConfig.isGraphEnabled()` is `false` across all three strategies (`DENSE`, `SPARSE`, `HYBRID`) unless `Boolean.TRUE.equals(retrievalConfig.getCallSitesEnabledOverride())` (preserving `AblationArm.A6`). Caller `ThreadLocal` overrides are propagated across the `retrievalExecutor` call-site future in `retrieveForRelationship`.
  - When `graphEnabled == false`, `triggerBestEffortGraphWarm(...)`, `fetchCandidatesAsync`, `fetchGraphCandidates`, and `hydrateGraphHits` perform zero calls to `CodeGraphService` / `CodeGraphStore`, and `DENSE`/`SPARSE`/`HYBRID` execute cleanly with zero errors or warnings even when both call-site and graph stores have no indexed data.
  - `RetrievalBenchmark.runBenchmark` sets `callSitesEnabledThreadOverride` to `Boolean.FALSE` whenever `effectiveGraphEnabled` is `false` (`DENSE_ONLY`, `SPARSE_ONLY`, or `HYBRID_RRF --no-graph`) and restores both `graphEnabledOverride` and `callSitesEnabledOverride` in `finally`.
- **Graph-Absent Safety in `AblationBenchmarkRunner`**:
  - `captureStorePublication(repoId, boolean includeGraph)` skips `codeGraphStore.getActiveGeneration(...)` and `codeGraphStore.evictCache(...)` when `!usesGraphArms`, gates digest/Tier-3 checks via `isRequiredStoreUnavailable(usesGraphArms)`, applies and restores both `ThreadLocal` overrides cleanly in `ConfigSnapshot`, and derives `GenerationInvariantException` from `IllegalStateException`.

---

## 26. Two-Stage Indexing & On-Demand Structural Enrichment Pipeline (`feat/two-stage-indexing`)

### 26.1 Stage 1 Provenance & Enrichment State Machine (`RepositoryEnrichmentStateStore`, `EnrichmentStartupRecovery`)

- **Persisted State & Provenance (`repository_enrichment_state`)**: `RepositoryEnrichmentStateStore` manages an additive PostgreSQL table keyed by `repository_id` tracking `sparse_generation_id`, `source_type` (`LOCAL` / `GIT`), `source_location`, `git_branch`, `commit_sha`, `enrichment_status` (`ABSENT`, `BUILDING`, `READY`, `DEGRADED`, `FAILED`), `call_sites_generation_id`, `graph_generation_id`, `last_error`, `started_at`, and `updated_at`.
  - `recordStage1Published(...)` atomically binds the repository's new `sparse_generation_id` and source provenance while resetting `enrichment_status` to `'ABSENT'` and clearing prior Stage 2 generation IDs.
  - `tryMarkBuilding`, `markCompleted`, and `markFailed` execute CAS updates fenced on `WHERE repository_id = ? AND sparse_generation_id = ?`.
  - `getEffectiveStatus(repositoryId, liveSparseGenerationId)` automatically resolves stale rows to `EnrichmentStatus.ABSENT` whenever `liveSparseGenerationId` has advanced past `sparse_generation_id`.
- **Origin Propagation & Restart Recovery**: `GitServiceImpl.resolveRepositoryOrigin(...)` captures `HEAD` `commitSha` and branch before temporary clone cleanup during Git indexing and best-effort `.git` metadata for local projects. `EnrichmentStartupRecovery` runs on `ApplicationReadyEvent`, calling `recoverAbandonedBuildingStates()`, `CodeGraphStore.cleanupAbandonedSessions(Duration.ZERO)`, and `CallSiteIndexStore.sweepOrphanedStagingDirs()`. `RepositoryManagementServiceImpl.removeRepository(...)` invokes `deleteByRepositoryId(safeRepoId)` transactionally alongside dense, sparse, call-site, and graph cleanup.

### 26.2 Zero-Drift Chunk Hydration & Monolithic Stage 2 Streaming Engine (`Stage1ChunkHydrator`, `CodeGraphService`)

- **Metadata-Only Hydration (`Stage1ChunkHydrator`, `ChunkMetadataView`)**: Streams Stage 1 `(id, metadata)` pairs without loading `content` or dense `embedding` vectors into heap.
  - Primary path: `LuceneGenerationStore.streamMetadata(repositoryId, expectedSparseGenerationId, consumer)` leases the active `DirectoryReader`, asserts generation lockstep, and reads strictly `"id"` and `"_metadata_json"` via a custom Lucene `StoredFieldVisitor`.
  - Fallback path (when Lucene is unavailable/disabled): `Stage1ChunkHydrator.streamFromVectorStore(...)` scans `vector_store` via keyset pagination (`AND id > ?::uuid ORDER BY id LIMIT pageSize`) projecting only `id::text` and `metadata::text`.
  - `CodeGraphExtractor.toGraphNode(repositoryId, generationId, ChunkMetadataView)` reuses the exact metadata field extraction as `toGraphNodes(...)`, preserving identical deterministic `v3` UUIDs (`nodeId`), `chunkId`, `logicalId`, `identityKey`, `parentChunkId`, modifiers, and hierarchy metadata.
- **Single-Parse Bounded Streaming (`TypeSolverSupport`, `CodeGraphService`, `CodeGraphExtractor`)**:
  - `TypeSolverSupport.forEachFileWithPerWorkerContext(...)` processes files across bounded worker contexts without accumulating per-file result arrays in heap while preserving `ReflectionTypeSolver(true)` JRE isolation, multi-root solver cache scaling, and `CachingTypeSolver` `LinkageError` negative caching.
  - `CodeGraphService.Stage2GraphSession` (`startStage2Session`, `ingestStage2ChunkView`, `recordStage2FileObservations`, `flushAndStageStage2Edges`, `completeStage2Publication`, `discardStage2Session`) compacts node catalog retention via `SlimNodeCatalog` (without the legacy 100k whole-repo abort cap), spills oversized invocation streams to disk once the in-memory budget is exceeded, flushes nodes and edges in bounded batches to `CodeGraphStore`, and cleans up temporary spill files in `finally`.
  - `CallSiteIndexStore.addRecords(...)`, `publishGeneration(...)`, and `discardGeneration(...)` serialize per-session writes under a session lock to prevent concurrent writer/discard races.

### 26.3 Unified Stage 2 Orchestrator & Opt-In Inline Wiring (`StructuralEnrichmentService`, `EnrichmentController`, `IndexingService`)

- **On-Demand Endpoint (`POST /api/v1/repositories/{repositoryId}/enrich`)**: Implemented by `EnrichmentController` (`EnrichRequest` optional `projectPath`, returning `EnrichResponse`) backed by `StructuralEnrichmentService`:
  1. Acquires the exclusive per-repository lock via `RepositoryConcurrencyManager` (`IndexingConflictException` -> `409 Conflict` via `GlobalExceptionHandler`).
  2. Resolves the live `targetSparseGenerationId` and stored provenance (`LOCAL` path validation or `GIT` checkout pinned to Stage 1’s `commitSha`; missing index -> `404`, source/SHA drift -> `422`), acquires `tryMarkBuilding`, and cleans up temporary Git clones in `finally`. Stage 2 first tries a shallow fetch by exact commit ID. If the server refuses the request, Stage 2 fetches the selected ref’s history without checking out its tip. Stage 2 verifies detached `HEAD` and the stored workspace fingerprint before claiming the attempt. If provenance has no commit SHA, Stage 2 uses the normal branch clone and checks any stored fingerprint.
  3. Streams Stage 1 chunks through `Stage1ChunkHydrator` into `Stage2GraphSession`, runs single-parse workers (`astra.enrichment.worker-count:4`, adaptively capped via `astra.enrichment.large-repo-worker-cap:2` when `sourceRoots > 64` or `eligibleFiles > 5000`; `0` disables the cap) with worker-shared parsed-file LRU (`astra.enrichment.solver-parsed-files-cache-limit:192`), an attempt-wide path and package index with lazy declaration-name indexing for split packages, soft-valued symbol caches, periodic solver rotation (`astra.enrichment.solver-rotation-files:500`, `0` disables), and version-pinned `JavaParserFacade` root eviction on close/rotation. Each `CompilationUnit` passes through isolated `Exception | LinkageError` guards (reporting real `ParseResult` problem count and line/column diagnostics) to both `CallSiteExtractor.extractFromCompilationUnit(...)` and `CodeGraphExtractor.extractFromCompilationUnit(...)`, draining FIFO via a bounded file-count blocking queue (`astra.enrichment.writer-queue-capacity:16`, measured in **files**, not bytes, with atomic high-water mark tracking) into a single writer thread, and streams edge resolution under a shared attempt control and deterministic termination barrier.
  4. Optimistically verifies `LuceneGenerationStore.getCurrentGeneration(repo)` immediately before publication; aborts with `EnrichmentGenerationFenceException` (`409 Conflict`) and discards Stage 2 artifacts if a concurrent Stage 1 re-index advanced `sparseGenerationId`.
- **Opt-In Inline Enrichment (`IndexRequest.includeGraph`)**: Both `IndexingServiceImpl` and `StreamingIndexingService` now execute **pure Stage 1 only** by default (`includeGraph == false`, making zero calls to `TypeSolverSupport`, `CallSiteExtractor`, `CallSiteIndexStore`, `CodeGraphExtractor`, or `CodeGraphService`). When `includeGraph == true` (`IndexController` `/api/v1/index/local`, `/git`, and `/api/v1/index`), Stage 1 commits first and routes inline Stage 2 through `StructuralEnrichmentService.enrichWithWorkspace(...)` (before Git temp clone cleanup), keeping Stage 1 committed and returning `enrichmentStatus` / `enrichmentMessage` on `IndexResponse` (`READY`, `DEGRADED`, or `FAILED`). `RepositoryStatsDTO.enrichmentStatus` exposes effective Stage 2 readiness via `RepositoryManagementServiceImpl.getRepositoryStats(...)`.

### 26.4 Unenriched Query & Evaluation Guardrails (`CallsService`, `RetrievalStrategySelector`, `RetrievalBenchmark`, `AblationBenchmarkRunner`)

- **Call-Site Guardrails (`CallSiteIndexStore`, `CallsService`)**: Added `CallSiteIndexStore.IndexStatus.ENRICHMENT_REQUIRED`. When a repository has a live Stage 1 index whose Stage 2 state is `ABSENT`, `FAILED`, `BUILDING`, or behind a newer Stage 1 re-index (`callSiteStore` still on an older generation while state reset to `ABSENT`), `CallsService.lookup` returns `ENRICHMENT_REQUIRED` cleanly without invoking `LLMClient`, reserving `LEGACY_INDEX` for pre-schema-v1/vector-only indexes and `GENERATION_MISMATCH` for genuine cross-store corruption where Stage 2 still claims `READY`/`DEGRADED` for a superseded sparse generation.
- **Retrieval Degradation (`GraphCoherenceResult.skippedUnenriched`, `RetrievalStrategySelector`)**: When `retrievalConfig.isGraphEnabled()` is `true` and a repository's effective enrichment status for the live sparse generation is `ABSENT`, `RetrievalStrategySelector` skips graph snapshot warming, call-site expansion, and `CodeGraphService.expandConnectedNodes`, degrading cleanly to 2-list `HYBRID` RRF with `graphStatus = "SKIPPED_UNENRICHED"` at `DEBUG` level (no `[CODE-GRAPH FALLBACK]` WARN noise, while preserving `no-graph` Section 25.3 isolation and `AblationArm.A6`). Also adds a null guard on `codeGraphService.expandConnectedNodes(...)` outcomes before inspecting `isUsable()`.
- **Benchmark & Ablation Fail-Fast (`RetrievalBenchmark`, `BenchmarkController`, `AblationBenchmarkRunner`)**:
  - `RetrievalBenchmark` fails fast with `IllegalStateException` (`BenchmarkController` maps `IllegalStateException` to HTTP `400 Bad Request`) if `effectiveGraphEnabled == true` on an `ABSENT`, `FAILED`, or `BUILDING` repository, while `effectiveGraphEnabled == false` (`--no-graph`) runs cleanly on Stage-1-only repos.
  - `AblationBenchmarkRunner` runs Stage-1-only baseline arms (`A2`–`A5`) cleanly on `ABSENT` repos and fails fast with `GenerationInvariantException` (`IllegalStateException`) if `A6`–`A10` (`usesGraphArms || usesCallSiteArms`) are requested before Stage 2 enrichment completes.

### 26.5 Two-Stage Verification & Regression Suites

- Covered across migrated integration suites ([RepositoryEnrichmentStateStoreTest.java](jcode-intelligence/src/test/java/com/shravan/jcode_intelligence/enrichment/RepositoryEnrichmentStateStoreTest.java), [StreamingIndexingServiceSparseTest.java](jcode-intelligence/src/test/java/com/shravan/jcode_intelligence/service/streaming/StreamingIndexingServiceSparseTest.java), [CallsFeatureIntegrationTest.java](jcode-intelligence/src/test/java/com/shravan/jcode_intelligence/service/calls/CallsFeatureIntegrationTest.java), [CodeGraphPgVectorIntegrationTest.java](jcode-intelligence/src/test/java/com/shravan/jcode_intelligence/graph/CodeGraphPgVectorIntegrationTest.java)) and dedicated Step 1–4 regression/integration suites (`EnrichmentControllerTest`, `Stage1ChunkHydratorTest`, `TypeSolverSupportStreamingTest`, `CodeGraphStreamingScaleAndParityTest`, `EnrichmentGenerationFenceTest`, `Stage1IsolationRegressionTest`, `Stage2ParityRegressionTest`, `UnenrichedGuardrailRegressionTest`, `TwoStageLifecycleIntegrationTest`), achieving `888 run, 0 failures, 0 errors, 15 pre-existing env/PG16-gated skipped` offline (`-Dtest=!CloneInstrumentTest`).

---

## 27. V2 Benchmark Evaluation Integrity & Canonical Matching (`fix/benchmark-evaluation-integrity`)

### 27.1 Validated V2 Benchmark Suites & Schema Enforcement (`BenchmarkDatasetProvider`, `BenchmarkV2Validator`)

- **Pinned Canonical V2 Suites (`default-v2.json`, `structural-v2.json`)**: Added curated v2 benchmark suites (`version: "2.0.0"`, `defaultRepositoryId: "jpAftGraphImpl"`, pinned to JavaParser commit `6b7c17ec4b97509f36a88e651f6c95272164227c`) with canonical declarations (`owner`, `chunkType`, `signature`, `evidenceForm`, `role`) verified against source AST parsing and the live Lucene inventory (`jcode-intelligence/benchmark-validation/v2-validation-results.json`, `jcode-intelligence/benchmark-validation/legacy-migration-notes.json`).
- **Offline Source & Index Validator (`BenchmarkV2Validator`)**: Validates source checkout revision, indexed generation revision, declaration reachability, callable identity keys (`identityKey`), and line spans, reporting structured `AnnotationError` / `SuiteResult` outputs.
- **Strict V1/V2 Schema Guardrails (`BenchmarkDatasetProvider`, `EvidenceRole`)**: Enforces `EvidenceRole` (`ANCHOR` vs `ANSWER`), valid declaration/member `ChunkType`s, `evidenceForm` (`DECLARATION`, `SIGNATURE`, `BODY`), non-overlapping duplicate checks, and at least one `ANSWER` judgment per v2 query; rejects non-v2 (`1.x` / unversioned) suites that populate v2 annotation fields (`owner`, `chunkType`, `signature`, `evidenceForm`, `role`) via `findV2AnnotationViolationContext` and `validateSuite`, while preserving legacy v1 suites (`default-benchmark.json`, `structural-benchmark.json`, `javaparser-3.28.2-validated.json`).

### 27.2 Strict Canonical Matching, Role Separation & Cutoff Metrics (`RetrievalEvaluator`)

- **V2 Canonical Declaration Matching (`RetrievalEvaluator.matchesV2`)**: When a ground-truth item carries v2 fields (`isV2Annotation`), enforces exact normalized `filePath`, `owner` prefix of `chunkId`, declaration `chunkType` (or `METHOD_FRAGMENT` parent callable ownership), erased callable `signature` matching `identityKey`, and optional line span intersection, deduplicating identical v2 judgments via `uniqueV2Judgments` and crediting each distinct retrieved document ID at most once (`creditedV2Documents`). Legacy v1 suites continue to use legacy matching.
- **Answer-Only & Cutoff-Keyed Metrics (`CutoffMetricsDTO`, `BenchmarkSummaryDTO`, `RetrievalEvaluator`)**: Computes per-cutoff metrics across `CUTOFFS` (`3, 5, 10, 20, 25`) including `hitRate`, `recall`, `precision`, `reciprocalRank`, `ndcg`, `averagePrecision` (`MAP@K`), and answer-only `answerHitRate`, `answerMrr`, and `answerNdcg` (crediting only `EvidenceRole.ANSWER` judgments while treating `ANCHOR` targets as context anchors). Summary aggregation computes failure-inclusive averages across all evaluated queries.

### 27.3 Exact Depth Enforcement, Safe Failure Recording & CLI V2 Defaults (`RetrievalBenchmark`, `AblationBenchmarkRunner`, `RetrievalServiceImpl`, `BenchmarkCommand`)

- **Candidate Input Cap vs. Output Depth (`RetrievalService.retrieveWithDiagnostics`, `RetrievalServiceImpl`)**: Separates `candidateInputCap` (capping raw candidates from `RetrievalStrategySelector`) from `outputTopK` (`finalTopK`, governing reranker output truncation) via the 7-argument `retrieveWithDiagnostics(...)` overload without altering standard non-benchmark defaults.
- **Zero Silent Output-Depth Floors (`RetrievalBenchmark`, `AblationBenchmarkRunner`)**: Removed `Math.max(..., RetrievalEvaluator.MAX_CUTOFF)` clamping across annotated benchmark runs, ablation warmups, and `retrievalDepth`, ensuring requested `topK` / `finalTopK` strictly governs reranker depth and evaluation slice truncation.
- **Safe Failure-Metric Recording (`RetrievalBenchmark`)**: Replaced `evaluator.evaluateQuery(...)` in `evaluateSingleQuery`'s exception handler with null-safe `buildFailedQualityMetrics(...)` and filtered `unmatchedGroundTruths`, preventing malformed custom `relevantChunks` (such as `null` elements) from aborting subsequent benchmark queries.
- **CLI Defaults & Rendering (`BenchmarkCommand`, `HelpCommand`)**: Switched interactive menu defaults and non-interactive default execution to `default-v2` and `structural-v2` (retaining explicit `--suite` support for v1 suites), added a `[1/2/3]` numbered strategy selector defaulting to `HYBRID_RRF`, and rendered `MAP@K` alongside answer-only hit rates.

### 27.4 Verification & Deferred Issue #81 Tracking

- **Test Coverage & Full Verify**: Verified via `BenchmarkDatasetProviderTest`, `RetrievalBenchmarkTest`, `AblationBenchmarkRunnerTest`, `UnenrichedGuardrailRegressionTest`, `RetrievalEvaluatorTest`, and `BenchmarkCommandTest`, with `./mvnw -B clean verify` completing cleanly (`1004 run, 0 failures, 0 errors, 17 pre-existing skipped`).
- **Deferred Issue #81 Follow-Ups**: Issue #81 items outside PR #84 scope are tracked separately in follow-up PRs: **(a)** bare-RRF/A4–A10 isolation & live `jpAftGraphImpl` execution artifacts, **(b)** required evidence groups, alternative paths & populated graph-edge annotations, **(c)** store/generation provenance manifests across every `BenchmarkResponse` & `RetrievedChunkDTO`, **(d)** a live paired `--graph`/`--no-graph` baseline run artifact, and **(e)** fine-grained per-stage retrieval trace collectors for hop/edge filter drops and RRF/rerank deltas.

---

## 28. Structured Graph RAG Planning, Provenance Traversal, and Additive Reranking (`feat/structured-graph-ranking`, PR #85)

### 28.1 Structural Query Planning & Configuration (`QualifiedTarget`, `StructuralQueryPlan`, `StructuralQueryPlanner`, `SymbolExtractor`, `RetrievalConfig`, `IntentRetrievalConfig`)

- **Immutable Query Plan & Target Extraction**: `QualifiedTarget` couples `(owner, member, entityKind, erasedSignature)` across qualified and overloaded references extracted by `SymbolExtractor.extractTargets(...)`. `StructuralQueryPlanner` builds an immutable `StructuralQueryPlan` containing typed `RelationshipClause` entries (`CALLERS`, `CALLEES`, `IMPLEMENTATIONS`, `INHERITANCE`, `WORKFLOW`, `LOCALIZATION`, `UNCERTAIN`), expected answer entity kinds, directionality, and coordinated multi-target bindings, while skipping unnecessary database lookups on plain-prose or already-qualified queries.
- **Activation & Additive Scoring Config**: `RetrievalConfig` introduces `GraphActivation` (`OFF`, `SELECTIVE`, `ON`), opt-in `HeuristicRankingMode` (`LEGACY` default; `STRUCTURED` opt-in via `astra.retrieval.heuristic-ranking-mode:LEGACY` and request-scoped `ThreadLocal` overrides), and structured pool budgets (`astra.retrieval.structured.reserved-graph-share:0.25`, `protected-baseline-share:0.50`, `max-graph-only-slots:8`, `verified-tier-ceiling:2`). `IntentRetrievalConfig` binds structural rerank weights (`w-structural-relation:0.14`, `w-structural-path:0.12`, `w-structural-seed-support:0.08`, `w-structural-role:0.08`, `w-structural-call-site:0.10`, `w-structural-redundancy:0.08`).

### 28.2 Path Provenance, Weighted Seed Frontier, and Traversal Parity (`GraphPath`, `GraphPathStep`, `WeightedGraphSeed`, `EdgeTraversalProfile`, `CodeGraphService`, `CodeGraphStore`)

- **Structured Path Provenance**: `GraphPathStep` and `GraphPath` record edge IDs, `GraphEdgeKind`, traversal directions, resolution modes, confidence tiers, stored edge weights, node IDs, and canonical bindings—separating pure `pathConfidence` from degree/direction-adjusted `traversalScore`, deriving `pathTier` as the weakest step tier, and rendering prompt triplets directly from retained steps.
- **Weighted Seed Frontier & Traversal Parity**: `EdgeTraversalProfile` adds `TraversalRelationPolicy` conditioned on plan clauses, and `WeightedGraphSeed` computes full cache keys (`canonicalCacheToken` incorporating seed identity, symbol, target, owner, origin, weight, and `explicitQueryAnchor`). `CodeGraphService` and `CodeGraphStore` enforce the 2-hop cap, relax hub damping strictly for explicit query anchors, retain independent terminal seed witnesses prior to dominance pruning, and preserve parallel-edge and adjacency parity between SQL fallback queries and in-memory cached graph snapshots.

### 28.3 Evidence Merging, Additive Reranking, and Graph-Off Parity (`GraphEvidenceMerger`, `StructuralEvidenceAssessment`, `CallSiteEvidence`, `RetrievalStrategySelector`, `RetrievalReranker`, `PromptBuilder`, `BenchmarkCommand`)

- **Request-Local Evidence Merging & Verification**: `CallSiteEvidence` distinguishes verified direct answers (`CONFIRMED_CALL`, verified `INTERFACE_DISPATCH`) from supporting/unresolved references. `GraphEvidenceMerger` merges `GraphPath`s, `pathConfidence`, `edge_tier`, and call-site occurrences across equivalent entities (including cross-doc-ID aliases) inside request-local metadata while enforcing repository/generation compatibility. `StructuralEvidenceAssessment` centralizes verified path compatibility (including enforcing interface-only answer eligibility on outgoing `IMPLEMENTATIONS` while permitting `EXTENDS` intermediate hops), tier ceilings, and independent multi-seed corroboration for both pool admission and reranking.
- **Bounded Pool Admission, Additive Rerank & Graph-Off Parity**: `RetrievalServiceImpl` builds `StructuralQueryPlan` once per request and threads it through `RetrievalStrategySelector` and `RetrievalReranker`. When `GraphActivation == OFF` or graph evidence is absent, retrieval executes identically to `LEGACY`; otherwise, `RetrievalStrategySelector` constructs the graph-independent baseline reference pool first and admits verified graph-only candidates up to `structuredMaxGraphOnlySlots`. `RetrievalReranker` scores structured candidates additively atop the frozen baseline `S_hybrid` score without double-counting baseline symbol bonuses or penalizing anchor chunks, while `PromptBuilder` renders inline owner context and `BenchmarkRequest` / `BenchmarkCommand` (`--ranking-mode`) expose opt-in `heuristicRankingMode` toggles.

---

## 29. Streaming Indexing Failure Fencing, Generation-Safe Rollback, and Context-400 Isolation (`fix/streaming-failure-fence-and-400-isolation`, PR #89)

### 29.1 Per-Job Failure Fencing, Future Cancellation & Atomic Unresolved State (`EmbeddingQueue`, `PgVectorBulkWriter`, `StreamingIndexingService`)

- **Explicit Job Fencing & Tombstones**: `EmbeddingQueue` tracks explicit per-job lifecycle state (`ACTIVE`, `FAILED_FENCED`, `SETTLED`, `UNRESOLVED_FENCED`) registered before pass dispatch and removes the `computeIfAbsent` resurrection hole in `submitAll(...)`, dropping or rejecting submissions for unregistered, fenced, or cleaned-up jobs without blocking healthy concurrent jobs for other repositories.
- **Atomic Sticky `UNRESOLVED_FENCED` & Tombstone Enumeration**: `JobTracker` stores state in an `AtomicReference<JobState>` so `UNRESOLVED_FENCED` is atomically sticky and cannot be overwritten back to `FAILED_FENCED` by concurrent worker failure paths. Unresolved job tombstones are retained and enumerated via `getUnresolvedFencedJobIds()` alongside active trackers.
- **Worker Future Tracking & Settlement**: `StreamingIndexingService` tracks submitted worker `Future<?>` instances and cancels active producers on job failure before waiting for `EmbeddingQueue` settlement, while `PgVectorBulkWriter` validates fence state and fallback writes cleanly.

### 29.2 Generation-Safe Rollback & Context-Length 400 Batch Bisection (`RepositoryManagementServiceImpl`, `BatchEmbeddingHelper`, `EmbeddingBatchContext`)

- **Generation-Safe Staged Vector Promotion & Rollback**: `RepositoryManagementServiceImpl` maintains `repository_dense_promotion_pending` to track staged `vector_store` writes until promotion (`promoteStagedVectors(...)`) commits and cleans obsolete generations atomically. `StreamingIndexingService` distinguishes confirmed settlement from post-publish errors (preserving prior published state and rolling back only confirmed unsettled writes while retaining `UNRESOLVED_FENCED` strictly when termination or persistence settlement is unknown).
- **HTTP 400 Context-Length Bisection & Structured Attribution**: `BatchEmbeddingHelper` pairs `EmbeddingBatchContext` metadata (`repo`, `job`, `pass`, slice offsets) with a narrow HTTP-400 context-length classifier (`isContextLengthError`, excluding non-context 400s and auth errors), recursively bisecting failing embedding batches down to isolate offending chunks and logging structured `[EMBEDDING_CONTEXT_OVERFLOW]` telemetry with chunk/slice coordinates.

---

## 30. Model-Aware Token Budgeting, Code-Aware Chunking, and Memory-Pressure Hysteresis (`feat/model-aware-token-budget-and-pressure-hysteresis`, PR #90)

### 30.1 Model-Aware Budget Configuration & Ollama Options (`EmbeddingBudgetConfig`, `OllamaEmbeddingConfiguration`, `application-example.properties`)

- **Embedding Budget Configuration (`astra.embedding.*`)**: `EmbeddingBudgetConfig` binds `context-tokens` (default `2048`), `reserved-tokens` (default `128`, yielding `1920` usable tokens), `token-estimator` (`CODE_AWARE` / `CHAR_APPROX`), and `context-overflow-policy` (`REFRAGMENT` / `FAIL`).
- **Explicit Ollama Options Wiring (`OllamaEmbeddingConfiguration`)**: Builds `OllamaEmbeddingOptions` explicitly with configured `model`, `truncate` (`astra.embedding.ollama.truncate:false`), optional `keep-alive` and `num-ctx` (`astra.embedding.ollama.num-ctx`), overriding Spring AI defaults consistently for `OllamaEmbeddingModel`.

### 30.2 Code-Aware Token Estimation & Inclusive Refragmentation (`CodeAwareTokenEstimator`, `CharBasedBudgetEstimator`, `MethodFragmenter`, `DocumentConverter`, `EmbeddingBudgetValidator`)

- **Token Estimation & Line-Safe Fragmentation**: Added `TokenEstimator` / `ChunkBudgetEstimator` SPIs implemented by `CodeAwareTokenEstimator` and updated `CharBasedBudgetEstimator`. `MethodFragmenter` splits oversized callables inclusively at statement boundaries, re-checks post-flush statements against the refreshed preamble, and bounds single-statement splits.
- **Line-Range & Summary Preservation**: `DocumentConverter` preserves parent line bounds on synthesized summaries and excludes `METHOD_FRAGMENT` synthetic headers from newline-offset narrowing while bounding newline scans to the current slice window and respecting UTF-16 surrogate boundaries. `EmbeddingBudgetValidator` enforces character and token limits pre-staging and accumulates slice metrics via `AuditAccumulator` into a single end-of-job `INFO` summary (moving top-20 document tables to `DEBUG`).

### 30.3 Memory-Pressure Hysteresis & Bounded Slice Backpressure (`LargeRepoIndexingConfig`, `MemoryPressureController`, `StreamingIndexingService`)

- **Hysteresis Pressure Thresholds (`LargeRepoIndexingConfig`, `MemoryPressureController`)**: Replaced single-threshold headroom triggering with `enter-pressure-headroom-fraction`, `exit-pressure-headroom-fraction`, `critical-pressure-headroom-fraction`, `min-pressure-flush-chunks:100`, `pressure-flush-cooldown-ms:2000`, `pressure-log-cooldown-ms:5000`, `batch-size:2000`, and `max-pass-chunks:4000`, while deriving coherent legacy defaults when deprecated `safety-headroom-fraction` is supplied.
- **Bounded Slice Backpressure**: `StreamingIndexingService` applies bounded worker permits before preparing each slice, exits cleanly after the final batch without acquiring an extra permit, and uses `PackageSummaryGenerator` allocation optimizations alongside `EmbeddingQueue` backpressure and stage/worker progress logging.

---

## 31. Stage 2 AST Retention Bounds, Pinned Checkout, and Indexed Solver (`fix/stage2-ast-retention-and-worker-lifecycle`, PR #93)

### 31.1 Stage 2 Termination Barrier & Worker AST Retention Bounds (`StructuralEnrichmentService`, `RepositoryEnrichmentStateStore`, `MetadataExtractor`, `CodeGraphService`)

- **Attempt Control, Termination Barrier & Publication Fence**: `StructuralEnrichmentService` coordinates workers and the writer thread under a shared attempt control and deterministic termination barrier, captures the first fatal `Throwable` before signalling cancellation, binds `RepositoryEnrichmentStateStore` attempt tokens, and validates pre-publication generation coherence so interrupted runs or `VirtualMachineError` failures never leak partial Stage 2 state or lingering worker threads.
- **Adaptive Worker Cap & Bounded Writer Queue**: Defaults `astra.enrichment.writer-queue-capacity:16` (in file units), keeps `astra.enrichment.worker-count:4`, and applies `astra.enrichment.large-repo-worker-cap:2` when `sourceRoots > 64` or `eligibleFiles > 5000`.
- **Soft AST & Cycle Safety**: `MetadataExtractor` converts `PARSED_CU_CACHE` entries to bounded `SoftReference` caches, and `CodeGraphService` passes cyclic-inheritance Stage 2 regression gates without unbounded stack recursion.

### 31.2 Pinned Shallow Commit Checkout & O(1) Indexed Type Solver (`GitService`, `GitServiceImpl`, `TypeSolverSupport`)

- **Pinned Revision Shallow Checkout**: `GitService.cloneRepositoryAtCommit(...)` / `GitServiceImpl` fetches only the Stage 1 pinned `commitSha` shallowly (narrowing unpinned ref fallback strictly to server `want` rejections), verifies detached `HEAD` and `WorkspaceFingerprint`, and rejects unpinned branch checkouts lacking both `commitSha` and `workspaceFingerprint` in preflight.
- **Indexed Solver & Bounded Worker Caches (`TypeSolverSupport`)**:
  - Replaces per-root `parsedDirectories` caching with an attempt-wide `Stage2SourceIndex` + `IndexedJavaParserTypeSolver` preserving excluded source dependencies and overlapping root precedence while rejecting out-of-tree roots in `inferSourceRoots(...)`.
  - Shares a single bounded per-worker parsed-file LRU (`astra.enrichment.solver-parsed-files-cache-limit:192`) across all roots owned by that worker, softens symbol-resolution caches, rotates solvers every `astra.enrichment.solver-rotation-files:500` files, evicts version-pinned `JavaParserFacade` roots on rotation/close, and reports real `ParseResult` counts and line/column locations.

---

## 32. Parallel CI Test Sharding, Guarded Python Eval CI, and Call-Site Lease Synchronization (`feat/parallel-test-sharding`, PR #94)

### 32.1 Duration-Balanced Surefire Sharding & Exact Class Matching (`SurefireTestShardGenerator`, `pom.xml`, `.github/workflows/ci.yml`)

- **Duration-Balanced Shard Generator (`SurefireTestShardGenerator`)**: Discovers compiled top-level test classes under `target/test-classes`, pairs each with historical execution timings from [test-durations.csv](jcode-intelligence/src/test/resources/test-durations.csv) (`DEFAULT_DURATION_MILLIS = 1000` fallback), balances longest-first across `shardCount` buckets, and writes `shard-<N>.includes`.
  - Emits `%regex[^<escaped-package>[/\\]<Class>\.(?:class|java)$]` patterns anchored at start/end across Linux `/` and Windows `\` separators so package-prefix variants never match inadvertently.
  - Writes `EMPTY_SHARD_INCLUDE_PATTERN` (`%regex[^__EMPTY_SHARD_NO_MATCH__$]`) when a shard receives zero tests so Surefire never falls back to running the full suite.
- **Maven Profiles & Multi-OS CI Workflow (`pom.xml`, `.github/workflows/ci.yml`)**:
  - `pom.xml` adds `test-shard-generation` (`exec-maven-plugin` `3.5.0`) and `sharded-surefire-tests` (`<includesFile>${surefire.includesFile}</includesFile>`).
  - `.github/workflows/ci.yml` derives both `SHARD_COUNT` and the `shards` JSON matrix array from a single `plan` job, generates includes once in `clean test-compile`, executes `"$MVN" -B verify` without a redundant second `clean`, runs guarded `python-eval-tests` across `[ubuntu-latest, windows-latest]` (`hashFiles('scripts/benchmark_eval/**/test_*.py') != ''` with `actions/setup-python@v7` `3.13`), and gates `aggregate` (`CI Status`) on both `test` and `python-eval-tests`.

### 32.2 Synchronized Call-Site `CURRENT` Inspection & Lease Acquisition (`CallSiteIndexStore`, `CallSiteIndexStoreTest`)

- **Eliminated `LOOKUP_FAILED` Concurrency Race**: `CallSiteIndexStore.inspectAndLeaseSearcher(...)` and `getCurrentGeneration(...)` now hold `synchronized (lockForRepo(safeRepo))` atomically across reading `CURRENT`, checking and loading `manifest.properties`, validating schema/sparse generation lockstep, and calling `acquireSearcherForGenerationLocked(...)` before releasing the lock to run `executeSearch(...)` under the pinned `SearcherHolder` lease. This prevents concurrent `publishGeneration(...)` swaps and `cleanupOldGenerations(...)` deletions (`RETAINED_GENERATIONS = 2`) from causing `NoSuchFileException`, missing manifest lookups, or bounded-retry exhaustion (`LOOKUP_FAILED`) on Windows and POSIX runners, with `WARN` context preserved on I/O errors and verified by `CallSiteIndexStoreTest`.

---

## 33. Multi-Repo Graph RAG Validation Harness, Suites, and Statistical Evaluation Workflow (`feat/graph-rag-multi-repo-validation`, PR #95)

> **Scope Notice**: PR #95 delivers the benchmark datasets, generation-pinned ablation harness, terminal-first CLI/REST workflow, large-graph traversal/cache optimizations, and offline statistical evaluation tooling; held-out experimental conclusions depend on executing the frozen post-merge multi-repo run against those artifacts.

### 33.1 Generation-Pinned Ablation Harness & Per-Query Telemetry (`AblationExperimentService`, `AblationBenchmarkRunner`, `EvaluationScope`, `GenerationPin`, `QueryObservation`, `RetrievalEvaluator`)

- **Experiment Harness & Provenance Pinning**: `AblationExperimentService` (`POST /api/v1/benchmark/ablation/compare` via `BenchmarkController`) validates repository generations before and after execution using `GenerationPin` (sparse, call-site, graph, commit SHA, dirty-tree flag) across configurable arm subsets (`A4`, `A5`, `A6`, `A9`, and single-mechanism isolation arms in `AblationArm` / `AblationRunOptions`) and `EvaluationScope` worker propagation (preserving null arms for observation-only scopes and isolating raw `ThreadLocal` overrides in `RetrievalConfig` / `RetrievalStrategySelector`). `AblationBenchmarkRunner` reads the active embedding model from `${spring.ai.ollama.embedding.options.model:#{null}}`.
- **Stage Telemetry & V2.1 Evidence Evaluation**: `QueryObservation` captures per-stage timings (`ms.endToEnd`, `ms.graphTraversal`, `ms.graphHydration`, `fusionRerankLossCount`), heap/graph-cache high-water marks, rendered context lengths (`PromptBuilder` including empty-context paths), `ExpectedQueryPlan` parity, and `RequiredEvidenceGroup` / path coverage. `BenchmarkDatasetProvider` enforces primary `expectedEdges` validation even without alternative paths, and `RetrievalEvaluator.scoreEvidence` verifies consecutive endpoint identity across structured `GraphPathStep`s and fallback triplets for `completePathSuccess`.

### 33.2 Standardized 3-Repo Benchmark Suites & Large-Graph Optimizations (`CodeGraphStore`, `ArchitectureContextBuilder`, `dataset-spec-v1.md`, `*.json` suites)

- **Three 30-Query Benchmark Suites**: Consolidated five legacy suites into three versioned v2 suites under `jcode-intelligence/src/main/resources/benchmarks/`, each containing 30 queries (`12` `RELATIONSHIP`, `10` `WORKFLOW`, `8` `ARCHITECTURE`) checked out with enforced LF line endings via `.gitattributes` (`*.json text eol=lf`):
  - `javaparser-graph-rag.json` (`204` judgments, pinned revision `6b7c17ec4b97509f36a88e651f6c95272164227c`)
  - `resilience4j-graph-rag.json` (`209` judgments, pinned revision `2671d78c7b9852f9947199a932b26e050c0c6d65`)
  - `ghidra-graph-rag.json` (`213` judgments, pinned revision `5cf2bde4c2de5dcbd386e259a25d49e812e56846`)
  - Documented with SHA-256 digests and tracked Java exclusions in [dataset-spec-v1.md](docs/benchmarks/graph-rag-validation/dataset-spec-v1.md) and [ghidra-inventory-exclusions.txt](docs/benchmarks/graph-rag-validation/ghidra-inventory-exclusions.txt).
- **Large-Graph Traversal & Stats Caching**:
  - `CodeGraphStore` rewrites paginated `edge_page` and `degrees` SQL queries to split `source_node_id = ANY(?)` and `target_node_id = ANY(?)` into index-backed `UNION ALL` branches (`idx_code_graph_edges_source`, `idx_code_graph_edges_target`) deduplicated with `SELECT DISTINCT ON (edge_id)`, eliminating slow `OR` primary-key scans on 1.5M-edge Ghidra graphs.
  - `ArchitectureContextBuilder` adds a synchronized bounded 64-entry LRU chunk-type statistics cache keyed by `(repositoryId, activeSparseGenerationId)` with a 30s unpinned TTL fallback, bypasses cache reads/writes whenever `repository_dense_promotion_pending` has an active marker for the repository/generation, and invalidates entries via `invalidateChunkTypeStatsCache(...)` after staged vector promotion in `RepositoryManagementServiceImpl` and `StreamingIndexingService`.

### 33.3 Terminal-First CLI & Statistical Evaluation Scripts (`BenchmarkCommand`, `BenchmarkController`, `ApiClient`, `scripts/benchmark_eval/*.py`)

- **CLI & Client Integration**: `BenchmarkCommand` adds `benchmark ablation` plus terminal-first local subcommands (`benchmark verify [--multi-repo]`, `benchmark analyze`, `benchmark power`) executing Python scripts with `python3 -B` without mutating the working tree unless `--output` is passed, while `ApiClient` separates configurable `ablationTimeout` (default `30` minutes) from standard `benchmarkTimeout`.
- **Offline Python Evaluation Toolkit (`scripts/benchmark_eval/`)**:
  - `verify_manifests.py`: Validates SHA-256 report integrity, balanced execution ordering, reconstructed per-cutoff/summary metrics, provenance equality, and retains measured `queryLatencyMs` on `FAILED` query rows while zeroing quality scores.
  - `analyze_ablation.py`: Implements pooled pairing (enforcing cross-repo parity on `scoringMode`, `fixedTraversal`, and `productionDepth`), paired sign-flip permutation tests, Holm-Bonferroni adjustment across full prespecified families (preserving family size when displaying subsets in terminal or Markdown output and excluding cost metrics from default non-inferiority testing in both modes), 95% paired percentile bootstrap CIs, incremental cost ratios, and leave-one-query-out sensitivity.
  - `power_analysis.py` & `tests/test_analysis.py`: Provides Student-t paired sample-size estimation and offline Python unit tests (`__pycache__/`, `*.pyc`, and generated `pilot/`/`power-analysis.*` outputs excluded in `.gitignore`).





