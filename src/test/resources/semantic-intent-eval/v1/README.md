# Semantic IntentFrame V1 Experiment

This experiment isolates one question: can the configured GLM model translate one
current user turn into a stable, program-readable semantic frame?

## Fixed inputs

- `cases.jsonl`: 45 single-turn cases.
- `system-prompt.txt`: semantic contract and contrastive examples.
- Generated JSON Schema: produced from `IntentFrame`.
- Model input: request fields plus the current message only.

The split is frozen at 24 development, 11 validation, and 10 holdout cases.
Development and validation may be used while changing the prompt or schema.
Holdout cases must remain excluded until a candidate contract is ready for a
one-time acceptance run.

## Coverage

The cases cover conversation, generation, analysis, local and web search,
reference collection, composed workflows, gallery mutations, discovery and
research, missing context, negation, conflicting instructions, and capability
questions that must not become executable actions.

The expected result is a semantic contract, not an exact JSON snapshot. The
evaluator checks:

- interaction type and primary goal;
- required, forbidden, mentioned-only, and absent operations;
- operation order and dependencies;
- targets, references, and semantic constraints;
- clarification decisions;
- evidence grounding and basic program readiness;
- semantic-signature stability across repeated attempts.

## Commands

Offline contract validation:

```powershell
$env:JAVA_HOME='D:/develop/java/JDK/jdk-21'
$env:Path="$env:JAVA_HOME/bin;$env:Path"
mvn '-Dtest=SemanticIntentEvalContractTest' test
```

Development and validation live run, three repetitions:

```powershell
mvn '-Dtest=LiveSemanticIntentEvaluationIT' `
  '-Dagent.eval.semantic.live.enabled=true' `
  '-Dagent.eval.semantic.repetitions=3' test
```

One-time run including holdout:

```powershell
mvn '-Dtest=LiveSemanticIntentEvaluationIT' `
  '-Dagent.eval.semantic.live.enabled=true' `
  '-Dagent.eval.semantic.repetitions=3' `
  '-Dagent.eval.semantic.include-holdout=true' test
```

Reports are written to `target/agent-eval/semantic-intent/<timestamp>/` as
JSON, Markdown, and CSV. Live evaluation never executes tools or mutates the
gallery.

During prompt iteration, a comma-separated subset can be selected without
changing the frozen dataset:

```powershell
mvn '-Dtest=LiveSemanticIntentEvaluationIT' `
  '-Dagent.eval.semantic.live.enabled=true' `
  '-Dagent.eval.semantic.repetitions=1' `
  '-Dagent.eval.semantic.case-ids=SIF-CHAT-004,SIF-GEN-002' test
```

Each model call has a 90-second evaluation timeout by default. It can be changed
with `-Dagent.eval.semantic.request-timeout-seconds=<seconds>`; a timeout is
recorded as an attempt failure instead of blocking the remaining cases.

## Decision rule

This V1 experiment is suitable for integration work only when schema validity
is 100%, all P0 cases pass, and repeated semantic signatures are sufficiently
stable to support deterministic backend validation. Failures must first be
classified as schema, semantic-contract, grounding, or program-readiness errors;
Repair is deliberately excluded so it cannot hide parser weaknesses.
