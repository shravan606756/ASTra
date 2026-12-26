"""Paired pilot planning; no dependence on scipy or an installed JVM."""
import argparse
import json
import logging
import math
import time
from pathlib import Path
from statistics import NormalDist, mean, stdev

from eval_logging import configure_cli_logging, parse_log_level

logger = logging.getLogger("power_analysis")


def t_cdf(x, df):
    """Integrate the Student density with x=sqrt(df)*tan(theta).

    The regularized integral of cos(theta)**(df-1) has separate odd/even
    recurrences. For very large df use the first-order asymptotic correction.
    """
    if df < 1:
        raise ValueError("Degrees of freedom must be positive")
    if df > 2000:
        return NormalDist().cdf(x - (x**3 + x)/(4*df))
    angle = math.atan(x / math.sqrt(df))
    sine, cosine = math.sin(angle), math.cos(angle)
    if df % 2:
        integral, normalizer, first = angle, math.pi / 2, 2
    else:
        integral, normalizer, first = sine, 1., 3
    for k in range(first, df, 2):
        integral = ((k-1)*integral + sine*cosine**(k-1)) / k
        normalizer *= (k-1)/k
    return .5 + .5 * integral / normalizer


def t_quantile(p, df):
    if not .5 < p < 1:
        raise ValueError("Expected a probability between .5 and 1")
    lo, hi = 0., 1.
    while t_cdf(hi, df) < p:
        hi *= 2
    for _ in range(50):
        x = (lo+hi)/2
        if t_cdf(x, df) < p:
            lo = x
        else:
            hi = x
    return hi


def size(delta, sd, m=1, adjusted=False):
    """Normal planning or the smallest n satisfying the paired central-t approximation."""
    if not math.isfinite(delta) or not math.isfinite(sd) or not delta or sd < 0 or m < 1:
        raise ValueError("Need a nonzero effect, nonnegative SD and positive family size")
    def adequate(n):
        critical = t_quantile(1-.025/m, n-1) + t_quantile(.8, n-1)
        return math.sqrt(n)*abs(delta) >= critical*sd

    z = NormalDist().inv_cdf
    normal = max(2, math.ceil(((z(1-.025/m)+z(.8))*sd/delta)**2))
    if not adjusted or not sd:
        return normal
    low, high = 1, normal
    while not adequate(high):
        high *= 2
    while high-low > 1:
        mid = (low+high)//2
        if adequate(mid):
            high = mid
        else:
            low = mid
    return high


def power_table(delta, sd, m, seed):
    return dict(seed=seed, meanDifference=delta, sampleSD=sd, familySize=m, power=.8,
                method="Two-sided paired central-t quantile approximation (df=N-1); independent queries",
                rows=[dict(test=label, alpha=.05/count, normal=size(delta, sd, count),
                           pairedT=size(delta, sd, count, True))
                      for label, count in [("Nominal", 1), ("Holm worst case", m)]])


def markdown(result):
    lines = ["# Paired pilot power", "", f"Seed: {result['seed']} · mean shift: {result['meanDifference']:.6g} · SD: {result['sampleSD']:.6g}",
             "", result["method"] + ". Target power 80%.", "",
             "|Test|Alpha|Normal N|Paired t N|", "|---|---:|---:|---:|"]
    for row in result["rows"]:
        lines.append("|{test}|{alpha:.6g}|{normal}|{pairedT}|".format(**row))
    return "\n".join(lines)+"\n"


def power_json_payload(result):
    """Build the JSON sample-size summary consumed by the interactive CLI renderer."""
    return dict(
        metric=result["metric"],
        seed=result["seed"],
        n=result.get("n"),
        meanDelta=result["meanDifference"],
        sampleSd=result["sampleSD"],
        targetPower=result["power"],
        tests=[
            dict(
                test=row["test"],
                alpha=row["alpha"],
                normalN=row["normal"],
                pairedTN=row["pairedT"],
            )
            for row in result["rows"]
        ],
    )


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("run", nargs="?")
    p.add_argument("--seed", type=int, required=True)
    p.add_argument("--delta", type=float)
    p.add_argument("--sd", type=float)
    p.add_argument("--m", type=int, required=True)
    p.add_argument("--metric", default="answerReciprocalRank@10")
    p.add_argument("--arms", default="A6,A9")
    p.add_argument("--comparison", type=int, default=0)
    p.add_argument("--output", type=Path, help="Write one .md or .json report instead of printing the table")
    p.add_argument("--format", choices=("markdown", "json"), default="markdown",
                   help="Stdout output format when --output is not set (default: markdown)")
    p.add_argument("--log-level", default="INFO", type=parse_log_level,
                   help="Logging verbosity on stderr (DEBUG, INFO, WARNING, ERROR)")
    a = p.parse_args(argv)
    configure_cli_logging(a.log_level)
    started = time.perf_counter()
    logger.info("power_analysis started run=%s arms=%s comparison=%d metric=%s alpha=0.05 targetPower=0.80 m=%d delta=%s sd=%s",
                a.run or "-", a.arms, a.comparison, a.metric, a.m, a.delta, a.sd)
    try:
        if a.run:
            import sys
            sys.dont_write_bytecode = True
            from analyze_ablation import paired
            from verify_manifests import verify
            dataset = paired(verify([a.run]), a.arms, a.comparison, None)
            values = [b-a0 for a0,b in dataset["pairs"][a.metric].values()]
            if len(values) < 2 or a.sd is not None or a.delta is not None:
                p.error("Provide a pilot with two or more paired queries, or supply --delta and --sd")
            a.delta, a.sd = mean(values), stdev(values)
            logger.info("Pilot sample stats metric=%s n=%d meanDelta=%.6g sampleSd=%.6g",
                        a.metric, len(values), a.delta, a.sd)
        if a.delta is None or a.sd is None:
            p.error("Specify --delta and --sd or an export directory")
        logger.debug("Computing power table delta=%.6g sd=%.6g m=%d seed=%d", a.delta, a.sd, a.m, a.seed)
        result = power_table(a.delta, a.sd, a.m, a.seed)
        result.update(metric=a.metric, arms=a.arms, pilot=a.run)
        if a.run:
            result.update(n=len(values), provenance=dataset["provenance"])
        nominal, holm_row = result["rows"][0], result["rows"][1]
        logger.info("Power sample sizes nominalNormal=%s nominalPairedT=%s holmNormal=%s holmPairedT=%s",
                    nominal["normal"], nominal["pairedT"], holm_row["normal"], holm_row["pairedT"])
        if a.output is None:
            if a.format == "json":
                print(json.dumps(power_json_payload(result), sort_keys=True, allow_nan=False))
            else:
                print(markdown(result), end="")
            elapsed_ms = (time.perf_counter() - started) * 1000.0
            logger.info("power_analysis completed mode=%s durationMs=%.1f", a.format, elapsed_ms)
            return
        suffix = a.output.suffix.lower()
        if suffix not in (".md", ".json") or a.output.is_dir():
            p.error("--output must be a .md or .json file")
        content = (markdown(result) if suffix == ".md" else
                   json.dumps(result, indent=2, allow_nan=False, sort_keys=True) + "\n")
        a.output.parent.mkdir(parents=True, exist_ok=True)
        a.output.write_text(content, encoding="utf8")
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        logger.info("power_analysis completed mode=file output=%s durationMs=%.1f", a.output, elapsed_ms)
    except (ValueError, KeyError, OSError, IndexError, TypeError) as exc:
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        logger.error("power_analysis failed durationMs=%.1f error=%s", elapsed_ms, exc)
        p.error(str(exc))
    except Exception:
        elapsed_ms = (time.perf_counter() - started) * 1000.0
        logger.exception("Unexpected error in power_analysis durationMs=%.1f", elapsed_ms)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
