# Project anomalies helper

- For usage, anomaly definitions and authorized fixes, use the `find-project-anomalies` skill.
- `scripts/project-anomalies.py` fetches milestone issues and PRs through `scripts/gh.py` and resolves outside references in batches. The skill passes `--output`: reports are named `YYYY-MM-DD-NN-ANOMALIES-<MILESTONE>.md` under `PROJECT_TMP` (the key defined in the personal AGENTS.md), defaulting to `tmp/` relative to the cwd without it. Keep GitHub queries out of per-item loops.
- `find_anomalies` and `render_report` operate on pre-resolved data without network calls. Merge resolved outsiders into the lookup maps before detection; missing numbers are skipped, not flagged.
