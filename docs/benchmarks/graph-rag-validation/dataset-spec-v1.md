# Dataset specification v1 — draft, pending adjudication

JavaParser is development and legacy reference only. Each held-out suite has 36 questions. The split was selected before any held-out retrieval. The target is a design minimum pending empirical power analysis. A single author inspected pinned sources and checked paths and callable identities against the Stage 1 inventory. Independent review is pending.

The initial labels use one-based groups. Roles identify the starting symbol and answering evidence. A declaration range identifies the header, a body range identifies a method. Call paths require consecutive source invocations. Cross-module questions require a declaration and a direct supertype in another module. Field dependencies are out of scope where no typed field edge exists.

## Draft SHA-256 checkpoints

File | SHA-256
--- | ---
default-v2.json | 4f487207e367a854534923fbcc0f5cab7ce1cb3f95d793e8621d033b7bb27aa1
ghidra-heldout-v1.json | e53bc0dbb57d14e236ba331f55c90748888dbf32c98cda448cf963736629b0a7
resilience4j-heldout-v1.json | 0fa62407e7719197f56775119a717dd603e96cdb18eb86a9c9e73f33fa79f958
structural-v2.json | 56fccebecf67241cd544cb849c02fc89d0c0c1bafb26caf9d4da9a19c34e9986

## Coverage

Each cell counts questions / judgments / edges. The two columns use independent source symbols.

Category | Resilience4j | Ghidra
--- | --- | ---
Direct localization | 4 / 4 / 0 | 4 / 4 / 0
Implementation comprehension | 4 / 4 / 0 | 4 / 4 / 0
Caller and callee discovery | 3 / 6 / 3 | 3 / 6 / 3
Inheritance and interface relationships | 3 / 6 / 3 | 3 / 6 / 3
One-hop structural discovery | 3 / 6 / 3 | 3 / 6 / 3
Multi-hop execution workflows | 4 / 12 / 8 | 4 / 12 / 8
Cross-module architecture | 3 / 6 / 3 | 3 / 6 / 3
Exception handling and propagation | 3 / 3 / 0 | 3 / 3 / 0
Callback and observer relationships | 3 / 6 / 3 | 3 / 6 / 3
Test-code localization | 3 / 3 / 0 | 3 / 3 / 0
Type and data dependencies | 3 / 6 / 3 | 3 / 6 / 3

## Inventory

The [Ghidra exclusion list](ghidra-inventory-exclusions.txt) contains all 293 tracked Java paths absent from the published chunk inventory. Absence alone does not establish a parser failure. No excluded path is eligible.

## Overlap

The four suites have 152 distinct IDs and whitespace-normalized, case-folded prompts. Legacy JavaParser suites outside the comparison reuse prompts and IDs. Distinct codebases and owner identities separate the held-out answers. Similar task categories are intentional. Semantic independence has not been independently reviewed.

## Pinned checkouts

Repository | Git revision | Questions | Judgments | Edges
--- | --- | ---: | ---: | ---:
ghidra|5cf2bde4c2de5dcbd386e259a25d49e812e56846|36|62|26
resilience4j|2671d78c7b9852f9947199a932b26e050c0c6d65|36|62|26

Resilience4j was READY and Ghidra was DEGRADED. I used the checked-out source for each prompt and initial label. The inventory served as an eligibility check after drafting. For methods I checked the enclosing declaration, direct invocations, parameter identity, and positive line overlap against the published chunk. For types the line span identifies the declaration header. For tests the target is the test class. Numeric chunk references in groups are one-based. A group may require an anchor to identify the starting point, but answer-only metrics use only answer roles. Each primary chain specifies one required path. No equivalent complete path was assumed from name similarity alone.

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
