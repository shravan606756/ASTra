"""Reference examples; the fixture deliberately does not call the code under test to fill summaries."""
import copy
import hashlib
import json
import math
import random
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

import analyze_ablation as aa
import power_analysis as power
import verify_manifests as vm


class NumericalTests(unittest.TestCase):
    def test_exact(self):
        self.assertEqual(aa.flip([1]*4, 6), .125)
        self.assertEqual(aa.flip([1,-1,2,-2], 6), 1)
        self.assertEqual(aa.flip([1,0,1,0], 6), .5)
        self.assertEqual(aa.flip([1]*16, 6, True), 1/65536)

    def test_randomization(self):
        d = [1.]*17
        self.assertEqual(aa.flip(d, 71), aa.flip(d, 71))
        self.assertGreaterEqual(aa.flip(d, 71), 1/100001)
        self.assertLess(aa.flip(d, 71), .001)

    def test_bootstrap(self):
        self.assertEqual(aa.bootstrap([2.]*7, 3), [2.,2.])
        self.assertEqual(aa.bootstrap([0,1], 6), [0,1])
        # For a 2-point sample the empirical bootstrap mean masses are .25/.5/.25.
        self.assertEqual(aa.bootstrap([-3,3], 4), [-3,3])

    def test_shift(self):
        draw = random.Random(42).gauss
        d = [draw(.2,.03) for _ in range(60)]
        lo,hi = aa.bootstrap(d, 9)
        self.assertEqual([lo,hi], aa.bootstrap(d,9))
        self.assertLess(lo,.2)
        self.assertGreater(hi,.2)
        self.assertAlmostEqual(hi-lo, 3.92*.03/math.sqrt(60), delta=.012)

    def test_holm(self):
        self.assertEqual(aa.holm([.9,.01,.6]), [1,.03,1])
        self.assertEqual(aa.holm([.021,.01,.02,.4]), [.06,.04,.06,.4])
        self.assertEqual(aa.holm([.1,.1]), [.2,.2])

    def test_non_inferiority(self):
        for shift,expected in [(0,"NON_INFERIOR"),(-.02,"INCONCLUSIVE"),(-.04,"INFERIOR")]:
            r = aa.compare({str(i):(0,shift) for i in range(6)}, 91, .02, 0, False)
            self.assertEqual(r["verdict"], expected)
            self.assertEqual(r["niP"], 1/64 if shift==0 else 1.)
        self.assertEqual(aa.compare({"a":(0,-1),"b":(0,1)},4,.02,0)["verdict"],"INCONCLUSIVE")

    def test_loqo(self):
        pairs = dict(S02=(0,1),Q18=(1,.2),X=(.4,.4))
        r = aa.compare(pairs,11)
        self.assertEqual(r["positive"], ["S02"])
        self.assertEqual(r["negative"][0], "Q18")
        self.assertTrue(r["loqo"]["S02"]["rankFlip"])
        self.assertEqual(r["loqo"]["S02"]["p"], 1.)
        self.assertTrue(aa.compare({str(i):(0,1) for i in range(6)},2)["loqo"]["0"]["significanceFlip"])

    def test_zero_denominator_and_ties(self):
        x = aa.compare({"r":(0,1e-13)},4)
        self.assertIsNone(x["relative"])
        self.assertEqual(x["ties"],1)
        self.assertFalse(x.get("loqo"))

    def test_repo_weights(self):
        table = aa.aggregate({"A/0":(0,1),"B/0":(1,0),"C/0":(0,1),"C/1":(0,1)},3,None,1e-12)
        self.assertAlmostEqual(table["macro"]["mean"],1/3)
        self.assertEqual(table["micro"]["mean"],.5)
        self.assertAlmostEqual(table["agreement"],2/3)
        self.assertEqual(table["loro"]["C"]["micro"]["mean"],0)
        self.assertEqual(table["loro"]["B"]["macro"]["mean"],1)
        self.assertAlmostEqual(table["loro"]["A"]["micro"]["mean"],1/3)

    def test_t_reference_and_power(self):
        self.assertAlmostEqual(power.t_quantile(.975,1),12.706205,places=5)
        self.assertAlmostEqual(power.t_quantile(.975,9),2.262157,places=5)
        self.assertEqual(power.size(1,1,1),8)
        self.assertEqual(power.size(1,1,1,True),10)
        self.assertGreater(power.size(.2,.4,5,True),power.size(.2,.4,1,True))
        with self.assertRaises(ValueError):
            power.size(0,1)

    def test_quantiles(self):
        r = aa.percentiles([10,30,40,20])
        self.assertTrue(r["smallN"])
        self.assertEqual(list(r["nearestRank"].values()),[20,40,40])
        for x,y in zip(r["linear"].values(), [25,38.5,39.7]):
            self.assertAlmostEqual(x,y)
        self.assertFalse(aa.percentiles(range(100))["smallN"])


# Independent export fixture. Two arms, two complete rotations, one success per slot.
# Candidate 1 is an anchor, 2 an answer. Both executions of a query are identical.
def sample(arm):
    graph = arm == "A9"
    ids = [1,2] if graph else [1]
    answers = [2] if graph else []
    delay = 12 if graph else 10
    score = dict(evidenceIds=ids,answerIds=answers,requiredEvidenceGroupCoverage=float(graph),
                 completePathSuccess=graph,edgePrecision=float(graph),edgeRecall=float(graph),allGroupsHit=graph)
    times = dict(dense=1,sparse=2,rrf=1,parent=0,callSite=0,graphTraversal=int(graph),
                 graphHydration=int(graph),admission=0,promptAssembly=1,rerank=2,fusionRerank=3,endToEnd=delay)
    plan = dict(targets=["A"],clauses=[dict(anchors=["A"],relation="CALLERS",direction="INCOMING")])
    obs = dict(returnedDepth=len(ids),requestedDepth=50,rawPoolSize=2,candidateCount=2,candidateCap=75,
               rerankPairCount=0,rerankMs=2,deliveredCharacters=40,estimatedTokens=10,
               contextCharacters=8,estimatedContextTokens=2,requestedHops=2*graph,requestedTier=2*graph,
               effectiveHops=2*graph,effectiveTier=2*graph,effectiveCandidateLimit=30*graph,effectiveVisitLimit=60*graph,
               effectivePolicy=None,expectedPlan=plan,predictedPlan=plan,planCorrect=True,
               preHydrationAnswerIds=answers,postHydrationAnswerIds=answers,
               preHydrationGraphRecall=float(graph),postHydrationGraphRecall=float(graph),
               postFusionRerankRecall=float(graph),fusionRerankEvidenceLoss=[],fusionInput=score,
               candidates=score,ranked=score,delivered=score,candidateVsRankedVsDelivered={
                   str(i):dict(candidate=i in ids,ranked=i in ids,delivered=i in ids) for i in (1,2)},
               latencyMs=times,usedHeapBytes=80,sampledPeakHeapBytes=100,estimatedGraphCacheBytes=50*graph,
               cachedSnapshots=int(graph),oversizedSnapshot=False,candidateToRankingLoss=[],graphToRankingLoss=[])
    cuts = {str(k):dict(hitRate=1.,recall=len(ids)/2,precision=len(ids)/k,reciprocalRank=1.,
                         ndcg=1. if graph else 1/(1+1/math.log2(3)),averagePrecision=len(ids)/2,
                         answerHitRate=float(graph),answerReciprocalRank=.5*graph,
                         answerNdcg=graph/math.log2(3),anchorOnlyMrr=1.) for k in (3,5,10,20,25,50)}
    q = dict(cutoffMetrics=cuts,reciprocalRank=1.,averagePrecision=len(ids)/2,contextPrecision=1.,
             contextRecall=len(ids)/2,suppliedSpanFraction=len(ids)/2,suppliedAllEvidenceHit=float(graph),
             allEvidenceHit=float(graph),edgePrecision=float(graph),edgeRecall=float(graph),signatureOnlyMatchedCount=0)
    row = dict(queryId="S02",query="Who calls A?",category="Structural",expectedIntent="RELATIONSHIP",
               classifiedIntent="RELATIONSHIP",intentMatch=True,hasGroundTruth=True,status="SUCCESS",
               graphStatus="COHERENT" if graph else "DISABLED",qualityMetrics=q,
               operationalMetrics=dict(totalLatencyMs=delay,embeddingLatencyMs=0,vectorSearchLatencyMs=6,
                   rerankingLatencyMs=2,retrievedChunkCount=len(ids),candidateCount=2),
               retrievedChunks=[],returnedDepth=len(ids),promptTokens=10,observation=obs)
    aggregate = {k:{name:round(val,4) for name,val in values.items()} for k,values in cuts.items()}
    summary = dict(recallAt5=len(ids)/2,recallAt10=len(ids)/2,recallAt20=len(ids)/2,mrr=1.,
                   ndcgAt10=aggregate["10"]["ndcg"],suppliedSpanFraction=len(ids)/2,
                   allEvidenceHitRate=float(graph),suppliedAllEvidenceHitRate=float(graph),
                   contextPrecision=1.,edgePrecision=float(graph),edgeRecall=float(graph),
                   faithfulness=None,citationPrecision=None,citationRecall=None,p50LatencyMs=delay,p95LatencyMs=delay,
                   totalPromptTokens=20,avgPromptTokens=10.,indexTimeMs=0,peakHeapBytes=0,
                   signatureOnlyMatchedCount=0,citationCorrectness=None,map=len(ids)/2,cutoffMetrics=aggregate)
    return dict(arm=arm,metrics=summary,queryResults=[row,copy.deepcopy(row)],
                stageLatencyMs={k:dict(p50=v,p95=v,p99=v) for k,v in times.items()},
                memoryHighWater=dict(sampledHeapBytes=100,estimatedGraphCacheBytes=50*graph),
                failuresAndFallbacks=dict(failedQueries=0,timeoutQueries=0,failedGenerations=0,
                degradedDenseFallbacks=0,degradedSparseFallbacks=0,graphFallbacks=0,rerankerFallbacks=0,
                skippedCitations=0,graphNotRunCount=0))


def fixture():
    repo = "example"
    pin = dict(repositoryId=repo,commitSha="a"*40,sparseGenerationId="g1",callSitesGenerationId="c2",
               graphGenerationId="g2",enrichmentStatus="READY")
    inv = dict(repositoryId=repo,indexedContentDigest="c"*64,rerankingStrategy="heuristic",finalTopK=50,
               maxContextDocuments=10,maxContextSize=10000,reservedResponseSize=0,sourceRoot=None,
               sourceRevision=pin["commitSha"],embeddingModel="unit",generationModel=None,judgeSettings=None,
               warmColdState="WARM",indexTimeMs=0,peakHeapBytes=0,evaluateGeneration=False)
    opts = dict(cycles=1,seed=83,candidateCap=75,fixedTraversal=True,productionDepth=False,scoringMode="STRUCTURED")
    policies = {}
    results = [sample("A6"),sample("A9")]
    for arm in results:
        name = arm["arm"]
        settings = {k:v for k,v in inv.items() if k!="repositoryId"}
        arm["pinnedMetadata"] = dict(settings,armId=name,armDescription=name,policyChecksum="d"*64,
                                    revisionStatus=None,hardware={},generationModel=None)
        policies[name] = dict(settings,arm=name,graphEnabled=name=="A9",heuristicRankingMode="STRUCTURED",
                              fixedTraversal=True,productionDepth=False,candidateCap=75,strategy="HYBRID")
    order = [dict(armId=arm,queryId="S02",executionIndex=i,rawLatencyMs=12 if arm=="A9" else 10)
             for i,arm in enumerate(("A6","A9","A9","A6"))]
    report = dict(suiteName="unit",repositoryId=repo,invariants=inv,executionOrder=order,
                  armResults=results,tier3ComparisonStatus=None,graphExclusiveAnswers=[
                      dict(queryId="S02",sampleIndex=i,baseline="A6",candidates=[2],ranked=[2],delivered=[2])
                      for i in range(2)])
    entry = dict(report="queries-0.json",invariants=inv,options=opts,policies=policies,executionOrder=order)
    manifest = dict(astraGitSha="b"*40,dirtyTree=False,datasetSha256="e"*64,datasetVersion="2.1.0",
                    suiteName="unit",before=pin,after=copy.deepcopy(pin),generationsEqual=True,
                    comparisons=[entry],request=dict(repositoryId=repo,cacheMode="WARM",cycles=1,seed=83,
                        topK=50,contextCharacters=10000,contextDocuments=10,candidateCap=75,arms="A6,A9"))
    return manifest,report


def save(root,manifest,report):
    root.mkdir(exist_ok=True)
    raw = json.dumps(report).encode()
    (root/"queries-0.json").write_bytes(raw)
    manifest["comparisons"][0]["fileSha256"] = hashlib.sha256(raw).hexdigest()
    (root/"experiment-manifest.json").write_text(json.dumps(manifest))


class Contract(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.manifest,self.report = fixture()
        save(self.root,self.manifest,self.report)

    def run_cli(self, program, *options):
        args = [sys.executable, str(ROOT / (program + ".py"))]
        if program != "power_analysis":
            args.append(str(self.root))
        else:
            args.extend(["--delta", "0.1", "--sd", "0.3", "--m", "2"])
        return subprocess.run([*args, "--seed", "7", *options], cwd=self.root, capture_output=True, text=True)

    def test_terminal_defaults_leave_tree_untouched(self):
        def snapshot():
            return {f.relative_to(self.root): f.read_bytes() if f.is_file() else None
                    for f in self.root.rglob("*")}
        before = snapshot()
        for program, heading in [("verify_manifests", "PASS"), ("analyze_ablation", "95%"),
                                 ("power_analysis", "Paired t")]:
            with self.subTest(program=program):
                run = self.run_cli(program)
                self.assertEqual(run.returncode, 0, run.stderr)
                self.assertEqual(snapshot(), before)
                self.assertIn(heading, run.stdout)
                self.assertNotIn("observationMeans", run.stdout)
                self.assertNotIn("{", run.stdout)
                if program == "verify_manifests":
                    for item in ["example", "a"*40, "g1", "c2", "g2", self.manifest["datasetSha256"],
                                 "Comparisons: 1", "A6", "A9"]:
                        self.assertIn(item, run.stdout)
                if program == "analyze_ablation":
                    for item in (*aa.HEADLINES, "Holm", "W/L/T", "p50/p95", "MiB"):
                        self.assertIn(item, run.stdout)
                    self.assertNotIn("precision@50", run.stdout)

    def test_verify_json_modes_and_failure(self):
        verbose = self.run_cli("verify_manifests", "--verbose")
        self.assertEqual(verbose.returncode, 0, verbose.stderr)
        full = json.loads(verbose.stdout)
        self.assertIn("observationMeans", full["verified"][0])
        output = self.root / "verification.json"
        result = self.run_cli("verify_manifests", "--output", str(output))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(output.read_text()), full)
        with (self.root / "queries-0.json").open("ab") as f:
            f.write(b" ")
        failure = self.run_cli("verify_manifests")
        self.assertNotEqual(failure.returncode, 0)
        self.assertIn("FAIL", failure.stdout)
        self.assertNotIn("Traceback", failure.stderr)

    def test_metric_display_preserves_holm_family(self):
        subset = self.run_cli("analyze_ablation", "--metrics", "recall@10",
                              "--family", "test=recall@10,mrr", "--nim", ".02")
        self.assertEqual(subset.returncode, 0, subset.stderr)
        self.assertIn("| recall@10 |", subset.stdout)
        self.assertNotIn("| mrr |", subset.stdout)
        self.assertIn("INCONCLUSIVE", subset.stdout)
        full = self.run_cli("analyze_ablation", "--all-metrics")
        self.assertEqual(full.returncode, 0, full.stderr)
        self.assertIn("| precision@50 |", full.stdout)

    def test_power_single_file(self):
        for ext in ("md", "json"):
            path = self.root / ext / ("pilot." + ext)
            run = self.run_cli("power_analysis", "--output", str(path))
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual(list(path.parent.iterdir()), [path])
            if ext == "md":
                self.assertIn("Paired t", path.read_text())
            else:
                self.assertEqual(json.loads(path.read_text())["seed"], 7)

    def test_round_trip(self):
        out = self.root/"out"
        for program,extra in [("verify_manifests",[]),("analyze_ablation",[
                "--output",str(out),"--metrics","answerHitRate@5,recall@10,mrr",
                "--family","primary=answerHitRate@5,recall@10,mrr"])]:
            cmd = [sys.executable,"-B",str(ROOT/(program+".py")),str(self.root),"--seed","7",*extra]
            run = subprocess.run(cmd,capture_output=True,text=True)
            self.assertEqual(run.returncode,0,run.stderr)
        r = json.loads((out/"analysis.json").read_text())
        self.assertEqual(r["seed"],7)
        self.assertEqual({f.name for f in out.iterdir()}, {"analysis.md", "analysis.json"})
        self.assertIn("recall@10", (out/"analysis.md").read_text())
        table = r["metrics"]["recall@10"]["micro"]
        self.assertEqual(table["holm"]["primary"],1.)
        self.assertEqual(table["n"],1)
        self.assertEqual(r["exclusive"]["example"]["totals"]["ranked.BOnly"],2)
        self.assertEqual(table["incrementalCost"]["ms.endToEnd"]["perUnit"],4)

    def test_pair(self):
        result = aa.paired(vm.verify([self.root]),"A9,A6")
        self.assertEqual(result["pairs"]["ranked.requiredEvidenceGroupCoverage"]["example/S02"],(1,0))
        self.assertEqual(result["exclusive"]["example"]["totals"]["delivered.AOnly"],2)
        self.assertEqual(result["pairs"]["ranked.completePathSuccess"]["example/S02"],(1,0))

    def test_provenance(self):
        for key in ("astraGitSha","datasetSha256","sparseGenerationId","callSitesGenerationId",
                    "graphGenerationId","commitSha"):
            with self.subTest(key=key):
                m,r=fixture()
                if key in m:
                    m[key]="f"*len(m[key])
                else:
                    m["before"][key]="f"*len(m["before"][key])
                    m["after"][key]=m["before"][key]
                save(self.root/"other",m,r)
                with self.assertRaises(ValueError):
                    vm.verify([self.root,self.root/"other"])

    def test_metric_tamper(self):
        for key in ("mrr","map","suppliedSpanFraction","avgPromptTokens","edgeRecall","p95LatencyMs",
                    "contextPrecision","ndcgAt10","anchorOnlyMrr","answerReciprocalRank"):
            with self.subTest(key=key):
                m,r=fixture()
                metrics=r["armResults"][0]["metrics"]
                if key in vm.FIELDS:
                    metrics=metrics["cutoffMetrics"]["50"]
                metrics[key]+=1e-5
                save(self.root,m,r)
                with self.assertRaises(ValueError):
                    vm.verify([self.root])

    def test_invalid_budget(self):
        self.report["armResults"][0]["queryResults"][0]["observation"]["candidateCap"] += 1
        save(self.root,self.manifest,self.report)
        with self.assertRaises(ValueError):
            vm.verify([self.root])

    def test_digest(self):
        with (self.root/"queries-0.json").open("ab") as f:
            f.write(b" ")
        with self.assertRaises(ValueError):
            vm.verify([self.root])

    def test_latency_tamper(self):
        self.report["armResults"][0]["stageLatencyMs"]["dense"]["p99"] += 1e-5
        save(self.root,self.manifest,self.report)
        with self.assertRaises(ValueError):
            vm.verify([self.root])

    def test_file_mode_excludes_costs_from_default_ni_and_preserves_holm_family(self):
        out = self.root / "out-subset"
        run = self.run_cli("analyze_ablation", "--output", str(out),
                           "--metrics", "recall@10,ms.endToEnd",
                           "--family", "test=recall@10,mrr", "--nim", ".02")
        self.assertEqual(run.returncode, 0, run.stderr)
        data = json.loads((out / "analysis.json").read_text())
        self.assertIn("verdict", data["metrics"]["recall@10"]["micro"])
        self.assertNotIn("verdict", data["metrics"]["ms.endToEnd"]["micro"])
        self.assertEqual(data["metrics"]["recall@10"]["micro"]["holm"]["test"], 1.0)
        self.assertIn("mrr", data["metrics"])
        md = (out / "analysis.md").read_text()
        self.assertIn("|recall@10|", md)
        self.assertIn("|ms.endToEnd|", md)
        self.assertNotIn("|mrr|", md)

        out_all = self.root / "out-all"
        run_all = self.run_cli("analyze_ablation", "--output", str(out_all), "--nim", ".02")
        self.assertEqual(run_all.returncode, 0, run_all.stderr)
        all_data = json.loads((out_all / "analysis.json").read_text())
        self.assertIn("verdict", all_data["metrics"]["recall@10"]["micro"])
        self.assertNotIn("verdict", all_data["metrics"]["ms.endToEnd"]["micro"])
        self.assertNotIn("verdict", all_data["metrics"]["sampledPeakHeapBytes"]["micro"])
        self.assertNotIn("verdict", all_data["metrics"]["queryLatencyMs"]["micro"])

    def test_failed_row_zeros_quality_but_retains_latency(self):
        m, r = fixture()
        row = copy.deepcopy(r["armResults"][0]["queryResults"][0])
        row["status"] = "FAILED"
        row["operationalMetrics"]["totalLatencyMs"] = 77
        metrics = vm.query_metrics(row)
        self.assertEqual(metrics["queryLatencyMs"], 77.0)
        self.assertEqual(metrics["recall@10"], 0.0)
        self.assertEqual(metrics["mrr"], 0.0)
        perf = aa.performance([row])
        self.assertEqual(perf["queryLatencyMs"]["mean"], 77.0)
        self.assertEqual(perf["queryLatencyMs"]["peak"], 77.0)

    def test_pooled_runs_reject_heterogeneous_options(self):
        for dim, mutated in [("scoringMode", "LEGACY"), ("fixedTraversal", False), ("productionDepth", True)]:
            with self.subTest(dim=dim):
                m2, r2 = fixture()
                for obj in (m2["before"], m2["after"], m2["comparisons"][0]["invariants"], m2["request"], r2["invariants"]):
                    obj["repositoryId"] = "second"
                r2["repositoryId"] = "second"
                m2["comparisons"][0]["options"][dim] = mutated
                for arm_name, pol in m2["comparisons"][0]["policies"].items():
                    key = "heuristicRankingMode" if dim == "scoringMode" else dim
                    pol[key] = mutated
                dir2 = self.root / f"run-{dim}"
                save(dir2, m2, r2)
                runs = vm.verify([self.root, dir2], multi=True)
                with self.assertRaises(ValueError):
                    aa.paired(runs, "A6,A9")

    def test_structured_stderr_logging_and_log_levels_preserve_stdout_contract(self):
        # 1. Default INFO logs structured lifecycle milestones to stderr while stdout stays clean
        verify_info = self.run_cli("verify_manifests", "--verbose")
        self.assertEqual(verify_info.returncode, 0, verify_info.stderr)
        parsed = json.loads(verify_info.stdout)
        self.assertEqual(len(parsed["verified"]), 1)
        self.assertIn("INFO [verify_manifests]", verify_info.stderr)
        self.assertIn("durationMs=", verify_info.stderr)

        analyze_debug = self.run_cli("analyze_ablation", "--log-level", "DEBUG")
        self.assertEqual(analyze_debug.returncode, 0, analyze_debug.stderr)
        self.assertIn("Paired analysis:", analyze_debug.stdout)
        self.assertIn("DEBUG [analyze_ablation]", analyze_debug.stderr)
        self.assertIn("bootstrapIterations=10000", analyze_debug.stderr)

        power_debug = self.run_cli("power_analysis", "--log-level", "debug")
        self.assertEqual(power_debug.returncode, 0, power_debug.stderr)
        self.assertIn("|Nominal|", power_debug.stdout)
        self.assertIn("DEBUG [power_analysis]", power_debug.stderr)

        # 2. --log-level ERROR suppresses INFO/DEBUG on stderr while computing identical output
        for script in ("verify_manifests", "analyze_ablation", "power_analysis"):
            with self.subTest(script=script):
                err_run = self.run_cli(script, "--log-level", "ERROR")
                self.assertEqual(err_run.returncode, 0, err_run.stderr)
                self.assertEqual(err_run.stderr.strip(), "")

        # 3. Invalid --log-level fails cleanly
        bad_level = self.run_cli("verify_manifests", "--log-level", "TRACE")
        self.assertNotEqual(bad_level.returncode, 0)

    def test_format_json_outputs_required_schemas_and_preserves_markdown_default(self):
        verify_json = self.run_cli("verify_manifests", "--format", "json")
        self.assertEqual(verify_json.returncode, 0, verify_json.stderr)
        v_obj = json.loads(verify_json.stdout)
        self.assertEqual(v_obj["status"], "PASS")
        self.assertGreaterEqual(v_obj["durationMs"], 0.0)
        for key in ("manifests", "comparisons", "queryRows", "repository", "commit",
                    "sparseGeneration", "callSiteGeneration", "graphGeneration",
                    "datasetSha256", "verifiedArms", "errors"):
            self.assertIn(key, v_obj)
        self.assertEqual(v_obj["verifiedArms"], ["A6", "A9"])
        self.assertEqual(v_obj["errors"], [])

        analyze_json = self.run_cli("analyze_ablation", "--format", "json", "--nim", "0.02")
        self.assertEqual(analyze_json.returncode, 0, analyze_json.stderr)
        a_obj = json.loads(analyze_json.stdout)
        for key in ("armA", "armB", "seed", "repos", "pairedQueries", "holmScope", "metrics", "resources"):
            self.assertIn(key, a_obj)
        self.assertEqual(a_obj["armA"], "A6")
        self.assertEqual(a_obj["armB"], "A9")
        self.assertEqual(a_obj["repos"], ["example"])
        self.assertTrue(len(a_obj["metrics"]) > 0)
        first_metric = a_obj["metrics"][0]
        for key in ("metric", "n", "baseline", "candidate", "delta", "wins", "losses", "ties",
                    "signFlipP", "holmP", "ciLow", "ciHigh", "niVerdict", "lowerIsBetter"):
            self.assertIn(key, first_metric)
        self.assertTrue(any(m["lowerIsBetter"] for m in a_obj["metrics"]))
        self.assertTrue(len(a_obj["resources"]) == 2)
        for key in ("repo", "arm", "p50Ms", "p95Ms", "heapMiB", "graphCacheMiB"):
            self.assertIn(key, a_obj["resources"][0])
        self.assertIn("INFO [analyze_ablation]", analyze_json.stderr)

        power_json = self.run_cli("power_analysis", "--format", "json")
        self.assertEqual(power_json.returncode, 0, power_json.stderr)
        p_obj = json.loads(power_json.stdout)
        for key in ("metric", "seed", "n", "meanDelta", "sampleSd", "targetPower", "tests"):
            self.assertIn(key, p_obj)
        self.assertEqual(len(p_obj["tests"]), 2)
        for key in ("test", "alpha", "normalN", "pairedTN"):
            self.assertIn(key, p_obj["tests"][0])

        # Default markdown output matches explicit --format markdown
        default_analyze = self.run_cli("analyze_ablation")
        explicit_analyze = self.run_cli("analyze_ablation", "--format", "markdown")
        self.assertEqual(default_analyze.stdout, explicit_analyze.stdout)
        self.assertEqual(default_analyze.returncode, 0)

    def test_verify_reconstructs_nonzero_fallbacks_and_rejects_mismatches(self):
        m, r = fixture()
        obs0 = r["armResults"][0]["queryResults"][0]["observation"]
        obs0["degradedDenseFallback"] = True
        obs0["rerankerFallback"] = True
        fails = r["armResults"][0]["failuresAndFallbacks"]
        fails["degradedDenseFallbacks"] = 1
        fails["rerankerFallbacks"] = 1
        save(self.root, m, r)
        runs = vm.verify([self.root])
        self.assertEqual(len(runs), 1)

        # Mismatched count (aggregate says 2 while only 1 query flagged) must fail verification
        fails["degradedDenseFallbacks"] = 2
        save(self.root, m, r)
        with self.assertRaises(ValueError):
            vm.verify([self.root])

    def test_multi_family_holm_failed_latency_and_multi_repo_verify_json(self):
        # 1. Multi-family Holm preserves holmByFamily without collapsing holmP to min()
        multi_fam = self.run_cli("analyze_ablation", "--format", "json",
                                 "--metrics", "answerReciprocalRank@10",
                                 "--family", "f1=answerReciprocalRank@10,mrr",
                                 "--family", "f2=answerReciprocalRank@10")
        self.assertEqual(multi_fam.returncode, 0, multi_fam.stderr)
        multi_obj = json.loads(multi_fam.stdout)
        row = multi_obj["metrics"][0]
        self.assertIsNone(row["holmP"])
        self.assertEqual(set(row["holmByFamily"].keys()), {"f1", "f2"})

        # 2. Failed query latency (77 ms) is included alongside success latency (10 ms) in resource percentiles
        m, r = fixture()
        for arm_res in r["armResults"]:
            arm_res["queryResults"][1]["status"] = "FAILED"
            arm_res["queryResults"][1]["operationalMetrics"]["totalLatencyMs"] = 77 if arm_res["arm"] == "A6" else 88
            arm_res["failuresAndFallbacks"]["failedQueries"] = 1
            rec = vm.reconstruct(arm_res["queryResults"], r["invariants"])
            arm_res["stageLatencyMs"] = rec["stageLatencyMs"]
            arm_res["memoryHighWater"] = rec["memoryHighWater"]
            for key, val in rec["metrics"].items():
                if key in arm_res["metrics"]:
                    arm_res["metrics"][key] = val
        fail_dir = self.root / "with-failure"
        save(fail_dir, m, r)
        lat_run = subprocess.run(
            [sys.executable, "-B", str(ROOT / "analyze_ablation.py"), str(fail_dir),
             "--seed", "7", "--format", "json"],
            capture_output=True, text=True)
        self.assertEqual(lat_run.returncode, 0, lat_run.stderr)
        lat_obj = json.loads(lat_run.stdout)
        res_a6 = next(x for x in lat_obj["resources"] if x["arm"] == "A6")
        self.assertEqual(res_a6["p95Ms"], 77.0)

        # 3. Multi-repo verify --format json clears single-repo fields and populates manifestDetails
        m2, r2 = fixture()
        for obj in (m2["before"], m2["after"], m2["comparisons"][0]["invariants"], m2["request"], r2["invariants"]):
            obj["repositoryId"] = "second"
        r2["repositoryId"] = "second"
        m2["before"]["commitSha"] = "b" * 40
        m2["after"]["commitSha"] = "b" * 40
        m2["comparisons"][0]["invariants"]["sourceRevision"] = "b" * 40
        for arm_res in r2["armResults"]:
            arm_res["pinnedMetadata"]["sourceRevision"] = "b" * 40
        m2["datasetSha256"] = "f" * 64
        dir2 = self.root / "repo2"
        save(dir2, m2, r2)
        multi_verify = subprocess.run(
            [sys.executable, "-B", str(ROOT / "verify_manifests.py"), str(self.root), str(dir2),
             "--seed", "7", "--multi-repo", "--format", "json"],
            capture_output=True, text=True)
        self.assertEqual(multi_verify.returncode, 0, multi_verify.stderr)
        mv = json.loads(multi_verify.stdout)
        self.assertEqual(mv["repository"], "example, second")
        self.assertIsNone(mv["commit"])
        self.assertIsNone(mv["datasetSha256"])
        self.assertEqual(len(mv["manifestDetails"]), 2)
        self.assertEqual([d["repository"] for d in mv["manifestDetails"]], ["example", "second"])
        self.assertEqual(mv["manifestDetails"][1]["commit"], "b" * 40)

    def test_verify_threshold_parity_and_legacy_rank_only_consistency(self):
        # 1. Valid manifest with A6/A9 sharing baseline threshold 0.45 and A10 relaxed to 0.1959
        m, r = fixture()
        a10 = sample("A10")
        settings = {k: v for k, v in r["invariants"].items() if k != "repositoryId"}
        a10["pinnedMetadata"] = dict(
            settings, armId="A10", armDescription="A10", policyChecksum="d" * 64,
            revisionStatus=None, hardware={}, generationModel=None,
            graphMinScoreThreshold=0.1959, legacyRankOnly=False,
        )
        r["armResults"].append(a10)
        for arm_res in r["armResults"]:
            base_row = arm_res["queryResults"][0]
            arm_res["queryResults"] = [copy.deepcopy(base_row) for _ in range(3)]
            rec = vm.reconstruct(arm_res["queryResults"], r["invariants"])
            arm_res["stageLatencyMs"] = rec["stageLatencyMs"]
            arm_res["memoryHighWater"] = rec["memoryHighWater"]
            for key, val in rec["metrics"].items():
                if key in arm_res["metrics"]:
                    arm_res["metrics"][key] = val
            name = arm_res["arm"]
            if name != "A10":
                arm_res["pinnedMetadata"]["graphMinScoreThreshold"] = 0.45
                arm_res["pinnedMetadata"]["legacyRankOnly"] = False
        r["graphExclusiveAnswers"].append(
            dict(queryId="S02", sampleIndex=2, baseline="A6", candidates=[2], ranked=[2], delivered=[2])
        )
        pols = m["comparisons"][0]["policies"]
        for name, pol in pols.items():
            pol["graphMaxTier"] = 2 if name == "A9" else 1
            pol["graphMinScoreThreshold"] = 0.45
            pol["legacyRankOnly"] = False
        pols["A10"] = dict(
            settings, arm="A10", graphEnabled=True, graphMaxTier=3,
            graphMinScoreThreshold=0.1959, legacyRankOnly=False,
            heuristicRankingMode="STRUCTURED", fixedTraversal=True,
            productionDepth=False, candidateCap=75, strategy="HYBRID",
        )
        m["comparisons"][0]["options"]["legacyRankOnly"] = False
        order = [dict(armId=arm, queryId="S02", executionIndex=i, rawLatencyMs=10)
                 for i, arm in enumerate(("A6", "A9", "A10", "A9", "A10", "A6", "A10", "A6", "A9"))]
        m["comparisons"][0]["executionOrder"] = order
        r["executionOrder"] = order
        save(self.root / "tier3-ok", m, r)
        self.assertEqual(len(vm.verify([self.root / "tier3-ok"])), 1)

        # 2. Non-Tier-3 threshold drift (A9 lowered to match A10) must fail
        m_bad, r_bad = copy.deepcopy(m), copy.deepcopy(r)
        r_bad["armResults"][1]["pinnedMetadata"]["graphMinScoreThreshold"] = 0.1959
        m_bad["comparisons"][0]["policies"]["A9"]["graphMinScoreThreshold"] = 0.1959
        save(self.root / "tier3-bleed", m_bad, r_bad)
        with self.assertRaises(ValueError):
            vm.verify([self.root / "tier3-bleed"])

        # 3. Tier-3 threshold exceeding non-Tier-3 threshold must fail
        m_high, r_high = copy.deepcopy(m), copy.deepcopy(r)
        r_high["armResults"][2]["pinnedMetadata"]["graphMinScoreThreshold"] = 0.50
        m_high["comparisons"][0]["policies"]["A10"]["graphMinScoreThreshold"] = 0.50
        save(self.root / "tier3-high", m_high, r_high)
        with self.assertRaises(ValueError):
            vm.verify([self.root / "tier3-high"])

        # 4. STRUCTURED comparison with legacyRankOnly=True in pinnedMetadata must fail
        m_ro, r_ro = copy.deepcopy(m), copy.deepcopy(r)
        r_ro["armResults"][0]["pinnedMetadata"]["legacyRankOnly"] = True
        m_ro["comparisons"][0]["policies"]["A6"]["legacyRankOnly"] = True
        save(self.root / "ro-mismatch", m_ro, r_ro)
        with self.assertRaises(ValueError):
            vm.verify([self.root / "ro-mismatch"])

    def test_decomposed_losses_depth_cap_and_counters_new_and_legacy(self):
        # Legacy manifest omitting all Slice 2 fields stays valid with no depthCapped section
        legacy_data = aa.paired(vm.verify([self.root]), "A6,A9")
        self.assertNotIn("depthCapped", legacy_data)
        legacy_run = self.run_cli("analyze_ablation")
        self.assertEqual(legacy_run.returncode, 0, legacy_run.stderr)
        self.assertNotIn("Depth-capped queries", legacy_run.stdout)

        # New-format manifest with decomposed losses, allEvidenceDepthCapped, executionPath, and counters
        m, r = fixture()
        for arm_res in r["armResults"]:
            is_graph = arm_res["arm"] == "A9"
            for row in arm_res["queryResults"]:
                obs = row["observation"]
                obs["preHydrationAnswerIds"] = [2, 5] if is_graph else []
                obs["postHydrationAnswerIds"] = [2, 4] if is_graph else []
                obs["fusionInput"] = copy.deepcopy(obs["fusionInput"])
                obs["candidates"] = copy.deepcopy(obs["candidates"])
                obs["ranked"] = copy.deepcopy(obs["ranked"])
                obs["delivered"] = copy.deepcopy(obs["delivered"])
                obs["candidates"]["evidenceIds"] = [1, 2, 3] if is_graph else [1]
                obs["candidates"]["answerIds"] = [2, 3] if is_graph else []
                obs["ranked"]["evidenceIds"] = [1, 2] if is_graph else [1]
                obs["ranked"]["answerIds"] = [2] if is_graph else []
                obs["delivered"]["evidenceIds"] = [1] if is_graph else [1]
                obs["delivered"]["answerIds"] = []
                obs["candidateVsRankedVsDelivered"] = {
                    str(i): dict(
                        candidate=i in obs["candidates"]["evidenceIds"],
                        ranked=i in obs["ranked"]["evidenceIds"],
                        delivered=i in obs["delivered"]["evidenceIds"],
                    )
                    for i in (1, 2, 3)
                }
                obs["returnedDepth"] = len(obs["ranked"]["evidenceIds"])
                row["returnedDepth"] = obs["returnedDepth"]
                obs["candidateToRankingLoss"] = [3] if is_graph else []
                obs["graphToRankingLoss"] = [4] if is_graph else []
                obs["fusionRerankEvidenceLoss"] = [3, 4] if is_graph else []
                obs["graphHydrationLoss"] = [5] if is_graph else []
                obs["graphAdmissionLoss"] = [4] if is_graph else []
                obs["graphRerankingLoss"] = []
                obs["graphDeliveryLoss"] = [2] if is_graph else []
                obs["allEvidenceDepthCapped"] = len(obs["candidateVsRankedVsDelivered"]) > obs["returnedDepth"]
                obs["executionPath"] = "SNAPSHOT" if is_graph else "NONE"
                obs["graphTraversalCounters"] = dict(
                    intendedSeeds=2 if is_graph else 0,
                    resolvedSeeds=1 if is_graph else 0,
                    ambiguousSeeds=1 if is_graph else 0,
                    missingSeeds=0,
                    prunedByThreshold=3 if is_graph else 0,
                    prunedByFanOut=1 if is_graph else 0,
                    prunedByVisitCap=0,
                    prunedByCandidateCap=0,
                )
                obs["hydrationMissCounters"] = dict(
                    missingUuid=0, missingDocument=1 if is_graph else 0,
                    generationMismatch=0, testProdFiltered=0,
                )
                obs["structuralAdmissionCounters"] = dict(
                    rejectedUnverifiedMode=0, rejectedMethodRef=1 if is_graph else 0,
                    rejectedUncorroboratedTier2=0, rejectedAnchorMismatch=0,
                    rejectedUncertainPlan=0, rejectedAdmissionCap=0,
                )
                # Keep pre-existing required consistency flags intact
                for stage in ("fusionInput", "candidates", "ranked", "delivered"):
                    obs[stage]["allGroupsHit"] = obs[stage]["requiredEvidenceGroupCoverage"] == 1
        r["graphExclusiveAnswers"] = [
            dict(queryId="S02", sampleIndex=i, baseline="A6", candidates=[2, 3], ranked=[2], delivered=[])
            for i in range(2)
        ]
        new_dir = self.root / "slice2-ok"
        save(new_dir, m, r)
        verified = vm.verify([new_dir])
        paired_data = aa.paired(verified, "A6,A9")
        self.assertEqual(paired_data["depthCapped"]["example"]["A"], dict(capped=2, total=2))
        self.assertEqual(paired_data["depthCapped"]["example"]["B"], dict(capped=2, total=2))
        self.assertEqual(paired_data["pairs"]["graphHydrationLoss.count"]["example/S02"], (0.0, 1.0))
        self.assertEqual(paired_data["pairs"]["graphAdmissionLoss.count"]["example/S02"], (0.0, 1.0))
        self.assertEqual(paired_data["pairs"]["graphRerankingLoss.count"]["example/S02"], (0.0, 0.0))
        self.assertEqual(paired_data["pairs"]["graphDeliveryLoss.count"]["example/S02"], (0.0, 1.0))
        for loss_metric in ("graphHydrationLoss.count", "graphAdmissionLoss.count",
                            "graphRerankingLoss.count", "graphDeliveryLoss.count"):
            self.assertTrue(aa.is_lower_is_better_metric(loss_metric))

        json_run = subprocess.run(
            [sys.executable, "-B", str(ROOT / "analyze_ablation.py"), str(new_dir),
             "--seed", "7", "--format", "json"],
            capture_output=True, text=True)
        self.assertEqual(json_run.returncode, 0, json_run.stderr)
        payload = json.loads(json_run.stdout)
        self.assertEqual(payload["depthCapped"]["example"]["A"], dict(capped=2, total=2))

        md_run = subprocess.run(
            [sys.executable, "-B", str(ROOT / "analyze_ablation.py"), str(new_dir), "--seed", "7"],
            capture_output=True, text=True)
        self.assertEqual(md_run.returncode, 0, md_run.stderr)
        self.assertIn("Depth-capped queries", md_run.stdout)

        # Reject bad decomposed loss set
        m_bad, r_bad = copy.deepcopy(m), copy.deepcopy(r)
        r_bad["armResults"][1]["queryResults"][0]["observation"]["graphDeliveryLoss"] = []
        save(self.root / "slice2-bad-loss", m_bad, r_bad)
        with self.assertRaises(ValueError):
            vm.verify([self.root / "slice2-bad-loss"])

        # Reject bad allEvidenceDepthCapped flag
        m_cap, r_cap = copy.deepcopy(m), copy.deepcopy(r)
        r_cap["armResults"][1]["queryResults"][0]["observation"]["allEvidenceDepthCapped"] = False
        save(self.root / "slice2-bad-cap", m_cap, r_cap)
        with self.assertRaises(ValueError):
            vm.verify([self.root / "slice2-bad-cap"])

        # Reject bad executionPath
        m_ep, r_ep = copy.deepcopy(m), copy.deepcopy(r)
        r_ep["armResults"][1]["queryResults"][0]["observation"]["executionPath"] = "UNKNOWN_PATH"
        save(self.root / "slice2-bad-ep", m_ep, r_ep)
        with self.assertRaises(ValueError):
            vm.verify([self.root / "slice2-bad-ep"])

        # Reject negative counter value
        m_neg, r_neg = copy.deepcopy(m), copy.deepcopy(r)
        r_neg["armResults"][1]["queryResults"][0]["observation"]["graphTraversalCounters"]["prunedByFanOut"] = -1
        save(self.root / "slice2-bad-ctr", m_neg, r_neg)
        with self.assertRaises(ValueError):
            vm.verify([self.root / "slice2-bad-ctr"])

        # Reject duplicate IDs in decomposed loss list (uniqueItems contract)
        m_dup, r_dup = copy.deepcopy(m), copy.deepcopy(r)
        r_dup["armResults"][1]["queryResults"][0]["observation"]["graphDeliveryLoss"] = [2, 2]
        save(self.root / "slice2-dup-loss", m_dup, r_dup)
        with self.assertRaisesRegex(ValueError, "Duplicate IDs"):
            vm.verify([self.root / "slice2-dup-loss"])

        # Reject bool entries inside decomposed loss list
        m_bool, r_bool = copy.deepcopy(m), copy.deepcopy(r)
        r_bool["armResults"][1]["queryResults"][0]["observation"]["graphAdmissionLoss"] = [True]
        save(self.root / "slice2-bool-loss", m_bool, r_bool)
        with self.assertRaises(ValueError):
            vm.verify([self.root / "slice2-bool-loss"])

    def test_pooled_runs_reject_incompatible_legacy_rank_only_and_thresholds(self):
        def make_legacy_run(repo, rank_only, threshold):
            m, r = fixture()
            m["before"]["repositoryId"] = repo
            m["after"]["repositoryId"] = repo
            m["request"]["repositoryId"] = repo
            r["repositoryId"] = repo
            r["invariants"]["repositoryId"] = repo
            m["comparisons"][0]["invariants"]["repositoryId"] = repo
            m["comparisons"][0]["options"]["scoringMode"] = "LEGACY"
            if rank_only is not None:
                m["comparisons"][0]["options"]["legacyRankOnly"] = rank_only
            for arm_res in r["armResults"]:
                name = arm_res["arm"]
                pol = m["comparisons"][0]["policies"][name]
                pol["heuristicRankingMode"] = "LEGACY"
                if rank_only is not None:
                    pol["legacyRankOnly"] = rank_only
                    arm_res["pinnedMetadata"]["legacyRankOnly"] = rank_only
                if threshold is not None:
                    pol["graphMinScoreThreshold"] = threshold
                    arm_res["pinnedMetadata"]["graphMinScoreThreshold"] = threshold
            return m, r

        d1, d2 = self.root / "pool-ro-false", self.root / "pool-ro-true"
        save(d1, *make_legacy_run("repo-a", False, 0.45))
        save(d2, *make_legacy_run("repo-b", True, 0.45))
        with self.assertRaisesRegex(ValueError, "legacyRankOnly"):
            aa.paired(vm.verify([d1, d2], True), "A6,A9")

        # Reject mixing explicit legacyRankOnly=True with unflagged legacy manifest
        d3 = self.root / "pool-ro-none"
        save(d3, *make_legacy_run("repo-c", None, 0.45))
        with self.assertRaisesRegex(ValueError, "legacyRankOnly"):
            aa.paired(vm.verify([d2, d3], True), "A6,A9")

        # Reject pooling runs with differing non-Tier-3 graphMinScoreThreshold
        d4 = self.root / "pool-th-diff"
        save(d4, *make_legacy_run("repo-d", False, 0.25))
        with self.assertRaisesRegex(ValueError, "graphMinScoreThreshold"):
            aa.paired(vm.verify([d1, d4], True), "A6,A9")

        # Legacy manifests omitting both fields remain poolable
        d5, d6 = self.root / "pool-legacy-a", self.root / "pool-legacy-b"
        save(d5, *make_legacy_run("repo-e", None, None))
        save(d6, *make_legacy_run("repo-f", None, None))
        pooled = aa.paired(vm.verify([d5, d6], True), "A6,A9")
        self.assertEqual(set(pooled["provenance"]), {"repo-e", "repo-f"})


class ControlAndPathCompleteTests(unittest.TestCase):
    """Tests manifest verification and ablation analysis on control, alternative-path, and group-coverage cohorts."""

    def setUp(self):
        """Create an isolated temporary fixture directory matching the Contract layout."""
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.addCleanup(self.tmp.cleanup)

    def test_localization_controls_and_mixed_cohorts(self):
        """Verify localization-only and mixed localization/structural cohorts pass verification and paired analysis."""
        # 1. Pure localization cohort (all queries have null edge metrics and null arm edge summary)
        m_loc, r_loc = fixture()
        for arm_res in r_loc["armResults"]:
            arm_res["metrics"]["edgePrecision"] = None
            arm_res["metrics"]["edgeRecall"] = None
            for row in arm_res["queryResults"]:
                row["qualityMetrics"]["edgePrecision"] = None
                row["qualityMetrics"]["edgeRecall"] = None
                for stage in ("fusionInput", "candidates", "ranked", "delivered"):
                    row["observation"][stage]["edgePrecision"] = None
                    row["observation"][stage]["edgeRecall"] = None
                    row["observation"][stage]["completePathSuccess"] = None
                    row["observation"][stage]["requiredEvidenceGroupCoverage"] = 1.0
                    row["observation"][stage]["allGroupsHit"] = True
        loc_dir = self.root / "loc-only-cohort"
        save(loc_dir, m_loc, r_loc)
        loc_verified = vm.verify([loc_dir])
        loc_paired = aa.paired(loc_verified, "A6,A9")
        self.assertIn("pairs", loc_paired)
        self.assertIn("planCorrect", loc_paired["pairs"])
        self.assertNotIn("edgeRecall", loc_paired["pairs"])
        self.assertNotIn("edgePrecision", loc_paired["pairs"])

        # 2. Pooled mixed localization + path-complete structural cohort across cohorts/suites
        m_path, r_path = fixture()
        for obj in (m_path["before"], m_path["after"], m_path["comparisons"][0]["invariants"],
                    m_path["request"], r_path["invariants"]):
            obj["repositoryId"] = "path-complete-repo"
        r_path["repositoryId"] = "path-complete-repo"
        m_path["before"]["commitSha"] = "b" * 40
        m_path["after"]["commitSha"] = "b" * 40
        m_path["comparisons"][0]["invariants"]["sourceRevision"] = "b" * 40
        m_path["datasetSha256"] = "f" * 64
        for arm_res in r_path["armResults"]:
            arm_res["pinnedMetadata"]["sourceRevision"] = "b" * 40
            arm_res["metrics"]["edgePrecision"] = 1.0
            arm_res["metrics"]["edgeRecall"] = 1.0
            for row in arm_res["queryResults"]:
                row["qualityMetrics"]["edgePrecision"] = 1.0
                row["qualityMetrics"]["edgeRecall"] = 1.0
                row["observation"]["delivered"]["edgePrecision"] = 1.0
                row["observation"]["delivered"]["edgeRecall"] = 1.0
                row["observation"]["delivered"]["completePathSuccess"] = True
                for stage in ("fusionInput", "candidates", "ranked", "delivered"):
                    row["observation"][stage]["requiredEvidenceGroupCoverage"] = 1.0
                    row["observation"][stage]["allGroupsHit"] = True
        path_dir = self.root / "path-complete-cohort"
        save(path_dir, m_path, r_path)

        mixed_verified = vm.verify([loc_dir, path_dir], multi=True)
        mixed_paired = aa.paired(mixed_verified, "A6,A9")
        self.assertIn("pairs", mixed_paired)
        self.assertIn("edgeRecall", mixed_paired["pairs"])
        self.assertEqual(set(mixed_paired["pairs"]["edgeRecall"].keys()), {"path-complete-repo/S02"})
        self.assertEqual(set(mixed_paired["pairs"]["planCorrect"].keys()),
                         {"example/S02", "path-complete-repo/S02"})
        self.assertEqual(len(mixed_verified), 2)

    def test_alternative_edge_path_manifest_parity_and_mismatch_rejection(self):
        """Enforce top-level qualityMetrics edge parity with observation.delivered for alternative edge paths."""
        m, r = fixture()
        for arm_res in r["armResults"]:
            arm_res["metrics"]["edgePrecision"] = 1.0
            arm_res["metrics"]["edgeRecall"] = 1.0
            for row in arm_res["queryResults"]:
                row["qualityMetrics"]["edgePrecision"] = 1.0
                row["qualityMetrics"]["edgeRecall"] = 1.0
                row["observation"]["delivered"]["edgePrecision"] = 1.0
                row["observation"]["delivered"]["edgeRecall"] = 1.0
                row["observation"]["delivered"]["completePathSuccess"] = True
        ok_dir = self.root / "alt-edge-ok"
        save(ok_dir, m, r)
        self.assertEqual(len(vm.verify([ok_dir])), 1)

        m_bad, r_bad = copy.deepcopy(m), copy.deepcopy(r)
        r_bad["armResults"][0]["queryResults"][0]["qualityMetrics"]["edgeRecall"] = 0.0
        bad_recall_dir = self.root / "alt-edge-recall-mismatch"
        save(bad_recall_dir, m_bad, r_bad)
        with self.assertRaisesRegex(ValueError, "delivered\\.edgeRecall"):
            vm.verify([bad_recall_dir])

        m_bad_p, r_bad_p = copy.deepcopy(m), copy.deepcopy(r)
        r_bad_p["armResults"][0]["queryResults"][0]["qualityMetrics"]["edgePrecision"] = 0.5
        bad_prec_dir = self.root / "alt-edge-precision-mismatch"
        save(bad_prec_dir, m_bad_p, r_bad_p)
        with self.assertRaisesRegex(ValueError, "delivered\\.edgePrecision"):
            vm.verify([bad_prec_dir])

    def test_required_evidence_groups_partial_and_legacy_compatibility(self):
        """Verify partial/complete allGroupsHit semantics alongside backward compatibility for legacy v1 fixtures."""
        # Legacy fixture omitting modern v2 fields remains valid
        m_leg, r_leg = fixture()
        for arm_res in r_leg["armResults"]:
            for row in arm_res["queryResults"]:
                for stage in ("fusionInput", "candidates", "ranked", "delivered"):
                    row["observation"][stage].pop("allGroupsHit", None)
                    row["observation"][stage].pop("requiredEvidenceGroupCoverage", None)
                    row["observation"][stage].pop("completePathSuccess", None)
        leg_dir = self.root / "legacy-v1-compat"
        save(leg_dir, m_leg, r_leg)
        verified_leg = vm.verify([leg_dir])
        self.assertEqual(len(verified_leg), 1)

        # Partial vs complete group coverage
        m, r = fixture()
        for arm_res in r["armResults"]:
            deliv0 = arm_res["queryResults"][0]["observation"]["delivered"]
            deliv0["requiredEvidenceGroupCoverage"] = 0.5
            deliv0["allGroupsHit"] = False
            deliv1 = arm_res["queryResults"][1]["observation"]["delivered"]
            deliv1["requiredEvidenceGroupCoverage"] = 1.0
            deliv1["allGroupsHit"] = True
        grp_ok_dir = self.root / "groups-ok"
        save(grp_ok_dir, m, r)
        self.assertEqual(len(vm.verify([grp_ok_dir])), 1)

        # Inconsistent allGroupsHit flag must fail verification
        m_bad, r_bad = copy.deepcopy(m), copy.deepcopy(r)
        r_bad["armResults"][0]["queryResults"][0]["observation"]["delivered"]["allGroupsHit"] = True
        grp_bad_dir = self.root / "groups-bad"
        save(grp_bad_dir, m_bad, r_bad)
        with self.assertRaises(ValueError):
            vm.verify([grp_bad_dir])

    def test_v2_control_path_complete_suite_discovery_and_mixed_cohort_e2e(self):
        """Discover astra-control-path-complete-v2, verify a real mixed manifest, and analyze without warnings."""
        list_run = subprocess.run(
            [sys.executable, "-B", str(ROOT / "verify_manifests.py"), "--list-suites", "--format", "json"],
            capture_output=True, text=True,
        )
        self.assertEqual(list_run.returncode, 0, list_run.stderr)
        listed = json.loads(list_run.stdout)
        v2_entry = next((s for s in listed if s["suiteName"] == "astra-control-path-complete-v2"), None)
        self.assertIsNotNone(v2_entry, f"Expected astra-control-path-complete-v2 in {listed}")
        self.assertEqual(v2_entry["version"], "2.1.0")
        self.assertEqual(v2_entry["queryCount"], 18)

        # Build a mixed v2 manifest covering localization control, negative control, and alt-edge path query
        v2_path = Path(v2_entry["path"])
        v2_sha = hashlib.sha256(v2_path.read_bytes()).hexdigest()
        m, r = fixture()
        m["suiteName"] = "astra-control-path-complete-v2"
        m["datasetSha256"] = v2_sha
        m["before"]["repositoryId"] = "astra"
        m["after"]["repositoryId"] = "astra"
        m["request"]["repositoryId"] = "astra"
        m["request"]["suiteName"] = "astra-control-path-complete-v2"
        r["suiteName"] = "astra-control-path-complete-v2"
        r["repositoryId"] = "astra"
        r["invariants"]["repositoryId"] = "astra"
        m["comparisons"][0]["invariants"]["repositoryId"] = "astra"

        def make_v2_row(arm_name, qid, query_text, intent, has_edges, alt_hit, groups_hit):
            row = copy.deepcopy(sample(arm_name)["queryResults"][0])
            row["queryId"] = qid
            row["query"] = query_text
            row["expectedIntent"] = intent
            row["classifiedIntent"] = intent
            edge_val = float(alt_hit) if has_edges else None
            path_val = bool(alt_hit) if has_edges else None
            cov_val = 1.0 if groups_hit else 0.0
            row["qualityMetrics"]["edgePrecision"] = edge_val
            row["qualityMetrics"]["edgeRecall"] = edge_val
            obs = row["observation"]
            obs["expectedPlan"] = None
            obs["predictedPlan"] = None
            obs["planCorrect"] = True
            for stage in ("fusionInput", "candidates", "ranked", "delivered"):
                obs[stage]["edgePrecision"] = edge_val
                obs[stage]["edgeRecall"] = edge_val
                obs[stage]["completePathSuccess"] = path_val
                obs[stage]["requiredEvidenceGroupCoverage"] = cov_val
                obs[stage]["allGroupsHit"] = groups_hit
            return row

        specs = [
            ("CTL-LOC-CLASS", "Where is QueryIntentClassifier defined?", "CLASS", False, False, True),
            ("CTL-NEG-UNRELATED", "Which methods in CitationParser call LuceneDocumentMapper?", "METHOD", False, False, False),
            ("CTL-FRAG-LEASE", "Which methods does CallSiteIndexStore.inspectRepository call through inspectAndLeaseSearcher?", "METHOD", True, True, True),
        ]
        rows_a6 = []
        rows_a9 = []
        for qid, text, intent, has_edges, alt_hit, groups_hit in specs:
            for _ in range(2):
                rows_a6.append(make_v2_row("A6", qid, text, intent, has_edges, False, groups_hit))
                rows_a9.append(make_v2_row("A9", qid, text, intent, has_edges, alt_hit, True))
        r["armResults"][0]["queryResults"] = rows_a6
        r["armResults"][1]["queryResults"] = rows_a9
        for arm_res in r["armResults"]:
            rec = vm.reconstruct(arm_res["queryResults"], r["invariants"])
            arm_res["stageLatencyMs"] = rec["stageLatencyMs"]
            arm_res["memoryHighWater"] = rec["memoryHighWater"]
            for key, val in rec["metrics"].items():
                if key in arm_res["metrics"]:
                    arm_res["metrics"][key] = val
        exec_order = []
        for q_idx, (qid, _, _, _, _, _) in enumerate(specs):
            exec_order.append(dict(armId="A6", queryId=qid, executionIndex=len(exec_order), rawLatencyMs=10))
            exec_order.append(dict(armId="A9", queryId=qid, executionIndex=len(exec_order), rawLatencyMs=12))
            exec_order.append(dict(armId="A9", queryId=qid, executionIndex=len(exec_order), rawLatencyMs=12))
            exec_order.append(dict(armId="A6", queryId=qid, executionIndex=len(exec_order), rawLatencyMs=10))
        m["comparisons"][0]["executionOrder"] = exec_order
        r["executionOrder"] = exec_order
        r["graphExclusiveAnswers"] = [
            dict(queryId=rows_a6[i]["queryId"], sampleIndex=i, baseline="A6", candidates=[2], ranked=[2], delivered=[2])
            for i in range(len(rows_a6))
        ]

        v2_dir = self.root / "v2-e2e"
        save(v2_dir, m, r)

        v_run = subprocess.run(
            [sys.executable, "-B", str(ROOT / "verify_manifests.py"), str(v2_dir),
             "--seed", "42", "--suite", "astra-control-path-complete-v2", "--format", "json"],
            capture_output=True, text=True,
        )
        self.assertEqual(v_run.returncode, 0, v_run.stderr)
        self.assertNotIn("WARNING", v_run.stderr)
        v_obj = json.loads(v_run.stdout)
        self.assertEqual(v_obj["status"], "PASS")
        self.assertEqual(v_obj["suiteName"], "astra-control-path-complete-v2")
        self.assertEqual(v_obj["datasetVersion"], "2.1.0")

        a_run = subprocess.run(
            [sys.executable, "-B", str(ROOT / "analyze_ablation.py"), str(v2_dir),
             "--seed", "42", "--suite", "astra-control-path-complete-v2",
             "--all-metrics", "--nim", "0.02", "--format", "json"],
            capture_output=True, text=True,
        )
        self.assertEqual(a_run.returncode, 0, a_run.stderr)
        self.assertNotIn("WARNING", a_run.stderr)
        a_obj = json.loads(a_run.stdout)
        self.assertEqual(a_obj["pairedQueries"], 3)
        by_metric = {row["metric"]: row for row in a_obj["metrics"]}
        self.assertEqual(by_metric["answerReciprocalRank@10"]["n"], 3)
        self.assertEqual(by_metric["edgeRecall"]["n"], 1)
        self.assertEqual(by_metric["delivered.completePathSuccess"]["n"], 1)

        # Reject unknown suite selector cleanly
        bad_suite = subprocess.run(
            [sys.executable, "-B", str(ROOT / "verify_manifests.py"), str(v2_dir),
             "--seed", "42", "--suite", "unknown-v99"],
            capture_output=True, text=True,
        )
        self.assertNotEqual(bad_suite.returncode, 0)
        self.assertIn("Unknown benchmark suite 'unknown-v99'", bad_suite.stdout)

        # Reject non-boolean completePathSuccess
        m_bad_cps, r_bad_cps = copy.deepcopy(m), copy.deepcopy(r)
        r_bad_cps["armResults"][0]["queryResults"][4]["observation"]["delivered"]["completePathSuccess"] = "true"
        bad_cps_dir = self.root / "v2-bad-cps"
        save(bad_cps_dir, m_bad_cps, r_bad_cps)
        with self.assertRaisesRegex(ValueError, "completePathSuccess"):
            vm.verify([bad_cps_dir])


if __name__ == "__main__":
    unittest.main()
