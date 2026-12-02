#!/usr/bin/env python3
"""Checksum manifest for the dataset and rule files a set of experiment configs uses.

Two modes:

  make    Hash every file the given configs point to and write a TSV manifest.
          python3 scripts/cluster/dataset_manifest.py make --out MANIFEST CONFIG [CONFIG ...]
                  [--source REPO_PATH=LOCAL_PATH ...]

          --source hashes LOCAL_PATH but records it under REPO_PATH, for files that the
          run expects at REPO_PATH but that live elsewhere on the machine making the manifest.

  verify  Check the files of a manifest on another machine (run from the repo root).
          python3 scripts/cluster/dataset_manifest.py verify MANIFEST [--search DIR ...] [--quick]

          Each file is looked up at its repo path first. If it is missing there, every --search
          directory is scanned for files with the same name, and each candidate is checked.
          --quick compares sizes only (no hashing). Exit status is 0 only if every file matches.

Manifest columns: dataset, role, repo_path, bytes, lines, sha256.
"""
import argparse
import datetime
import hashlib
import json
import os
import subprocess
import sys

ROLES = ["graph", "train", "valid", "test", "schema", "types_file",
         "anyburl_rules", "anyburl_rules_CP", "amie_rules", "amie_rules_CP"]
CHUNK = 1 << 20


def digest(path):
    """Return (bytes, lines, sha256) of a file in a single pass."""
    h = hashlib.sha256()
    size = lines = 0
    with open(path, "rb") as f:
        while chunk := f.read(CHUNK):
            h.update(chunk)
            size += len(chunk)
            lines += chunk.count(b"\n")
    return size, lines, h.hexdigest()


def git_head():
    try:
        return subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True,
                              text=True, check=True).stdout.strip()
    except Exception:
        return "unknown"


# ------------------------------------------------------------------ make
def make(args):
    sources = {}
    for s in args.source or []:
        repo_path, _, local = s.partition("=")
        if not local:
            sys.exit(f"--source needs REPO_PATH=LOCAL_PATH, got {s!r}")
        sources[repo_path] = local

    rows, seen, problems = [], set(), []
    for cfg_path in args.configs:
        cfg = json.load(open(cfg_path))
        dataset = cfg.get("dataset_name", os.path.basename(cfg_path))
        for role in ROLES:
            repo_path = cfg.get(role) or ""
            if not repo_path or repo_path in seen:
                continue
            seen.add(repo_path)
            local = sources.get(repo_path, repo_path)
            if not os.path.isfile(local):
                problems.append(f"{dataset}/{role}: not found at {local}")
                continue
            size, lines, sha = digest(local)
            rows.append((dataset, role, repo_path, size, lines, sha))
            print(f"  {dataset:22s} {role:17s} {size:>13,d} B  {sha[:12]}", file=sys.stderr)

    if problems:
        sys.exit("Missing files, manifest not written:\n  " + "\n  ".join(problems))

    with open(args.out, "w") as out:
        out.write(f"# dataset manifest, generated {datetime.date.today()} at commit {git_head()}\n")
        out.write(f"# configs: {' '.join(args.configs)}\n")
        out.write("# verify from the repo root: python3 scripts/cluster/dataset_manifest.py verify <this file>\n")
        out.write("dataset\trole\trepo_path\tbytes\tlines\tsha256\n")
        for r in rows:
            out.write("\t".join(map(str, r)) + "\n")
    print(f"wrote {len(rows)} entries to {args.out}", file=sys.stderr)


# ---------------------------------------------------------------- verify
def read_manifest(path):
    entries = []
    for line in open(path):
        if line.startswith("#") or line.startswith("dataset\t") or not line.strip():
            continue
        dataset, role, repo_path, size, lines, sha = line.rstrip("\n").split("\t")
        entries.append(dict(dataset=dataset, role=role, repo_path=repo_path,
                            bytes=int(size), lines=int(lines), sha256=sha))
    return entries


def index_by_name(roots):
    """basename -> list of paths under the search roots (symlinks followed)."""
    index = {}
    for root in roots:
        for dirpath, _, files in os.walk(root, followlinks=True):
            for name in files:
                index.setdefault(name, []).append(os.path.join(dirpath, name))
    return index


def check(path, e, quick):
    """Return a status string for one candidate file."""
    size = os.path.getsize(path)
    if size != e["bytes"]:
        return f"MISMATCH size {size:,d} != {e['bytes']:,d}"
    if quick:
        return "OK (size only)"
    _, lines, sha = digest(path)
    if sha != e["sha256"]:
        return f"MISMATCH sha256 (lines {lines:,d} vs {e['lines']:,d})"
    return "OK"


def verify(args):
    entries = read_manifest(args.manifest)
    index = index_by_name(args.search) if args.search else {}
    failures = 0
    for e in entries:
        label = f"{e['dataset']}/{e['role']}"
        if os.path.isfile(e["repo_path"]):
            status = check(e["repo_path"], e, args.quick)
            print(f"{label:40s} {status:45s} {e['repo_path']}")
            failures += not status.startswith("OK")
            continue

        candidates = index.get(os.path.basename(e["repo_path"]), [])
        if not candidates:
            print(f"{label:40s} {'MISSING':45s} {e['repo_path']}")
            failures += 1
            continue
        results = [(c, check(c, e, args.quick)) for c in candidates]
        matches = [c for c, s in results if s.startswith("OK")]
        print(f"{label:40s} {'NOT AT REPO PATH; ' + str(len(matches)) + '/' + str(len(results)) + ' candidates match':45s} {e['repo_path']}")
        for c, s in results:
            print(f"{'':40s}   {s:43s} {c}")
        failures += 1  # the run reads repo_path, so it must be linked or copied there

    print(f"\n{len(entries) - failures}/{len(entries)} files OK at their repo paths.")
    if failures:
        print("Fix every line that is not OK before submitting jobs: link or copy a matching "
              "candidate to its repo path, or fetch the file from the Zenodo record.")
    sys.exit(1 if failures else 0)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="mode", required=True)

    m = sub.add_parser("make")
    m.add_argument("--out", required=True)
    m.add_argument("--source", action="append", metavar="REPO_PATH=LOCAL_PATH")
    m.add_argument("configs", nargs="+")

    v = sub.add_parser("verify")
    v.add_argument("manifest")
    v.add_argument("--search", action="append", metavar="DIR")
    v.add_argument("--quick", action="store_true")

    args = p.parse_args()
    make(args) if args.mode == "make" else verify(args)


if __name__ == "__main__":
    main()
