# Java Debugger Skill — UX Improvements Design

**Date:** 2026-03-14
**Status:** Draft
**Context:** Based on real-world feedback from an extended debugging session re-implementing the Rust regex engine in Java. The skill was used to find a surrogate-pair bug and implement equivalence class optimizations. See `docs/superpowers/java-debugger-feedback.md` in the regex project for the raw feedback.

## Problem

The debugger produces more output than needed for most invocations. Claude (the only consumer) wastes context window tokens on 80+ frame stack traces, verbose object serialization, and full JSON structure when it only needs eval results. Every invocation required post-processing (Python piping) to extract useful information. Error conditions (timeouts, wrong module, no-code lines) produce confusing output that sends Claude down wrong paths.

## Design Philosophy

**Better defaults, not more flags.** The zero-flag invocation should produce good output for the common case. Full verbosity remains available when needed. Smart behaviors (auto-advance, stack filtering) are always-on because they're strictly better.

## Changes

### 1. Output Formats (`--format <mode>`)

Default changes from full JSON to compact.

| Mode | Description | Default? |
|---|---|---|
| `compact` | One line per hit with location, method, and eval/local values | **Yes (new)** |
| `eval` | JSONL — one JSON object per hit containing only eval results | No |
| `json` | Full JSON array (current behavior) | No (was default) |

**Compact format:**

```
HIT com.example.CharClassBuilder:42 build() | classCount=257, representative=55296 | eval: nfa.lookSetAny().containsWord()=true
HIT com.example.CharClassBuilder:42 build() | classCount=1, representative=97 | eval: nfa.lookSetAny().containsWord()=false
```

One line per breakpoint hit. Pipe-separated sections: location+method, locals (if enabled), eval results. Easy for Claude to scan without JSON parsing.

**Compact format for other event types:**

```
WATCH com.example.Foo:58 setPrice() | field: price | old=10.0, new=11.0
ACCESS com.example.Foo:72 getPrice() | field: price | value=11.0
EXCEPTION com.example.Foo:33 parse() | java.lang.NumberFormatException: For input string: "abc"
```

Each event type uses a distinct prefix (`HIT`, `WATCH`, `ACCESS`, `EXCEPTION`) for easy filtering.

**Eval format (JSONL):**

```json
{"classCount": 257, "representative": 55296, "nfa.lookSetAny().containsWord()": true}
{"classCount": 1, "representative": 97, "nfa.lookSetAny().containsWord()": false}
```

One JSON object per line. No wrapping array. Useful when Claude needs structured data but only cares about eval expressions. Includes locals if `--no-locals` is not set.

Each line includes a `"location"` key for context, plus namespaced `"locals"` and `"eval"` keys to avoid key collisions:

```json
{"location": "com.example.CharClassBuilder:42", "locals": {"classCount": 257, "representative": 55296}, "eval": {"nfa.lookSetAny().containsWord()": true}}
```

When `--no-locals` is set, the `"locals"` key is omitted. When no `--eval` expressions are provided, the `"eval"` key is omitted.

**JSON format (unchanged):**

Full JSON array with all fields. Use when Claude needs deep object inspection, stack traces, or watchpoint details.

### 2. Stack Trace Filtering

**Default: filter out framework frames.** Application code is what matters; JUnit, Surefire, Gradle, and reflection internals are noise.

Filtered package prefixes (hardcoded):
- `org.junit`
- `org.apache.maven`
- `org.apache.surefire`
- `org.gradle`
- `worker.org.gradle`
- `sun.reflect`
- `java.lang.reflect`
- `jdk.internal`
- `org.testng`
- `org.assertj`

**`--stack-depth N`** (default: 10) — hard cap on remaining frames after filtering.

**`--stack-full`** — disable filtering, show all frames. Only useful with `--format json` for diagnosing framework-level issues.

Stack traces are only included in `json` format. Compact and eval formats omit them (the location field is sufficient).

### 3. Exit Codes & Stream Separation

**Errors and warnings → stderr. Results → stdout. Always.**

| Exit code | Meaning |
|---|---|
| 0 | Success (breakpoints hit, results captured) |
| 1 | Error (bad args, connection failed, no debug info) |
| 2 | Timeout (port not reachable, or event loop deadline exceeded) |

Current behavior sends error JSON to stdout and exits 0 on timeout. This breaks piping and confuses Claude.

**Timeout with partial results:** When the event loop deadline is exceeded but some breakpoint hits were already captured, emit the partial results to stdout (they're still useful) and exit with code 2. A stderr message clarifies: `"Warning: timeout after Ns — partial results (M hits captured)"`. When the port is unreachable (no hits possible), emit nothing to stdout, error to stderr, exit 2.

### 4. Hit Limiting (`--max-hits N`)

Default: 50. Stop capturing state after N breakpoint hits. When the limit is reached, emit to stderr:

```
Warning: hit limit reached (50), use --max-hits to increase
```

When the limit is reached, **disable all breakpoint requests** (remove them from the JDI event request manager) so the VM runs at full speed without suspend/resume overhead per hit. This is important because `--max-hits` is most useful in exactly the hot-loop scenario where per-hit overhead would be worst.

Does **not** apply in `--count-only` mode (counting is cheap).

### 5. Count-Only Mode (`--count-only`)

No state capture, no locals, no evals. Just count hits per breakpoint location. If `--eval` or `--watch` are also specified, they are silently ignored (no warning — the intent is clear). Output:

```
com.example.Foo:42 build() — 347 hits
com.example.Foo:89 merge() — 12 hits
```

Use case: understanding call frequency before setting targeted breakpoints with `--break-if` or `--max-hits`.

### 6. Auto-Advance Past Method Signatures

When a breakpoint target line has no code (`locationsOfLine()` returns empty), try lines N+1, N+2, N+3. If any have code, set the breakpoint there and emit to stderr:

```
Note: no code at CharClassBuilder:29, breakpoint set at CharClassBuilder:31
```

If none of the next 3 lines have code, emit the existing warning and skip. Always-on — no flag needed.

### 7. Multi-Module Maven Diagnostic

When a timeout occurs in Maven mode, check if the `--maven-project` directory contains a reactor POM (`pom.xml` with `<modules>`). If so, append to stderr:

```
Error: timeout — if this is a multi-module Maven project, point --maven-project
at the submodule containing the test class
```

This is a diagnostic hint, not auto-detection. Auto-detection (scanning submodule POMs for matching packages) is fragile and deferred to a future iteration.

### 8. Conditional Breakpoints (`--break-if "ClassName:line" "condition"`)

Evaluate a condition at the JDI level before capturing state. If the condition is falsy, skip the hit silently.

**`--break-if` implicitly creates a breakpoint** — no separate `--break` needed for the same location. If both `--break "Foo:42"` and `--break-if "Foo:42" "x > 5"` are specified, a single JDI BreakpointRequest is created; the condition is checked, and if false, state is still captured (because the unconditional `--break` also targets that line). In practice, combining both on the same line is unusual — SKILL.md will not suggest it.

**Supported condition forms:**

| Form | Example |
|---|---|
| Comparison | `classCount > 256` |
| Equality | `representative == 55296` |
| Null check | `config == null`, `config != null` |
| Boolean expression | `list.isEmpty()` |
| String equality | `name == "foo"` |

**Implementation:**
1. Parse condition for operator (`>`, `<`, `>=`, `<=`, `==`, `!=`)
2. Left side: resolve using existing `resolveRef` (supports `var`, `var.field`, `var.method()`)
3. Right side: parse as literal (integer, long, double, `null`, `true`/`false`, quoted string) or resolve as expression
4. Compare using JDI value types

**Error handling:** If the very first condition evaluation fails, emit a stderr warning and **continue trying** on subsequent hits (the variable may not be in scope yet, or the first hit may be on a different code path). If all condition evaluations fail (zero hits captured by the end), emit a summary warning to stderr: `"Warning: condition never matched — 0 of N hits passed, last error: <reason>"`. This ensures Claude notices when a typo in the condition silently filters everything.

```
Warning: condition evaluation failed at ClassName:42: <reason>
```

**Interactions:**
- `--count-only` with `--break-if`: counts only hits where condition is true
- `--max-hits` applies after condition filtering
- Works with all `--format` modes

**Not supported:**
- `&&`/`||` compound conditions — set multiple conditional breakpoints instead
- Method calls with arguments — only no-arg methods (same as `--eval`)

### 9. SKILL.md Updates

The skill documentation is updated to reflect new defaults and guide Claude toward optimal usage.

**Key changes:**

- Remove Python piping examples (no longer needed)
- Default examples use no format flag (compact is default)
- Show `--format eval` as the go-to when only expressions matter
- Show `--format json` only for deep object inspection
- Update options reference table with all new flags
- Update exit code and output format documentation

**New quick reference section:**

```
Most invocations need only:
  --break "ClassName:line" --eval "expr" --no-locals

Use --format eval when you only care about expression values.
Use --format json when you need to inspect object structure.
Use --count-only to understand call frequency before setting targeted breakpoints.
Use --break-if to avoid output explosion in hot loops.
Use --max-hits N if you expect many hits but only need a sample.
```

**New debugging patterns:**

- **Narrowing with count-only first:** If unsure how many times a breakpoint fires, use `--count-only` first. If >100 hits, add `--break-if` or `--max-hits` before capturing state.
- **Conditional breakpoints for hot paths:** When debugging in a loop or frequently-called method, use `--break-if` to capture only interesting iterations.
- **Multi-module Maven:** Always point `--maven-project` at the submodule containing the test, not the reactor root.

### 10. Implementation Notes

**Expression evaluation unification:** The existing `evaluateExpr` method handles `==` for reference equality in `--eval` expressions. The `--break-if` condition parser adds `>`, `<`, `>=`, `<=`, `!=` and literal parsing. These should be unified into a single `evaluateCondition` method that both `--eval` (when the expression contains an operator) and `--break-if` use. The existing `resolveRef` and `resolveAndFormat` methods remain unchanged — they handle the value resolution side. The new code is the comparison layer on top.

**Auto-advance limitation:** The N+1/N+2/N+3 heuristic works for method signatures but will not help with lambda bodies, which are compiled into synthetic methods in a different class. This is a known limitation — do not attempt to handle it.

**Gradle multi-project builds:** The multi-module diagnostic (Section 7) applies to Maven only. Gradle's `--debug-jvm` and `--tests` flags work differently, and multi-project Gradle builds are less likely to produce the same "silent timeout" failure. Deferred.

**Evals:** The existing `evals/evals.json` assertions check for semantic debugging quality (used debugger, found root cause, minimal fix), not output format. They are format-agnostic and do not need changes for the new default output format. However, new eval cases should be added for the new features (conditional breakpoints, count-only, format modes).

## Summary of New/Changed CLI Arguments

| Argument | Type | Default | Description |
|---|---|---|---|
| `--format <mode>` | string | `compact` | Output format: `compact`, `eval`, `json` |
| `--stack-depth <N>` | int | 10 | Max stack frames after filtering (json format only) |
| `--stack-full` | flag | off | Disable framework stack filtering |
| `--max-hits <N>` | int | 50 | Max breakpoint hits to capture |
| `--count-only` | flag | off | Count hits only, no state capture |
| `--break-if <loc> <cond>` | string pair (repeatable) | — | Conditional breakpoint |

## Files Modified

1. **`skills/java-debugger/scripts/DebugInspector.java`** — All runtime changes (formats, filtering, conditions, exit codes, auto-advance, diagnostics)
2. **`skills/java-debugger/SKILL.md`** — Updated documentation, patterns, and flag reference
3. **`evals/evals.json`** — Updated to reflect new default output format
