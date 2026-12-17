#!/usr/bin/env python3
"""Summarize the existing JNI Opus instrumentation benchmark and compare with Phase 1."""
from __future__ import annotations

import argparse
import json
import os
import re
from pathlib import Path

PATTERN = re.compile(
    r"HamSedaOpusBench: api=(?P<api>\d+), libopus=(?P<libopus>[^,]+), "
    r"complexity=(?P<complexity>\d+), frames=(?P<frames>\d+), "
    r"cpuP50Ms=(?P<cpu_p50>[\d.]+), cpuP95Ms=(?P<cpu_p95>[\d.]+), "
    r"wallP50Ms=(?P<wall_p50>[\d.]+), wallP95Ms=(?P<wall_p95>[\d.]+), "
    r"averagePacketBytes=(?P<packet_bytes>[\d.]+)"
)


def fail(message: str) -> None:
    raise SystemExit(f"ERROR: {message}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--log-dir", required=True, type=Path)
    parser.add_argument("--baseline", required=True, type=Path)
    parser.add_argument("--report", required=True, type=Path)
    args = parser.parse_args()
    if not args.log_dir.is_dir():
        fail(f"Instrumentation log directory does not exist: {args.log_dir}")
    baseline = json.loads(args.baseline.read_text(encoding="utf-8"))
    rows = {}
    log_files = sorted(args.log_dir.rglob("logcat-*benchmarksEncoderComplexitiesFourThroughTenOnThisDevice*.txt"))
    if len(log_files) != 1:
        fail(f"Expected one Opus benchmark instrumentation log, found {len(log_files)}: {log_files}")
    for line in log_files[0].read_text(encoding="utf-8", errors="replace").splitlines():
        match = PATTERN.search(line)
        if not match:
            continue
        values = match.groupdict()
        level = int(values["complexity"])
        rows[level] = {
            "api": int(values["api"]), "libopus": values["libopus"], "complexity": level,
            "frames": int(values["frames"]), "cpu_p50_ms": float(values["cpu_p50"]),
            "cpu_p95_ms": float(values["cpu_p95"]), "wall_p50_ms": float(values["wall_p50"]),
            "wall_p95_ms": float(values["wall_p95"]), "average_packet_bytes": float(values["packet_bytes"]),
        }
    expected = list(range(4, 11))
    missing = [level for level in expected if level not in rows]
    if missing:
        fail(f"Missing Opus benchmark complexity levels: {missing}")
    before = {int(row["complexity"]): row for row in baseline["opus_benchmark"]["results"]}
    results = []
    for level in expected:
        row = rows[level]
        old = before[level]
        row["cpu_p95_delta_ms"] = round(row["cpu_p95_ms"] - float(old["cpu_p95_ms"]), 3)
        row["wall_p95_delta_ms"] = round(row["wall_p95_ms"] - float(old["wall_p95_ms"]), 3)
        row["packet_size_delta_bytes"] = round(row["average_packet_bytes"] - float(old["average_packet_bytes"]), 1)
        if row["frames"] != 120 or row["libopus"] != "libopus 1.6.1":
            fail(f"Unexpected benchmark shape at complexity {level}: {row}")
        results.append(row)
    apis = {row["api"] for row in results}
    if len(apis) != 1:
        fail(f"Benchmark includes mixed Android API levels: {sorted(apis)}")

    report = {
        "api": next(iter(apis)), "runtime": "Android x86_64 emulator",
        "libopus": "libopus 1.6.1", "frame_duration_ms": 20,
        "synthetic_frames_per_complexity": 120, "results": results,
        "note": "Emulator timing is diagnostic only; physical-device CPU, thermal and listening tests remain required.",
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    lines = [
        "### Native Opus encoder benchmark",
        f"- Source log: `{log_files[0].name}`.",
        f"- Runtime: Android API {report['api']}, x86_64 emulator; libopus 1.6.1.",
        "- Method: 120 deterministic speech-like 48 kHz mono frames at each complexity (4–10).",
        "- CPU time is the primary real-time metric; wall P95 can include emulator scheduling pauses.",
        "", "| Complexity | CPU P50 | CPU P95 | Wall P50 | Wall P95 | Avg packet | CPU P95 Δ | Packet Δ |",
        "|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for row in results:
        lines.append(
            f"| {row['complexity']} | {row['cpu_p50_ms']:.3f} ms | {row['cpu_p95_ms']:.3f} ms | "
            f"{row['wall_p50_ms']:.3f} ms | {row['wall_p95_ms']:.3f} ms | "
            f"{row['average_packet_bytes']:.1f} B | {row['cpu_p95_delta_ms']:+.3f} ms | "
            f"{row['packet_size_delta_bytes']:+.1f} B |"
        )
    lines.extend(["", "> Emulator results are not a physical handset benchmark or an acoustic-quality test. "
                  "Validate low-end and flagship devices separately.", ""])
    summary = "\n".join(lines)
    print(summary, end="")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
            stream.write(summary)


if __name__ == "__main__":
    main()
