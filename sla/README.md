# API Latency SLA Monitor (Java)

## How to Run
Requires **Java 17+** (zero external libraries or build tools).

Run on telemetry and rules:
```
cd C:\Users\hp\Downloads\sla-monitor\sla
java Alerts.java sample/telemetry.csv sample/rules.json
```

Run tests:
```
javac Alerts.java AlertsTest.java && java AlertsTest
```

Alerts print to `stdout` (sorted by date, then rule id). Warnings for malformed rows, duplicate rows, or invalid rules print to `stderr`.

## Key Design Decisions
- **Calendar days, not row counts:** A window of `N` days requires a row for every one of those `N` calendar days. A missing date breaks streaks and makes trailing windows undefined.
- **Exact decimal math (`BigDecimal`):** Avoids binary floating-point bugs (e.g., `0.1 + 0.2 + 0.3 > 0.6` in `double`). Averages are checked without division (`sum > max * N`) so repeating decimals never introduce rounding errors.
- **Rising-edge firing:** `pct_spike`, `error_budget_burn`, and `p95_volatility` fire only on the first day the condition becomes true (when it was not true the day before), and re-arm if the condition clears.
- **Cooldowns in `sla_breach`:** Fires when `streak == consecutive_days` and `days_since_last_fire >= cooldown_days`. A streak suppressed by cooldown does not fire later inside the same continuous breach.
- **Fault-tolerant input parsing:** Out-of-order dates are sorted per endpoint via `TreeMap`, duplicate `(endpoint, date)` rows keep the last row with a warning, and bad CSV rows or invalid rules are skipped with warnings.

## How I Used the Assistant

I used ChatGPT and Google Antigravity during the development of this project to understand the requirements, plan the implementation, identify edge cases, and improve code quality.

### ChatGPT

I used ChatGPT for:

Understanding the problem statement and breaking it into smaller tasks.

Understanding the four SLA rules: sla_breach, pct_spike, error_budget_burn, and p95_volatility.

Discussing the algorithms, calculations, and expected behaviour of each rule.

Identifying edge cases and designing test scenarios.

Understanding errors and debugging implementation issues.

Preparing project documentation and presentation explanations.

### Google Antigravity

I used Google Antigravity as an AI-assisted development environment for:

Assisting with project implementation and code organisation.

Reviewing the implementation of individual components.

Identifying potential bugs and suggesting improvements.

Assisting with debugging and validating the application workflow.

## One Thing the Assistant Got Wrong & What I Changed
- The first AI version was ~450 lines with untyped Map<String, Object> lookups, Predicate lambdas, and backward streak scanning that made it hard to follow. I simplified it to a typed Rule record and 4 linear eval... method
## For pushing in the git 
- git status 
- git add .
- git commit -m "changes in the file  "
- git push