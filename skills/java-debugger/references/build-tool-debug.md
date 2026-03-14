# Build Tool Debug Configuration

## Table of Contents
1. [Maven Surefire](#maven-surefire)
2. [Maven Failsafe](#maven-failsafe)
3. [Gradle](#gradle)
4. [Custom JDWP Configuration](#custom-jdwp-configuration)
5. [Troubleshooting](#troubleshooting)

## Maven Surefire

### Basic Usage

```bash
# Debug all tests
mvn -Dmaven.surefire.debug test

# Debug a specific test class
mvn -Dmaven.surefire.debug -Dtest=com.example.MyTest test

# Debug a specific test method
mvn -Dmaven.surefire.debug -Dtest=com.example.MyTest#myTestMethod test

# Multi-module: target a specific module
mvn -pl my-module -Dmaven.surefire.debug -Dtest=com.example.MyTest test
```

### Default Behavior

`-Dmaven.surefire.debug` is equivalent to:
```
-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=5005
```

- **Port:** 5005
- **Suspend:** Yes — the JVM waits for a debugger before starting test execution
- **Transport:** TCP socket

### Custom Debug Arguments

Override the defaults by providing the full JDWP string:
```bash
mvn "-Dmaven.surefire.debug=-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=localhost:8000" test
```

### Useful Surefire Options

```bash
# Disable test timeout (debug mode can trigger timeouts)
mvn -Dmaven.surefire.debug -Dsurefire.timeout=0 test

# Fork mode: ensure single fork for debugging
mvn -Dmaven.surefire.debug -DforkCount=1 test

# Increase JVM memory for the test fork
mvn -Dmaven.surefire.debug -DargLine="-Xmx1g" test
```

### With Test Patterns

```bash
# Wildcard test names
mvn -Dmaven.surefire.debug -Dtest="*Integration*" test

# Multiple test classes
mvn -Dmaven.surefire.debug -Dtest="MyTest,YourTest" test

# Multiple methods
mvn -Dmaven.surefire.debug -Dtest="MyTest#method1+method2" test
```

## Maven Failsafe

For integration tests using the Failsafe plugin:

```bash
# Debug integration tests
mvn -Dmaven.failsafe.debug verify

# Debug a specific integration test
mvn -Dmaven.failsafe.debug -Dit.test=com.example.MyIT verify
```

Same defaults as Surefire (port 5005, suspend=y).

## Gradle

### Basic Usage

```bash
# Debug all tests
gradle test --debug-jvm

# Debug a specific test class
gradle test --debug-jvm --tests "com.example.MyTest"

# Debug a specific test method
gradle test --debug-jvm --tests "com.example.MyTest.myTestMethod"

# Disable parallel execution (important for debugging)
gradle test --debug-jvm --no-parallel
```

### Default Behavior

`--debug-jvm` enables:
```
-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=5005
```

Same defaults as Maven: port 5005, suspend=y.

### Custom Configuration in build.gradle

```gradle
test {
    debugOptions {
        enabled = true
        port = 8000
        server = true
        suspend = true
    }
}
```

### build.gradle.kts (Kotlin DSL)

```kotlin
tasks.test {
    debugOptions {
        enabled.set(true)
        port.set(8000)
        server.set(true)
        suspend.set(true)
    }
}
```

### Useful Gradle Options

```bash
# Single specific test with full output
gradle test --debug-jvm --tests "MyTest" --info

# Clean test results before debugging (forces re-run)
gradle cleanTest test --debug-jvm --tests "MyTest"
```

### Gotchas

- **forkEvery:** If set to a non-zero value, the test JVM may restart during execution. You'll need to reattach the debugger when this happens.
- **JDK 9+ network restrictions:** By default, debug connections are only accepted from localhost. For remote debugging, set host to `"*"` or the machine's IP.
- **Parallel execution:** Debugging with `--parallel` can be confusing. Always use `--no-parallel` for debug sessions.

## Custom JDWP Configuration

The JDWP agent accepts these options:

| Option | Values | Description |
|--------|--------|-------------|
| `transport` | `dt_socket` | TCP socket transport (standard) |
| `server` | `y` / `n` | `y`: JVM listens for debugger. `n`: JVM connects to debugger |
| `suspend` | `y` / `n` | `y`: JVM waits for debugger before running. `n`: JVM runs immediately |
| `address` | `host:port` | Address to listen on or connect to |
| `onthrow` | exception class | Only activate debugger when this exception is thrown |
| `onuncaught` | `y` / `n` | Activate debugger on uncaught exceptions |
| `timeout` | milliseconds | Timeout for debugger connection |

### Direct JVM Invocation

For running a Java program directly (not via build tool):
```bash
java -agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=localhost:5005 \
  -cp target/classes:target/test-classes com.example.MyTest
```

## Troubleshooting

### "Connection refused" when attaching jdb

The test JVM hasn't started yet or isn't listening on the expected port.
- Wait longer before attaching (increase sleep)
- Check the port: `ss -tlnp | grep 5005`
- Verify the JVM started: check Maven/Gradle output

### Test times out during debug session

The JVM is suspended waiting for debugger interaction, and the test framework's timeout fires.
- Maven: add `-Dsurefire.timeout=0`
- Gradle: configure `timeout` in test task or remove timeout settings
- JUnit 5: remove `@Timeout` annotations during debugging

### "Unable to open debugger port" (port already in use)

Another process is using port 5005.
- Find it: `ss -tlnp | grep 5005`
- Kill it or use a different port (see custom JDWP configuration above)

### jdb shows no local variables

Compiled without debug info. Ensure the build includes debug symbols:
- Maven: this is the default for `maven-compiler-plugin`
- Gradle: add `options.compilerArgs << '-g'` to the `compileJava` task
- Verify: `javap -l ClassName.class` should show a `LocalVariableTable`

### jdb hangs after `cont`

No breakpoint is being hit. Verify:
- The breakpoint location is correct (right class, right line number)
- The test actually executes that code path
- Use `catch java.lang.Exception` as a broader net to verify jdb is working
