# Test-lab harness (`e2e/lab`)

Autonomously runs new test parts in parallel (each capped at 45 minutes) and produces a strict summary where any missing or incomplete part fails the run.

## Layout beside the existing split (`walk`, `update`, `later`, `server`)

Existing files (`e2e/run.sh`, `e2e/drive.py`, `e2e/server.py`, `e2e/later.sh`, `e2e/pc.sh`, `e2e/FROM`, `e2e/MINIFY`, `e2e/ONLY`) are untouched.

New parts in `manifest.json`:
- `lab-pc-core` — Desktop core/engine/v2/later/multi-window tests + TypeScript checks (`Spidergram-Desktop/scripts/testlab/run_part.mjs`).
- `lab-pc-critical` — Desktop real-path message continuity, forum, clock-skew and rollback tests (`testlab_critical.test.ts`).
- `lab-interop` — Live Java ↔ TypeScript v2 and `.spiderbackup` interop vectors (`v2_interop.test.ts` + `backup.test.ts` with `SPIDER_INTEROP_DIR`).
- `lab-cross-chat` — Android emulator (`SpiderE2ELab`, `debug.spider.only=lab_cross`) beside Desktop runtime (`cross_chat.test.ts`) over shared `e2e/server.py`.
- `lab-pc-win` — Windows Rust checks (`cargo check --all-targets`, `cargo test --lib`).

## Strict summary contract

Each part writes `results/<part>.json`:
```json
{ "part": "...", "expected": 14, "passed": 14, "failed": 0, "skipped": 0, "durationSec": 420.5, "status": "pass", "details": [] }
```

Aggregate across all required parts:
```bash
python3 e2e/lab/summary.py aggregate \
  --manifest e2e/lab/manifest.json \
  --profile all \
  --results-dir results \
  --md-out results/summary.md \
  --json-out results/summary.json
```

Exit code is `1` if:
- any required part has no `<part>.json` (`MISSING`),
- `passed + failed < expectedMin` (`INCOMPLETE`),
- `failed > 0`, `crash == true`, or `status != "pass"` (`FAIL`).

## Example GitHub Actions matrix (for later wiring via workflow-enabled account)

```yaml
jobs:
  part:
    strategy:
      fail-fast: false
      matrix:
        part: [walk, update, later, server, lab-cross-chat, lab-interop]
    runs-on: ubuntu-latest
    timeout-minutes: 45
    steps:
      - uses: actions/checkout@v4
      - run: bash e2e/lab/run_part.sh "${{ matrix.part }}" results
      - if: always()
        uses: actions/upload-artifact@v4
        with:
          name: result-${{ matrix.part }}
          path: results/${{ matrix.part }}.json

  summary:
    needs: [part]
    if: always()
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/download-artifact@v4
        with:
          pattern: result-*
          path: results
          merge-multiple: true
      - run: |
          python3 e2e/lab/summary.py aggregate \
            --manifest e2e/lab/manifest.json \
            --profile all \
            --results-dir results \
            --md-out "$GITHUB_STEP_SUMMARY"
```

## The test bench (`bench.py`)

One machine with the emulator, the PC app and the mailbox server of the bench; both apps are built with
`SPIDER_TESTLAB=1` (`SpiderLab`): Telegram's test servers, no pushes, updates or bot. Groups of functions are in
`groups.json`; the first line of `RUN` says what a push to `test-lab` runs.
