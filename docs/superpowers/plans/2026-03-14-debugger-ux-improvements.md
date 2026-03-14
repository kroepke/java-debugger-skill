# Java Debugger UX Improvements Implementation Plan

> **For agentic workers:** REQUIRED: Use superpowers:subagent-driven-development (if subagents available) or superpowers:executing-plans to implement this plan. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Improve DebugInspector output quality, add conditional breakpoints, and update SKILL.md so Claude gets better results with fewer flags.

**Architecture:** All runtime changes are in the single-file `DebugInspector.java` (currently 602 lines). Output formatting is a new concern extracted into helper methods. Condition evaluation extends the existing `resolveRef`/`evaluateExpr` machinery. SKILL.md is rewritten to reflect new defaults and patterns.

**Tech Stack:** Java 21 (single-file source execution), JDI (Java Debug Interface), Maven/Gradle build tool integration.

**Spec:** `docs/superpowers/specs/2026-03-14-debugger-ux-improvements-design.md`

---

## Chunk 1: Foundation — Exit codes, stream separation, and new CLI args

These changes are prerequisites for everything else. They restructure the control flow and error handling, and parse the new flags. Every subsequent task depends on this foundation.

### Task 1: Add new config fields and parse new CLI arguments

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java:39-101`

- [ ] **Step 1: Add new config fields after line 51**

Add these fields to the config section (after `catchExceptions`):

```java
    private String format = "compact";          // compact, eval, json
    private int stackDepth = 10;
    private boolean stackFull = false;
    private int maxHits = 50;
    private boolean countOnly = false;
    private final List<String[]> conditionalBreakpoints = new ArrayList<>(); // [className, line, condition]
```

- [ ] **Step 2: Add new cases to the parseArgs switch statement**

Add these cases inside the `switch (args[i])` block, before the `default` case:

```java
                case "--format" -> format = args[++i];
                case "--stack-depth" -> stackDepth = Integer.parseInt(args[++i]);
                case "--stack-full" -> stackFull = true;
                case "--max-hits" -> maxHits = Integer.parseInt(args[++i]);
                case "--count-only" -> countOnly = true;
                case "--break-if" -> {
                    String spec = args[++i];
                    String cond = args[++i];
                    int colon = spec.lastIndexOf(':');
                    conditionalBreakpoints.add(new String[]{spec.substring(0, colon), spec.substring(colon + 1), cond});
                }
```

- [ ] **Step 3: Update the validation check**

The existing check (line 97) requires at least one `--break`, `--watch`, or `--catch`. Update it to also accept `--break-if`:

```java
        if (breakpoints.isEmpty() && watchpoints.isEmpty() && catchExceptions.isEmpty() && conditionalBreakpoints.isEmpty()) {
            System.err.println("Error: at least one --break, --break-if, --watch, or --catch is required");
            System.exit(1);
        }
```

- [ ] **Step 4: Validate --format value**

After the validation check, add:

```java
        if (!format.equals("compact") && !format.equals("eval") && !format.equals("json")) {
            System.err.println("Error: --format must be one of: compact, eval, json");
            System.exit(1);
        }
```

- [ ] **Step 5: Verify the file compiles**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

Expected: prints usage and exits 0. (The `--help` text won't include the new flags yet — that's a later task.)

- [ ] **Step 6: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: parse new CLI args (format, stack-depth, max-hits, count-only, break-if)"
```

### Task 2: Restructure exit codes and stream separation

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java:58-67` (main), `:103-118` (run), `:160-172` (waitForPort), `:252-297` (processEvents)

This task introduces a `TimeoutException` for distinguishing timeouts from other errors, moves all error output to stderr, and implements exit code 2 for timeouts with partial result support.

- [ ] **Step 1: Add a TimeoutException inner class**

Add before the `main` method (after line 56):

```java
    private static class TimeoutException extends RuntimeException {
        TimeoutException(String msg) { super(msg); }
    }
```

- [ ] **Step 2: Update waitForPort to throw TimeoutException**

Change line 171 from:
```java
        throw new RuntimeException("Timeout waiting for debug port " + port + " after " + timeoutSecs + "s");
```
to:
```java
        throw new TimeoutException("Timeout waiting for debug port " + port + " after " + timeoutSecs + "s");
```

- [ ] **Step 3: Make processEvents track whether it timed out**

Add a field to the runtime state section:

```java
    private boolean eventLoopTimedOut = false;
```

At the end of `processEvents()`, after the while loop ends (when deadline is exceeded without VMDeath/VMDisconnect), set the flag:

```java
        // If we get here, the deadline was exceeded (not VMDeath/VMDisconnect)
        eventLoopTimedOut = true;
```

This line goes right before the closing `}` of `processEvents()`, after the while loop.

- [ ] **Step 4: Rename printJsonOutput to printOutput**

Rename `printJsonOutput` (line 514) to `printOutput`. For now it still prints JSON — later tasks will add compact and eval formats. This is just the rename to reflect that it will dispatch on format. **This must be done before Step 5 so the file compiles.**

- [ ] **Step 5: Update the run() method for exit code handling**

Replace the current `run()` method (lines 103-118) with:

```java
    private void run() throws Exception {
        try {
            if ("maven".equals(mode)) {
                startMavenDebug();
            } else if ("gradle".equals(mode)) {
                startGradleDebug();
            }
            waitForPort();
            attachToVm();
            configureEventRequests();
            processEvents();
        } finally {
            cleanup();
        }
        printOutput();
        if (eventLoopTimedOut) {
            System.err.println("Warning: timeout after " + timeoutSecs + "s — partial results (" + hits.size() + " hits captured)");
            System.exit(2);
        }
    }
```

- [ ] **Step 6: Update main() for TimeoutException**

Replace the main method (lines 58-67) with:

```java
    public static void main(String[] args) {
        DebugInspector inspector = new DebugInspector();
        try {
            inspector.parseArgs(args);
            inspector.run();
        } catch (TimeoutException e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(2);
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(1);
        }
    }
```

- [ ] **Step 7: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

Expected: prints usage, exits 0.

- [ ] **Step 8: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: exit code 2 for timeouts, errors to stderr, partial result support"
```

### Task 3: Multi-module Maven diagnostic

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java` — `waitForPort` method and a new helper

- [ ] **Step 1: Add the isReactorPom helper method**

Add after the `waitForPort` method:

```java
    private boolean isReactorPom() {
        try {
            File pom = new File(projectDir, "pom.xml");
            if (!pom.exists()) return false;
            String content = new String(java.nio.file.Files.readAllBytes(pom.toPath()));
            return content.contains("<modules>");
        } catch (IOException e) {
            return false;
        }
    }
```

- [ ] **Step 2: Update waitForPort to add the diagnostic hint**

In `waitForPort`, change the `throw new TimeoutException(...)` line to:

```java
        String hint = "";
        if ("maven".equals(mode) && isReactorPom()) {
            hint = " — if this is a multi-module project, point --maven-project at the submodule containing the test class";
        }
        throw new TimeoutException("Timeout waiting for debug port " + port + " after " + timeoutSecs + "s" + hint);
```

- [ ] **Step 3: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

- [ ] **Step 4: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: diagnostic hint for multi-module Maven timeouts"
```

---

## Chunk 2: Output Formats

### Task 4: Stack trace filtering

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java:301-316` (captureBreakpointState, stack trace section)

- [ ] **Step 1: Add the framework prefix list as a static field**

Add to the config section:

```java
    private static final List<String> FRAMEWORK_PREFIXES = List.of(
        "org.junit", "org.apache.maven", "org.apache.surefire",
        "org.gradle", "worker.org.gradle", "sun.reflect",
        "java.lang.reflect", "jdk.internal", "org.testng", "org.assertj"
    );
```

- [ ] **Step 2: Add an isFrameworkFrame helper**

Add after the `FRAMEWORK_PREFIXES` field:

```java
    private boolean isFrameworkFrame(String frameClass) {
        for (String prefix : FRAMEWORK_PREFIXES) {
            if (frameClass.startsWith(prefix)) return true;
        }
        return false;
    }
```

- [ ] **Step 3: Update the stack trace capture in captureBreakpointState**

Replace the stack trace block (lines 307-316) with:

```java
        try {
            List<String> stack = thread.frames().stream()
                .map(f -> f.location().declaringType().name() + "." +
                           f.location().method().name() + ":" +
                           f.location().lineNumber())
                .filter(frame -> stackFull || !isFrameworkFrame(frame.substring(0, frame.lastIndexOf('.'))))
                .limit(stackDepth)
                .collect(Collectors.toList());
            state.put("stack", stack);
        } catch (IncompatibleThreadStateException e) {
            state.put("stack", List.of("unavailable"));
        }
```

Note: The filter extracts the class name from the frame string (`ClassName.method:line` → `ClassName`) by finding the last `.` before the method name. This is slightly imprecise but works because the full format is `package.Class.method:line` — we need the part before the last `.method:line`. A more robust approach:

```java
                .filter(frame -> {
                    if (stackFull) return true;
                    // frame format: "pkg.Class.method:line" — extract class portion
                    int lastColon = frame.lastIndexOf(':');
                    String withoutLine = lastColon >= 0 ? frame.substring(0, lastColon) : frame;
                    int lastDot = withoutLine.lastIndexOf('.');
                    String className = lastDot >= 0 ? withoutLine.substring(0, lastDot) : withoutLine;
                    return !isFrameworkFrame(className);
                })
```

Use this more robust version.

- [ ] **Step 4: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

- [ ] **Step 5: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: filter framework stack frames by default, add --stack-depth and --stack-full"
```

### Task 5: Compact output format

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java` — `printOutput` method, add `printCompactOutput`

- [ ] **Step 1: Add printCompactOutput method**

Add a new method after `printOutput`:

```java
    private void printCompactOutput() {
        for (Map<String, Object> hit : hits) {
            StringBuilder sb = new StringBuilder();
            String event = (String) hit.get("event");
            String location = (String) hit.get("location");
            String method = (String) hit.get("method");

            if ("field_modification".equals(event)) {
                sb.append("WATCH ").append(location).append(' ').append(method).append("()");
                sb.append(" | field: ").append(shortFieldName((String) hit.get("field")));
                sb.append(" | old=").append(formatCompactValue(hit.get("oldValue")));
                sb.append(", new=").append(formatCompactValue(hit.get("newValue")));
            } else if ("field_access".equals(event)) {
                sb.append("ACCESS ").append(location).append(' ').append(method).append("()");
                sb.append(" | field: ").append(shortFieldName((String) hit.get("field")));
                sb.append(" | value=").append(formatCompactValue(hit.get("value")));
            } else if ("exception".equals(event)) {
                sb.append("EXCEPTION ").append(location).append(' ').append(method).append("()");
                sb.append(" | ").append(hit.get("exceptionType")).append(": ").append(hit.get("message"));
            } else {
                sb.append("HIT ").append(location).append(' ').append(method).append("()");
                // Locals
                @SuppressWarnings("unchecked")
                Map<String, Object> locals = (Map<String, Object>) hit.get("locals");
                if (locals != null && !locals.isEmpty()) {
                    sb.append(" | ");
                    int count = 0;
                    for (var entry : locals.entrySet()) {
                        if (count++ > 0) sb.append(", ");
                        sb.append(entry.getKey()).append('=').append(formatCompactValue(entry.getValue()));
                    }
                }
                // Evals
                @SuppressWarnings("unchecked")
                Map<String, Object> evals = (Map<String, Object>) hit.get("eval");
                if (evals != null && !evals.isEmpty()) {
                    sb.append(" | eval: ");
                    int count = 0;
                    for (var entry : evals.entrySet()) {
                        if (count++ > 0) sb.append(", ");
                        sb.append(entry.getKey()).append('=').append(formatCompactValue(entry.getValue()));
                    }
                }
            }
            System.out.println(sb);
        }
    }
```

- [ ] **Step 2: Add shortFieldName and formatCompactValue helpers**

`shortFieldName` strips the declaring type prefix from fully-qualified field names (e.g., `com.example.Foo.price` → `price`) since the location already shows the class.

```java
    private String shortFieldName(String fqField) {
        if (fqField == null) return "?";
        int dot = fqField.lastIndexOf('.');
        return dot >= 0 ? fqField.substring(dot + 1) : fqField;
    }
```

`formatCompactValue` converts a value to a short string suitable for compact output. Add:

```java
    @SuppressWarnings("unchecked")
    private String formatCompactValue(Object val) {
        if (val == null) return "null";
        if (val instanceof String s) return "\"" + s + "\"";
        if (val instanceof Number || val instanceof Boolean) return val.toString();
        if (val instanceof Map<?,?> map) {
            // For objects, show type if available, otherwise just {...}
            Object type = ((Map<String, Object>) map).get("type");
            Object value = ((Map<String, Object>) map).get("value");
            if (value != null) return String.valueOf(value);
            if (type != null) return "<" + type + ">";
            return "{...}";
        }
        if (val instanceof List<?> list) return "[" + list.size() + " items]";
        return val.toString();
    }
```

- [ ] **Step 3: Refactor printOutput into format dispatch**

The current `printOutput` method contains the JSON printing logic (the `StringBuilder` with `toJson` calls). **Extract** that body into a new method called `printJsonOutput`, then **replace** `printOutput` with a dispatch:

```java
    private void printOutput() {
        if (hits.isEmpty()) return;
        switch (format) {
            case "compact" -> printCompactOutput();
            case "eval" -> printEvalOutput();
            case "json" -> printJsonOutput();
        }
    }

    private void printJsonOutput() {
        // This is the EXISTING body that was in printOutput — move it here unchanged
        StringBuilder sb = new StringBuilder();
        sb.append("[\n");
        for (int i = 0; i < hits.size(); i++) {
            if (i > 0) sb.append(",\n");
            toJson(hits.get(i), sb, 1);
        }
        sb.append("\n]");
        System.out.println(sb);
    }

    private void printEvalOutput() {
        // Placeholder — implemented in Task 6
    }
```

- [ ] **Step 4: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

- [ ] **Step 5: Test compact format manually with the test-projects**

Run:
```bash
java skills/java-debugger/scripts/DebugInspector.java \
  --maven-project test-projects/debug-testbed \
  --test "com.example.debugtestbed.TemperatureStatsTest#averageFahrenheitShouldExcludeNullReadings" \
  --break "com.example.debugtestbed.TemperatureStats:34" \
  --eval "validCount" \
  --eval "sum" \
  --no-locals \
  --port 6010
```

Expected: one-line output starting with `HIT com.example.debugtestbed.TemperatureStats:34` (or a nearby line) with eval values.

- [ ] **Step 6: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: compact output format (new default)"
```

### Task 6: Eval (JSONL) output format

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java` — fill in `printEvalOutput`

- [ ] **Step 1: Implement printEvalOutput**

Replace the placeholder:

```java
    @SuppressWarnings("unchecked")
    private void printEvalOutput() {
        for (Map<String, Object> hit : hits) {
            Map<String, Object> line = new LinkedHashMap<>();
            // Add location for context
            line.put("location", hit.get("location"));

            Map<String, Object> locals = (Map<String, Object>) hit.get("locals");
            if (locals != null && !locals.isEmpty()) {
                line.put("locals", locals);
            }
            Map<String, Object> evals = (Map<String, Object>) hit.get("eval");
            if (evals != null && !evals.isEmpty()) {
                line.put("eval", evals);
            }

            // For watchpoint/exception events, include event-specific fields
            String event = (String) hit.get("event");
            if (event != null) {
                line.put("event", event);
                if (hit.containsKey("field")) line.put("field", hit.get("field"));
                if (hit.containsKey("oldValue")) line.put("oldValue", hit.get("oldValue"));
                if (hit.containsKey("newValue")) line.put("newValue", hit.get("newValue"));
                if (hit.containsKey("value")) line.put("value", hit.get("value"));
                if (hit.containsKey("exceptionType")) line.put("exceptionType", hit.get("exceptionType"));
                if (hit.containsKey("message")) line.put("message", hit.get("message"));
            }

            // Print as single-line JSON (no pretty-printing)
            StringBuilder sb = new StringBuilder();
            toJsonInline(line, sb);
            System.out.println(sb);
        }
    }
```

- [ ] **Step 2: Add toJsonInline helper for single-line JSON**

```java
    @SuppressWarnings("unchecked")
    private void toJsonInline(Object obj, StringBuilder sb) {
        if (obj == null) { sb.append("null"); return; }
        if (obj instanceof Boolean b) { sb.append(b); return; }
        if (obj instanceof Number n) { sb.append(n); return; }
        if (obj instanceof String s) { sb.append('"').append(escapeJson(s)).append('"'); return; }
        if (obj instanceof Map<?,?> map) {
            sb.append('{');
            int j = 0;
            for (var entry : ((Map<String, Object>) map).entrySet()) {
                if (j++ > 0) sb.append(',');
                sb.append('"').append(escapeJson(entry.getKey())).append("\":");
                toJsonInline(entry.getValue(), sb);
            }
            sb.append('}');
            return;
        }
        if (obj instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(',');
                toJsonInline(list.get(i), sb);
            }
            sb.append(']');
            return;
        }
        sb.append('"').append(escapeJson(obj.toString())).append('"');
    }
```

- [ ] **Step 3: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

- [ ] **Step 4: Test eval format with the test-projects**

Run:
```bash
java skills/java-debugger/scripts/DebugInspector.java \
  --maven-project test-projects/debug-testbed \
  --test "com.example.debugtestbed.TemperatureStatsTest#averageFahrenheitShouldExcludeNullReadings" \
  --break "com.example.debugtestbed.TemperatureStats:34" \
  --eval "validCount" \
  --eval "sum" \
  --no-locals \
  --format eval \
  --port 6011
```

Expected: single-line JSON with `"location"`, `"eval"` keys. No wrapping array.

- [ ] **Step 5: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: eval (JSONL) output format with namespaced locals/eval keys"
```

---

## Chunk 3: Hit Control — max-hits, count-only, auto-advance

### Task 7: Max-hits limiting with breakpoint disabling

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java:252-297` (processEvents)

- [ ] **Step 1: Add hit-limit logic to the event loop**

In `processEvents()`, after each `hits.add(...)` call for BreakpointEvent, ModificationWatchpointEvent, AccessWatchpointEvent, and ExceptionEvent, add a check. The cleanest approach is to extract a helper:

Add a field:

```java
    private boolean hitLimitReached = false;
```

Add a helper method:

```java
    private void checkHitLimit() {
        if (!countOnly && hits.size() >= maxHits && !hitLimitReached) {
            hitLimitReached = true;
            System.err.println("Warning: hit limit reached (" + maxHits + "), use --max-hits to increase");
            // Disable all breakpoint/watchpoint requests to let VM run at full speed
            EventRequestManager erm = vm.eventRequestManager();
            erm.breakpointRequests().forEach(erm::deleteEventRequest);
            erm.accessWatchpointRequests().forEach(erm::deleteEventRequest);
            erm.modificationWatchpointRequests().forEach(erm::deleteEventRequest);
            // Keep exception requests and ClassPrepare active (lightweight)
        }
    }
```

- [ ] **Step 2: Call checkHitLimit after each hits.add() in processEvents**

After each `hits.add(...)` call in the event loop (there are 4: BreakpointEvent, ModificationWatchpointEvent, AccessWatchpointEvent, ExceptionEvent), add:

```java
                    checkHitLimit();
```

- [ ] **Step 3: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

- [ ] **Step 4: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: --max-hits with breakpoint disabling for hot-loop safety"
```

### Task 8: Count-only mode

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java` — processEvents, printOutput

- [ ] **Step 1: Add a hit counter map**

Add to runtime state:

```java
    private final Map<String, Integer> hitCounts = new LinkedHashMap<>();
```

- [ ] **Step 2: Update processEvents for count-only mode**

In the BreakpointEvent handler, replace:

```java
                } else if (event instanceof BreakpointEvent bpe) {
                    hits.add(captureBreakpointState(bpe.location(), bpe.thread()));
```

with:

```java
                } else if (event instanceof BreakpointEvent bpe) {
                    if (countOnly) {
                        String key = bpe.location().declaringType().name() + ":" + bpe.location().lineNumber()
                            + " " + bpe.location().method().name() + "()";
                        hitCounts.merge(key, 1, Integer::sum);
                    } else {
                        hits.add(captureBreakpointState(bpe.location(), bpe.thread()));
                        checkHitLimit();
                    }
```

Do the same for watchpoint and exception events — in count-only mode, just count; otherwise capture + checkHitLimit.

- [ ] **Step 3: Add printCountOutput method**

```java
    private void printCountOutput() {
        for (var entry : hitCounts.entrySet()) {
            System.out.println(entry.getKey() + " — " + entry.getValue() + " hits");
        }
    }
```

- [ ] **Step 4: Replace printOutput to handle count-only**

**Replace** the `printOutput` method from Task 5 with this version that adds count-only dispatch:

```java
    private void printOutput() {
        if (countOnly) {
            printCountOutput();
            return;
        }
        if (hits.isEmpty()) return;
        switch (format) {
            case "compact" -> printCompactOutput();
            case "eval" -> printEvalOutput();
            case "json" -> printJsonOutput();
        }
    }
```

- [ ] **Step 5: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

- [ ] **Step 6: Test count-only mode**

Run:
```bash
java skills/java-debugger/scripts/DebugInspector.java \
  --maven-project test-projects/debug-testbed \
  --test "com.example.debugtestbed.ScoreAggregatorTest#aggregateShouldNotMutateInputMaps" \
  --break "com.example.debugtestbed.ScoreAggregator:30" \
  --count-only \
  --port 6012
```

Expected: output like `com.example.debugtestbed.ScoreAggregator:30 aggregate() — N hits`

- [ ] **Step 7: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: --count-only mode for hit frequency analysis"
```

### Task 9: Auto-advance past method signatures

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java:221-234` (installRequestsForClass, breakpoint section)

- [ ] **Step 1: Extract auto-advance into a helper method**

Add a helper that both `breakpoints` and `conditionalBreakpoints` loops will call:

```java
    private void installBreakpointAtLine(String className, int line, ReferenceType refType, EventRequestManager erm) {
        try {
            List<Location> locs = refType.locationsOfLine(line);
            if (!locs.isEmpty()) {
                erm.createBreakpointRequest(locs.get(0)).enable();
            } else {
                // Auto-advance: try next 3 lines (handles method signature lines)
                boolean found = false;
                for (int offset = 1; offset <= 3 && !found; offset++) {
                    List<Location> altLocs = refType.locationsOfLine(line + offset);
                    if (!altLocs.isEmpty()) {
                        erm.createBreakpointRequest(altLocs.get(0)).enable();
                        System.err.println("Note: no code at " + className + ":" + line
                            + ", breakpoint set at " + className + ":" + (line + offset));
                        found = true;
                    }
                }
                if (!found) {
                    System.err.println("Warning: no code at " + className + ":" + line + " (or next 3 lines)");
                }
            }
        } catch (AbsentInformationException e) {
            System.err.println("Warning: no debug info for " + className + " (compile with -g)");
        }
    }
```

- [ ] **Step 2: Update breakpoint installation to use the helper**

Replace the breakpoint loop in `installRequestsForClass` (lines 221-235) and add a conditional breakpoint loop:

```java
        for (String[] bp : breakpoints) {
            if (bp[0].equals(className)) {
                installBreakpointAtLine(className, Integer.parseInt(bp[1]), refType, erm);
            }
        }

        for (String[] cbp : conditionalBreakpoints) {
            if (cbp[0].equals(className)) {
                installBreakpointAtLine(className, Integer.parseInt(cbp[1]), refType, erm);
            }
        }
```

- [ ] **Step 3: Update configureEventRequests to include conditional breakpoint classes**

In `configureEventRequests` (line 196), the `neededClasses` set must also include classes from `conditionalBreakpoints`:

```java
        for (String[] cbp : conditionalBreakpoints) neededClasses.add(cbp[0]);
```

- [ ] **Step 4: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

- [ ] **Step 5: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: auto-advance breakpoints past method signatures (try +1/+2/+3)"
```

---

## Chunk 4: Conditional Breakpoints

### Task 10: Condition evaluation engine

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java` — new `evaluateCondition` method, update `evaluateExpr`

This task adds the condition evaluation logic. It extends the existing expression resolution machinery with comparison operators and literal parsing.

- [ ] **Step 1: Add resolveConditionSide helper**

This resolves a condition operand — tries literal parsing first, then expression resolution. Used by the condition evaluator.

```java
    private Object resolveConditionSide(String expr, StackFrame frame, ThreadReference thread) throws Exception {
        String trimmed = expr.trim();
        // Try literal first
        if ("null".equals(trimmed)) return null;
        if ("true".equals(trimmed)) return Boolean.TRUE;
        if ("false".equals(trimmed)) return Boolean.FALSE;
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) return trimmed.substring(1, trimmed.length() - 1);
        // Try numeric literal
        try { return Long.parseLong(trimmed); } catch (NumberFormatException ignored) {}
        try { return Double.parseDouble(trimmed); } catch (NumberFormatException ignored) {}
        // Resolve as expression
        return resolveRef(trimmed, frame, thread);
    }
```

- [ ] **Step 2: Add evaluateCondition method**

This is the core of conditional breakpoints. It parses the condition, resolves both sides, and compares.

```java
    private boolean evaluateCondition(String condition, StackFrame frame, ThreadReference thread) throws Exception {
        // Find the operator
        String[] operators = {">=", "<=", "!=", "==", ">", "<"};
        String op = null;
        int opIdx = -1;
        for (String candidate : operators) {
            int idx = condition.indexOf(candidate);
            if (idx > 0) {
                op = candidate;
                opIdx = idx;
                break;
            }
        }

        if (op == null) {
            // No operator — evaluate as boolean expression (e.g., "list.isEmpty()")
            Object result = resolveRef(condition.trim(), frame, thread);
            if (result instanceof BooleanValue bv) return bv.value();
            if (result instanceof Boolean b) return b;
            return result != null; // non-null is truthy
        }

        String leftExpr = condition.substring(0, opIdx).trim();
        String rightExpr = condition.substring(opIdx + op.length()).trim();

        Object left = resolveConditionSide(leftExpr, frame, thread);
        Object right = resolveConditionSide(rightExpr, frame, thread);

        // Unwrap JDI values to Java values for comparison
        left = unwrapJdiValue(left);
        right = unwrapJdiValue(right);

        return compareValues(left, right, op);
    }

    private Object unwrapJdiValue(Object val) {
        if (val instanceof IntegerValue v) return (long) v.value();
        if (val instanceof LongValue v) return v.value();
        if (val instanceof ShortValue v) return (long) v.value();
        if (val instanceof ByteValue v) return (long) v.value();
        if (val instanceof FloatValue v) return v.value();
        if (val instanceof DoubleValue v) return v.value();
        if (val instanceof BooleanValue v) return v.value();
        if (val instanceof CharValue v) return (long) v.value();
        if (val instanceof StringReference v) return v.value();
        return val; // ObjectReference, null, or already-unwrapped literal
    }

    private boolean compareValues(Object left, Object right, String op) {
        // Null comparisons
        if ("==".equals(op)) {
            if (left == null && right == null) return true;
            if (left == null || right == null) return false;
            if (left instanceof ObjectReference lo && right instanceof ObjectReference ro)
                return lo.uniqueID() == ro.uniqueID();
            return left.equals(right);
        }
        if ("!=".equals(op)) return !compareValues(left, right, "==");

        // Numeric comparisons
        if (left instanceof Number ln && right instanceof Number rn) {
            double ld = ln.doubleValue();
            double rd = rn.doubleValue();
            return switch (op) {
                case ">" -> ld > rd;
                case "<" -> ld < rd;
                case ">=" -> ld >= rd;
                case "<=" -> ld <= rd;
                default -> false;
            };
        }

        throw new RuntimeException("Cannot compare " + left + " " + op + " " + right
            + " (types: " + (left == null ? "null" : left.getClass().getSimpleName())
            + ", " + (right == null ? "null" : right.getClass().getSimpleName()) + ")");
    }
```

- [ ] **Step 3: Update evaluateExpr to use the unified comparison logic**

Replace the existing `evaluateExpr` method (lines 426-439) with:

```java
    private Object evaluateExpr(String expr, StackFrame frame, ThreadReference thread) throws Exception {
        // Check if this is a comparison expression
        String[] operators = {">=", "<=", "!=", "==", ">", "<"};
        for (String op : operators) {
            int idx = expr.indexOf(op);
            if (idx > 0) {
                return evaluateCondition(expr, frame, thread);
            }
        }
        // Simple expression — resolve and format
        return resolveAndFormat(expr.trim(), frame, thread);
    }
```

- [ ] **Step 4: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

- [ ] **Step 5: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: condition evaluation engine with comparison operators and literal parsing"
```

### Task 11: Wire conditional breakpoints into the event loop

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java` — processEvents (BreakpointEvent handler)

- [ ] **Step 1: Add tracking fields for condition stats**

```java
    private int conditionTotal = 0;    // Total condition evaluations
    private int conditionPassed = 0;   // Conditions that passed
    private String lastConditionError = null;
```

- [ ] **Step 2: Add a method to find the condition for a breakpoint location**

```java
    private String getConditionForLocation(Location loc) {
        String className = loc.declaringType().name();
        int line = loc.lineNumber();
        for (String[] cbp : conditionalBreakpoints) {
            if (cbp[0].equals(className)) {
                // Check if the line matches (accounting for auto-advance)
                int targetLine = Integer.parseInt(cbp[1]);
                if (line >= targetLine && line <= targetLine + 3) {
                    return cbp[2];
                }
            }
        }
        return null;
    }

    private boolean hasUnconditionalBreakpoint(Location loc) {
        String className = loc.declaringType().name();
        String line = String.valueOf(loc.lineNumber());
        for (String[] bp : breakpoints) {
            if (bp[0].equals(className)) {
                int targetLine = Integer.parseInt(bp[1]);
                // Account for auto-advance
                if (loc.lineNumber() >= targetLine && loc.lineNumber() <= targetLine + 3) {
                    return true;
                }
            }
        }
        return false;
    }
```

- [ ] **Step 3: Update the BreakpointEvent handler in processEvents**

Replace:

```java
                } else if (event instanceof BreakpointEvent bpe) {
                    if (countOnly) {
                        // count-only logic from Task 8
                    } else {
                        hits.add(captureBreakpointState(bpe.location(), bpe.thread()));
                        checkHitLimit();
                    }
```

with:

```java
                } else if (event instanceof BreakpointEvent bpe) {
                    String condition = getConditionForLocation(bpe.location());
                    boolean capture = true;

                    if (condition != null) {
                        conditionTotal++;
                        try {
                            StackFrame frame = bpe.thread().frame(0);
                            capture = evaluateCondition(condition, frame, bpe.thread());
                            if (capture) conditionPassed++;
                        } catch (Exception e) {
                            lastConditionError = e.getMessage();
                            capture = false;
                            if (conditionTotal == 1) {
                                System.err.println("Warning: condition evaluation failed at "
                                    + bpe.location().declaringType().name() + ":" + bpe.location().lineNumber()
                                    + ": " + e.getMessage());
                            }
                        }
                        // If there's also an unconditional breakpoint here, capture anyway
                        if (!capture && hasUnconditionalBreakpoint(bpe.location())) {
                            capture = true;
                        }
                    }

                    if (capture) {
                        if (countOnly) {
                            String key = bpe.location().declaringType().name() + ":" + bpe.location().lineNumber()
                                + " " + bpe.location().method().name() + "()";
                            hitCounts.merge(key, 1, Integer::sum);
                        } else {
                            hits.add(captureBreakpointState(bpe.location(), bpe.thread()));
                            checkHitLimit();
                        }
                    }
```

- [ ] **Step 4: Add end-of-run summary for condition failures**

In the `run()` method, after `processEvents()` returns and before `printOutput()`, add:

```java
        if (conditionTotal > 0 && conditionPassed == 0) {
            System.err.println("Warning: condition never matched — 0 of " + conditionTotal
                + " hits passed, last error: " + (lastConditionError != null ? lastConditionError : "condition was false"));
        }
```

- [ ] **Step 5: Verify compilation**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

- [ ] **Step 6: Test conditional breakpoints with test-projects**

Run:
```bash
java skills/java-debugger/scripts/DebugInspector.java \
  --maven-project test-projects/debug-testbed \
  --test "com.example.debugtestbed.OrderProcessorTest#calculateTotalShouldNotMutateItemPrices" \
  --break-if "com.example.debugtestbed.OrderProcessor:43" "item.getPrice() > 10.0" \
  --eval "item.getPrice()" \
  --no-locals \
  --port 6013
```

Expected: only captures hits where item price > 10.0.

- [ ] **Step 7: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: conditional breakpoints with --break-if"
```

---

## Chunk 5: Documentation and Release

### Task 12: Update --help text

**Files:**
- Modify: `skills/java-debugger/scripts/DebugInspector.java:573-600` (printUsage)

- [ ] **Step 1: Replace the printUsage method**

```java
    private void printUsage() {
        System.out.println("""
            DebugInspector - JDI-based non-interactive Java debugger

            Usage:
              java DebugInspector.java --maven-project <dir> --test <class#method> --break <class:line> [options]
              java DebugInspector.java --attach --port <port> --break <class:line> [options]

            Modes:
              --maven-project <dir>   Start Maven test in debug mode, attach, inspect
              --gradle-project <dir>  Start Gradle test in debug mode, attach, inspect
              --attach                Attach to already-running JVM

            Required (at least one):
              --break <class:line>       Set breakpoint (repeatable)
              --break-if <class:line> <condition>  Conditional breakpoint (repeatable)

            Options:
              --test <class#method>   Test to run (required for maven/gradle mode)
              --watch <class.field>   Watch field access/modification (repeatable)
              --eval <expr>           Evaluate expression at breakpoint (repeatable)
              --catch <exception>     Break on exception type
              --no-locals             Don't dump local variables
              --port <port>           Debug port (default: 5005, always override this)
              --timeout <seconds>     Timeout (default: 30)
              --max-depth <n>         Object inspection depth (default: 2)
              --max-elements <n>      Max collection elements (default: 10)
              --format <mode>         Output format: compact (default), eval, json
              --stack-depth <n>       Max stack frames after filtering (default: 10, json only)
              --stack-full            Show all stack frames (disable framework filtering)
              --max-hits <n>          Max breakpoint hits to capture (default: 50)
              --count-only            Count hits per location, no state capture

            Exit codes:
              0  Success
              1  Error (bad args, connection failure)
              2  Timeout (with partial results if any were captured)
            """);
    }
```

- [ ] **Step 2: Verify compilation and help output**

Run: `java --source 21 skills/java-debugger/scripts/DebugInspector.java --help`

Expected: updated help text with all new flags.

- [ ] **Step 3: Commit**

```bash
git add skills/java-debugger/scripts/DebugInspector.java
git commit -m "feat: update --help with all new flags and exit codes"
```

### Task 13: Rewrite SKILL.md

**Files:**
- Modify: `skills/java-debugger/SKILL.md`

- [ ] **Step 1: Rewrite SKILL.md**

Replace the entire file. The new version:

- Keeps the same frontmatter (name, description, allowed-tools)
- Updates the description to mention compact default output
- Keeps "When to Use" and "When Not to Use" sections
- Replaces the "Basic Usage" section with examples that don't use `--format` (compact is default)
- Adds a **Quick Reference** section after basic usage
- Updates **Core Debugging Patterns** — replaces Pattern 1-5 with updated versions plus new patterns:
  - Pattern 6: Narrowing with count-only first
  - Pattern 7: Conditional breakpoints for hot paths
  - Pattern 8: Multi-module Maven projects
- Updates **Reading the Output** to show compact format as primary, eval and json as secondary
- Updates **All Options Reference** table with all new flags
- Updates **Debugging Workflow** to use count-only → targeted breakpoints flow
- Updates **Troubleshooting** with new exit codes

The full SKILL.md content is long — write it in one pass to ensure consistency. Key principles:
- Default examples use no `--format` flag
- Always use `--no-locals` in examples unless locals are specifically needed
- Always use unique ports (6001-6099)
- Guide Claude toward `--count-only` before setting breakpoints on hot paths
- Guide Claude toward `--break-if` when loop counts are high

- [ ] **Step 2: Review the written SKILL.md for consistency with DebugInspector.java**

Read both files and verify flag names, defaults, and behavior descriptions match.

- [ ] **Step 3: Commit**

```bash
git add skills/java-debugger/SKILL.md
git commit -m "docs: rewrite SKILL.md for new defaults, formats, and patterns"
```

### Task 14: Version bump and final verification

**Files:**
- Modify: `.claude-plugin/plugin.json`

- [ ] **Step 1: Bump version to 0.2.0**

In `.claude-plugin/plugin.json`, change `"version": "0.1.1"` to `"version": "0.2.0"`.

- [ ] **Step 2: Run a full end-to-end test with the test-projects**

Test 1 — compact format (default):
```bash
java skills/java-debugger/scripts/DebugInspector.java \
  --maven-project test-projects/debug-testbed \
  --test "com.example.debugtestbed.TemperatureStatsTest#averageFahrenheitShouldExcludeNullReadings" \
  --break "com.example.debugtestbed.TemperatureStats:34" \
  --eval "validCount" \
  --eval "sum" \
  --no-locals \
  --port 6020
```

Test 2 — count-only:
```bash
java skills/java-debugger/scripts/DebugInspector.java \
  --maven-project test-projects/debug-testbed \
  --test "com.example.debugtestbed.ScoreAggregatorTest#aggregateShouldNotMutateInputMaps" \
  --break "com.example.debugtestbed.ScoreAggregator:30" \
  --count-only \
  --port 6021
```

Test 3 — conditional breakpoint:
```bash
java skills/java-debugger/scripts/DebugInspector.java \
  --maven-project test-projects/debug-testbed \
  --test "com.example.debugtestbed.OrderProcessorTest#calculateTotalShouldNotMutateItemPrices" \
  --break-if "com.example.debugtestbed.OrderProcessor:43" "item.getPrice() > 10.0" \
  --eval "item.getPrice()" \
  --no-locals \
  --port 6022
```

Test 4 — json format (backward compat):
```bash
java skills/java-debugger/scripts/DebugInspector.java \
  --maven-project test-projects/debug-testbed \
  --test "com.example.debugtestbed.TemperatureStatsTest#averageFahrenheitShouldExcludeNullReadings" \
  --break "com.example.debugtestbed.TemperatureStats:34" \
  --format json \
  --port 6023
```

Verify: exit code 0 for all, output matches expected format, stack traces are filtered in json mode.

- [ ] **Step 3: Commit**

```bash
git add .claude-plugin/plugin.json
git commit -m "release: bump version to 0.2.0"
```
