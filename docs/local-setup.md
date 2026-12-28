# Local Setup Guide

This guide covers running ASTra locally, including PostgreSQL (`pgvector`), Ollama embeddings, LLM configuration, the Spring Boot backend, and the interactive CLI companion.

For repository architecture and implementation details, see [implementation.md](implementation.md). For the HTTP API specification, see [openapi.yaml](openapi.yaml).

## Prerequisites

- **Java 21+** SDK (JDK 24/25+ is supported; `--enable-native-access=ALL-UNNAMED` is preconfigured for Maven, Surefire, `spring-boot:run`, and `astra/.mvn/jvm.config`)
- **Docker and Docker Compose** (for PostgreSQL with `pgvector`)
- **Ollama** installed locally (for local text embeddings)
- **Groq API key** (or an OpenAI-compatible API key for LLM chat completion)

## 1. Start the Database

From the `astra` directory, start PostgreSQL with `pgvector`:

```bash
cd astra
docker compose -f docker-compose.yaml up -d
```

This exposes PostgreSQL on port `5432` and initializes database `jcode_db` with the default `postgres` / `postgres` credentials defined in `astra/docker-compose.yaml`.

## 2. Set Up Local Embeddings

Pull the embedding model using Ollama:

```bash
ollama pull nomic-embed-text
```

Ensure Ollama is running locally on `http://localhost:11434` (or update `spring.ai.ollama.base-url` in your local properties file).

## 3. Configure API Keys

Copy `astra/src/main/resources/application-example.properties` to `astra/src/main/resources/application.properties` and set your LLM API key (or export `SPRING_AI_OPENAI_API_KEY` as an environment variable):

```properties
spring.ai.openai.api-key=your_groq_api_key_here
```

`application.properties` is for local configuration and should not be committed with real credentials.

## 4. Build and Run the Backend

From the `astra` directory, build the project and start the Spring Boot server:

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

The backend listens on `http://localhost:8080`. If you run `AstraApplication` directly from an IDE on JDK 24/25+, add `--enable-native-access=ALL-UNNAMED` to its VM options to suppress Lucene 10 native access warnings.

If you pass `-Dspring-boot.run.jvmArguments="..."` on the command line, include `--enable-native-access=ALL-UNNAMED` in that value since command-line overrides replace the `pom.xml` default.

## 5. Launch or Install the CLI Companion

In a new terminal window, start the ASTra interactive shell from the repository root:

**Linux:**
```bash
./bin/astra.sh
```

**Windows:**
```cmd
.\bin\astra.bat
```

*(You can also run `./astra.sh` or `.\astra.bat` directly from inside `astra/`.)*

### Optional: Install Global `astra` Command

To run `astra` from any directory, run the platform installer inside `astra/`:

**Linux:**
```bash
cd astra
./install.sh
```

This symlinks `astra/astra.sh` to `/usr/local/bin/astra` (or falls back to `~/.local/bin/astra`). Run `./uninstall.sh` inside `astra/` to remove it.

**Windows:**
```cmd
cd astra
install.bat
```

This adds `astra` to your User `PATH` (restart your terminal afterward). Run `uninstall.bat` inside `astra/` to remove it.

## 6. Quick Indexing Verification

Once the backend is running, verify indexing via HTTP:

```bash
# Index from a local directory (Linux)
curl -X POST http://localhost:8080/api/index \
  -H "Content-Type: application/json" \
  -d '{ "projectPath": "/path/to/my-java-app", "repositoryId": "my-java-app" }'

# Index from a local directory (Windows)
curl -X POST http://localhost:8080/api/index \
  -H "Content-Type: application/json" \
  -d '{ "projectPath": "C:/projects/my-java-app", "repositoryId": "my-java-app" }'

# Index directly from GitHub
curl -X POST http://localhost:8080/api/index \
  -H "Content-Type: application/json" \
  -d '{ "gitUrl": "https://github.com/javaparser/javaparser", "repositoryId": "javaparser" }'
```

## 7. Running Offline Tests & Evaluation Scripts

From the repository root:

- **OpenAPI spec sync:**
  ```bash
  ./astra/mvnw -f astra/pom.xml test -Dtest=OpenApiSpecSyncTest
  ```
- **Python evaluation unit tests:**
  ```bash
  python3 -m unittest discover -s eval -p "test_*.py" -v
  ```
