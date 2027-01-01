"""Read the retrieval-only AblationExperimentService export and check each execution."""
import argparse
import hashlib
import json
import logging
import math
import re
import time
from collections import Counter, defaultdict
from pathlib import Path

from eval_logging import configure_cli_logging, parse_log_level

logger = logging.getLogger("verify_manifests")

BUILTIN_BENCHMARKS_DIR = Path(__file__).resolve().parents[1] / "astra" / "src" / "main" / "resources" / "benchmarks"
GRAPH_SUFFIX = "-graph-rag"
CUTOFFS = ("3", "5", "10", "20", "25", "50")
FIELDS = ("hitRate", "recall", "precision", "reciprocalRank", "ndcg", "averagePrecision",
          "answerHitRate", "answerReciprocalRank", "answerNdcg", "anchorOnlyMrr")
STAGES = ("candidates", "ranked", "delivered")
BUDGETS = ("finalTopK", "maxContextDocuments", "maxContextSize", "reservedResponseSize")
TRACE_METRICS = ("preHydrationGraphRecall", "postHydrationGraphRecall", "postFusionRerankRecall", "planCorrect")
COSTS = ("usedHeapBytes", "sampledPeakHeapBytes", "estimatedGraphCacheBytes", "cachedSnapshots",
         "deliveredCharacters", "estimatedTokens", "contextCharacters", "estimatedContextTokens",
         "candidateCount", "rawPoolSize", "rerankPairCount", "rerankMs", "returnedDepth")
ALIASES = {"mrr": "reciprocalRank", "map": "averagePrecision", "allEvidenceHitRate": "allEvidenceHit",
           "suppliedAllEvidenceHitRate": "suppliedAllEvidenceHit", "contextPrecision": "contextPrecision",
           "suppliedSpanFraction": "suppliedSpanFraction", "edgePrecision": "edgePrecision", "edgeRecall": "edgeRecall"}
GATES = ("NOT_APPLICABLE_FOR_INTENT", "SKIPPED_BY_INTENT", "COHERENT", "DISABLED")
EXECUTION_PATHS = ("NONE", "SNAPSHOT", "TRAVERSAL_CACHE", "SQL_FALLBACK")
DECOMPOSED_LOSS_FIELDS = (
    "graphHydrationLoss",
    "graphAdmissionLoss",
    "graphRerankingLoss",
    "graphDeliveryLoss",
)
COUNTER_SPECS = {
    "graphTraversalCounters": (
        "intendedSeeds",
        "resolvedSeeds",
        "ambiguousSeeds",
        "missingSeeds",
        "prunedByThreshold",
        "prunedByFanOut",
        "prunedByVisitCap",
        "prunedByCandidateCap",
    ),
    "hydrationMissCounters": (
        "missingUuid",
        "missingDocument",
        "generationMismatch",
        "testProdFiltered",
    ),
    "structuralAdmissionCounters": (
        "rejectedUnverifiedMode",
        "rejectedMethodRef",
        "rejectedUncorroboratedTier2",
        "rejectedAnchorMismatch",
        "rejectedUncertainPlan",
        "rejectedAdmissionCap",
    ),
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def number(value):
    require(type(value) in (int, float) and math.isfinite(value), f"Invalid number {value!r}")
    return value


def equal(actual, expected, name):
    if type(expected) in (float, int):
        ok = abs(number(actual) - expected) <= 1e-9
    else:
        ok = actual == expected
    require(ok, f"{name}: reported {actual!r}, reconstructed {expected!r}")


def read_json(data):
    def unique(pairs):
        obj = dict(pairs)
        require(len(obj) == len(pairs), "Duplicate JSON key")
        return obj

    def invalid(value):
        raise ValueError("Nonfinite number: " + value)
    return json.loads(data, object_pairs_hook=unique, parse_constant=invalid)


def java_mean(values):
    # Java DoubleStream.average, including the compensation at the last sample.
    total = correction = 0.
    count = 0
    for value in values:
        if value is None:
            continue
        y = number(value) - correction
        updated = total + y
        correction = (updated - total) - y
        total = updated
        count += 1
    return math.floor((total - correction) / count * 10000 + .5) / 10000 if count else None


def nearest(values, p):
    return sorted(values)[math.ceil(len(values) * p / 100) - 1]


def reconstruct(rows, invariants):
    """Recreate ArmEvaluationMetrics, incl. failure denominators and role-specific nulls."""
    annotated, qualities, observations, times = [], [], [], []
    for row in rows:
        qm = row.get("qualityMetrics") or {}
        failed = row["status"] != "SUCCESS"
        if failed:
            has_roles = qm.get("answerHitRateAt3") is not None or any(
                t.get("role") for t in row.get("unmatchedGroundTruths", []))
            qm = {k: 0. for k in ALIASES.values() if k not in
                  ("suppliedSpanFraction", "suppliedAllEvidenceHit", "edgePrecision", "edgeRecall")
                  or qm.get(k) is not None}
            qm["cutoffMetrics"] = {k: {key: 0. for key in FIELDS[:10 if has_roles else 6]} for k in CUTOFFS}
        if row["hasGroundTruth"]:
            cuts = qm["cutoffMetrics"]
            equal(set(cuts), set(CUTOFFS), "query cutoffs")
            for k, values in cuts.items():
                require(all(values.get(key) is not None for key in FIELDS[:6]), f"Missing metrics @{k}")
                for key, value in values.items():
                    if value is not None:
                        require(key in FIELDS and 0 <= number(value) <= 1, "Invalid " + key)
            annotated.append(qm)
        qualities.append(qm)
        times.append(row["operationalMetrics"]["totalLatencyMs"])
        if row.get("observation") is not None:
            observations.append(row["observation"])
    cuts = {k: {field: java_mean(q["cutoffMetrics"][k].get(field) for q in annotated)
                for field in FIELDS} for k in CUTOFFS}
    metrics = {key: java_mean(q.get(field) for q in (qualities if key.startswith("edge") else annotated))
               for key, field in ALIASES.items()}
    for k in ("5", "10", "20"):
        metrics["recallAt" + k] = cuts[k]["recall"]
    tokens = sum(q.get("promptTokens") or 0 for q in rows)
    metrics.update(cutoffMetrics=cuts if annotated else None, ndcgAt10=cuts["10"]["ndcg"],
                   p50LatencyMs=nearest(times, 50), p95LatencyMs=nearest(times, 95),
                   totalPromptTokens=tokens, avgPromptTokens=java_mean(q.get("promptTokens") or 0 for q in rows),
                   signatureOnlyMatchedCount=sum(q.get("signatureOnlyMatchedCount") or 0 for q in qualities),
                   indexTimeMs=invariants["indexTimeMs"], peakHeapBytes=invariants["peakHeapBytes"],
                   faithfulness=None, citationPrecision=None, citationRecall=None, citationCorrectness=None)
    stages = defaultdict(list)
    for o in observations:
        for stage, value in o["latencyMs"].items():
            require(number(value) >= 0, "Negative latency")
            stages[stage].append(value)
    return dict(metrics=metrics, stageLatencyMs={
        k: {"p"+str(p): nearest(v, p) for p in (50, 95, 99)} for k, v in stages.items()},
        memoryHighWater={key: max((r[field] for r in observations), default=0) for key, field in
                         [("sampledHeapBytes", "sampledPeakHeapBytes"), ("estimatedGraphCacheBytes", "estimatedGraphCacheBytes")]})


def check_tree(actual, expected, name):
    if isinstance(expected, dict):
        require(isinstance(actual, dict), name + " missing object")
        require(not actual.keys() - expected.keys(), f"{name}: unknown metrics {actual.keys()-expected.keys()}")
        for key, value in expected.items():
            check_tree(actual.get(key), value, name + "." + key)
    else:
        equal(actual, expected, name)


def evidence(row):
    obs = row["observation"]
    answers = {}
    for stage in (*STAGES, "fusionInput"):
        score = obs[stage]
        ids = score["answerIds"]
        require(len(set(ids)) == len(ids) and set(ids) <= set(score["evidenceIds"])
                and all(type(i) is int and i > 0 for i in ids), "Invalid answer IDs")
        answers[stage] = set(ids)
        coverage = score.get("requiredEvidenceGroupCoverage")
        equal(score.get("allGroupsHit"), None if coverage is None else coverage == 1, stage + ".allGroupsHit")
        path_success = score.get("completePathSuccess")
        if path_success is not None:
            require(type(path_success) is bool, stage + ".completePathSuccess must be bool")
    lost = (set(obs["postHydrationAnswerIds"]) | answers["fusionInput"] | answers["candidates"]) - answers["ranked"]
    equal(set(obs["fusionRerankEvidenceLoss"]), lost, "fusionRerankEvidenceLoss")
    if obs.get("expectedPlan") is not None:
        equal(obs["planCorrect"], obs["expectedPlan"] == obs.get("predictedPlan"), "planCorrect")
    for key, flags in obs["candidateVsRankedVsDelivered"].items():
        for stage, flag in zip(STAGES, ("candidate", "ranked", "delivered")):
            equal(flags[flag], int(key) in obs[stage]["evidenceIds"], key + "." + flag)
    return answers


def validate_projections(row):
    """Cross-check projected quality aliases, decomposed loss sets, depth-cap flag, and counters."""
    quality = row.get("qualityMetrics") or {}
    for k, cut in quality.get("cutoffMetrics", {}).items():
        for field in FIELDS:
            alias = field + "At" + k
            if alias in quality:
                equal(quality[alias], cut.get(field), alias)
    obs = row["observation"]
    for score in (*STAGES, "fusionInput"):
        for key in ("requiredEvidenceGroupCoverage", "edgePrecision", "edgeRecall"):
            if obs[score].get(key) is not None:
                require(0 <= number(obs[score][key]) <= 1, score+"."+key)
    for edge_key in ("edgePrecision", "edgeRecall"):
        if quality.get(edge_key) is not None and obs.get("delivered", {}).get(edge_key) is not None:
            equal(quality[edge_key], obs["delivered"][edge_key], f"delivered.{edge_key}")
    for prefix in ("preHydration", "postHydration"):
        ids = obs[prefix+"AnswerIds"]
        require(len(set(ids)) == len(ids) and all(type(i) is int and i>0 for i in ids), prefix)
    for field, answer_ids in (("candidateToRankingLoss", obs["candidates"]["answerIds"]),
                              ("graphToRankingLoss", obs["postHydrationAnswerIds"])):
        if field in obs:
            equal(set(obs[field]), set(answer_ids)-set(obs["ranked"]["answerIds"]), field)
    pre_h = set(obs["preHydrationAnswerIds"])
    post_h = set(obs["postHydrationAnswerIds"])
    cand = set(obs["candidates"]["answerIds"])
    ranked = set(obs["ranked"]["answerIds"])
    delivered = set(obs["delivered"]["answerIds"])
    for field, expected_loss in (
        ("graphHydrationLoss", pre_h - post_h),
        ("graphAdmissionLoss", post_h - cand),
        ("graphRerankingLoss", (post_h & cand) - ranked),
        ("graphDeliveryLoss", (post_h & ranked) - delivered),
    ):
        if field in obs:
            raw_loss = obs[field]
            require(isinstance(raw_loss, list), f"Invalid {field}: expected list")
            require(all(type(i) is int and i > 0 for i in raw_loss),
                    f"Invalid {field}: entries must be positive integers")
            require(len(raw_loss) == len(set(raw_loss)), f"Duplicate IDs in {field}: {raw_loss!r}")
            equal(set(raw_loss), expected_loss, field)
    if "allEvidenceDepthCapped" in obs:
        capped = obs["allEvidenceDepthCapped"]
        require(type(capped) is bool, f"Invalid allEvidenceDepthCapped: {capped!r}")
        expected_capped = len(obs["candidateVsRankedVsDelivered"]) > obs["returnedDepth"]
        equal(capped, expected_capped, "allEvidenceDepthCapped")
    if "executionPath" in obs and obs["executionPath"] is not None:
        require(obs["executionPath"] in EXECUTION_PATHS, f"Invalid executionPath: {obs['executionPath']!r}")
    for group_name, keys in COUNTER_SPECS.items():
        group = obs.get(group_name)
        if group is None:
            continue
        require(isinstance(group, dict), f"Invalid {group_name}: expected object")
        for key in keys:
            if key in group:
                val = group[key]
                require(type(val) is int and val >= 0, f"Invalid {group_name}.{key}: {val!r}")


def query_metrics(row):
    """Extract numeric quality, trace, and latency metrics for one query row.

    Failed rows zero all populated quality metrics while retaining measured
    total operational latency when available.
    """
    quality = row.get("qualityMetrics") or {}
    values = {k+"@"+n:v for n,cut in quality.get("cutoffMetrics",{}).items()
              for k,v in cut.items() if v is not None}
    values.update({k:v for k,v in quality.items() if k in ALIASES.values() or k=="contextRecall"})
    values.update({alias: quality.get(key) for alias, key in ALIASES.items()})
    if row["status"] == "FAILED":
        failed = {k: 0. for k, v in values.items() if v is not None}
        latency = (row.get("operationalMetrics") or {}).get("totalLatencyMs")
        if latency is not None:
            failed["queryLatencyMs"] = float(latency)
        return failed
    o = row["observation"]
    values.update({k:o.get(k) for k in TRACE_METRICS})
    values["fusionRerankLossCount"] = len(o["fusionRerankEvidenceLoss"])
    for stage in ("fusionInput", *STAGES):
        for k,v in o[stage].items():
            if v is not None and isinstance(v,(bool,int,float)):
                values[stage+"."+k] = float(v)
        values[stage+".answers"] = len(o[stage]["answerIds"])
        values[stage+".evidence"] = len(o[stage]["evidenceIds"])
    if o.get("expectedPlan") is not None:
        prediction = o.get("predictedPlan") or {}
        for field in ("targets","clauses"):
            values["plan."+field] = float(o["expectedPlan"][field] == prediction.get(field))
    for key in ("preHydrationAnswerIds", "postHydrationAnswerIds", "candidateToRankingLoss", "graphToRankingLoss",
                *DECOMPOSED_LOSS_FIELDS):
        if key in o:
            values[key + ".count"] = len(o[key])
    if "allEvidenceDepthCapped" in o and o["allEvidenceDepthCapped"] is not None:
        values["allEvidenceDepthCapped"] = float(bool(o["allEvidenceDepthCapped"]))
    values["intentCorrect"] = float(row.get("intentMatch",False))
    for src,dest in (("candidates","ranked"),("ranked","delivered"),("candidates","delivered")):
        ids = set(o[src]["evidenceIds"])
        if ids:
            values[src+"To"+dest.title()+"Retention"] = len(ids.intersection(o[dest]["evidenceIds"]))/len(ids)
    for k,v in o["latencyMs"].items():
        values["ms."+k] = v
    values.update({k:o.get(k) for k in COSTS})
    values["queryLatencyMs"] = row["operationalMetrics"]["totalLatencyMs"]
    return {k:float(v) for k,v in values.items() if v is not None}


def observation_means(rows):
    samples = {}
    for row in rows:
        if row["status"] == "SUCCESS":
            for key, value in query_metrics(row).items():
                samples.setdefault(key, []).append(value)
    return {key: math.fsum(values) / len(values) for key, values in samples.items()}


def verify_arm(arm, policy, inv, cap, opts=None):
    """Validate one arm's metrics, provenance, failure counts, and optional threshold/rank-only fields.

    Preserves backward compatibility with older manifests that omit ``graphMinScoreThreshold``
    or ``legacyRankOnly`` in ``pinnedMetadata``, ``policies``, or ``options``.
    """
    name = arm["arm"]
    pinned = arm["pinnedMetadata"]
    equal(pinned["armId"], name, "armId")
    for key in (*BUDGETS, "indexedContentDigest", "sourceRevision", "rerankingStrategy", "warmColdState"):
        equal(pinned[key], inv[key], key)
    for key in BUDGETS:
        equal(policy[key], inv[key], key)
    equal(policy["arm"], name, "policy arm")
    equal(policy["candidateCap"], cap, "candidateCap")
    pinned_threshold = pinned.get("graphMinScoreThreshold")
    policy_threshold = policy.get("graphMinScoreThreshold")
    if pinned_threshold is not None:
        number(pinned_threshold)
    if policy_threshold is not None:
        number(policy_threshold)
    if pinned_threshold is not None and policy_threshold is not None:
        equal(pinned_threshold, policy_threshold, f"{name}.graphMinScoreThreshold")
    pinned_rank_only = pinned.get("legacyRankOnly")
    policy_rank_only = policy.get("legacyRankOnly")
    if pinned_rank_only is not None:
        require(type(pinned_rank_only) is bool, f"Invalid {name}.pinnedMetadata.legacyRankOnly: {pinned_rank_only!r}")
    if policy_rank_only is not None:
        require(type(policy_rank_only) is bool, f"Invalid {name}.policies.legacyRankOnly: {policy_rank_only!r}")
    if pinned_rank_only is not None and policy_rank_only is not None:
        equal(pinned_rank_only, policy_rank_only, f"{name}.legacyRankOnly")
    if opts is not None:
        scoring_mode = opts.get("scoringMode") if opts.get("scoringMode") is not None else policy.get("heuristicRankingMode")
        if scoring_mode == "STRUCTURED":
            if pinned_rank_only is not None:
                equal(pinned_rank_only, False, f"{name}.pinnedMetadata.legacyRankOnly")
            if policy_rank_only is not None:
                equal(policy_rank_only, False, f"{name}.policies.legacyRankOnly")
        if opts.get("legacyRankOnly") is not None:
            require(type(opts["legacyRankOnly"]) is bool, f"Invalid options.legacyRankOnly: {opts['legacyRankOnly']!r}")
            expected_rank_only = bool(opts["legacyRankOnly"]) and scoring_mode == "LEGACY"
            if pinned_rank_only is not None:
                equal(pinned_rank_only, expected_rank_only, f"{name}.pinnedMetadata.legacyRankOnly")
            if policy_rank_only is not None:
                equal(policy_rank_only, expected_rank_only, f"{name}.policies.legacyRankOnly")
    rows = arm["queryResults"]
    require(rows, "No query rows")
    for row in rows:
        require(row["queryId"] and row["query"], "Blank query")
        if row["status"] == "FAILED":
            continue
        equal(row["status"], "SUCCESS", "query status")
        o = row["observation"]
        equal(o["candidateCap"], cap, "candidateCap")
        require(0 <= o["candidateCount"] <= cap, "Candidate cap exceeded")
        available_context = max(0, inv["maxContextSize"] - inv["reservedResponseSize"])
        require(o["contextCharacters"] <= available_context, "Context overflow")
        evidence(row)
        require(o["returnedDepth"] == row["returnedDepth"] and o["returnedDepth"] <= cap, "Returned depth")
        require(o["estimatedTokens"] == row["promptTokens"], "Prompt token mismatch")
        equal(o["estimatedContextTokens"], (o["contextCharacters"]+3)//4, "context tokens")
        require(not inv["evaluateGeneration"], "Generation results are outside the retrieval export")
        for k in TRACE_METRICS[:-1]:
            if o.get(k) is not None:
                require(0 <= number(o[k]) <= 1, k)
        validate_projections(row)

    for field, value in reconstruct(rows, inv).items():
        check_tree(arm[field], value, name+"."+field)
    for key, value in observation_means(rows).items():
        if key in arm:
            equal(arm[key], value, name + "." + key)
    counts = arm["failuresAndFallbacks"]
    failures = [q for q in rows if q["status"] == "FAILED"]
    equal(counts["failedQueries"], len(failures), "failedQueries")
    equal(counts["timeoutQueries"], sum(any(t in (q.get("errorMessage") or "").lower()
                                           for t in ("timeout", "timed out")) for q in failures), "timeoutQueries")
    for key in ("failedGenerations", "skippedCitations"):
        equal(counts[key], 0, key)
    success_rows = [q for q in rows if q["status"] == "SUCCESS"]
    for count_key, obs_key in (
        ("degradedDenseFallbacks", "degradedDenseFallback"),
        ("degradedSparseFallbacks", "degradedSparseFallback"),
        ("rerankerFallbacks", "rerankerFallback"),
    ):
        reconstructed = 0
        for q in success_rows:
            flag = q["observation"].get(obs_key)
            if flag is not None:
                require(type(flag) is bool, f"Invalid {obs_key}: {flag!r}")
                if flag:
                    reconstructed += 1
        equal(counts[count_key], reconstructed, count_key)
    active = [q["graphStatus"] for q in success_rows]
    equal(counts["graphFallbacks"], sum(s not in GATES for s in active), "graphFallbacks")
    equal(counts["graphNotRunCount"], active.count("NOT_RUN"), "graphNotRunCount")
    return rows


def publication(m):
    for key, size in (("astraGitSha", 40), ("datasetSha256", 64)):
        require(re.fullmatch(f"[0-9a-fA-F]{{{size}}}", m[key]), "Invalid " + key)
    require(m["generationsEqual"] is True, "Publication changed")
    pin = m["before"]
    equal(m["after"], pin, "publication")
    require(re.fullmatch("[0-9a-fA-F]{40}", pin["commitSha"]), "Missing source SHA")
    for key in ("repositoryId", "sparseGenerationId", "callSitesGenerationId", "graphGenerationId"):
        require(isinstance(pin[key], str) and pin[key].strip(), "Missing " + key)
    equal(m["request"]["repositoryId"], pin["repositoryId"], "repositoryId")
    return pin


def _is_tier3_arm(arm_name, policy):
    tier = policy.get("graphMaxTier")
    if tier is not None:
        return number(tier) >= 3
    return arm_name == "A10"


def read_run(path):
    """Load and validate an ablation export directory and every comparison report it references."""
    path = Path(path)
    root = path if path.is_dir() else path.parent
    m = read_json((root / "experiment-manifest.json").read_bytes())
    pin = publication(m)
    reports = []
    for i, entry in enumerate(m["comparisons"]):
        file = entry["report"]
        equal(file, f"queries-{i}.json", "report name")
        raw = (root / file).read_bytes()
        equal(hashlib.sha256(raw).hexdigest(), entry["fileSha256"], file)
        report = read_json(raw)
        equal(report["invariants"], entry["invariants"], "invariants")
        equal(report["executionOrder"], entry["executionOrder"], "executionOrder")
        inv = report["invariants"]
        for repo in (report["repositoryId"], inv["repositoryId"]):
            equal(repo, pin["repositoryId"], "repositoryId")
        equal(report["suiteName"], m["suiteName"], "suite")
        equal(inv["sourceRevision"], pin["commitSha"], "commit")
        require(not inv["evaluateGeneration"], "Expected retrieval-only export")
        opts = entry["options"]
        cap = opts["candidateCap"]
        require(cap > 0, "Missing candidate cap")
        req = m["request"]
        equal(opts["seed"], req["seed"], "order seed")
        equal(opts["cycles"], req["cycles"], "cycles")
        if req.get("candidateCap") is not None:
            equal(cap, req["candidateCap"], "input budget")
        equal(inv["finalTopK"], req["topK"], "finalTopK")
        equal(inv["warmColdState"], req["cacheMode"], "cacheMode")
        require(inv["maxContextDocuments"] <= req["contextDocuments"] and
                inv["maxContextSize"] <= req["contextCharacters"], "Budget mismatch")
        require(not inv["evaluateGeneration"], "Expected retrieval-only export")
        require(type(opts["cycles"]) is int and opts["cycles"] > 0, "Invalid cycles")
        arms = {}
        non_tier3_thresholds = {}
        tier3_thresholds = {}
        for result in report["armResults"]:
            name = result["arm"]
            require(name not in arms, "Duplicate arm")
            policy = entry["policies"][name]
            arms[name] = verify_arm(result, policy, inv, cap, opts)
            eff_threshold = result["pinnedMetadata"].get("graphMinScoreThreshold")
            if eff_threshold is None:
                eff_threshold = policy.get("graphMinScoreThreshold")
            if eff_threshold is not None:
                if _is_tier3_arm(name, policy):
                    tier3_thresholds[name] = eff_threshold
                else:
                    non_tier3_thresholds[name] = eff_threshold
        equal(set(arms), set(entry["policies"]), "policy arms")
        require(arms, "Empty report")
        if non_tier3_thresholds:
            baseline_threshold = next(iter(non_tier3_thresholds.values()))
            for name, threshold in non_tier3_thresholds.items():
                equal(threshold, baseline_threshold, f"non-Tier-3 graphMinScoreThreshold parity ({name})")
            for name, threshold in tier3_thresholds.items():
                require(threshold <= baseline_threshold + 1e-9,
                        f"Tier-3 arm {name} graphMinScoreThreshold ({threshold}) exceeds non-Tier-3 threshold ({baseline_threshold})")
        for name in arms:
            mode = opts.get("scoringMode")
            if mode is not None:
                equal(entry["policies"][name]["heuristicRankingMode"], mode, "scoringMode")
            for flag in ("fixedTraversal", "productionDepth"):
                equal(entry["policies"][name][flag], opts[flag], flag)

        first = next(iter(arms.values()))
        for rows in arms.values():
            equal([(r["queryId"], r["query"]) for r in rows], [(r["queryId"], r["query"]) for r in first], "paired IDs")
        order = report["executionOrder"]
        block = len(arms) * opts["cycles"]
        frequencies = Counter(q["queryId"] for q in first)
        require(set(frequencies.values()) == {block}, "Missing repetitions")
        slots = Counter()
        occurrences = Counter()
        for i, event in enumerate(order):
            key = (event["armId"], event["queryId"])
            slots[key, i % len(arms)] += 1
            row = arms[key[0]][i//len(arms)]
            equal(event["queryId"], row["queryId"], "query order")
            occurrences[key] += 1
        require(all(slots[(a,q),j] == opts["cycles"] for a in arms for q in frequencies
                    for j in range(len(arms))), "Unbalanced execution order")

        require(len(order) == len(arms)*len(first), "Incomplete order")
        for i, execution in enumerate(order):
            equal(execution["executionIndex"], i, "execution index")
            equal(execution["queryId"], arms[execution["armId"]][i//len(arms)]["queryId"], "execution query")
        if "graphExclusiveAnswers" in report:
            expected = []
            for baseline in ("A5", "A6"):
                if "A9" not in arms or baseline not in arms:
                    continue
                for i, (a,b) in enumerate(zip(arms[baseline], arms["A9"])):
                    if a.get("observation") and b.get("observation"):
                        expected.append(dict(queryId=a["queryId"], sampleIndex=i, baseline=baseline, **{
                            s: sorted(set(b["observation"][s]["answerIds"])-set(a["observation"][s]["answerIds"]))
                            for s in STAGES}))
            equal(report["graphExclusiveAnswers"], expected, "exclusive discoveries")
        reports.append((entry, arms))
    require(reports, "Empty comparisons")
    return m, reports


def compatible(left, right, across=False):
    a, ca = left
    b, cb = right
    for key in ("astraGitSha", "dirtyTree"):
        equal(a[key], b[key], key)
    if not across:
        for key in ("datasetSha256", "before", "suiteName", "datasetVersion"):
            equal(a[key], b[key], key)
    for key in (*BUDGETS, "rerankingStrategy", "warmColdState"):
        equal(ca["invariants"][key], cb["invariants"][key], key)
    for key in ("seed", "cycles", "candidateCap"):
        equal(ca["options"][key], cb["options"][key], key)


def discover_builtin_suites(benchmarks_dir=BUILTIN_BENCHMARKS_DIR):
    """Discover curated benchmark suite JSON descriptors shipped in the ASTra checkout."""
    root = Path(benchmarks_dir) if benchmarks_dir is not None else BUILTIN_BENCHMARKS_DIR
    suites = {}
    if not root.is_dir():
        return suites
    for path in sorted(root.glob("*.json")):
        raw = path.read_bytes()
        data = read_json(raw)
        suite_name = data.get("suiteName")
        if not isinstance(suite_name, str) or not suite_name.strip():
            continue
        queries = data.get("queries")
        query_ids = tuple(q["queryId"] for q in queries if isinstance(q, dict) and q.get("queryId")) if isinstance(queries, list) else ()
        suites[suite_name.strip().lower()] = dict(
            suiteName=suite_name.strip(),
            suiteFile=path.name,
            path=str(path),
            version=data.get("version"),
            defaultRepositoryId=data.get("defaultRepositoryId"),
            sourceRevision=data.get("sourceRevision"),
            queryCount=len(queries) if isinstance(queries, list) else 0,
            queryIds=frozenset(query_ids),
            sha256=hashlib.sha256(raw).hexdigest(),
        )
    return suites


def resolve_suite_selector(selector, benchmarks_dir=BUILTIN_BENCHMARKS_DIR):
    """Resolve a built-in suite identifier (v1 or v2) or local suite JSON path."""
    require(isinstance(selector, str) and selector.strip(), "Suite selector must not be blank")
    raw_selector = selector.strip()
    suites = discover_builtin_suites(benchmarks_dir)
    norm = raw_selector.lower()
    if norm.endswith(".json") and ("/" not in raw_selector and "\\" not in raw_selector) and not Path(raw_selector).is_file():
        norm = norm[:-5]
    if norm in suites:
        return suites[norm]
    if not norm.endswith(GRAPH_SUFFIX) and (norm + GRAPH_SUFFIX) in suites:
        return suites[norm + GRAPH_SUFFIX]
    candidate = Path(raw_selector)
    if candidate.is_file():
        raw = candidate.read_bytes()
        data = read_json(raw)
        suite_name = data.get("suiteName")
        require(isinstance(suite_name, str) and suite_name.strip(), f"Suite file missing suiteName: {candidate}")
        queries = data.get("queries")
        query_ids = tuple(q["queryId"] for q in queries if isinstance(q, dict) and q.get("queryId")) if isinstance(queries, list) else ()
        return dict(
            suiteName=suite_name.strip(),
            suiteFile=candidate.name,
            path=str(candidate),
            version=data.get("version"),
            defaultRepositoryId=data.get("defaultRepositoryId"),
            sourceRevision=data.get("sourceRevision"),
            queryCount=len(queries) if isinstance(queries, list) else 0,
            queryIds=frozenset(query_ids),
            sha256=hashlib.sha256(raw).hexdigest(),
        )
    available = ", ".join(spec["suiteName"] for spec in suites.values()) or "none"
    raise ValueError(f"Unknown benchmark suite '{selector}'. Available built-in suites: {available}")


def _validate_against_suite_spec(manifest, reports, suite_spec):
    """Verify manifest suite identity, dataset digest/version, and query IDs against a suite spec."""
    equal(manifest["suiteName"], suite_spec["suiteName"], "expected suiteName")
    if suite_spec.get("sha256") is not None:
        equal(manifest["datasetSha256"], suite_spec["sha256"], "expected datasetSha256")
    if suite_spec.get("version") is not None and manifest.get("datasetVersion") is not None:
        equal(manifest["datasetVersion"], suite_spec["version"], "expected datasetVersion")
    valid_ids = suite_spec.get("queryIds")
    if valid_ids:
        for _, arms in reports:
            for rows in arms.values():
                for row in rows:
                    require(row["queryId"] in valid_ids,
                            f"Query '{row['queryId']}' is absent from suite '{suite_spec['suiteName']}'")


def verify(paths, multi=False, expected_suite=None):
    """Verify all ablation runs under ``paths``, optionally cross-checking against ``expected_suite``."""
    seen = {}
    runs = []
    for path in paths:
        m, reports = read_run(path)
        if expected_suite is not None:
            _validate_against_suite_spec(m, reports, expected_suite)
        for comparison, arms in reports:
            repo = m["before"]["repositoryId"]
            if seen:
                compatible(seen.get(repo, next(iter(seen.values()))), (m,comparison), multi and repo not in seen)
            seen[repo] = (m,comparison)
        runs.append((m,reports))
    return runs


def summary(runs):
    lines = ["Verification: PASS"]
    for manifest, reports in runs:
        pin = manifest["before"]
        arms = sorted({name for _, results in reports for name in results})
        lines.extend([
            f"Suite: {manifest.get('suiteName', '-')}  Version: {manifest.get('datasetVersion', '-')}",
            f"Repository: {pin['repositoryId']}  Commit: {pin['commitSha']}",
            f"Sparse: {pin['sparseGenerationId']}  Call sites: {pin['callSitesGenerationId']}",
            f"Graph: {pin['graphGenerationId']}",
            f"Dataset SHA-256: {manifest['datasetSha256']}",
            f"Comparisons: {len(reports)}  Verified arms: {', '.join(arms)}",
        ])
    return "\n".join(lines)


def verification_json_payload(runs, elapsed_ms, errors=None):
    """Build the compact machine-readable JSON summary for CLI manifest verification output."""
    errors = list(errors or [])
    if not runs:
        return dict(
            status="FAIL" if errors else "PASS",
            durationMs=round(elapsed_ms, 1),
            manifests=0,
            comparisons=0,
            queryRows=0,
            suiteName=None,
            datasetVersion=None,
            repository=None,
            commit=None,
            sparseGeneration=None,
            callSiteGeneration=None,
            graphGeneration=None,
            datasetSha256=None,
            manifestDetails=[],
            verifiedArms=[],
            errors=errors,
        )
    comparisons_count = sum(len(reports) for _, reports in runs)
    query_rows_count = sum(len(rows) for _, reports in runs for _, arms in reports for rows in arms.values())
    repos = list(dict.fromkeys(m["before"]["repositoryId"] for m, _ in runs))
    single_manifest = len(runs) == 1
    first_manifest = runs[0][0]
    first_pin = first_manifest["before"]
    verified_arms = sorted({name for _, reports in runs for _, arms in reports for name in arms})
    manifest_details = [
        dict(
            repository=m["before"]["repositoryId"],
            suiteName=m.get("suiteName"),
            datasetVersion=m.get("datasetVersion"),
            commit=m["before"].get("commitSha"),
            sparseGeneration=m["before"].get("sparseGenerationId"),
            callSiteGeneration=m["before"].get("callSitesGenerationId"),
            graphGeneration=m["before"].get("graphGenerationId"),
            datasetSha256=m.get("datasetSha256"),
        )
        for m, _ in runs
    ]
    return dict(
        status="PASS" if not errors else "FAIL",
        durationMs=round(elapsed_ms, 1),
        manifests=len(runs),
        comparisons=comparisons_count,
        queryRows=query_rows_count,
        suiteName=first_manifest.get("suiteName") if single_manifest else None,
        datasetVersion=first_manifest.get("datasetVersion") if single_manifest else None,
        repository=repos[0] if len(repos) == 1 else ", ".join(repos),
        commit=first_pin.get("commitSha") if single_manifest else None,
        sparseGeneration=first_pin.get("sparseGenerationId") if single_manifest else None,
        callSiteGeneration=first_pin.get("callSitesGenerationId") if single_manifest else None,
        graphGeneration=first_pin.get("graphGenerationId") if single_manifest else None,
        datasetSha256=first_manifest.get("datasetSha256") if single_manifest else None,
        manifestDetails=manifest_details,
        verifiedArms=verified_arms,
        errors=errors,
    )


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs", nargs="*")
    parser.add_argument("--seed", type=int)
    parser.add_argument("--multi-repo", action="store_true")
    parser.add_argument("--suite", help="Built-in benchmark suite name or path to expected suite JSON")
    parser.add_argument("--benchmarks-dir", type=Path, help="Override directory scanned for built-in suites")
    parser.add_argument("--list-suites", action="store_true", help="List available built-in benchmark suites and exit")
    parser.add_argument("--verbose", action="store_true", help="Print the full verification JSON")
    parser.add_argument("--output", type=Path, help="Write full JSON to this file")
    parser.add_argument("--format", choices=("markdown", "json"), default="markdown",
                        help="Stdout output format (default: markdown)")
    parser.add_argument("--log-level", default="INFO", type=parse_log_level,
                        help="Logging verbosity on stderr (DEBUG, INFO, WARNING, ERROR)")
    args = parser.parse_args(argv)
    configure_cli_logging(args.log_level)
    if args.list_suites:
        suites = discover_builtin_suites(args.benchmarks_dir or BUILTIN_BENCHMARKS_DIR)
        if args.format == "json":
            listing = [
                {k: v for k, v in spec.items() if k != "queryIds"}
                for spec in suites.values()
            ]
            print(json.dumps(listing, sort_keys=True, allow_nan=False))
        else:
            print("Built-in benchmark suites:")
            for spec in suites.values():
                print(f"- {spec['suiteName']} ({spec['suiteFile']}, v{spec.get('version') or '-'}, "
                      f"{spec['queryCount']} queries, defaultRepo={spec.get('defaultRepositoryId') or '-'})")
        return
    if not args.runs:
        parser.error("the following arguments are required: runs")
    if args.seed is None:
        parser.error("the following arguments are required: --seed")
    started = time.perf_counter()
    logger.info("verify_manifests started dirs=%d multiRepo=%s paths=%s",
                len(args.runs), args.multi_repo, ", ".join(args.runs))
    try:
        expected_suite = (resolve_suite_selector(args.suite, args.benchmarks_dir or BUILTIN_BENCHMARKS_DIR)
                          if args.suite else None)
        runs = verify(args.runs, args.multi_repo, expected_suite=expected_suite)
        comparisons_count = sum(len(reports) for _, reports in runs)
        query_rows_count = sum(len(rows) for _, reports in runs for _, arms in reports for rows in arms.values())
        for manifest, reports in runs:
            pin = manifest.get("before", {})
            logger.debug("Verified run repo=%s commit=%s suite=%s comparisons=%d",
                         pin.get("repositoryId"), pin.get("commitSha"),
                         manifest.get("suiteName"), len(reports))
        logger.info("Verified manifests=%d comparisons=%d queryRows=%d status=PASS",
                    len(runs), comparisons_count, query_rows_count)
        if not args.verbose and not args.output:
            elapsed_ms = (time.perf_counter() - started) * 1000.0
            if args.format == "json":
                print(json.dumps(verification_json_payload(runs, elapsed_ms), sort_keys=True, allow_nan=False))
            else:
                print(summary(runs))
            logger.info("verify_manifests completed status=PASS durationMs=%.1f", elapsed_ms)
            return
        payload = dict(seed=args.seed, verified=[dict(repository=m["before"], comparisons=len(reports),
                       observationMeans=[{name: observation_means(rows)
                                          for name, rows in arms.items()} for _, arms in reports],
                       dataset=m["datasetSha256"], git=m["astraGitSha"]) for m, reports in runs])
        content = json.dumps(payload, sort_keys=True, indent=2, allow_nan=False)
        if args.output:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(content + "\n", encoding="utf-8")
            logger.debug("Wrote verification JSON output=%s", args.output)
        if args.verbose and args.format == "markdown":
            print(content)
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        if args.format == "json":
            print(json.dumps(verification_json_payload(runs, elapsed_ms), sort_keys=True, allow_nan=False))
        logger.info("verify_manifests completed status=PASS durationMs=%.1f", elapsed_ms)
    except (OSError, ValueError, KeyError, TypeError, IndexError, AttributeError) as exc:
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        logger.warning("verify_manifests failed status=FAIL durationMs=%.1f error=%s", elapsed_ms, exc)
        if args.format == "json":
            print(json.dumps(verification_json_payload(None, elapsed_ms, [str(exc)]), sort_keys=True, allow_nan=False))
        else:
            print(f"Verification: FAIL ({', '.join(args.runs)}) - {exc}")
        raise SystemExit(1) from None
    except Exception:
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        logger.exception("Unexpected error in verify_manifests durationMs=%.1f", elapsed_ms)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
