<p align="center">
  <img src="astra/assets/logo.png" alt="ASTra Logo" width="180">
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

**Massive codebases. Limited memory. No compromise on intelligence.**

Conventional code search loses structural context through flat chunking, while memory-intensive AST and graph indexers struggle to scale beyond JVM heap limits.

**ASTra takes a different approach.** A scale-adaptive, memory-bounded ingestion pipeline combines AST-aware chunking, heap-pressure backpressure, and independent graph construction with hybrid vector, BM25, and graph-based retrieval  automatically adapting to repository scale.

Validated end-to-end on **[NSA's Ghidra](https://github.com/NationalSecurityAgency/ghidra)** - `1,180+ packages`, `21K+ Java types`, `160K+ methods`, `306K+ graph nodes`, and `~1.5M edges`. Over **1.5×** the Java codebase size of **[`spring-projects/spring-framework`](https://github.com/spring-projects/spring-framework)**.

**All on a single laptop. No distributed infrastructure required.**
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
From the `astra` directory, start PostgreSQL with `pgvector`:

```bash
cd astra
docker compose -f docker-compose.yaml up -d
```
*Maps to port `5432` and configures database `jcode_db` with default credentials.*

### 2. Set Up Local Embeddings
Pull the embedding model using Ollama:

```bash
ollama pull nomic-embed-text
```

### 3. Configure API Keys
Copy `astra/src/main/resources/application-example.properties` to `astra/src/main/resources/application.properties` and set your LLM API key (or export `SPRING_AI_OPENAI_API_KEY` as an environment variable):

```properties
spring.ai.openai.api-key=your_groq_api_key_here
```

### 4. Build and Run
From the `astra` directory, build the project and start the backend server:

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

**Linux** (from the repository root or `astra/`):
```bash
./astra.sh
```

**Windows** (from the repository root or `astra/`):
```cmd
.\astra.bat
```

#### Optional: Install Global `astra` Command
To run `astra` from any directory, run the platform installer inside `astra/`:

**Linux:**
```bash
cd astra
./install.sh
```
*Symlinks `astra.sh` to `/usr/local/bin/astra` (or falls back to `~/.local/bin/astra`). Run `./uninstall.sh` to remove it.*

**Windows:**
```cmd
cd astra
install.bat
```
*Adds `astra` to your User `PATH` (restart your terminal afterward). Run `uninstall.bat` to remove it.*


### OpenAPI

The MVC test checks [the published specification](docs/openapi.yaml) in CI.
A local server exposes [Swagger UI](http://localhost:8080/swagger-ui.html),
[JSON](http://localhost:8080/v3/api-docs) and [YAML](http://localhost:8080/v3/api-docs.yaml).

After changing endpoints or DTOs, regenerate the specification from the repository root.

```sh
./astra/mvnw -f astra/pom.xml test -Dtest=OpenApiSpecSyncTest -DupdateOpenApi=true
```
