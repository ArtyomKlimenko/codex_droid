---
name: investigate-failure
description: "Investigate a failure, missing data or inconsistent reports without making changes."
---

Identify the environment, version, observation time and scope. Trace one affected object from the last confirmed success to the earliest divergence. Check freshness, page boundaries, filtering, retries and missing observations. An empty partial response cannot establish absence.

Distinguish observations from hypotheses. Name a safe check that separates competing explanations. If a write timed out, identify a read-only reconciliation path. Do not retry writes, restart services, modify data or disclose raw private logs.
