"""Paired, deterministic retrieval comparison: all effects are B minus A."""
import sys

# The terminal commands import sibling modules from the checkout.
sys.dont_write_bytecode = True
import argparse
import json
import logging
import math
import random
import statistics as st
import time
from collections import Counter, defaultdict
from functools import lru_cache
from pathlib import Path

from eval_logging import configure_cli_logging, parse_log_level
from verify_manifests import (BUILTIN_BENCHMARKS_DIR, COSTS, STAGES, _is_tier3_arm, query_metrics,
                              compatible, evidence, nearest, number, read_json, require,
                              resolve_suite_selector, verify)

logger = logging.getLogger("analyze_ablation")


def flip(d, seed, right=False):
    """Inclusive conditional randomization test. Exact binary integer sums avoid lost ties."""
    return _flip(tuple(sorted(d)), seed, right)


@lru_cache(maxsize=4096)
def _flip(d, seed, right):
    require(d, "Empty sample")
    if not any(d):
        return 1.
    ratios = [float(number(x)).as_integer_ratio() for x in d if x]
    denominator = max(y for _,y in ratios)
    values = [x*(denominator//y) for x,y in ratios]
    observed = sum(values)
    if observed == 0 and not right:
        return 1.0
    target = observed if right else abs(observed)
    if len(d) <= 16:
        # Doubling the list appends every assignment of the next sign.
        sums = [0]
        for x in values:
            sums = [y+x for y in sums] + [y-x for y in sums]
        return sum((v if right else abs(v)) >= target for v in sums)/len(sums)
    # Eight independent bits per block. Precompute signed subtotals for speed.
    blocks = []
    for i in range(0, len(values), 8):
        sums = [0]
        for x in values[i:i+8]:
            sums = [y+x for y in sums] + [y-x for y in sums]
        blocks.append(sums)
    draw = random.Random(seed).getrandbits
    count = 0
    for _ in range(100_000):
        v = sum(table[draw(8) % len(table)] for table in blocks)
        count += (v if right else abs(v)) >= target
    return (count+1)/100001


def quantile(sorted_values, p):
    require(sorted_values and 0 <= p <= 1, "Invalid quantile")
    pos = (len(sorted_values)-1)*p
    k = int(pos)
    return sorted_values[k] + (pos-k)*(sorted_values[math.ceil(pos)]-sorted_values[k])


@lru_cache(maxsize=4096)
def _intervals(d, seed):
    require(d, "Empty bootstrap")
    if min(d) == max(d):
        return (d[0], d[0]), (d[0], d[0])
    sample = random.Random(seed).choices
    n = len(d)
    dist = sorted(math.fsum(sample(d,k=n))/n for _ in range(10_000))
    return tuple((quantile(dist, alpha), quantile(dist, 1-alpha)) for alpha in (.025, .05))


def bootstrap(d, seed):
    return list(_intervals(tuple(sorted(d)), seed)[0])


def holm(ps):
    adjusted = [0.]*len(ps)
    high = 0.
    for i,j in enumerate(sorted(range(len(ps)), key=ps.__getitem__)):
        require(0 <= number(ps[j]) <= 1, "Invalid p-value")
        high = max(high, ps[j]*(len(ps)-i))
        adjusted[j] = min(1.,high)
    return adjusted


def stats(d, seed):
    return dict(n=len(d), mean=st.fmean(d), sd=st.stdev(d) if len(d)>1 else None,
                ci=bootstrap(d,seed), p=flip(d,seed),
                method="exact" if len(d)<=16 else "monteCarlo")


def compare(data, seed, nim=None, tol=1e-12, sensitivity=True):
    require(data and math.isfinite(tol) and tol>=0, "Need pairs and a nonnegative tolerance")
    ids = list(data)
    a,b = zip(*data.values())
    d = [number(y)-number(x) for x,y in data.values()]
    r = stats(d, seed)
    mean_a = st.fmean(a)
    r.update(A=mean_a, B=st.fmean(b), relative=r["mean"]/mean_a if mean_a else None,
             median=st.median(d), wins=sum(x>tol for x in d), losses=sum(x< -tol for x in d),
             ties=sum(abs(x)<=tol for x in d), differences=dict(zip(ids,d)))
    r["meanAbsoluteDifference"] = st.fmean(map(abs,d))
    if nim is not None:
        require(number(nim)>=0, "Negative non-inferiority margin")
        p = flip([x+nim for x in d],seed,True)
        lo,hi = r["ci"]
        verdict = "INCONCLUSIVE"
        if lo > -nim and p < .05:
            verdict = "NON_INFERIOR"
        elif hi < -nim:
            verdict = "INFERIOR"
        r.update(niP=p, verdict=verdict, margin=nim, ci90=_intervals(tuple(sorted(d)), seed)[1])
    if sensitivity and len(d)>1:
        omitted = {}
        for i,key in enumerate(ids):
            s = stats(d[:i]+d[i+1:],seed)
            s.update(rankFlip=sign(s["mean"],tol)!=sign(r["mean"],tol),
                     significanceFlip=(s["p"]<.05)!=(r["p"]<.05), influence=r["mean"]-s["mean"])
            omitted[key] = s
        r["loqo"] = omitted
        for direction,label in [(1,"positive"),(-1,"negative")]:
            r[label] = [key for key in sorted(ids,key=lambda k:-direction*omitted[k]["influence"])
                        if direction*omitted[key]["influence"]>tol][:3]
    return r


def sign(x,tol):
    return int(x>tol)-int(x< -tol)


def percentiles(values):
    ordered = sorted(values)
    return dict(n=len(values), smallN=len(values)<100, nearestRank={
        "p"+str(p):nearest(ordered,p) for p in (50,95,99)}, linear={
        "p"+str(p):quantile(ordered,p/100) for p in (50,95,99)})


def performance(rows):
    raw = defaultdict(list)
    combined_latencies = []
    for row in rows:
        qm = query_metrics(row)
        for k,v in qm.items():
            if k in COSTS or k=="queryLatencyMs" or k.startswith("ms."):
                raw[k].append(v)
        lat = qm.get("ms.endToEnd")
        if lat is None:
            lat = qm.get("queryLatencyMs")
        if lat is not None:
            combined_latencies.append(lat)
    result = {k:dict(mean=st.fmean(v),peak=max(v),**percentiles(v)) for k,v in sorted(raw.items())}
    if combined_latencies:
        result["executionLatencyMs"] = dict(mean=st.fmean(combined_latencies), peak=max(combined_latencies),
                                            **percentiles(combined_latencies))
    return result


def exclusive(left,right):
    counts = Counter()
    details = []
    for index,(a,b) in enumerate(zip(left,right,strict=True)):
        if not a.get("observation") or not b.get("observation"):
            continue
        aa,bb = evidence(a),evidence(b)
        stages = {}
        for stage in STAGES:
            plus = sorted(bb[stage]-aa[stage])
            minus = sorted(aa[stage]-bb[stage])
            stages[stage] = {"BOnly":plus,"AOnly":minus}
            counts[stage+".BOnly"] += len(plus)
            counts[stage+".AOnly"] += len(minus)
        details.append(dict(queryId=a["queryId"],sampleIndex=index,stages=stages))
    return dict(totals=dict(counts), pairs=details, missing=len(left)-len(details))


def _depth_capped_summary(rows):
    """Return ``{'capped': int, 'total': int}`` when rows include ``allEvidenceDepthCapped``, else None."""
    capped = 0
    total = 0
    for row in rows:
        obs = row.get("observation")
        if row.get("status") != "SUCCESS" or not obs or "allEvidenceDepthCapped" not in obs:
            continue
        if obs["allEvidenceDepthCapped"] is None:
            continue
        total += 1
        if obs["allEvidenceDepthCapped"]:
            capped += 1
    return dict(capped=capped, total=total) if total else None


def _resolved_legacy_rank_only(entry, arm_name):
    """Return effective ``legacyRankOnly`` flag for ``arm_name`` in ``entry``, or None if omitted."""
    policy = (entry.get("policies") or {}).get(arm_name) or {}
    if policy.get("legacyRankOnly") is not None:
        return bool(policy["legacyRankOnly"])
    opts = entry.get("options") or {}
    if opts.get("legacyRankOnly") is not None:
        scoring = opts.get("scoringMode") if opts.get("scoringMode") is not None else policy.get("heuristicRankingMode")
        return bool(opts["legacyRankOnly"]) and scoring == "LEGACY"
    return None


def _non_tier3_threshold(entry):
    """Return the shared non-Tier-3 ``graphMinScoreThreshold`` recorded in ``entry``, or None if omitted."""
    policies = entry.get("policies") or {}
    for arm_name, policy in policies.items():
        if _is_tier3_arm(arm_name, policy):
            continue
        threshold = policy.get("graphMinScoreThreshold")
        if threshold is not None:
            return float(threshold)
    return None


def _check_treatment_compatibility(left_entry, right_entry, arm_a, arm_b, context):
    """Reject pooling runs with incompatible ``legacyRankOnly`` or non-Tier-3 thresholds.

    Remains backward-compatible when legacy manifests omit both fields.
    """
    ro_left = (_resolved_legacy_rank_only(left_entry, arm_a), _resolved_legacy_rank_only(left_entry, arm_b))
    ro_right = (_resolved_legacy_rank_only(right_entry, arm_a), _resolved_legacy_rank_only(right_entry, arm_b))
    if ro_left != (None, None) or ro_right != (None, None):
        require(ro_left == ro_right,
                f"Mismatched legacyRankOnly {context}: {ro_left!r} vs {ro_right!r}")
    th_left = _non_tier3_threshold(left_entry)
    th_right = _non_tier3_threshold(right_entry)
    if th_left is not None and th_right is not None:
        require(abs(th_left - th_right) <= 1e-9,
                f"Mismatched non-Tier-3 graphMinScoreThreshold {context}: {th_left!r} vs {th_right!r}")


def paired(runs, arms, comparison=0, comparison_b=None):
    """Pair per-query metrics and costs across arms for one or more compatible repository runs."""
    a,b = [name.strip() for name in arms.split(",")]
    require(comparison>=0 and (comparison_b is None or comparison_b>=0),"Negative comparison index")
    split = len(runs)==2 and runs[0][0]["before"]["repositoryId"] == runs[1][0]["before"]["repositoryId"]
    output = dict(pairs=defaultdict(dict), costs={}, exclusive={}, provenance={}, missing={})
    depth_capped = {}
    pooled_anchor = None
    pooled_options = None
    for left,right in ([runs] if split else [(run,run) for run in runs]):
        first, second = left[1][comparison], right[1][comparison if comparison_b is None else comparison_b]
        compatible((left[0],first[0]), (right[0],second[0]))
        require(a!=b or first[0]["options"]!=second[0]["options"],"Identical comparison arms")
        for dimension in ("scoringMode","productionDepth","fixedTraversal"):
            if comparison_b is None:
                require(first[0]["options"][dimension]==second[0]["options"][dimension], "Unmatched "+dimension)
        if comparison_b is None and split:
            _check_treatment_compatibility(first[0], second[0], a, b, "across split runs")
        run_options = tuple((d, (first[0]["options"].get(d), second[0]["options"].get(d)))
                            for d in ("scoringMode","productionDepth","fixedTraversal"))
        if pooled_anchor is None:
            pooled_anchor = (left[0], first[0])
            pooled_options = dict(run_options)
        else:
            compatible(pooled_anchor, (left[0], first[0]), across=True)
            for dimension, pair_vals in run_options:
                require(pooled_options[dimension] == pair_vals,
                        f"Mismatched {dimension} across pooled runs: {pooled_options[dimension]!r} vs {pair_vals!r}")
            _check_treatment_compatibility(pooled_anchor[1], first[0], a, b, "across pooled runs")
        repo = left[0]["before"]["repositoryId"]
        require(repo not in output["provenance"], "Duplicate repo")
        x,y = first[1][a],second[1][b]
        require(first[0]["policies"][a]["candidateCap"]==second[0]["policies"][b]["candidateCap"],"Candidate cap")
        output["provenance"][repo] = {k:left[0][k] for k in
            ("suiteName","before","astraGitSha","datasetSha256","datasetVersion","dirtyTree")}
        output["provenance"][repo].update(optionsA=first[0]["options"],optionsB=second[0]["options"],
                                           invariants=first[0]["invariants"])
        require([(q["queryId"],q["query"]) for q in x]==[(q["queryId"],q["query"]) for q in y], "Mispaired queries")
        output["costs"][repo] = {"A":performance(x),"B":performance(y)}
        output["exclusive"][repo] = exclusive(x,y)
        cap_a = _depth_capped_summary(x)
        cap_b = _depth_capped_summary(y)
        if cap_a is not None or cap_b is not None:
            depth_capped[repo] = {"A": cap_a, "B": cap_b}
        observations = defaultdict(list)
        for l,r in zip(x,y,strict=True):
            key = repo+"/"+l["queryId"]
            observations[key].append((query_metrics(l),query_metrics(r)))
        for key,rows in observations.items():
            for metric in sorted(set().union(*(u.keys() | v.keys() for u,v in rows))):
                vals = [(u[metric],v[metric]) for u,v in rows if metric in u and metric in v]
                if len(vals)==len(rows):
                    output["pairs"][metric][key] = tuple(map(st.fmean,zip(*vals)))
                else:
                    output["missing"].setdefault(metric,[]).append(key)
    if depth_capped:
        output["depthCapped"] = depth_capped
    return output


def aggregate(data,seed,nim,tol):
    by_repo = defaultdict(dict)
    for key,pair in sorted(data.items()):
        by_repo[key.split("/",1)[0]][key] = pair
    per = {k:compare(v,seed,nim,tol) for k,v in by_repo.items()}
    means = {k:(v["A"],v["B"]) for k,v in per.items()}
    macro = compare(means,seed,nim,tol,False)
    micro = compare(data,seed,nim,tol) if len(per)>1 else next(iter(per.values()))
    loro = {}
    for repo in by_repo:
        if len(per)>1:
            sub = {k:v for k,v in data.items() if k.split("/",1)[0]!=repo}
            loro[repo] = dict(micro=compare(sub,seed,nim,tol,False),
                              macro=compare({k:v for k,v in means.items() if k!=repo},seed,nim,tol,False))
    return dict(repositories=per, macro=macro, micro=micro, loro=loro, K=len(per),
                directions={k:sign(v["mean"],tol) for k,v in per.items()},
                agreement=sum(sign(v["mean"],tol)==sign(macro["mean"],tol) for v in per.values())/len(per))


def adjust(tables,families):
    require(isinstance(families,dict),"Expected a family object")
    for family,metrics in families.items():
        require(isinstance(metrics,list) and metrics and len(set(metrics))==len(metrics), "Invalid family")
        for scope in ("macro","micro"):
            values = [tables[m][scope] for m in metrics]
            for result,p in zip(values,holm([r["p"] for r in values])):
                result.setdefault("holm",{})[family] = p


def ratio(cost,delta):
    return cost/delta if delta else None


def analyze(dataset, seed, families, nim=None, tol=1e-12, selected=None, localization=None):
    """Run paired inference, Holm-Bonferroni family adjustment, and incremental cost ratios."""
    pairs = dataset["pairs"]
    keys = sorted(selected or pairs)
    require(keys, "No paired measurements")
    tables = {}
    for k in keys:
        margin = nim if localization is None or k in localization else None
        tables[k] = aggregate(pairs[k],seed,margin,tol)
    adjust(tables,families)
    # Apply Holm separately to each prespecified hypothesis family within each repository too.
    for name,metrics in families.items():
        repos = set().union(*(tables[m]["repositories"] for m in metrics))
        for repo in repos:
            rows = [tables[m]["repositories"].get(repo) for m in metrics]
            for row,p in zip(rows,holm([v["p"] if v else 1. for v in rows])):
                if row:
                    row.setdefault("holm",{})[name] = p
    for metric,table in tables.items():
        if metric.startswith("ms.") or metric in COSTS or metric=="queryLatencyMs":
            continue
        for scope in ("micro","macro"):
            value = table[scope]
            for cost in ("ms.endToEnd","estimatedContextTokens"):
                if cost not in pairs:
                    continue
                common = pairs[metric].keys() & pairs[cost].keys()
                if not common:
                    continue
                d = {i:pairs[metric][i][1]-pairs[metric][i][0] for i in sorted(common)}
                c = {i:pairs[cost][i][1]-pairs[cost][i][0] for i in sorted(common)}
                def average(values):
                    if scope=="micro":
                        return st.fmean(values.values())
                    return st.fmean(st.fmean(v for k,v in values.items() if k.startswith(repo+"/"))
                                    for repo in sorted({k.split("/",1)[0] for k in values}))
                value.setdefault("incrementalCost",{})[cost] = dict(n=len(d),costChange=average(c),
                    qualityChange=average(d),perUnit=ratio(average(c),average(d)))
    return dict(seed=seed, families=families, inference={
        "permutation":"exact n<=16; otherwise 100000 with plus-one correction",
        "bootstrap":"10000 paired percentile, type 7; no BCa, avoiding undefined jackknife acceleration for tied metrics",
        "clusters":"Macro resamples whole repository blocks. Micro assumes independent query pairs. Repetitions averaged first.",
        "convention":"B minus A; higher wins for quality, positive cost deltas mean more expensive",
        "quantiles":"nearest rank and linear p*(n-1); n<100 has unstable tail estimates"
    }, metrics=tables, **{k:v for k,v in dataset.items() if k!="pairs"})


def markdown(result, displayed=None):
    """Render the paired comparison, cost, exclusivity, and sensitivity tables in Markdown."""
    displayed_keys = list(displayed) if displayed is not None else list(result["metrics"])
    lines = ["# Paired retrieval analysis", "", f"Seed: {result['seed']}. B minus A. Absolute changes are signed. Relative changes are fractions.",
             "", "Each repeated query contributes one mean pair. Micro pools queries. Macro gives each repository one vote.",
             "Macro intervals resample repository blocks; micro intervals assume independent queries. Few repositories limit generalization.",
             "Exact sign flips through 16 pairs, otherwise 100,000 seeded draws with plus-one correction. Two-sided unless testing non-inferiority.",
             "10,000 paired percentile bootstrap samples (linear interpolation). NI uses the 95% bounds and a one-sided shifted test.",
             "", "|Scope|Metric|N|A|B|Change|95% CI|p|Holm|W/L/T|NI|", "|---|---|---:|---:|---:|---:|---|---:|---|---|---|"]
    def fmt(x):
        return "—" if x is None else f"{x:.6g}"
    for key in displayed_keys:
        table = result["metrics"][key]
        for label,row in [*table["repositories"].items(),("macro",table["macro"]),("micro",table["micro"])]:
            lines.append("|"+"|".join(map(str,[label,key,row["n"],fmt(row["A"]),fmt(row["B"]),fmt(row["mean"]),
                " to ".join(map(fmt,row["ci"])),fmt(row["p"]),", ".join(f"{k}: {fmt(v)}" for k,v in row.get("holm",{}).items()),
                f"{row['wins']}/{row['losses']}/{row['ties']}",row.get("verdict","")]))+"|")
    lines += ["","## Execution costs","", "Nearest rank and linear (index p × (n−1)). * Fewer than 100 samples: upper tails are unstable.",
              "", "|Repository|Arm|Metric|n|Mean|Nearest p50/95/99|Linear p50/95/99|","|---|---|---|---:|---:|---|---|"]
    for repo,arms in result["costs"].items():
        for arm,metrics in arms.items():
            for k,v in metrics.items():
                if k == "executionLatencyMs":
                    continue
                def show(method):
                    return "/".join(fmt(v[method]["p"+str(p)]) for p in (50,95,99))
                lines.append(f"|{repo}|{arm}|{k}|{v['n']}{'*' if v['smallN'] else ''}|{fmt(v['mean'])}|{show('nearestRank')}|{show('linear')}|")
    lines += ["","## Exclusive answer occurrences","","|Repository|Stage|B only|A only|","|---|---|---:|---:|"]
    for repo,obs in result["exclusive"].items():
        for s in STAGES:
            lines.append(f"|{repo}|{s}|{obs['totals'].get(s+'.BOnly',0)}|{obs['totals'].get(s+'.AOnly',0)}|")
    if result.get("depthCapped"):
        lines += ["","## Depth-capped queries","","|Repository|A capped|B capped|","|---|---|---|"]
        for repo,caps in result["depthCapped"].items():
            def fmt_cap(entry):
                return "—" if entry is None else f"{entry['capped']}/{entry['total']}"
            lines.append(f"|{repo}|{fmt_cap(caps.get('A'))}|{fmt_cap(caps.get('B'))}|")
    lines += ["","## Incremental cost per unit quality","","|Metric|Scope|Cost|Change|Per unit|","|---|---|---|---:|---:|"]
    for metric in displayed_keys:
        table = result["metrics"][metric]
        for scope in ("macro","micro"):
            for cost,record in table[scope].get("incrementalCost",{}).items():
                lines.append(f"|{metric}|{scope}|{cost}|{fmt(record['costChange'])}|{fmt(record['perUnit'])}|")
    lines += ["", "## Sensitivity", "", "The JSON contains each deletion, including rank and significance flips.", "",
              "|Metric|Agreement|Positive influence|Negative influence|","|---|---:|---|---|"]
    for key in displayed_keys:
        table = result["metrics"][key]
        row = table["micro"]
        lines.append(f"|{key}|{fmt(table['agreement'])}|{', '.join(row.get('positive',[]))}|{', '.join(row.get('negative',[]))}|")
    return "\n".join(lines)+"\n"


HEADLINES = (
    "answerReciprocalRank@10", "answerHitRate@10", "answerNdcg@10", "ndcg@10",
    "recall@25", "recall@50", "hitRate@5", "mrr", "ms.endToEnd", "ms.graphTraversal",
    "ms.graphHydration", "fusionRerankLossCount",
)


def terminal(result, displayed):
    baseline, candidate = result["settings"]["arms"].split(",")
    print(f"Paired analysis: {baseline} vs {candidate}  |  seed {result['seed']}  |  pooled queries")
    print("Delta = candidate minus baseline. W/L/T = higher/lower/tied. Lower costs are better.")
    print("| Metric | N | Baseline | Candidate | Delta | W/L/T | Sign-flip p | Holm p | 95% bootstrap CI | NI |")
    print("|---|---:|---:|---:|---:|---|---:|---:|---|---|")
    for name in displayed:
        row = result["metrics"][name]["micro"]
        adjusted = row.get("holm", {})
        if len(result["families"]) == 1:
            correction = ", ".join(f"{p:.4g}" for p in adjusted.values())
        else:
            correction = ", ".join(f"{family}: {p:.4g}" for family, p in adjusted.items())
        lo, hi = row["ci"]
        verdict = row.get("verdict", "-")
        print(f"| {name} | {row['n']} | {row['A']:.5g} | {row['B']:.5g} | {row['mean']:+.4g} "
              f"| {row['wins']}/{row['losses']}/{row['ties']} | {row['p']:.4g} | {correction or '-'} "
              f"| [{lo:.4g}, {hi:.4g}] | {verdict} |")
    print("Holm: " + (", ".join(result["families"]) or "no family specified")
          + ". NI = non-inferiority; - = not tested.")
    print("\nLatency (p50/p95 ms, nearest rank) and memory (peak MiB)")
    for repo, arms in result["costs"].items():
        for arm, label in (("A", baseline), ("B", candidate)):
            costs = arms[arm]
            latency = costs.get("executionLatencyMs") or costs.get("ms.endToEnd") or costs.get("queryLatencyMs")
            times = "-"
            if latency:
                ranks = latency["nearestRank"]
                times = f"{ranks['p50']:.4g}/{ranks['p95']:.4g}"
            def mib(metric):
                return f"{costs[metric]['peak']/2**20:.3g}" if metric in costs else "-"
            print(f"{repo} {label}: {times} ms | heap {mib('sampledPeakHeapBytes')} MiB "
                  f"| graph cache {mib('estimatedGraphCacheBytes')} MiB")
    if result.get("depthCapped"):
        print("\nDepth-capped queries (distinct relevant judgments > returnedDepth)")
        for repo, caps in result["depthCapped"].items():
            parts = []
            for arm_key, label in (("A", baseline), ("B", candidate)):
                entry = caps.get(arm_key)
                if entry is not None:
                    parts.append(f"{label} {entry['capped']}/{entry['total']}")
            if parts:
                print(f"{repo}: " + " | ".join(parts))


LOSS_COUNT_METRICS = (
    "fusionRerankLossCount",
    "candidateToRankingLoss.count",
    "graphToRankingLoss.count",
    "graphHydrationLoss.count",
    "graphAdmissionLoss.count",
    "graphRerankingLoss.count",
    "graphDeliveryLoss.count",
)


def is_lower_is_better_metric(name):
    """Return True when lower numeric values represent better performance or lower cost."""
    return name.startswith("ms.") or name in COSTS or name == "queryLatencyMs" or name in LOSS_COUNT_METRICS


def terminal_json_payload(result, displayed):
    """Build the structured JSON summary of paired metrics and resource usage for CLI rendering."""
    baseline, candidate = [part.strip() for part in result["settings"]["arms"].split(",")]
    repos = list(result["provenance"].keys())
    paired_queries = max(
        (result["metrics"][name]["micro"]["n"] for name in displayed),
        default=max((table["micro"]["n"] for table in result["metrics"].values()), default=0),
    )
    holm_scope = ", ".join(result["families"]) or "displayed"
    metrics_rows = []
    for name in displayed:
        row = result["metrics"][name]["micro"]
        adjusted = dict(row.get("holm", {}))
        holm_p = next(iter(adjusted.values())) if len(adjusted) == 1 else None
        lo, hi = row["ci"]
        metrics_rows.append(dict(
            metric=name,
            n=row["n"],
            baseline=row["A"],
            candidate=row["B"],
            delta=row["mean"],
            wins=row["wins"],
            losses=row["losses"],
            ties=row["ties"],
            signFlipP=row["p"],
            holmP=holm_p,
            holmByFamily=adjusted,
            ciLow=lo,
            ciHigh=hi,
            niVerdict=row.get("verdict"),
            lowerIsBetter=is_lower_is_better_metric(name),
        ))
    resources = []
    for repo, arms in result["costs"].items():
        prov = result["provenance"].get(repo, {})
        mode_a = (prov.get("optionsA") or {}).get("scoringMode")
        mode_b = (prov.get("optionsB") or {}).get("scoringMode")
        for arm_key, label, mode in (("A", baseline, mode_a), ("B", candidate, mode_b)):
            costs = arms[arm_key]
            latency = costs.get("executionLatencyMs") or costs.get("ms.endToEnd") or costs.get("queryLatencyMs")
            p50_ms = latency["nearestRank"]["p50"] if latency else None
            p95_ms = latency["nearestRank"]["p95"] if latency else None
            heap_mib = (costs["sampledPeakHeapBytes"]["peak"] / 2**20) if "sampledPeakHeapBytes" in costs else None
            cache_mib = (costs["estimatedGraphCacheBytes"]["peak"] / 2**20) if "estimatedGraphCacheBytes" in costs else None
            display_arm = f"{label} ({mode})" if (baseline == candidate and mode and mode_a != mode_b) else label
            resources.append(dict(
                repo=repo,
                arm=display_arm,
                p50Ms=p50_ms,
                p95Ms=p95_ms,
                heapMiB=heap_mib,
                graphCacheMiB=cache_mib,
            ))
    first_prov = next(iter(result["provenance"].values()), {})
    mode_a = (first_prov.get("optionsA") or {}).get("scoringMode")
    mode_b = (first_prov.get("optionsB") or {}).get("scoringMode")
    scoring_label = mode_a if mode_a == mode_b else f"{mode_a}->{mode_b}"
    payload = dict(
        armA=f"{baseline} ({mode_a})" if (baseline == candidate and mode_a and mode_a != mode_b) else baseline,
        armB=f"{candidate} ({mode_b})" if (baseline == candidate and mode_b and mode_a != mode_b) else candidate,
        seed=result["seed"],
        repos=repos,
        pairedQueries=paired_queries,
        holmScope=holm_scope,
        scoringMode=scoring_label,
        metrics=metrics_rows,
        resources=resources,
    )
    if result.get("depthCapped"):
        payload["depthCapped"] = result["depthCapped"]
    return payload


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runs",nargs="+")
    parser.add_argument("--seed",type=int,required=True)
    parser.add_argument("--suite", help="Built-in benchmark suite name or path to expected suite JSON")
    parser.add_argument("--benchmarks-dir", type=Path, help="Override directory scanned for built-in suites")
    parser.add_argument("--nim","--nim-margin",type=float)
    parser.add_argument("--tol","--tie-tolerance",type=float,default=1e-12)
    parser.add_argument("--arms",default="A6,A9")
    parser.add_argument("--comparison",type=int,default=0)
    parser.add_argument("--comparison-b",type=int)
    parser.add_argument("--family","--primary-family",action="append",default=[],metavar="NAME=metric,metric")
    parser.add_argument("--families",type=Path)
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--metrics", help="Comma-separated subset of available metric names")
    selection.add_argument("--all-metrics", action="store_true", help="Show every paired metric in the terminal")
    parser.add_argument("--localization",help="Comma-separated metrics for NI only")
    parser.add_argument("--output", type=Path, help="Write analysis.json and analysis.md instead of a terminal table")
    parser.add_argument("--format", choices=("markdown", "json"), default="markdown",
                        help="Stdout output format when --output is not set (default: markdown)")
    parser.add_argument("--log-level", default="INFO", type=parse_log_level,
                        help="Logging verbosity on stderr (DEBUG, INFO, WARNING, ERROR)")
    args=parser.parse_args(argv)
    configure_cli_logging(args.log_level)
    started = time.perf_counter()
    logger.info("analyze_ablation started dirs=%s arms=%s comparisonA=%d comparisonB=%s",
                ", ".join(args.runs), args.arms, args.comparison, args.comparison_b)
    try:
        families=read_json(args.families.read_bytes()) if args.families else {}
        for item in args.family:
            name,values=item.split("=",1)
            require(name and name not in families,"Duplicate/empty family")
            families[name]=values.split(",")
        expected_suite = (resolve_suite_selector(args.suite, args.benchmarks_dir or BUILTIN_BENCHMARKS_DIR)
                          if args.suite else None)
        exports=verify(args.runs,True,expected_suite=expected_suite)
        data=paired(exports,args.arms,args.comparison,args.comparison_b)
        paired_queries = len(next(iter(data["pairs"].values()))) if data["pairs"] else 0
        logger.info("Paired dataset ready repos=%s pairedQueries=%d availableMetrics=%d bootstrapIterations=10000",
                    ",".join(data["provenance"].keys()), paired_queries, len(data["pairs"]))
        selected = args.metrics.split(",") if args.metrics else None
        localization = args.localization.split(",") if args.localization else None
        if selected is None:
            selected = (sorted(data["pairs"]) if args.all_metrics else
                        [key for key in HEADLINES if key in data["pairs"]]) if args.output is None else sorted(data["pairs"])
        require(selected, "No headline metrics available; try --all-metrics")
        # Hidden family members still contribute to the prespecified Holm correction in both modes.
        tested = list(dict.fromkeys(selected + [key for keys in families.values() for key in keys]))
        if not families:
            families = {"displayed": tested}
        if localization is None:
            localization = [k for k in tested if not k.startswith("ms.") and k not in COSTS
                            and k != "queryLatencyMs" and k not in LOSS_COUNT_METRICS
                            and k != "allEvidenceDepthCapped"]
        result = analyze(data, args.seed, families, args.nim, args.tol, tested, localization)
        result["settings"] = vars(args)
        for metric_name in selected[:4]:
            micro = result["metrics"][metric_name]["micro"]
            logger.info("Headline metric=%s n=%d baseline=%.5g candidate=%.5g delta=%+.4g p=%.4g verdict=%s",
                        metric_name, micro["n"], micro["A"], micro["B"], micro["mean"], micro["p"],
                        micro.get("verdict", "-"))
        for metric_name in selected:
            micro = result["metrics"][metric_name]["micro"]
            logger.debug("Metric detail=%s n=%d ci=[%.4g,%.4g] wlt=%d/%d/%d",
                         metric_name, micro["n"], micro["ci"][0], micro["ci"][1],
                         micro["wins"], micro["losses"], micro["ties"])
        if args.output is None:
            if args.format == "json":
                print(json.dumps(terminal_json_payload(result, selected), sort_keys=True, allow_nan=False))
            else:
                terminal(result, selected)
            elapsed_ms = (time.perf_counter() - started) * 1000.0
            logger.info("analyze_ablation completed mode=%s displayedMetrics=%d durationMs=%.1f",
                        args.format, len(selected), elapsed_ms)
            return
        args.output.mkdir(parents=True,exist_ok=True)
        (args.output/"analysis.json").write_text(json.dumps(result,indent=2,sort_keys=True,default=str,allow_nan=False)+"\n",encoding="utf8")
        (args.output/"analysis.md").write_text(markdown(result, selected),encoding="utf8")
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        logger.info("analyze_ablation completed mode=file outputDir=%s displayedMetrics=%d durationMs=%.1f",
                    args.output, len(selected), elapsed_ms)
    except (OSError,KeyError,ValueError,IndexError,TypeError,AttributeError) as exc:
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        logger.error("analyze_ablation failed durationMs=%.1f error=%s", elapsed_ms, exc)
        parser.error(str(exc))
    except Exception:
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        logger.exception("Unexpected error in analyze_ablation durationMs=%.1f", elapsed_ms)
        raise SystemExit(1) from None


if __name__=="__main__":
    main()
