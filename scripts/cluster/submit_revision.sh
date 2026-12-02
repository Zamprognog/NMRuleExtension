#!/bin/bash
# Submit the revision runs to SLURM. Run from the repo root on the cluster login node.
#
#   scripts/cluster/submit_revision.sh [--partition P] [--time T] [--only a,b] [--sbatch-args "..."]
#                                      [--skip-build] [--skip-verify] [--allow-dirty] [--dry-run]
#
# Steps: refuse a dirty tree -> quick size check against the manifest -> build ONCE ->
# one sbatch job per row of JOBS. Jobs only run java; they never build, so parallel jobs
# cannot clobber each other's classes. See scripts/cluster/README.md.
set -uo pipefail

# name | config | stages | LP mode
# One mat job per dataset: two jobs materializing the same dataset at once would race on
# "newest materialization directory".
JOBS=(
    "nmr_nell_mat  | scripts/cluster/configs/NELL995.json            | mat,mateval | -"
    "nmr_yago_mat  | scripts/cluster/configs/yago4.5.json            | mat,mateval | -"
    "nmr_cskg_mat  | scripts/cluster/configs/CSKG2.json              | mat,mateval | -"
    "nmr_hetio_mat | scripts/cluster/configs/hetionet.json           | mat,mateval | -"
    "nmr_flip_mat  | scripts/cluster/configs/YAGO4.5-10-flipIFP.json | mat,mateval | -"
    "nmr_hetio_lp  | scripts/cluster/configs/hetionet.json           | lp          | anyburl"
    # LP for the other datasets only reproduces the paper unless the LP code changes.
    # "nmr_nell_lp   | scripts/cluster/configs/NELL995.json            | lp          | full"
    # "nmr_yago_lp   | scripts/cluster/configs/yago4.5.json            | lp          | full"
    # "nmr_cskg_lp   | scripts/cluster/configs/CSKG2.json              | lp          | full"
    # "nmr_hetio_lp_amie | scripts/cluster/configs/hetionet.json       | lp          | amie"
)

PARTITION=""; TIME=""; ONLY=""; EXTRA=""
SKIP_BUILD=0; SKIP_VERIFY=0; ALLOW_DIRTY=0; DRY_RUN=0
while [[ $# -gt 0 ]]; do
    case "$1" in
        --partition)   PARTITION="$2"; shift 2 ;;
        --time)        TIME="$2"; shift 2 ;;
        --only)        ONLY="$2"; shift 2 ;;
        --sbatch-args) EXTRA="$2"; shift 2 ;;
        --skip-build)  SKIP_BUILD=1; shift ;;
        --skip-verify) SKIP_VERIFY=1; shift ;;
        --allow-dirty) ALLOW_DIRTY=1; shift ;;
        --dry-run)     DRY_RUN=1; shift ;;
        -h|--help)     sed -n '2,10p' "$0"; exit 0 ;;
        *) echo "unknown option: $1" >&2; exit 2 ;;
    esac
done

[[ -f pom.xml && -f scripts/cluster/run_stages.sbatch ]] || { echo "run from the repo root" >&2; exit 2; }

# ------------------------------------------------------------------ checks
echo "commit: $(git rev-parse --short HEAD)"
if [[ -n "$(git status --porcelain --untracked-files=no)" ]]; then
    git status --short --untracked-files=no
    if [[ $ALLOW_DIRTY -eq 0 ]]; then
        echo "ERROR: tracked files are modified; commit first so results map to a commit (--allow-dirty to override)" >&2
        exit 1
    fi
fi

if [[ $SKIP_VERIFY -eq 0 ]]; then
    echo "--- quick manifest check (sizes) ---"
    python3 scripts/cluster/dataset_manifest.py verify scripts/cluster/manifest_revision.tsv --quick \
        || { echo "ERROR: dataset files do not match the manifest; run a full verify (see README)" >&2; exit 1; }
fi

# ------------------------------------------------------------------- build
if [[ $SKIP_BUILD -eq 0 ]]; then
    if command -v squeue >/dev/null && squeue -h -u "$USER" -o '%j' | grep -q '^nmr_'; then
        echo "ERROR: nmr_* jobs are still queued or running; rebuilding would change their classes under them." >&2
        echo "       Wait for them, or pass --skip-build to submit against the current build." >&2
        exit 1
    fi
    if [[ $DRY_RUN -eq 1 ]]; then
        echo "[dry-run] mvn -q -DskipTests clean compile && mvn -q dependency:build-classpath ..."
    else
        echo "--- building ---"
        mvn -q -DskipTests clean compile || { echo "ERROR: build failed" >&2; exit 1; }
        mvn -q dependency:build-classpath -Dmdep.outputFile=target/experiment-classpath.txt \
            || { echo "ERROR: classpath resolution failed" >&2; exit 1; }
    fi
fi

# ------------------------------------------------------------------ submit
mkdir -p runs/cluster
SBATCH_OPTS=()
[[ -n "$PARTITION" ]] && SBATCH_OPTS+=(--partition "$PARTITION")
[[ -n "$TIME" ]] && SBATCH_OPTS+=(--time "$TIME")
# shellcheck disable=SC2206
[[ -n "$EXTRA" ]] && SBATCH_OPTS+=($EXTRA)

for row in "${JOBS[@]}"; do
    IFS='|' read -r name config stages mode <<< "$row"
    name=$(echo $name); config=$(echo $config); stages=$(echo $stages); mode=$(echo $mode)
    [[ -n "$ONLY" && ",$ONLY," != *",$name,"* ]] && continue
    [[ "$mode" == "-" ]] && mode="full"

    # Values contain commas, which sbatch --export cannot carry, so they travel in the
    # environment (sbatch exports the submitting environment by default).
    cmd=(env CONFIG="$config" STAGES="$stages" MODE="$mode"
         sbatch --job-name "$name" "${SBATCH_OPTS[@]}" scripts/cluster/run_stages.sbatch)
    if [[ $DRY_RUN -eq 1 ]]; then
        echo "[dry-run] ${cmd[*]}"
    else
        echo -n "$name: "; "${cmd[@]}"
    fi
done
echo "logs: runs/cluster/<job-name>_<job-id>/ and runs/cluster/slurm_<job-name>_<job-id>.out"
