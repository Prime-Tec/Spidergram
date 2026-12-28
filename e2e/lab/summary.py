#!/usr/bin/env python3
"""Test-lab result parser and aggregator.

Rules enforced strictly:
1. Every required part in the selected manifest profile must have a JSON result file.
   A missing result file fails the run (status = MISSING).
2. A part whose total executed checks (passed + failed) is below expectedMin fails
   the run (status = INCOMPLETE), catching silent crashes or accidental skips.
3. Any failed check, crash flag, or non-pass status fails the run (exit code 1).
"""

import argparse
import json
import os
import re
import sys
import tempfile
from pathlib import Path


def parse_emulator_log(part: str, log_path: Path, exit_code: int, duration_sec: float, expected_min: int) -> dict:
    text = log_path.read_text(encoding="utf-8", errors="replace") if log_path.exists() else ""
    summary_re = re.compile(
        r"== passed (\d+), failed (\d+), finished runs (\d+), crash (True|False)"
    )
    matches = summary_re.findall(text)
    passed = 0
    failed = 0
    runs = 0
    crash = False
    if matches:
        p_s, f_s, r_s, c_s = matches[-1]
        passed, failed, runs, crash = int(p_s), int(f_s), int(r_s), (c_s == "True")
    else:
        done_matches = re.findall(r"DONE passed (\d+) failed (\d+)", text)
        if done_matches:
            passed = sum(int(p) for p, _ in done_matches)
            failed = sum(int(f) for _, f in done_matches)
            runs = len(done_matches)
        else:
            crash = True

    details = []
    if crash:
        details.append("emulator reported crash or missing DONE line")
    if exit_code != 0:
        details.append(f"process exited with code {exit_code}")
    if runs == 0:
        details.append("no completed emulator run found in log")

    status = "pass"
    if crash or exit_code != 0 or failed > 0 or runs == 0:
        status = "fail"
    elif (passed + failed) < expected_min:
        status = "incomplete"
        details.append(f"executed {passed + failed} checks, expected at least {expected_min}")

    return {
        "part": part,
        "expected": expected_min,
        "passed": passed,
        "failed": failed,
        "skipped": 0,
        "runs": runs,
        "crash": crash,
        "exitCode": exit_code,
        "durationSec": round(duration_sec, 2),
        "status": status,
        "details": details,
    }


def evaluate(manifest: dict, profile: str, results_dir: Path, parts_override=None) -> tuple[dict, bool]:
    part_names = parts_override if parts_override else manifest["profiles"][profile]
    parts_meta = manifest["parts"]

    rows = []
    all_ok = True
    total_expected = 0
    total_passed = 0
    total_failed = 0
    total_skipped = 0
    missing_parts = []
    failed_parts = []

    for name in part_names:
        meta = parts_meta[name]
        expected_min = int(meta.get("expectedMin", 1))
        total_expected += expected_min
        res_file = results_dir / f"{name}.json"

        if not res_file.exists():
            all_ok = False
            missing_parts.append(name)
            rows.append({
                "part": name,
                "expectedMin": expected_min,
                "passed": 0,
                "failed": 0,
                "skipped": 0,
                "durationSec": 0.0,
                "verdict": "MISSING",
                "reason": f"result file not found: {res_file.name}",
            })
            continue

        try:
            data = json.loads(res_file.read_text(encoding="utf-8"))
        except Exception as exc:
            all_ok = False
            failed_parts.append(name)
            rows.append({
                "part": name,
                "expectedMin": expected_min,
                "passed": 0,
                "failed": 0,
                "skipped": 0,
                "durationSec": 0.0,
                "verdict": "INVALID_JSON",
                "reason": str(exc),
            })
            continue

        passed = int(data.get("passed", 0))
        failed = int(data.get("failed", 0))
        skipped = int(data.get("skipped", 0))
        duration = float(data.get("durationSec", 0.0))
        raw_status = str(data.get("status", "unknown"))
        crash = bool(data.get("crash", False))
        details = data.get("details") or []

        total_passed += passed
        total_failed += failed
        total_skipped += skipped

        reasons = []
        if crash:
            reasons.append("crash")
        if raw_status != "pass":
            reasons.append(f"status={raw_status}")
        if failed > 0:
            reasons.append(f"failed={failed}")
        if (passed + failed) < expected_min:
            reasons.append(f"ran {passed + failed} < min {expected_min}")
        if details:
            reasons.extend(str(d) for d in details[:3])

        if reasons:
            all_ok = False
            failed_parts.append(name)
            verdict = "INCOMPLETE" if (failed == 0 and not crash and (passed + failed) < expected_min) else "FAIL"
        else:
            verdict = "PASS"

        rows.append({
            "part": name,
            "expectedMin": expected_min,
            "passed": passed,
            "failed": failed,
            "skipped": skipped,
            "durationSec": round(duration, 2),
            "verdict": verdict,
            "reason": "; ".join(reasons),
        })

    summary = {
        "profile": profile if not parts_override else "custom",
        "ok": all_ok,
        "partsRequired": len(part_names),
        "partsPassed": sum(1 for r in rows if r["verdict"] == "PASS"),
        "partsMissing": len(missing_parts),
        "partsFailed": len(failed_parts),
        "checksExpectedMin": total_expected,
        "checksPassed": total_passed,
        "checksFailed": total_failed,
        "checksSkipped": total_skipped,
        "rows": rows,
    }
    return summary, all_ok


def format_markdown(summary: dict) -> str:
    verdict_word = "PASS" if summary["ok"] else "FAIL"
    lines = [
        f"## Test-lab summary ({summary['profile']}): {verdict_word}",
        "",
        f"- Parts: **{summary['partsPassed']} / {summary['partsRequired']}** passed "
        f"(missing: {summary['partsMissing']}, failed: {summary['partsFailed']})",
        f"- Checks: **{summary['checksPassed']}** passed, **{summary['checksFailed']}** failed, "
        f"skipped: {summary['checksSkipped']} (required min: **{summary['checksExpectedMin']}**)",
        "",
        "| Part | Min checks | Passed | Failed | Skipped | Time (s) | Verdict | Note |",
        "|---|---:|---:|---:|---:|---:|---|---|",
    ]
    for r in summary["rows"]:
        lines.append(
            f"| `{r['part']}` | {r['expectedMin']} | {r['passed']} | {r['failed']} | "
            f"{r['skipped']} | {r['durationSec']:.1f} | **{r['verdict']}** | {r['reason']} |"
        )
    return "\n".join(lines) + "\n"


def run_self_test() -> int:
    manifest = {
        "profiles": {"p": ["a", "b"]},
        "parts": {
            "a": {"expectedMin": 5},
            "b": {"expectedMin": 3},
        },
    }
    with tempfile.TemporaryDirectory() as tmp:
        d = Path(tmp)
        # Case 1: missing part b -> MUST fail
        (d / "a.json").write_text(json.dumps({"part": "a", "passed": 5, "failed": 0, "status": "pass"}), encoding="utf-8")
        s1, ok1 = evaluate(manifest, "p", d)
        assert not ok1 and s1["partsMissing"] == 1 and s1["rows"][1]["verdict"] == "MISSING", s1

        # Case 2: part b incomplete (ran 2 < min 3) -> MUST fail
        (d / "b.json").write_text(json.dumps({"part": "b", "passed": 2, "failed": 0, "status": "pass"}), encoding="utf-8")
        s2, ok2 = evaluate(manifest, "p", d)
        assert not ok2 and s2["rows"][1]["verdict"] == "INCOMPLETE", s2

        # Case 3: part b has 1 failure -> MUST fail
        (d / "b.json").write_text(json.dumps({"part": "b", "passed": 3, "failed": 1, "status": "fail"}), encoding="utf-8")
        s3, ok3 = evaluate(manifest, "p", d)
        assert not ok3 and s3["rows"][1]["verdict"] == "FAIL", s3

        # Case 4: both meet min and pass -> MUST pass
        (d / "b.json").write_text(json.dumps({"part": "b", "passed": 3, "failed": 0, "status": "pass"}), encoding="utf-8")
        s4, ok4 = evaluate(manifest, "p", d)
        assert ok4 and s4["checksPassed"] == 8 and s4["checksExpectedMin"] == 8, s4

        # Case 5: parse_emulator_log detects crash and counts
        log = d / "emu.log"
        log.write_text("12:00:00 DONE passed 10 failed 0\n== passed 10, failed 0, finished runs 2, crash False\n", encoding="utf-8")
        rec = parse_emulator_log("a", log, 0, 12.5, 5)
        assert rec["status"] == "pass" and rec["passed"] == 10, rec

        log_crash = d / "emu_crash.log"
        log_crash.write_text("12:00:00 started\n", encoding="utf-8")
        rec_c = parse_emulator_log("a", log_crash, 1, 3.0, 5)
        assert rec_c["status"] == "fail" and rec_c["crash"] is True, rec_c

    print("summary.py self-test: PASS (6/6)")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Spidergram test-lab summary & log parser")
    parser.add_argument("--self-test", action="store_true", help="Run built-in unit checks")
    sub = parser.add_subparsers(dest="cmd")

    p_agg = sub.add_parser("aggregate", help="Aggregate part results against manifest")
    p_agg.add_argument("--manifest", required=True)
    p_agg.add_argument("--profile", default="lab")
    p_agg.add_argument("--parts", default="", help="Comma-separated override list of parts")
    p_agg.add_argument("--results-dir", required=True)
    p_agg.add_argument("--md-out", default="")
    p_agg.add_argument("--json-out", default="")

    p_emu = sub.add_parser("parse-emu", help="Parse drive.py output log into a part JSON")
    p_emu.add_argument("--part", required=True)
    p_emu.add_argument("--log", required=True)
    p_emu.add_argument("--out", required=True)
    p_emu.add_argument("--exit-code", type=int, required=True)
    p_emu.add_argument("--duration", type=float, default=0.0)
    p_emu.add_argument("--expected-min", type=int, default=1)

    args = parser.parse_args()
    if args.self_test:
        return run_self_test()

    if args.cmd == "parse-emu":
        rec = parse_emulator_log(args.part, Path(args.log), args.exit_code, args.duration, args.expected_min)
        out = Path(args.out)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(rec, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(json.dumps(rec, ensure_ascii=False))
        return 0 if rec["status"] == "pass" else 1

    if args.cmd == "aggregate":
        manifest = json.loads(Path(args.manifest).read_text(encoding="utf-8"))
        override = [x.strip() for x in args.parts.split(",") if x.strip()] if args.parts else None
        summary, ok = evaluate(manifest, args.profile, Path(args.results_dir), override)
        md = format_markdown(summary)
        print(md)
        if args.md_out:
            Path(args.md_out).parent.mkdir(parents=True, exist_ok=True)
            Path(args.md_out).write_text(md, encoding="utf-8")
        if args.json_out:
            Path(args.json_out).parent.mkdir(parents=True, exist_ok=True)
            Path(args.json_out).write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        return 0 if ok else 1

    parser.print_help()
    return 2


if __name__ == "__main__":
    sys.exit(main())
