# Revision runs on a SLURM cluster

Runs the experiments needed for the revision on a cluster, with the same code, data and rule files
as the paper. `data/` is not in git, so this folder carries everything a fresh checkout needs:

| File | Role |
|---|---|
| `configs/*.json` | The five dataset configs the revision uses. All except `hetionet.json` are copies of the ones in `data/`. |
| `manifest_revision.tsv` | Size, line count and SHA-256 of every dataset and rule file those configs read (47 files). |
| `dataset_manifest.py` | Makes the manifest (locally) and verifies it (on the cluster). |
| `submit_revision.sh` | Checks, builds once, and submits one SLURM job per dataset and stage group. |
| `run_stages.sbatch` | The job: runs `lp`, `mat`, `mateval` for one config on an exclusive node and records provenance. |

## What differs from the paper's configs

Only `configs/hetionet.json`: AnyBURL Full points to `hetionet_rules_anyburl-100` (5,850 rules,
support 2, confidence 0.1, 100 s, as the paper states). The paper's Hetionet Full rules were mined
with support 100 and confidence 0.2. The Hetionet CP and AMIE rule files are the paper's, unchanged.
The `-1000` rule set is not used: the paper states a 100 s mining time for every rule set.

## Steps

**1. Code.** Commit everything locally, push, and check out that commit on the cluster. Every
job records the commit, and `submit_revision.sh` refuses a tree with modified tracked files.
The build needs **JDK 21** and Maven. If the cluster uses modules, load them before submitting;
jobs inherit the environment. To use a specific java, set `JAVA=/path/to/jdk-21/bin/java`.

**2. Data layout.** Configs read repo-relative paths (`data/<dataset>/data/...`,
`data/<dataset>/rules/...`, `yago_flip_experiment/{data,rules}/...`). Link the cluster copies into
place, as on the local machine, and create the output folders:

```sh
for ds in NELL995 YAGO4.5 CSKG2 hetionet; do
    mkdir -p data/$ds/predictions
    ln -sfn /path/to/cluster/datasets/$ds/data  data/$ds/data
    ln -sfn /path/to/cluster/datasets/$ds/rules data/$ds/rules
done
ln -sfn /path/to/flip/data  yago_flip_experiment/data
ln -sfn /path/to/flip/rules yago_flip_experiment/rules
mkdir -p yago_flip_experiment/predictions_ifp
```

Hetionet needs four rule files in one `rules/` folder: the cluster's `hetionet_rules_anyburl-100`
plus the paper's `hetionet_rules_anyburl_CP-100`, `hetionet_rules_amie_3CP.tsv` and
`hetionet_rules_amie_4CP.tsv` (copy them over; they are also in the Zenodo tarball). If the flip
dataset is not on the cluster, copy it, or rebuild it with `yago_flip_experiment/flip_yago.py`
and check it with the manifest.

**3. Verify the data** (full hashes, a few minutes for ~3.3 GB):

```sh
python3 scripts/cluster/dataset_manifest.py verify scripts/cluster/manifest_revision.tsv \
    --search /path/to/cluster/datasets
```

Every line must say `OK`. `--search` lists matching files found elsewhere when one is missing at
its repo path. A `MISMATCH` means a different file: do not run on it. The Hetionet validation split
must be the fixed one (22,502 lines).

**4. Submit.** Try a dry run first:

```sh
scripts/cluster/submit_revision.sh --partition <p> --time <hh:mm:ss> --dry-run
scripts/cluster/submit_revision.sh --partition <p> --time <hh:mm:ss>
```

`--only nmr_hetio_lp,nmr_nell_mat` submits a subset; `--sbatch-args "--account X"` passes extra
options. Edit `JOBS` in `submit_revision.sh` to add the LP runs of other datasets.

## Jobs

| Job | Config | Stages | Why |
|---|---|---|---|
| `nmr_{nell,yago,cskg,hetio,flip}_mat` | each dataset | mat, mateval | One timing basis for all materialization tables; NELL and flip change with the pooled in-rule check (`ced5466`); Hetionet Full changes with the new rules |
| `nmr_hetio_lp` | `hetionet.json` | lp (AnyBURL Full + CP) | New Hetionet Full rules; CP should reproduce the paper |

## Timing

Materialization times go in the paper, so:

- keep `--exclusive` (set in `run_stages.sbatch`) and use one node type for all `*_mat` jobs;
- keep `HEAP=12g`, as in the local runs;
- report the CPU model from `provenance.txt`.

LP metrics do not depend on the machine; LP runtime is not reported.

## Output

- `runs/cluster/<job>_<id>/`: `provenance.txt`, `summary.txt`, one log per stage.
- `runs/cluster/slurm_<job>_<id>.out`: the job's stdout.
- Materialized triples: `<predictions_dir>/materialization/<timestamp>/`, as for local runs.

Do not resubmit while `nmr_*` jobs run: a rebuild replaces their classes. `submit_revision.sh`
refuses to build in that case; use `--skip-build` to submit against the current build.
