---
name: java-debugger
description: Debug Java code by inspecting program state at breakpoints and watchpoints using the bundled DebugInspector tool, instead of adding System.out.println statements or writing throwaway debug programs. Use this skill whenever you need to understand why Java code produces wrong results — especially when test cases fail and you need to observe variable values, object state, or execution flow. Triggers on debugging Java test failures, investigating unexpected behavior, understanding program state, "why does this test fail", "what value does X have", or any situation where you'd otherwise reach for System.out.println or write a temporary main() method to probe values. Even for quick debugging tasks, prefer DebugInspector over modifying source code — it runs in seconds, is non-invasive, and returns structured JSON.
allowed-tools: Bash(java *), Bash(mvn *), Bash(gradle *)
---

# Java Debugger

When you need to understand why Java code misbehaves — wrong return values, unexpected nulls, failed assertions — use the bundled `DebugInspector` tool to inspect program state at runtime. It uses Java's Debug Interface (JDI) to set breakpoints, capture local variables, evaluate expressions, and watch field modifications — all in a single command that returns structured JSON. No code modification needed.

Adding `System.out.println` for debugging is tempting but costly: you modify code, recompile, risk leaving debug artifacts behind, and can only see what you thought to print. DebugInspector lets you inspect anything at any point, including things you didn't anticipate.

## When to Use This Skill

**Use DebugInspector when:**
- A test fails and you need to see what values variables actually hold
- You suspect a logic error but can't tell from reading the code which path executes
- You need to observe object state (field values, collection contents, reference identity)
- You want to check if two references point to the same object (aliasing bugs)
- You need to track down unexpected field mutations
- An exception is thrown and you need the full state at the throw site

**Don't use DebugInspector when:**
- The failure is obvious from the stack trace or error message alone
- The issue is a compilation error, missing dependency, or configuration problem
- A simple assertion in a test would answer your question faster

## The DebugInspector Tool

The tool lives at `scripts/DebugInspector.java` relative to this skill. It's a single-file Java program that uses JDI (Java Debug Interface) to launch a test in debug mode, attach, set breakpoints/watchpoints, collect state, and return structured JSON — all in one command, typically completing in 3-5 seconds.

### Basic Usage (Maven)

```bash
java ${CLAUDE_SKILL_DIR}/scripts/DebugInspector.java \
  --maven-project <project-dir> \
  --test "<fully.qualified.TestClass#testMethod>" \
  --break "<fully.qualified.ClassName>:<line>" \
  --port <unique-port>
```

### Basic Usage (Gradle)

```bash
java ${CLAUDE_SKILL_DIR}/scripts/DebugInspector.java \
  --gradle-project <project-dir> \
  --test "<fully.qualified.TestClass#testMethod>" \
  --break "<fully.qualified.ClassName>:<line>" \
  --port <unique-port>
```

### Attach to Existing JVM

If the JVM is already running with JDWP enabled:

```bash
java ${CLAUDE_SKILL_DIR}/scripts/DebugInspector.java \
  --attach \
  --port <port> \
  --break "<fully.qualified.ClassName>:<line>"
```

### Important: Always specify a unique --port

Use a port other than 5005 (e.g., 6001-6099) to avoid conflicts with other debug sessions. Pick a different port for each concurrent debug run.

## Core Debugging Patterns

### Pattern 1: Inspect locals at a breakpoint

The most common pattern. Set a breakpoint at a line of interest and inspect all local variables:

```bash
java ${CLAUDE_SKILL_DIR}/scripts/DebugInspector.java \
  --maven-project /path/to/project \
  --test "com.example.MyTest#testMethod" \
  --break "com.example.MyClass:42" \
  --port 6001
```

Output includes all local variables with their types, values, and object IDs. For reference types, object IDs let you detect aliasing (two variables pointing to the same object have the same `id`).

### Pattern 2: Evaluate expressions

Use `--eval` to evaluate expressions at breakpoints — variable lookups, field access, and no-arg method calls:

```bash
java ${CLAUDE_SKILL_DIR}/scripts/DebugInspector.java \
  --maven-project /path/to/project \
  --test "com.example.MyTest#testMethod" \
  --break "com.example.MyClass:42" \
  --eval "myList.size()" \
  --eval "myVar.someField" \
  --eval "this.fieldName" \
  --port 6001
```

Supported expression forms:
- `varname` — a local variable (shown in detail)
- `varname.fieldName` — field access on a local variable
- `varname.methodName()` — no-arg method call on a local variable
- `a == b` — reference identity comparison (returns true/false)
- `this.fieldName` — field of the current object

### Pattern 3: Watch field modifications

Use `--watch` to break every time a field is accessed or modified. This is essential for tracking down mutation bugs:

```bash
java ${CLAUDE_SKILL_DIR}/scripts/DebugInspector.java \
  --maven-project /path/to/project \
  --test "com.example.MyTest#testMethod" \
  --watch "com.example.MyClass.fieldName" \
  --port 6001
```

The output shows each modification with old and new values, plus the full stack trace of who modified it. For inner classes, use `$` syntax: `com.example.Outer$Inner.field`.

### Pattern 4: Catch exceptions

Break when a specific exception is thrown to see the state at the throw site:

```bash
java ${CLAUDE_SKILL_DIR}/scripts/DebugInspector.java \
  --maven-project /path/to/project \
  --test "com.example.MyTest#testMethod" \
  --catch "java.lang.NullPointerException" \
  --port 6001
```

### Pattern 5: Multiple breakpoints

Set multiple breakpoints to trace execution through a method:

```bash
java ${CLAUDE_SKILL_DIR}/scripts/DebugInspector.java \
  --maven-project /path/to/project \
  --test "com.example.MyTest#testMethod" \
  --break "com.example.MyClass:25" \
  --break "com.example.MyClass:31" \
  --break "com.example.MyClass:35" \
  --port 6001
```

Each breakpoint hit appears as a separate entry in the JSON output with its own locals snapshot.

## Reading the Output

The tool outputs a JSON array. Each element is a breakpoint/watchpoint hit:

```json
[
  {
    "location": "com.example.MyClass:42",
    "method": "myMethod",
    "stack": ["com.example.MyClass.myMethod:42", "com.example.MyTest.testMethod:15", ...],
    "locals": {
      "myVar": 42,
      "myString": "hello",
      "myObj": {"type": "com.example.Foo", "id": 1832, "fields": {"name": "bar", "count": 3}},
      "myList": {"type": "java.util.ArrayList", "id": 1840, "fields": {...}}
    },
    "eval": {
      "myList.size()": 5,
      "a == b": true
    }
  }
]
```

Key things to look for:
- **Object IDs**: Two variables with the same `id` reference the same object (aliasing)
- **Field values**: Check if fields hold expected values
- **`null` values**: Variables that shouldn't be null
- **Eval results**: Computed values, method return values, identity comparisons

For watchpoint events, additional fields appear:
```json
{
  "event": "field_modification",
  "field": "com.example.MyClass.price",
  "oldValue": 10.0,
  "newValue": 11.0
}
```

## Debugging Workflow

1. **Read the failing test** to understand what's expected
2. **Read the source code** under test to form a hypothesis about where the bug might be
3. **Run DebugInspector** with breakpoints at suspicious locations
4. **Analyze the JSON output** — compare actual variable values against expected values
5. **Iterate** if needed — adjust breakpoints based on what you learned, run again
6. **Fix the bug** once you understand the root cause
7. **Run the test** to verify the fix

Each DebugInspector invocation takes 3-5 seconds, so iterating is cheap.

## All Options Reference

| Option | Description |
|--------|-------------|
| `--maven-project <dir>` | Start Maven surefire in debug mode |
| `--gradle-project <dir>` | Start Gradle test in debug mode |
| `--attach` | Attach to an already-running JVM |
| `--test <class#method>` | Test to run (required for maven/gradle mode) |
| `--break <class:line>` | Set breakpoint (repeatable) |
| `--watch <class.field>` | Watch field access/modification (repeatable) |
| `--eval <expr>` | Evaluate expression at breakpoint (repeatable) |
| `--catch <exception>` | Break when exception is thrown |
| `--no-locals` | Skip dumping local variables |
| `--port <port>` | Debug port (default: 5005, always override this) |
| `--timeout <seconds>` | Max wait time (default: 30) |
| `--max-depth <n>` | Object inspection depth (default: 2) |
| `--max-elements <n>` | Max collection elements to show (default: 10) |

## Troubleshooting

Read `references/build-tool-debug.md` for build-tool-specific debug configuration and common issues (port conflicts, test timeouts, missing debug info).
