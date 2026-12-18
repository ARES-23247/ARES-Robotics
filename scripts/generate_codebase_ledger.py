#!/usr/bin/env python3
"""Generate or verify a reproducible Kotlin size inventory, not audit/test evidence."""

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
DEST = ROOT / "ARES-Analytics" / "config" / "maintainability" / "codebase_ledger.json"

def parse_baseline(path: Path) -> dict:
    ceiling = {}
    if not path.is_file():
        return ceiling
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if "=" in line:
            k, v = line.split("=", 1)
            ceiling[k.strip()] = int(v.strip())
    return ceiling

def compute_ledger(root: Path):
    areslib_baseline = parse_baseline(root / "ARESLib-Kotlin" / "config" / "maintainability" / "large-production-kotlin-baseline.txt")
    analytics_baseline = parse_baseline(root / "ARES-Analytics" / "config" / "maintainability" / "large-production-kotlin-baseline.txt")

    tracked_files = subprocess.check_output(
        ["git", "ls-files", "-z", "*.kt"],
        cwd=root,
        text=True,
        encoding="utf-8",
        errors="surrogateescape"
    ).rstrip("\0").split("\0")

    production_files = []
    violations_count = 0
    microfiles_count = 0
    grandfathered_count = 0

    for rel in sorted(tracked_files):
        if "/src/main/" not in rel or any(part in ("build", ".gradle") for part in Path(rel).parts):
            continue
        p = root / rel
        lines = len(p.read_text(encoding="utf-8").splitlines())

        product = rel.split("/")[0] if "/" in rel else "root"
        if product in ("ARESLib-Kotlin", "ARES-FRC"):
            limit = 500
        elif product == "templates":
            limit = 1000
        else:
            limit = 750

        # Check baseline grandfathering
        is_grandfathered = False
        allowed_limit = limit
        if product == "ARESLib-Kotlin":
            sub_rel = rel[len("ARESLib-Kotlin/"):].replace("\\", "/")
            if sub_rel in areslib_baseline:
                allowed_limit = areslib_baseline[sub_rel]
                is_grandfathered = True
                grandfathered_count += 1
        elif product == "ARES-Analytics":
            sub_rel = rel[len("ARES-Analytics/"):].replace("\\", "/")
            if sub_rel in analytics_baseline:
                allowed_limit = analytics_baseline[sub_rel]
                is_grandfathered = True
                grandfathered_count += 1

        is_over_limit = lines > allowed_limit
        is_microfile = lines < 25
        
        if is_over_limit:
            violations_count += 1
        if is_microfile:
            microfiles_count += 1

        production_files.append({
            "path": rel,
            "product": product,
            "lines": lines,
            "lineLimit": limit,
            "effectiveLimit": allowed_limit,
            "grandfathered": is_grandfathered,
            "compliant": not is_over_limit,
            "isMicrofile": is_microfile
        })

    return {
        "schemaVersion": 2,
        "scope": "Tracked production Kotlin file sizes; no review or test coverage claim.",
        "summary": {
            "totalProductionKotlinFiles": len(production_files),
            "grandfatheredFiles": grandfathered_count,
            "violationsOverLimit": violations_count,
            "microfilesRemaining": microfiles_count,
            "maintainabilityRatchet": "PASS" if violations_count == 0 else "FAIL"
        },
        "files": production_files
    }

def verify_ledger(data: dict, root: Path) -> dict:
    current = compute_ledger(root)
    if data != current:
        raise ValueError("Ledger differs from current source. Stage source paths and regenerate it.")
    summary = current["summary"]
    if summary["violationsOverLimit"]:
        raise ValueError(f"Maintainability size limits exceeded: {summary['violationsOverLimit']}")
    # Small files are descriptive inventory, not evidence of a defect or a release blocker.
    return summary

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify", action="store_true", help="Verify that the ledger is up-to-date and passing")
    parser.add_argument("--ledger-path", type=Path, default=DEST, help="Path to codebase_ledger.json")
    args = parser.parse_args()

    ledger_path = args.ledger_path
    if args.verify:
        if not ledger_path.is_file():
            print(f"ERROR: Ledger file does not exist: {ledger_path}", file=sys.stderr)
            sys.exit(1)
        try:
            with open(ledger_path, "r", encoding="utf-8") as f:
                data = json.load(f)
        except Exception as e:
            print(f"ERROR: Could not parse ledger: {e}", file=sys.stderr)
            sys.exit(1)

        try:
            summary = verify_ledger(data, ROOT)
        except (ValueError, OSError, subprocess.CalledProcessError) as error:
            print(f"ERROR: {error}", file=sys.stderr)
            sys.exit(1)

        print(f"Ledger verified: {summary.get('totalProductionKotlinFiles')} files, 0 violations, ratchet {summary.get('maintainabilityRatchet')}.")
        sys.exit(0)

    # Generate atomically
    ledger = compute_ledger(ROOT)
    ledger_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w",
            encoding="utf-8",
            newline="\n",
            dir=ledger_path.parent,
            prefix=ledger_path.name + ".",
            suffix=".tmp",
            delete=False,
        ) as f:
            tmp_path = Path(f.name)
            json.dump(ledger, f, indent=2)
            f.write("\n")
        os.replace(tmp_path, ledger_path)
    finally:
        if tmp_path is not None:
            tmp_path.unlink(missing_ok=True)

    summary = ledger["summary"]
    print(f"Generated {ledger_path} with {summary['totalProductionKotlinFiles']} production files.")
    print(f"Grandfathered: {summary['grandfatheredFiles']}, Violations: {summary['violationsOverLimit']}, Small files: {summary['microfilesRemaining']}")

if __name__ == "__main__":
    main()
