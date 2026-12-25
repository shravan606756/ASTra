# Dataset specification v1 — three-repository Graph RAG validation suites

The three shipped suites under `jcode-intelligence/src/main/resources/benchmarks/` follow the standardized v2 schema (`version: 2.0.0`) with 30 multi-hop structural queries each (90 queries total: 12 `RELATIONSHIP`, 10 `WORKFLOW`, and 8 `ARCHITECTURE` per repository). Each suite targets one repository with source-derived chunk judgments grounded against pinned commits and the Stage 1 chunk inventory.

Roles identify the starting symbol (`ANCHOR`) and answering evidence (`ANSWER`). A declaration range identifies the header and a body range identifies a method or constructor. Answer-only metrics credit `ANSWER` roles while conventional metrics evaluate all relevant chunks.

## Shipped suite SHA-256 checkpoints

File | Repository | Git revision | Queries | Judgments | Edges | SHA-256
--- | --- | --- | ---: | ---: | ---: | ---
`javaparser-graph-rag.json` | `javaparser` (`jpAftGraphImpl`) | `6b7c17ec4b97509f36a88e651f6c95272164227c` | 30 | 204 | 0 | `79e3304f08baac72e2519300cfd174d80712ec7e5b51b7cc9e192afe8ee12254`
`resilience4j-graph-rag.json` | `resilience4j` | `2671d78c7b9852f9947199a932b26e050c0c6d65` | 30 | 209 | 0 | `234a29625dfa1f5fbc5823c2c4c103058cfcd1e47df375b65cce7157b0dc9491`
`ghidra-graph-rag.json` | `ghidra` | `5cf2bde4c2de5dcbd386e259a25d49e812e56846` | 30 | 213 | 0 | `2532f0e6dbdb525a7f95b7de26dde4b71238ff95bec661cb874e3727b8139fe4`

## Coverage

Each suite shares the identical 30-query structural intent and category distribution:

Category | Expected intent | Queries per suite
--- | --- | ---:
Dependencies and caller relationships | `RELATIONSHIP` | 12
Multi-class execution flows | `WORKFLOW` | 10
Architectural and subsystem design | `ARCHITECTURE` | 8

## Inventory

The [Ghidra exclusion list](ghidra-inventory-exclusions.txt) contains all 293 tracked Java paths absent from the published chunk inventory. Absence alone does not establish a parser failure. No excluded path is eligible.

## Overlap

Distinct codebases and canonical owner identities separate each repository's ground-truth answers across `javaparser`, `resilience4j`, and `ghidra`, while sharing balanced structural categories (`RELATIONSHIP`, `WORKFLOW`, `ARCHITECTURE`).

## Pinned checkouts

Each source judgment was checked against the checked-out source tree at the pinned revision and validated against the published chunk inventory for declaring owner, callable identity/signature, chunk type, and line range overlap. Note that `default-benchmark.json`, `default-v2.json`, `javaparser-3.28.2-validated.json`, `structural-benchmark.json`, and `structural-v2.json` were consolidated into the three standardized `*-graph-rag.json` suites above.

### Explicit parser failures

The enrichment state identifies the following files. These paths are a subset of the exclusion list. Other exclusions include files without published declarations. Parser messages alone cannot determine a required Java release for every file.

- `Ghidra/Debug/Debugger-api/src/main/java/ghidra/debug/api/control/TraceControlMode.java`
- `Ghidra/Debug/Debugger-api/src/main/java/ghidra/debug/flatapi/FlatDebuggerAPI.java`
- `Ghidra/Debug/Debugger-dap/src/main/java/dap/DapDebugAdapter.java`
- `Ghidra/Debug/Debugger-dap/src/main/java/dap/DapPlugin.java`
- `Ghidra/Debug/Debugger-rmi-trace/src/main/java/ghidra/app/plugin/core/debug/gui/tracermi/launcher/AbstractTraceRmiLaunchOffer.java`
- `Ghidra/Debug/Debugger-rmi-trace/src/main/java/ghidra/app/plugin/core/debug/gui/tracermi/launcher/LaunchAction.java`
- `Ghidra/Debug/Debugger-rmi-trace/src/main/java/ghidra/app/plugin/core/debug/gui/tracermi/launcher/TraceRmiLauncherServicePlugin.java`
- `Ghidra/Debug/Debugger/developer_scripts/EmulateGapsInTrace.java`
- `Ghidra/Debug/Debugger/src/main/java/ghidra/app/plugin/core/debug/disassemble/FixedPlatformTraceAssemblePatchAction.java`
- `Ghidra/Debug/Debugger/src/main/java/ghidra/app/plugin/core/debug/disassemble/FixedPlatformTraceDisassembleAction.java`
