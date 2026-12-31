---
name: verify-change
description: "Verify a change, reproduce a regression or check evidence of completion without altering acceptance criteria."
---

Check the requested behavior against the actual entry point. Identify a counterexample to a plausible wrong solution, a boundary input and a failure path. For a retry, check the resulting state and count effects. Treat missing values separately from real zeroes.

When allowed, run the relevant checks on the final files. Inspect counts, skips and exit status. Keep expected results independent of the implementation. State what passed, failed or was not run and why. Preserve the tests and explain any gap between a fixture and the live result.
