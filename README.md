<p align="center">
  <img src="jcode-intelligence/assets/logo.png" alt="ASTra Logo" width="180">
</p>

<h1 align="center">ASTra</h1>

<p align="center">
  <strong>Memory-bounded AST indexing and hybrid graph retrieval for large, multi-module Java repositories.</strong>
</p>

<p align="center">
  <a href="https://github.com/shravan606756/ASTra/actions/workflows/ci.yml"><img src="https://github.com/shravan606756/ASTra/actions/workflows/ci.yml/badge.svg" alt="Build Status"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg" alt="License: Apache 2.0"></a>
  <a href="https://github.com/shravan606756/ASTra/releases"><img src="https://img.shields.io/badge/version-v1.0.0-informational.svg" alt="Version"></a>
  <a href="https://github.com/shravan606756/ASTra/pulls"><img src="https://img.shields.io/badge/PRs-welcome-brightgreen.svg" alt="PRs Welcome"></a>
  <a href="https://github.com/shravan606756/ASTra/issues"><img src="https://img.shields.io/github/issues/shravan606756/ASTra" alt="Open Issues"></a>
</p>

Large Java repositories break conventional code search from both ends. Deeply nested packages, multi-module layouts, and long call or inheritance chains lose their meaning under flat text chunking—while AST and graph indexers that load an entire repository into memory run straight into a JVM `OutOfMemoryError` long before ingestion finishes.

ASTra classifies incoming repositories by scale and routes them automatically: normal repositories take a fast direct ingestion path, while large codebases switch to a memory-bounded streaming pipeline. Instead of accumulating full syntax trees and embeddings in heap, Stage 1 parses compilation units at the AST level and streams chunks in bounded batches with heap-pressure backpressure, token-budgeted embedding, and crash-safe staged writes—keeping JVM memory flat on a single machine. Stage 2 runs independently without blocking search, building a persisted code graph and call-site index under bounded AST retention.

At query time, ASTra combines vector and BM25 retrieval with graph traversal across call sites, types, and cross-package relationships—shifting automatically from in-memory snapshots to indexed SQL traversal whenever a repository's graph outgrows RAM. Tested end-to-end on a single laptop against **NSA's Ghidra** (1,180+ packages, 21,000+ Java types, 160,000+ methods; 306K+ graph nodes and ~1.5M edges)—over **1.5× the Java codebase size of `spring-projects/spring-framework`**.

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

