---
name: contract-review
description: "Review code or a diff against acceptance criteria. Use for read-only feedback, including changes to data formats and side effects."
---

Identify the base revision, current diff including new files, and behavior expected by the caller. Trace one real call per material change. For persisted data, check an existing reader. For external effects, inspect interruption after the effect and before acknowledgment.

Prioritize reproducible defects by impact. Give the relevant location, minimal failing input, observed consequence and smallest useful fix. Flag assumptions separately. If no defect is established, state coverage and gaps. Do not edit or publish.
