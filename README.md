# 1BRC solver — optimisation run (77 cycles)

Author: Aarish Bhesania, 2027-01-01

| File | What it is |
|---|---|
| `CalculateAverage.java` | the solver (single file, JDK core library only, `sun.misc.Unsafe` is JDK) |
| `REPORT.md` | verdict, design decisions, model with sensitivity, cycles 1-77, ablation, plateau, reproduce, what an 8-core run must still prove |
| `ledger.csv` | every cycle 1–77: variant, change, dataset, median/min/spread, rows/s/core, cycles/row, phases, keep/revert, reason |
| `model.py` | rate audit against the ledger, headline (end-to-end median) and diagnostic (steady-state) predictions, sensitivity at 0.80/0.90/1.00 |
| `run8core/` | ready-to-run package: solver, generator, reference, own station list, `bench8.sh`, README with the pass threshold |

Verdict: **modelled interval fully under the 1.535 s leaderboard time**
(1 vCPU build machine, so the 8-core target is modelled, never measured).
On the official-length dataset (14.0 bytes/row): **115.9 M rows/s/core
streaming** median of 5 (23.3 cycles/row, 1.62 GB/s/core). Modelled 8-core
interval at scaling 1.00 / 0.90 / 0.80: **1.12 / 1.24 / 1.39 s**.
Correctness: byte-identical to the reference on 9 verification files plus a
fresh seed. See `REPORT.md` for the proof table, design, and what an 8-core
run must still prove.
