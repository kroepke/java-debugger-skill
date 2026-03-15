///usr/bin/env java --source 21 "$0" "$@"; exit $?
// ^ shebang trick: this file can be run as ./DebugInspector.java args...

import com.sun.jdi.*;
import com.sun.jdi.connect.*;
import com.sun.jdi.event.*;
import com.sun.jdi.request.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.stream.*;

/**
 * JDI-based debugging tool for non-interactive state inspection.
 *
 * Modes:
 *   --maven-project <dir>   Start Maven surefire in debug mode, attach, inspect, return results
 *   --attach                Attach to an already-running JVM (requires --port)
 *
 * Required:
 *   --test <class#method>   Test to run (Maven mode) or just context (attach mode)
 *   --break <class:line>    Breakpoint location (repeatable)
 *
 * Options:
 *   --watch <class.field>   Watch field access/modification (repeatable)
 *   --eval <expr>           Evaluate expression at breakpoint (repeatable).
 *                           Supports: variable names, var.field, var.method()
 *   --catch <exception>     Break when exception is thrown
 *   --no-locals             Skip dumping local variables (they're shown by default)
 *   --port <port>           Debug port (default: 5005)
 *   --timeout <seconds>     Max time to wait for results (default: 30)
 *   --max-depth <n>         Max depth for object inspection (default: 2)
 *   --max-elements <n>      Max collection elements to show (default: 10)
 *
 * Output: JSON array of breakpoint/watchpoint hits with local variables and evaluations.
 */
public class DebugInspector {

    private static class TimeoutException extends RuntimeException {
        TimeoutException(String msg) { super(msg); }
    }

    // Config
    private String mode = "attach";
    private String projectDir = ".";
    private String testSelector = "";
    private int port = 5005;
    private int timeoutSecs = 30;
    private boolean showLocals = true;
    private int maxDepth = 2;
    private int maxElements = 10;
    private final List<String[]> breakpoints = new ArrayList<>();  // [className, line]
    private final List<String[]> watchpoints = new ArrayList<>();  // [className, fieldName]
    private final List<String> evalExprs = new ArrayList<>();
    private final List<String> catchExceptions = new ArrayList<>();
    private String format = "compact";          // compact, eval, json
    private int stackDepth = 10;
    private boolean stackFull = false;
    private int maxHits = 50;
    private boolean countOnly = false;
    private final List<String[]> conditionalBreakpoints = new ArrayList<>(); // [className, line, condition]

    private static final List<String> FRAMEWORK_PREFIXES = List.of(
        "org.junit", "org.apache.maven", "org.apache.surefire",
        "org.gradle", "worker.org.gradle", "sun.reflect",
        "java.lang.reflect", "jdk.internal", "org.testng", "org.assertj"
    );

    // Runtime state
    private Process buildProcess;
    private final LinkedList<String> buildOutputTail = new LinkedList<>();
    private VirtualMachine vm;
    private final List<Map<String, Object>> hits = new ArrayList<>();
    private final Map<String, Integer> hitCounts = new LinkedHashMap<>();
    private boolean eventLoopTimedOut = false;
    private boolean hitLimitReached = false;
    private int conditionTotal = 0;
    private int conditionPassed = 0;
    private String lastConditionError = null;

    private void checkHitLimit() {
        if (!countOnly && hits.size() >= maxHits && !hitLimitReached) {
            hitLimitReached = true;
            System.err.println("Warning: hit limit reached (" + maxHits + "), use --max-hits to increase");
            EventRequestManager erm = vm.eventRequestManager();
            erm.breakpointRequests().forEach(erm::deleteEventRequest);
            erm.accessWatchpointRequests().forEach(erm::deleteEventRequest);
            erm.modificationWatchpointRequests().forEach(erm::deleteEventRequest);
        }
    }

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

    private void parseArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--maven-project" -> { mode = "maven"; projectDir = args[++i]; }
                case "--gradle-project" -> { mode = "gradle"; projectDir = args[++i]; }
                case "--attach" -> mode = "attach";
                case "--test" -> testSelector = args[++i];
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--timeout" -> timeoutSecs = Integer.parseInt(args[++i]);
                case "--no-locals" -> showLocals = false;
                case "--max-depth" -> maxDepth = Integer.parseInt(args[++i]);
                case "--max-elements" -> maxElements = Integer.parseInt(args[++i]);
                case "--break" -> {
                    String spec = args[++i];
                    int colon = spec.lastIndexOf(':');
                    breakpoints.add(new String[]{spec.substring(0, colon), spec.substring(colon + 1)});
                }
                case "--watch" -> {
                    String spec = args[++i];
                    int dot = spec.lastIndexOf('.');
                    watchpoints.add(new String[]{spec.substring(0, dot), spec.substring(dot + 1)});
                }
                case "--eval" -> evalExprs.add(args[++i]);
                case "--catch" -> catchExceptions.add(args[++i]);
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
                case "--help", "-h" -> { printUsage(); System.exit(0); }
                default -> System.err.println("Unknown option: " + args[i]);
            }
        }
        if (breakpoints.isEmpty() && watchpoints.isEmpty() && catchExceptions.isEmpty() && conditionalBreakpoints.isEmpty()) {
            System.err.println("Error: at least one --break, --break-if, --watch, or --catch is required");
            System.exit(1);
        }
        if (!format.equals("compact") && !format.equals("eval") && !format.equals("json")) {
            System.err.println("Error: --format must be one of: compact, eval, json");
            System.exit(1);
        }
    }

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
        if (conditionTotal > 0 && conditionPassed == 0) {
            System.err.println("Warning: condition never matched — 0 of " + conditionTotal
                + " hits passed, last error: " + (lastConditionError != null ? lastConditionError : "condition was false"));
        }
        printOutput();
        if (eventLoopTimedOut) {
            System.err.println("Warning: timeout after " + timeoutSecs + "s — partial results (" + hits.size() + " hits captured)");
            System.exit(2);
        }
    }

    // ── Build tool integration ──────────────────────────────────────────

    private void startMavenDebug() throws Exception {
        String jdwpArg = "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=localhost:" + port;
        // Prefer Maven wrapper (mvnw) if present in project dir
        String mvnCmd = "mvn";
        File mvnw = new File(projectDir, "mvnw");
        if (mvnw.exists() && mvnw.canExecute()) {
            mvnCmd = mvnw.getAbsolutePath();
        }
        List<String> cmd = List.of(
            mvnCmd, "-q",
            "-Dmaven.surefire.debug=" + jdwpArg,
            "-Dsurefire.timeout=0",
            "-Dtest=" + testSelector,
            "test"
        );
        startBuildProcess(cmd);
    }

    private void startGradleDebug() throws Exception {
        // Prefer Gradle wrapper (gradlew) if present in project dir
        String gradleCmd = "gradle";
        File gradlew = new File(projectDir, "gradlew");
        if (gradlew.exists() && gradlew.canExecute()) {
            gradleCmd = gradlew.getAbsolutePath();
        }
        List<String> cmd = List.of(
            gradleCmd, "-q",
            "test", "--debug-jvm",
            "--tests", testSelector.replace('#', '.')
        );
        startBuildProcess(cmd);
    }

    private void startBuildProcess(List<String> cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(new File(projectDir));
        pb.redirectErrorStream(true);
        buildProcess = pb.start();

        // Capture last 20 lines of output for diagnostics on failure
        Thread drainer = new Thread(() -> {
            try (var r = new BufferedReader(new InputStreamReader(buildProcess.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    synchronized (buildOutputTail) {
                        if (buildOutputTail.size() >= 20) buildOutputTail.removeFirst();
                        buildOutputTail.addLast(line);
                    }
                }
            } catch (IOException ignored) {}
        });
        drainer.setDaemon(true);
        drainer.start();
    }

    private void waitForPort() throws Exception {
        long deadline = System.currentTimeMillis() + timeoutSecs * 1000L;
        while (System.currentTimeMillis() < deadline) {
            // Fail fast if build process died
            if (buildProcess != null && !buildProcess.isAlive()) {
                int exitCode = buildProcess.exitValue();
                String tail = getBuildOutputTail();
                throw new RuntimeException("Build process exited with code " + exitCode
                    + " before debug port opened" + (tail.isEmpty() ? "" : "\n" + tail));
            }
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("localhost", port), 200);
                Thread.sleep(200); // Brief pause for JVM to be fully ready
                return;
            } catch (IOException e) {
                Thread.sleep(300);
            }
        }
        String hint = "";
        if ("maven".equals(mode) && isReactorPom()) {
            hint = " — if this is a multi-module project, point --maven-project at the submodule containing the test class";
        }
        String tail = getBuildOutputTail();
        throw new TimeoutException("Timeout waiting for debug port " + port + " after " + timeoutSecs + "s" + hint
            + (tail.isEmpty() ? "" : "\nBuild output (last lines):\n" + tail));
    }

    private String getBuildOutputTail() {
        synchronized (buildOutputTail) {
            return String.join("\n", buildOutputTail);
        }
    }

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

    // ── JDI attach ─────────────────────────────────────────────────────

    private void attachToVm() throws Exception {
        AttachingConnector connector = Bootstrap.virtualMachineManager()
            .attachingConnectors().stream()
            .filter(c -> c.name().equals("com.sun.jdi.SocketAttach"))
            .findFirst()
            .orElseThrow(() -> new RuntimeException("SocketAttach connector not found"));

        Map<String, Connector.Argument> connArgs = connector.defaultArguments();
        connArgs.get("hostname").setValue("localhost");
        connArgs.get("port").setValue(String.valueOf(port));
        vm = connector.attach(connArgs);
    }

    // ── Event request setup ────────────────────────────────────────────

    private void configureEventRequests() throws Exception {
        EventRequestManager erm = vm.eventRequestManager();

        // Collect all class names that need ClassPrepareRequest
        Set<String> neededClasses = new HashSet<>();
        for (String[] bp : breakpoints) neededClasses.add(bp[0]);
        for (String[] wp : watchpoints) neededClasses.add(wp[0]);
        for (String[] cbp : conditionalBreakpoints) neededClasses.add(cbp[0]);

        for (String className : neededClasses) {
            List<ReferenceType> loaded = vm.classesByName(className);
            if (!loaded.isEmpty()) {
                installRequestsForClass(className, loaded.get(0));
            } else {
                ClassPrepareRequest cpr = erm.createClassPrepareRequest();
                cpr.addClassFilter(className);
                cpr.enable();
            }
        }

        for (String exClass : catchExceptions) {
            List<ReferenceType> types = vm.classesByName(exClass);
            ExceptionRequest er = erm.createExceptionRequest(
                types.isEmpty() ? null : types.get(0), true, true);
            er.enable();
        }
    }

    private void installBreakpointAtLine(String className, int line, ReferenceType refType, EventRequestManager erm) {
        try {
            List<Location> locs = refType.locationsOfLine(line);
            if (!locs.isEmpty()) {
                erm.createBreakpointRequest(locs.get(0)).enable();
            } else {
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

    private void installRequestsForClass(String className, ReferenceType refType) {
        EventRequestManager erm = vm.eventRequestManager();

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

        for (String[] wp : watchpoints) {
            if (wp[0].equals(className)) {
                Field field = refType.fieldByName(wp[1]);
                if (field != null) {
                    erm.createModificationWatchpointRequest(field).enable();
                    erm.createAccessWatchpointRequest(field).enable();
                } else {
                    System.err.println("Warning: field " + wp[1] + " not found in " + className);
                }
            }
        }
    }

    private String getConditionForLocation(Location loc) {
        String className = loc.declaringType().name();
        int line = loc.lineNumber();
        for (String[] cbp : conditionalBreakpoints) {
            if (cbp[0].equals(className)) {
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
        for (String[] bp : breakpoints) {
            if (bp[0].equals(className)) {
                int targetLine = Integer.parseInt(bp[1]);
                if (loc.lineNumber() >= targetLine && loc.lineNumber() <= targetLine + 3) {
                    return true;
                }
            }
        }
        return false;
    }

    // ── Event loop ─────────────────────────────────────────────────────

    private void processEvents() throws Exception {
        vm.resume();
        long deadline = System.currentTimeMillis() + timeoutSecs * 1000L;

        while (System.currentTimeMillis() < deadline) {
            EventSet eventSet = vm.eventQueue().remove(500);
            if (eventSet == null) {
                // Check if build process died
                if (buildProcess != null && !buildProcess.isAlive()) return;
                continue;
            }

            for (Event event : eventSet) {
                if (event instanceof ClassPrepareEvent cpe) {
                    installRequestsForClass(cpe.referenceType().name(), cpe.referenceType());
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
                } else if (event instanceof ModificationWatchpointEvent mwe) {
                    if (countOnly) {
                        String key = mwe.field().declaringType().name() + "." + mwe.field().name() + " (modification)";
                        hitCounts.merge(key, 1, Integer::sum);
                    } else {
                        Map<String, Object> state = captureBreakpointState(mwe.location(), mwe.thread());
                        state.put("event", "field_modification");
                        state.put("field", mwe.field().declaringType().name() + "." + mwe.field().name());
                        state.put("oldValue", formatValue(mwe.valueCurrent(), mwe.thread(), 0));
                        state.put("newValue", formatValue(mwe.valueToBe(), mwe.thread(), 0));
                        hits.add(state);
                        checkHitLimit();
                    }
                } else if (event instanceof AccessWatchpointEvent awe) {
                    if (countOnly) {
                        String key = awe.field().declaringType().name() + "." + awe.field().name() + " (access)";
                        hitCounts.merge(key, 1, Integer::sum);
                    } else {
                        Map<String, Object> state = captureBreakpointState(awe.location(), awe.thread());
                        state.put("event", "field_access");
                        state.put("field", awe.field().declaringType().name() + "." + awe.field().name());
                        state.put("value", formatValue(awe.valueCurrent(), awe.thread(), 0));
                        hits.add(state);
                        checkHitLimit();
                    }
                } else if (event instanceof ExceptionEvent exe) {
                    if (countOnly) {
                        String key = exe.exception().type().name() + " at " + exe.location().declaringType().name()
                            + ":" + exe.location().lineNumber();
                        hitCounts.merge(key, 1, Integer::sum);
                    } else {
                        Map<String, Object> state = captureBreakpointState(exe.location(), exe.thread());
                        state.put("event", "exception");
                        state.put("exceptionType", exe.exception().type().name());
                        try {
                            state.put("message", invokeToString(exe.exception(), exe.thread()));
                        } catch (Exception e) { state.put("message", "unavailable"); }
                        hits.add(state);
                        checkHitLimit();
                    }
                } else if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent) {
                    return;
                }
            }

            try { vm.resume(); } catch (VMDisconnectedException e) { return; }
        }
        eventLoopTimedOut = true;
    }

    // ── State capture ──────────────────────────────────────────────────

    private Map<String, Object> captureBreakpointState(Location loc, ThreadReference thread) throws Exception {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("location", loc.declaringType().name() + ":" + loc.lineNumber());
        state.put("method", loc.method().name());

        // Stack trace (compact) — no method invocations, safe to do first
        try {
            List<String> stack = thread.frames().stream()
                .map(f -> f.location().declaringType().name() + "." +
                           f.location().method().name() + ":" +
                           f.location().lineNumber())
                .filter(frame -> {
                    if (stackFull) return true;
                    int lastColon = frame.lastIndexOf(':');
                    String withoutLine = lastColon >= 0 ? frame.substring(0, lastColon) : frame;
                    int lastDot = withoutLine.lastIndexOf('.');
                    String className = lastDot >= 0 ? withoutLine.substring(0, lastDot) : withoutLine;
                    return !isFrameworkFrame(className);
                })
                .limit(stackDepth)
                .collect(Collectors.toList());
            state.put("stack", stack);
        } catch (IncompatibleThreadStateException e) {
            state.put("stack", List.of("unavailable"));
        }

        // Local variables — collect ALL raw values first (no method invocations),
        // then format them. This avoids frame invalidation from toString() calls.
        if (showLocals) {
            try {
                StackFrame frame = thread.frame(0);
                List<LocalVariable> vars = frame.visibleVariables();
                Map<LocalVariable, Value> rawValues = frame.getValues(vars);

                // Now format — safe even if method invocations invalidate the frame
                Map<String, Object> locals = new LinkedHashMap<>();
                for (LocalVariable var : vars) {
                    Value val = rawValues.get(var);
                    try {
                        locals.put(var.name(), formatValue(val, thread, 0));
                    } catch (Exception e) {
                        locals.put(var.name(), "<error: " + e.getMessage() + ">");
                    }
                }
                state.put("locals", locals);
            } catch (AbsentInformationException e) {
                state.put("locals_error", "compile with -g flag for local variable info");
            } catch (IncompatibleThreadStateException e) {
                state.put("locals_error", "thread state incompatible");
            }
        }

        // Evaluate expressions — re-acquire frame for each since method invocations
        // may invalidate the previous frame reference
        if (!evalExprs.isEmpty()) {
            Map<String, Object> evals = new LinkedHashMap<>();
            for (String expr : evalExprs) {
                try {
                    StackFrame frame = thread.frame(0);
                    evals.put(expr, evaluateExpr(expr, frame, thread));
                } catch (Exception e) {
                    evals.put(expr, "ERROR: " + e.getMessage());
                }
            }
            state.put("eval", evals);
        }

        return state;
    }

    private boolean isFrameworkFrame(String frameClass) {
        for (String prefix : FRAMEWORK_PREFIXES) {
            if (frameClass.startsWith(prefix)) return true;
        }
        return false;
    }

    // ── Value formatting ───────────────────────────────────────────────

    private Object formatValue(Value val, ThreadReference thread, int depth) {
        if (val == null) return "null";
        if (val instanceof BooleanValue v) return v.value();
        if (val instanceof ByteValue v) return v.value();
        if (val instanceof CharValue v) return String.valueOf(v.value());
        if (val instanceof ShortValue v) return v.value();
        if (val instanceof IntegerValue v) return v.value();
        if (val instanceof LongValue v) return v.value();
        if (val instanceof FloatValue v) return v.value();
        if (val instanceof DoubleValue v) return v.value();
        if (val instanceof StringReference v) return v.value();
        if (val instanceof ArrayReference arr) {
            if (depth >= maxDepth) return arr.type().name() + "[" + arr.length() + "]";
            List<Object> items = new ArrayList<>();
            int n = Math.min(arr.length(), maxElements);
            for (int i = 0; i < n; i++) items.add(formatValue(arr.getValue(i), thread, depth + 1));
            if (arr.length() > maxElements) items.add("...(" + arr.length() + " total)");
            return items;
        }
        if (val instanceof ObjectReference obj) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("type", obj.referenceType().name());
            result.put("id", obj.uniqueID());
            if (depth >= maxDepth) return result;

            // For known types, try toString() (safe for immutable types)
            String typeName = obj.referenceType().name();
            boolean safeToString = typeName.startsWith("java.lang.") ||
                                   typeName.startsWith("java.math.") ||
                                   typeName.equals("java.util.UUID");
            if (safeToString) {
                try {
                    result.put("value", invokeToString(obj, thread));
                } catch (Exception e) {
                    result.put("value", "<unavailable>");
                }
                return result;
            }

            // For other objects, show fields (no method invocations needed)
            if (depth < maxDepth) {
                Map<String, Object> fields = new LinkedHashMap<>();
                int fieldCount = 0;
                for (Field f : obj.referenceType().visibleFields()) {
                    if (!f.isStatic() && fieldCount < maxElements) {
                        try {
                            fields.put(f.name(), formatValue(obj.getValue(f), thread, depth + 1));
                        } catch (Exception e) {
                            fields.put(f.name(), "<error>");
                        }
                        fieldCount++;
                    }
                }
                if (!fields.isEmpty()) result.put("fields", fields);
            }
            return result;
        }
        return val.toString();
    }

    // ── Expression evaluation ──────────────────────────────────────────

    private Object evaluateExpr(String expr, StackFrame frame, ThreadReference thread) throws Exception {
        String[] operators = {">=", "<=", "!=", "==", ">", "<"};
        for (String op : operators) {
            int idx = expr.indexOf(op);
            if (idx > 0) {
                return evaluateCondition(expr, frame, thread);
            }
        }
        return resolveAndFormat(expr.trim(), frame, thread);
    }

    private Object resolveConditionSide(String expr, StackFrame frame, ThreadReference thread) throws Exception {
        String trimmed = expr.trim();
        if ("null".equals(trimmed)) return null;
        if ("true".equals(trimmed)) return Boolean.TRUE;
        if ("false".equals(trimmed)) return Boolean.FALSE;
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) return trimmed.substring(1, trimmed.length() - 1);
        try { return Long.parseLong(trimmed); } catch (NumberFormatException ignored) {}
        try { return Double.parseDouble(trimmed); } catch (NumberFormatException ignored) {}
        return resolveRef(trimmed, frame, thread);
    }

    private boolean evaluateCondition(String condition, StackFrame frame, ThreadReference thread) throws Exception {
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
            Object result = resolveRef(condition.trim(), frame, thread);
            if (result instanceof BooleanValue bv) return bv.value();
            if (result instanceof Boolean b) return b;
            return result != null;
        }

        String leftExpr = condition.substring(0, opIdx).trim();
        String rightExpr = condition.substring(opIdx + op.length()).trim();

        Object left = resolveConditionSide(leftExpr, frame, thread);
        Object right = resolveConditionSide(rightExpr, frame, thread);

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
        return val;
    }

    private boolean compareValues(Object left, Object right, String op) {
        if ("==".equals(op)) {
            if (left == null && right == null) return true;
            if (left == null || right == null) return false;
            if (left instanceof ObjectReference lo && right instanceof ObjectReference ro)
                return lo.uniqueID() == ro.uniqueID();
            return left.equals(right);
        }
        if ("!=".equals(op)) return !compareValues(left, right, "==");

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

    private Object resolveRef(String expr, StackFrame frame, ThreadReference thread) throws Exception {
        String[] parts = expr.split("\\.");
        Value current = null;

        // First part: local variable or 'this'
        if ("this".equals(parts[0])) {
            current = frame.thisObject();
        } else {
            try {
                LocalVariable var = frame.visibleVariableByName(parts[0]);
                if (var != null) current = frame.getValue(var);
            } catch (AbsentInformationException e) {
                throw new RuntimeException("No debug info available");
            }
        }

        // Navigate dot path
        for (int i = 1; i < parts.length && current instanceof ObjectReference obj; i++) {
            String member = parts[i];
            if (member.endsWith("()")) {
                // Method call
                String methodName = member.substring(0, member.length() - 2);
                current = invokeMethod(obj, methodName, thread);
            } else {
                // Field access
                Field f = obj.referenceType().fieldByName(member);
                if (f != null) {
                    current = obj.getValue(f);
                } else {
                    throw new RuntimeException("Field '" + member + "' not found on " + obj.referenceType().name());
                }
            }
        }
        return current;
    }

    private Object resolveAndFormat(String expr, StackFrame frame, ThreadReference thread) throws Exception {
        Object ref = resolveRef(expr, frame, thread);
        if (ref instanceof Value v) return formatValue(v, thread, 0);
        return ref;
    }

    // ── JDI method invocation helpers ──────────────────────────────────

    private String invokeToString(ObjectReference obj, ThreadReference thread) throws Exception {
        Method m = obj.referenceType().methodsByName("toString", "()Ljava/lang/String;").get(0);
        StringReference result = (StringReference) obj.invokeMethod(
            thread, m, Collections.emptyList(), ObjectReference.INVOKE_SINGLE_THREADED);
        return result.value();
    }

    private Value invokeMethod(ObjectReference obj, String name, ThreadReference thread) throws Exception {
        List<Method> methods = obj.referenceType().methodsByName(name);
        // Find a no-arg method
        Method m = methods.stream()
            .filter(method -> method.argumentTypeNames().isEmpty())
            .findFirst()
            .orElseThrow(() -> new RuntimeException("No no-arg method '" + name + "' on " + obj.referenceType().name()));
        return obj.invokeMethod(thread, m, Collections.emptyList(), ObjectReference.INVOKE_SINGLE_THREADED);
    }

    // ── Cleanup ────────────────────────────────────────────────────────

    private void cleanup() {
        try { if (vm != null) vm.dispose(); } catch (Exception ignored) {}
        if (buildProcess != null) {
            buildProcess.destroyForcibly();
            try { buildProcess.waitFor(); } catch (InterruptedException ignored) {}
        }
    }

    // ── JSON output ────────────────────────────────────────────────────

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

    private void printCountOutput() {
        for (var entry : hitCounts.entrySet()) {
            System.out.println(entry.getKey() + " \u2014 " + entry.getValue() + " hits");
        }
    }

    private void printJsonOutput() {
        StringBuilder sb = new StringBuilder();
        sb.append("[\n");
        for (int i = 0; i < hits.size(); i++) {
            if (i > 0) sb.append(",\n");
            toJson(hits.get(i), sb, 1);
        }
        sb.append("\n]");
        System.out.println(sb);
    }

    @SuppressWarnings("unchecked")
    private void printEvalOutput() {
        for (Map<String, Object> hit : hits) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("location", hit.get("location"));

            Map<String, Object> locals = (Map<String, Object>) hit.get("locals");
            if (locals != null && !locals.isEmpty()) {
                line.put("locals", locals);
            }
            Map<String, Object> evals = (Map<String, Object>) hit.get("eval");
            if (evals != null && !evals.isEmpty()) {
                line.put("eval", evals);
            }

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

            StringBuilder sb = new StringBuilder();
            toJsonInline(line, sb);
            System.out.println(sb);
        }
    }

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

    private String shortFieldName(String fqField) {
        if (fqField == null) return "?";
        int dot = fqField.lastIndexOf('.');
        return dot >= 0 ? fqField.substring(dot + 1) : fqField;
    }

    @SuppressWarnings("unchecked")
    private String formatCompactValue(Object val) {
        if (val == null) return "null";
        if (val instanceof String s) return "\"" + s + "\"";
        if (val instanceof Number || val instanceof Boolean) return val.toString();
        if (val instanceof Map<?,?> map) {
            Object type = ((Map<String, Object>) map).get("type");
            Object value = ((Map<String, Object>) map).get("value");
            if (value != null) return String.valueOf(value);
            if (type != null) return "<" + type + ">";
            return "{...}";
        }
        if (val instanceof List<?> list) return "[" + list.size() + " items]";
        return val.toString();
    }

    @SuppressWarnings("unchecked")
    private void toJson(Object obj, StringBuilder sb, int indent) {
        if (obj == null) { sb.append("null"); return; }
        if (obj instanceof Boolean b) { sb.append(b); return; }
        if (obj instanceof Number n) { sb.append(n); return; }
        if (obj instanceof String s) { sb.append('"').append(escapeJson(s)).append('"'); return; }
        if (obj instanceof Map<?,?> map) {
            sb.append("{\n");
            int j = 0;
            for (var entry : ((Map<String, Object>) map).entrySet()) {
                if (j++ > 0) sb.append(",\n");
                sb.append("  ".repeat(indent + 1)).append('"').append(escapeJson(entry.getKey())).append("\": ");
                toJson(entry.getValue(), sb, indent + 1);
            }
            sb.append('\n').append("  ".repeat(indent)).append('}');
            return;
        }
        if (obj instanceof List<?> list) {
            if (list.isEmpty()) { sb.append("[]"); return; }
            // Short lists of primitives on one line
            boolean simple = list.stream().allMatch(e -> e instanceof String || e instanceof Number || e instanceof Boolean);
            if (simple && list.size() <= 5) {
                sb.append('[');
                for (int i = 0; i < list.size(); i++) {
                    if (i > 0) sb.append(", ");
                    toJson(list.get(i), sb, indent);
                }
                sb.append(']');
                return;
            }
            sb.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(",\n");
                sb.append("  ".repeat(indent + 1));
                toJson(list.get(i), sb, indent + 1);
            }
            sb.append('\n').append("  ".repeat(indent)).append(']');
            return;
        }
        sb.append('"').append(escapeJson(obj.toString())).append('"');
    }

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

    private static String escapeJson(String s) {
        if (s == null) return "null";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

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
}
