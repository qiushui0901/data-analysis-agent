# B2B SaaS Domain Rules

- Always filter `subscriptions` by `snapshot_date` and `events` by `event_date`.
- Distinguish `ACTIVE` vs `CHURNED` subscriptions explicitly when computing MRR deltas.
- Do not sum `active_workspaces` across multiple snapshot dates as unique customers.
