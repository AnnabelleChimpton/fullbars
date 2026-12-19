#!/usr/bin/env python3
"""Run alternating, seed-matched shadow/active trials locally. Resume from a dedicated JSONL file."""
import argparse
import json
import math
import os
from pathlib import Path
import statistics
import subprocess

HERE = Path(__file__).resolve().parent
DURATION = {"stepdown": 40, "tunnel": 48}


def summarize(rows):
    for scenario in DURATION:
        runs = {(r["seed"], r["feedback"]): r for r in rows if r["scenario"] == scenario}
        seeds = sorted(s for s, mode in runs if mode == "active" and (s, "shadow") in runs)
        if not seeds:
            continue
        print(f"{scenario}, {len(seeds)} pairs. Median / p95 / worst, shadow then active")
        for key in ("decoded_av_return_s", "motion_gap_s", "tone_gap_s", "slate_entries",
                    "srt_dropped_unrecoverable", "abr_queue_p95_ms", "abr_target_mean_kbps",
                    "receiver_holds", "receiver_hold_samples", "receiver_reductions"):
            if key == "decoded_av_return_s" and scenario != "tunnel":
                continue
            if any(key not in row for row in runs.values()):
                continue

            def values(mode):
                # Keep missing recoveries visible at the worst end of the distribution.
                return [r[key] if r[key] is not None else math.inf for r in (runs[s, mode] for s in seeds)]

            def stats(v):
                return statistics.median(v), sorted(v)[math.ceil(.95 * len(v)) - 1], max(v)

            a, b = values("shadow"), values("active")
            print(key, stats(a), stats(b), "lower/equal/higher", sum(x < y for x, y in zip(b, a)),
                  sum(x == y for x, y in zip(b, a)), sum(x > y for x, y in zip(b, a)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path)
    parser.add_argument("--pairs", type=int, default=30)
    parser.add_argument("--report-only", action="store_true")
    args = parser.parse_args()
    rows = list(map(json.loads, args.results.read_text().splitlines())) if args.results.exists() else []
    done = {(r["scenario"], r["seed"], r["feedback"]) for r in rows}
    env = dict(os.environ, SOURCE="synth", ABR="balanced", MEDIA="1", RANDOM_TIMING="1")
    if not args.report_only:
        for seed in range(1, args.pairs + 1):
            for scenario, duration in DURATION.items():
                for mode in (("shadow", "active") if seed % 2 else ("active", "shadow")):
                    if (scenario, seed, mode) in done:
                        continue
                    output = subprocess.check_output([str(HERE / "run.sh"), "staylive", scenario, str(duration)],
                                                     env=dict(env, FEEDBACK=mode, SEED=str(seed)), text=True)
                    env["SKIP_BUILD"] = "1"
                    run = HERE / output.strip().split("results in ")[-1]
                    row = json.loads((run / "result.json").read_text())
                    if not row["receiver_intervals"]:
                        raise RuntimeError(f"missing feedback in {run}")
                    with args.results.open("a") as out:
                        print(json.dumps(row), file=out)
                    rows.append(row)
                    print(run.name, mode, row["motion_gap_s"], row["tone_gap_s"], flush=True)
    summarize(rows)


if __name__ == "__main__":
    main()
