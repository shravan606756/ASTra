# JavaParser pilot and held-out sample size

The pilot uses jpAftGraphImpl at `6b7c17ec4b97509f36a88e651f6c95272164227c`. The Java runner produced JSON with the existing dirty worktree. The active legacy sparse generation lacked provenance.json. I copied the index into a temporary directory and reconstructed its manifest using generation.properties for the identifier, revision and timestamp, enrichment metadata for the Git URL and branch, and the pinned count of 1,411 files. The workspace fingerprint was unavailable. The original generation directory stayed intact. This is a reconstructed-provenance development pilot.

Each arm saw the same query, input cap of 100, returned depth 50, 20 context documents and 16,000 context characters. A6 uses call sites. A9 adds graph traversal up to two hops and tier 2. Policy uses intent gates. Fixed requests fixed traversal. Matched includes A5 as the additional hybrid control. The same query repeated in different execution slots contributes one paired observation. The four-arm held-out pool contributes no effect estimate.

The planning endpoint is **answerReciprocalRank@10**, measured as A9 minus A6. We use two-sided alpha 0.05 and the most stringent Holm threshold of 0.025 for a family of two (answer hit rate and reciprocal rank at 10). This family was selected for development analysis. Sample sizes use 80% power and a central-t quantile approximation. Seed 83.

Suite and traversal | Queries | Mean Δ | Paired variance | SD | Wins/losses/ties | Nominal N | Adjusted N
--- | ---: | ---: | ---: | ---: | --- | ---: | ---:
[default-v2-fixed](pilot/default-v2-fixed/analysis/analysis.md) | 50 | -0.00022222222 | 2.4691358e-06 | 0.0015713484 | 0/1/49 | 395 | 478
[default-v2-matched](pilot/default-v2-matched/analysis/analysis.md) | 50 | -0.00022222222 | 2.4691358e-06 | 0.0015713484 | 0/1/49 | 395 | 478
[default-v2-matched-repeat](pilot/default-v2-matched-repeat/analysis/analysis.md) | 50 | -0.00022222222 | 2.4691358e-06 | 0.0015713484 | 0/1/49 | 395 | 478
[default-v2-policy](pilot/default-v2-policy/analysis/analysis.md) | 50 | -0.00022222222 | 2.4691358e-06 | 0.0015713484 | 0/1/49 | 395 | 478
[structural-v2-fixed](pilot/structural-v2-fixed/analysis/analysis.md) | 30 | 0.0041666667 | 0.00052083333 | 0.022821773 | 1/0/29 | 238 | 288
[structural-v2-matched](pilot/structural-v2-matched/analysis/analysis.md) | 30 | 0.0041666667 | 0.00052083333 | 0.022821773 | 1/0/29 | 238 | 288
[structural-v2-matched-repeat](pilot/structural-v2-matched-repeat/analysis/analysis.md) | 30 | 0.0041666667 | 0.00052083333 | 0.022821773 | 1/0/29 | 238 | 288
[structural-v2-policy](pilot/structural-v2-policy/analysis/analysis.md) | 30 | 0.0041666667 | 0.00052083333 | 0.022821773 | 1/0/29 | 238 | 288

## Interpretation

The design targets 36 questions per repository (72 total), including at least three per category. This meets the coverage floor. Even 80 queries fall well below the pilot-based sample sizes. Only one pair changes per suite at this cutoff, and the changes have opposite signs. A leave-one-changing-query-out calculation collapses the effect and variance to zero. Extrapolating the point estimate to new codebases is therefore highly uncertain. The default-suite calculation estimates sensitivity to a regression.

Policy, fixed and matched executions revisit the same tasks. Counting them as independent observations would exaggerate power. Multiple prompts share source owners. Repository clustering and heterogeneity make the independent-pair approximation optimistic. Treat held-out results as estimation with uncertainty. A null result cannot establish equivalence. No held-out measurements entered planning.

## Reproduction

Create the output directory first. Run the three scripts in scripts/benchmark_eval on each pilot subdirectory containing experiment-manifest.json. Use seed 83, A6,A9, the two endpoints above plus answer NDCG and all-judgment recall at 10, and family size two for power. The analysis and verification files sit beside each export. Java report bytes and digests are preserved. The manifest records the local dirty build, which a Git revision alone cannot reproduce.


## Export audit

All eight Java manifests and their corresponding query reports pass the Python verifier at absolute tolerance 1e-9. The same JSON fed the analyzer and power CLI. The parser needed no changes. Two requests for each matched suite produced repeat files. Each repeat has its own directory and is excluded from the effective sample size. The extra matched arm is A5. Pilot graph fusion uses the configured mode recorded below. Only the heuristic retrieval phase ran.

The active sparse generation was `gen_1797447600696_abe5fc6b9c5e4f4390bc7bd8190d9b64`, the call-site generation was `457483ab-67c6-40f0-b1bf-d267bbb5674a`, and the graph generation was `f60e48dd-889a-46bc-a175-a98d4bc13416`. Scoring was `LEGACY`. The policy and fixed labels refer to traversal control. Both use a fixed evaluation depth.

### Reproduce from the repository root

Replace RUN with the relative directory containing the Java manifest and OUT with a dedicated analysis directory. Use the same suite and query IDs within a comparison. The first four runs have two arms. The matched series adds A5.

```sh
python3 scripts/benchmark_eval/analyze_ablation.py "$RUN" --seed 83 --metrics answerHitRate@10,answerNdcg@10,answerReciprocalRank@10,recall@10 --family primary=answerHitRate@10,answerReciprocalRank@10 --output "$OUT"
python3 scripts/benchmark_eval/power_analysis.py "$RUN" --seed 83 --m 2 --output "$OUT"
python3 scripts/benchmark_eval/verify_manifests.py "$RUN" --seed 83 --output "$OUT/verification.json"
```


## Matched-budget control

Both matched suites also compare A5 with A9. A5 omits both call sites and graph traversal, so the A9 minus A5 contrast includes the effect of adding call sites. Use A6 as the call-site control for graph attribution. All four exports per suite pass joint provenance verification within that suite. Java-reported values are rounded as in the runner before applying the numerical tolerance.

Suite | A5 to A9 paired change | 95% bootstrap interval | Wins/losses/ties
--- | ---: | --- | ---
[default-v2-matched](pilot/default-v2-matched/control-analysis/analysis.md) | -0.000222222 | -0.000666667 to 0 | 0/1/49
[structural-v2-matched](pilot/structural-v2-matched/control-analysis/analysis.md) | 0.00892857 | 0 to 0.022619 | 2/0/28

For the control reports pass `--arms A5,A9` to the analyzer with the planning metric alone and a separate output directory.
