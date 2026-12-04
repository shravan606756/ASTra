<p align="center">
  <img src="jcode-intelligence/assets/logo.png" alt="ASTra Logo" width="180">
</p>

<h1 align="center">ASTra</h1>

<p align="center">
  <strong>Stop reading code like text. Query it like a compiler.</strong><br>
  AST-Level Semantic Intelligence & Surgical Retrieval for Java Codebases
</p>

<p align="center">
  <a href="https://github.com/shravan606756/ASTra/actions/workflows/ci.yml"><img src="https://github.com/shravan606756/ASTra/actions/workflows/ci.yml/badge.svg" alt="Build Status"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg" alt="License: Apache 2.0"></a>
  <a href="https://github.com/shravan606756/ASTra/releases"><img src="https://img.shields.io/badge/version-v1.0.0-informational.svg" alt="Version"></a>
  <a href="https://github.com/shravan606756/ASTra/pulls"><img src="https://img.shields.io/badge/PRs-welcome-brightgreen.svg" alt="PRs Welcome"></a>
  <a href="https://github.com/shravan606756/ASTra/issues"><img src="https://img.shields.io/github/issues/shravan606756/ASTra" alt="Open Issues"></a>
</p>

<p align="center">
  <strong>Zero guesswork. Zero blind token splits. Complete architectural dominion.</strong>
</p>

Standard AI code search is fundamentally broken. Blindly slicing source files into arbitrary token chunks butchers method boundaries, severs inheritance chains, and feeds LLMs hallucinated noise.

**ASTra doesn't guess. It dissects.**

By compiling the Abstract Syntax Tree of every compilation unit, ASTra maps your entire Java repository into an interconnected, type-aware semantic graph. Ask anything in plain English—trace end-to-end execution flows, uncover hidden cross-package dependencies, or isolate exact implementations across hundreds of thousands of lines of code.

No hallucinations. No superficial keyword matching. Just surgical, line-accurate truth in milliseconds.

---

### Quick Indexing Examples

```bash
# Index from a local directory (Linux)
curl -X POST http://localhost:8080/api/v1/index \
  -H "Content-Type: application/json" \
  -d '{ "projectPath": "/path/to/my-java-app", "repositoryId": "my-java-app" }'

# Index from a local directory (Windows)
curl -X POST http://localhost:8080/api/v1/index \
  -H "Content-Type: application/json" \
  -d '{ "projectPath": "C:/projects/my-java-app", "repositoryId": "my-java-app" }'

# Index directly from GitHub
curl -X POST http://localhost:8080/api/v1/index \
  -H "Content-Type: application/json" \
  -d '{ "gitUrl": "https://github.com/javaparser/javaparser", "repositoryId": "javaparser" }'
```

## Getting Started

### Prerequisites
- **Java 21+** SDK
- **Docker & Docker Compose** (for PostgreSQL + `pgvector`)
- **Ollama** installed locally (for local text embeddings)
- **Groq API Key** (or OpenAI key for LLM chat completion)

### 1. Start the Database
From the `jcode-intelligence` directory, start PostgreSQL with `pgvector`:

```bash
cd jcode-intelligence
docker compose -f docker-compose.yaml up -d
```
*Maps to port `5432` and configures database `jcode_db` with default credentials.*

### 2. Set Up Local Embeddings
Pull the embedding model using Ollama:

```bash
ollama pull nomic-embed-text
```

### 3. Configure API Keys
Copy `jcode-intelligence/src/main/resources/application-example.properties` to `jcode-intelligence/src/main/resources/application.properties` and set your LLM API key (or export `SPRING_AI_OPENAI_API_KEY` as an environment variable):

```properties
spring.ai.openai.api-key=your_groq_api_key_here
```

### 4. Build and Run
From the `jcode-intelligence` directory, build the project and start the backend server:

**Linux:**
```bash
./mvnw clean install
./mvnw spring-boot:run
```

**Windows:**
```cmd
.\mvnw.cmd clean install
.\mvnw.cmd spring-boot:run
```

### 5. Launch or Install the CLI Companion
In a new terminal window, start the ASTra interactive shell directly:

**Linux** (from the repository root or `jcode-intelligence/`):
```bash
./astra.sh
```

**Windows** (from the repository root or `jcode-intelligence/`):
```cmd
.\astra.bat
```

#### Optional: Install Global `astra` Command
To run `astra` from any directory, run the platform installer inside `jcode-intelligence/`:

**Linux:**
```bash
cd jcode-intelligence
./install.sh
```
*Symlinks `astra.sh` to `/usr/local/bin/astra` (or falls back to `~/.local/bin/astra`). Run `./uninstall.sh` to remove it.*

**Windows:**
```cmd
cd jcode-intelligence
install.bat
```
*Adds `jcode-intelligence` to your User `PATH` (restart your terminal afterward). Run `uninstall.bat` to remove it.*

---

## Call-Site Lookup (`calls`) & Index Migration Notes

ASTra indexes Java call sites, method references, type hierarchies, and static Spring/DI usages into a versioned, generation-locked store (`data/call-sites`, configurable via `astra.indexing.call-sites.dir`, schema v1) alongside `pgvector` and the Lucene sparse index (`data/sparse-index`).

### Supported `calls` Targets

- **Method name (all overloads):** `calls execute` or `calls execute()`
- **Explicit signature (overload filter):** `calls execute(BackupJob, ProcessHolder)` or `calls execute(void)`
- **Type-qualified method:** `calls BackupStrategy.execute` or `calls com.example.BackupStrategy.execute(BackupJob)`
- **Method or constructor reference:** `calls BackupStrategy::execute` or `calls BackupJob::new`
- **Class / interface / Spring bean type:** `calls ThreadPoolTaskExecutor`

Results distinguish **confirmed direct calls**, **interface / polymorphic dispatch candidates**, **method references**, **unresolved candidates**, and **static Spring / DI usages** (`@Bean` factories, constructor/field injection, calls on injected beans, `@Async("...")`) from **supporting enclosing source chunks**. REST clients query `POST /api/v1/chat` with `mode: "CALLS"` (e.g. `{ "mode": "CALLS", "callTarget": "BackupStrategy.execute", "repositoryId": "my-java-app" }`), receiving structured evidence under `callLookup` alongside attributed `sources`.

### Upgrading Existing / Legacy Repositories

Repositories indexed before schema v1 (`LEGACY_INDEX`) or with out-of-sync sparse/call-site generations (`GENERATION_MISMATCH`) will report an explicit rebuild warning rather than silently claiming zero callers. Reindex those repositories via `index` (or `POST /api/v1/index`) to generate schema v1 call-site data while preserving clean generation isolation.

