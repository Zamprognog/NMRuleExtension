#!/bin/bash
# One SLURM job = one dataset config, one or more stages, on an exclusive node.
# Submit through scripts/cluster/submit_revision.sh, which builds once and sets the variables below.
#
# Required environment:
#   CONFIG   dataset config JSON (repo-relative)
#   STAGES   comma-separated subset of lp,mat,mateval (run in that order)
# Optional:
#   MODE     LP rule miners: full|anyburl|amie            (default: full)
#   PCTS     materialization top-N% rule thresholds      (default: 1,5,10)
#   HEAP     JVM max heap; keep equal to local runs     (default: 12g)
#   JAVA     java executable                            (default: java on PATH)
#
#SBATCH --nodes=1
#SBATCH --ntasks=1
#SBATCH --exclusive
#SBATCH --output=runs/cluster/slurm_%x_%j.out
set -uo pipefail

: "${CONFIG:?set CONFIG}" "${STAGES:?set STAGES}"
MODE="${MODE:-full}"; PCTS="${PCTS:-1,5,10}"; HEAP="${HEAP:-12g}"; JAVA="${JAVA:-java}"

cd "${SLURM_SUBMIT_DIR:-$(pwd)}"
CP_FILE=target/experiment-classpath.txt
[[ -d target/classes && -s "$CP_FILE" ]] || { echo "ERROR: build first (submit_revision.sh does)"; exit 2; }
CLASSPATH="target/classes:$(cat "$CP_FILE")"
JAVA_OPTS=(-Xmx"$HEAP" -XX:+UseG1GC -Dfile.encoding=UTF-8)

RUN_DIR="runs/cluster/${SLURM_JOB_NAME:-manual}_${SLURM_JOB_ID:-$(date +%Y%m%d_%H%M%S)}"
mkdir -p "$RUN_DIR"

now() { date '+%Y-%m-%dT%H:%M:%S%z'; }
sha256() { python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$1"; }

# -------------------------------------------------------------- provenance
{
    echo "date        $(now)"
    echo "host        $(hostname)"
    echo "job         ${SLURM_JOB_ID:-none} (${SLURM_JOB_NAME:-none}) partition=${SLURM_JOB_PARTITION:-?}"
    echo "commit      $(git rev-parse HEAD)"
    echo "dirty       $(git status --porcelain --untracked-files=no | wc -l | tr -d ' ') tracked file(s) modified"
    echo "config      $CONFIG  (sha256 $(sha256 "$CONFIG" | cut -c1-16))"
    echo "stages      $STAGES   mode=$MODE   pcts=$PCTS   heap=$HEAP"
    echo "java        $("$JAVA" -version 2>&1 | head -1)"
    echo "cpu         $(lscpu 2>/dev/null | sed -n 's/^Model name:[[:space:]]*//p' | head -1)  x$(nproc)"
    echo "memory      $(free -g 2>/dev/null | awk '/^Mem:/{print $2" GB"}')"
} | tee "$RUN_DIR/provenance.txt"

predictions_dir() {
    python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["predictions_dir"])' "$CONFIG"
}

FAILED=0
run_stage() {
    local stage="$1" main="$2"; shift 2
    local log="$RUN_DIR/${stage}.log" start status
    echo; echo ">>> stage=$stage  $(date '+%H:%M:%S')  $main $*"
    start=$(date +%s)
    "$JAVA" "${JAVA_OPTS[@]}" -cp "$CLASSPATH" "$main" "$@" > "$log" 2>&1
    status=$?
    echo "$stage exit=$status $(( $(date +%s) - start ))s" | tee -a "$RUN_DIR/summary.txt"
    [[ $status -eq 0 ]] || FAILED=1
    return $status
}

has_stage() { [[ ",$STAGES," == *",$1,"* ]]; }

# ------------------------------------------------------------------ stages
if has_stage lp; then
    run_stage lp nmRuleExtension.RunExperiment "$CONFIG" "$MODE"
fi

MAT_DIR=""
if has_stage mat; then
    base="$(predictions_dir)materialization"
    before=$(ls -1d "$base"/*/ 2>/dev/null | sort | tail -1)
    run_stage mat nmRuleExtension.RunMaterialization "$CONFIG" "$PCTS"
    after=$(ls -1d "$base"/*/ 2>/dev/null | sort | tail -1)
    if [[ -n "$after" && "$after" != "$before" ]]; then
        MAT_DIR="$after"
        echo "materialization output: $MAT_DIR" | tee -a "$RUN_DIR/summary.txt"
    else
        echo "!!! mat produced no new output directory" | tee -a "$RUN_DIR/summary.txt"
        FAILED=1
    fi
fi

if has_stage mateval; then
    if [[ -z "$MAT_DIR" ]] && ! has_stage mat; then
        # Evaluating an earlier job's output: take the newest directory, and say so.
        MAT_DIR=$(ls -1d "$(predictions_dir)materialization"/*/ 2>/dev/null | sort | tail -1)
        echo "mateval without mat in this job: using newest directory $MAT_DIR" | tee -a "$RUN_DIR/summary.txt"
    fi
    if [[ -n "$MAT_DIR" ]]; then
        run_stage mateval nmRuleExtension.evaluation.MaterializationEvaluationPipeline "$CONFIG" "$MAT_DIR"
    else
        echo "!!! no materialization output to evaluate; skipping mateval" | tee -a "$RUN_DIR/summary.txt"
        FAILED=1
    fi
fi

echo; echo "done $(now); logs in $RUN_DIR"
exit $FAILED
