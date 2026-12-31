---
name: release-evidence
description: "Establish which revision reached an environment and whether the intended effect is observable. Read-only."
---

Trace the target revision through the actual build, artifact, delivery decision, installation and running component. A skipped job or cached response leaves a gap. For multiple nodes, compare versions and distinguish disk state from the active process.

Use only permitted reads. Give a timestamp with zone, the evidence for each step, one observable user effect and unresolved gaps. Do not start a build, restart, publish, roll back or repeat the operation.
