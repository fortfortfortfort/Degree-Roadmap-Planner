import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Independent correctness checks for the degree planner (owner: Kiran Shanker).
 *
 * <p>The checks never call the code they verify. Every property is recomputed
 * from the course list alone, so a bug in {@link GraphAlgorithms} or
 * {@link SemesterPlanner} cannot hide itself.
 *
 * <p>Properties checked:
 * <ol>
 *   <li>Topological order: every course exactly once, each prerequisite before its dependent.</li>
 *   <li>No course is scheduled twice, and completed courses are not rescheduled.</li>
 *   <li>Every prerequisite is finished in a strictly earlier term.</li>
 *   <li>No term exceeds the unit cap, and each reported total matches its courses.</li>
 *   <li>Every course is placed in a term in which it is offered.</li>
 * </ol>
 *
 * <p>Run: {@code javac *.java && java PlanVerifier} (exit code 1 if any check fails).
 * Integration checks against teammates' code are reported as SKIP until that code is merged.
 */
public final class PlanVerifier {
    /** Longest time a planner or graph call may take on a tiny fixture before it is treated as an infinite loop. */
    private static final long TIMEOUT_SECONDS = 5;

    private PlanVerifier() { }

    // =====================================================================
    // Checks: each returns human-readable errors; an empty list means valid.
    // =====================================================================

    /** Checks that {@code order} lists every course exactly once with each prerequisite before its dependent. */
    public static List<String> checkTopologicalOrder(List<Course> courses, List<String> order) {
        Objects.requireNonNull(courses, "courses");
        List<String> errors = new ArrayList<>();
        if (order == null) {
            errors.add("order is null");
            return errors;
        }
        Set<String> known = new HashSet<>();
        for (Course c : courses) {
            known.add(c.id());
        }
        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            String id = order.get(i);
            if (!known.contains(id)) {
                errors.add("unknown course " + id + " in order");
            }
            if (position.putIfAbsent(id, i) != null) {
                errors.add("course " + id + " appears more than once in order");
            }
        }
        for (Course c : courses) {
            Integer at = position.get(c.id());
            if (at == null) {
                errors.add("course " + c.id() + " is missing from order");
                continue;
            }
            for (String p : c.prerequisites()) {
                Integer prerequisiteAt = position.get(p);
                if (prerequisiteAt != null && prerequisiteAt >= at) {
                    errors.add("prerequisite " + p + " is not before " + c.id());
                }
            }
        }
        return errors;
    }

    /**
     * Checks a semester plan against every planning rule: no repeated or
     * rescheduled courses, prerequisites finished in a strictly earlier term,
     * the unit cap, term offerings, correct unit totals, consecutive
     * numbering, alternating Fall/Spring terms and full coverage of the
     * remaining courses. Empty waiting terms are allowed.
     */
    public static List<String> checkPlan(List<Course> courses, Set<String> completedIds,
                                         List<Semester> plan, int maxUnitsPerSemester) {
        Objects.requireNonNull(courses, "courses");
        Objects.requireNonNull(completedIds, "completedIds");
        List<String> errors = new ArrayList<>();
        if (plan == null) {
            errors.add("plan is null");
            return errors;
        }
        Map<String, Course> byId = new HashMap<>();
        for (Course c : courses) {
            byId.put(c.id(), c);
        }
        // Semester in which each course is finished; completed courses count as semester 0.
        Map<String, Integer> finishedIn = new HashMap<>();
        for (String id : completedIds) {
            finishedIn.put(id, 0);
        }

        int expectedNumber = 1;
        Term previousTerm = null;
        for (Semester s : plan) {
            int n = s.number();
            if (n != expectedNumber) {
                errors.add("semester numbered " + n + " but expected " + expectedNumber);
            }
            expectedNumber = n + 1;
            if (previousTerm != null && s.term() == previousTerm) {
                errors.add("semester " + n + " repeats term " + s.term() + " (terms must alternate)");
            }
            previousTerm = s.term();

            int units = 0;
            Set<String> thisTerm = new HashSet<>();
            for (String id : s.courseIds()) {
                Course c = byId.get(id);
                if (c == null) {
                    errors.add("semester " + n + " schedules unknown course " + id);
                    continue;
                }
                if (completedIds.contains(id)) {
                    errors.add("semester " + n + " schedules already-completed course " + id);
                } else if (finishedIn.containsKey(id) || !thisTerm.add(id)) {
                    errors.add("course " + id + " is scheduled twice");
                }
                units += c.units();
                if (!c.offeredIn().contains(s.term())) {
                    errors.add("course " + id + " is not offered in " + s.term() + " (semester " + n + ")");
                }
                for (String p : c.prerequisites()) {
                    if (!finishedIn.containsKey(p)) {
                        errors.add("prerequisite " + p + " of " + id + " is not finished before semester " + n);
                    }
                }
            }
            if (units > maxUnitsPerSemester) {
                errors.add("semester " + n + " has " + units + " units, over the cap of " + maxUnitsPerSemester);
            }
            if (units != s.totalUnits()) {
                errors.add("semester " + n + " reports " + s.totalUnits() + " units but its courses sum to " + units);
            }
            for (String id : thisTerm) {
                finishedIn.put(id, n);
            }
        }
        for (Course c : courses) {
            if (!finishedIn.containsKey(c.id())) {
                errors.add("course " + c.id() + " is never scheduled");
            }
        }
        return errors;
    }

    /**
     * Checks that {@code path} is a closed cycle in the prerequisite graph, such as [A, B, A]:
     * it starts and ends on the same course and each step follows a real prerequisite edge.
     * Steps may run prerequisite-to-dependent or the reverse, as long as the direction is consistent.
     */
    public static List<String> checkCyclePath(List<Course> courses, List<String> path) {
        List<String> errors = new ArrayList<>();
        if (path == null || path.size() < 2) {
            errors.add("cycle path is too short: " + path);
            return errors;
        }
        if (!path.get(0).equals(path.get(path.size() - 1))) {
            errors.add("cycle path does not end where it starts: " + path);
        }
        Set<String> edges = new HashSet<>();
        for (Course c : courses) {
            for (String p : c.prerequisites()) {
                edges.add(p + "->" + c.id());
            }
        }
        boolean forward = true;
        boolean backward = true;
        for (int i = 0; i + 1 < path.size(); i++) {
            forward &= edges.contains(path.get(i) + "->" + path.get(i + 1));
            backward &= edges.contains(path.get(i + 1) + "->" + path.get(i));
        }
        if (!forward && !backward) {
            errors.add("cycle path does not follow prerequisite edges: " + path);
        }
        return errors;
    }

    /**
     * Longest prerequisite chain, counted in courses, among courses not yet
     * completed. Computed independently with Kahn's algorithm in O(V + E).
     * Returns -1 if the remaining courses contain a cycle.
     */
    public static int longestChain(List<Course> courses, Set<String> completedIds) {
        Map<String, List<String>> dependents = new HashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        for (Course c : courses) {
            if (!completedIds.contains(c.id())) {
                dependents.putIfAbsent(c.id(), new ArrayList<>());
                inDegree.putIfAbsent(c.id(), 0);
            }
        }
        for (Course c : courses) {
            if (completedIds.contains(c.id())) {
                continue;
            }
            for (String p : c.prerequisites()) {
                if (dependents.containsKey(p)) {
                    dependents.get(p).add(c.id());
                    inDegree.merge(c.id(), 1, Integer::sum);
                }
            }
        }
        Deque<String> ready = new ArrayDeque<>();
        Map<String, Integer> depth = new HashMap<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) {
                ready.add(e.getKey());
                depth.put(e.getKey(), 1);
            }
        }
        int processed = 0;
        int longest = 0;
        while (!ready.isEmpty()) {
            String u = ready.poll();
            processed++;
            int du = depth.get(u);
            longest = Math.max(longest, du);
            for (String w : dependents.get(u)) {
                depth.merge(w, du + 1, Math::max);
                if (inDegree.merge(w, -1, Integer::sum) == 0) {
                    ready.add(w);
                }
            }
        }
        return processed == inDegree.size() ? longest : -1;
    }

    // =====================================================================
    // Test runner
    // =====================================================================

    public static void main(String[] args) {
        Results results = new Results();

        section("Verifier self-tests (hand-made fixtures)");
        topologicalOrderChecks(results);
        planChecks(results);
        cyclePathChecks(results);
        longestChainChecks(results);
        greedyGapChecks(results);
        generatorChecks(results);

        section("Integration checks (teammates' code; SKIP until merged)");
        graphIntegrationChecks(results);
        plannerIntegrationChecks(results);
        datasetIntegrationChecks(results);

        System.out.println();
        System.out.printf("PASS %d, FAIL %d, SKIP %d%n", results.passed, results.failed, results.skipped);
        if (results.failed > 0) {
            System.exit(1);
        }
    }

    private static void topologicalOrderChecks(Results r) {
        List<Course> chain = Fixtures.chain();
        r.expectValid("topo checker accepts a valid order", checkTopologicalOrder(chain, List.of("A", "B", "C")));
        r.expectError("topo checker rejects prerequisite after dependent",
                checkTopologicalOrder(chain, List.of("B", "A", "C")), "not before");
        r.expectError("topo checker rejects a missing course",
                checkTopologicalOrder(chain, List.of("A", "B")), "missing");
        r.expectError("topo checker rejects a repeated course",
                checkTopologicalOrder(chain, List.of("A", "A", "B", "C")), "more than once");
        r.expectError("topo checker rejects an unknown course",
                checkTopologicalOrder(chain, List.of("A", "B", "C", "X")), "unknown");
        r.expectError("topo checker rejects null", checkTopologicalOrder(chain, null), "null");
    }

    private static void planChecks(Results r) {
        // A (3u), B (3u, needs A), F (1u, Fall only)
        List<Course> courses = List.of(Fixtures.course("A", 3), Fixtures.course("B", 3, "A"),
                new Course("F", 1, List.of(), EnumSet.of(Term.FALL)));
        Set<String> none = Set.of();
        List<Semester> valid = List.of(sem(1, Term.FALL, 4, "A", "F"), sem(2, Term.SPRING, 3, "B"));

        r.expectValid("plan checker accepts a valid plan", checkPlan(courses, none, valid, 4));
        r.expectValid("plan checker accepts a completed prerequisite",
                checkPlan(courses, Set.of("A"), List.of(sem(1, Term.FALL, 4, "B", "F")), 4));
        r.expectValid("plan checker accepts an empty waiting term",
                checkPlan(courses, none, List.of(sem(1, Term.SPRING, 3, "A"), sem(2, Term.FALL, 4, "B", "F"),
                        sem(3, Term.SPRING, 0)), 4));
        r.expectError("plan checker rejects prerequisite in the same term",
                checkPlan(courses, none, List.of(sem(1, Term.FALL, 7, "A", "B", "F")), 7), "not finished before");
        r.expectError("plan checker rejects exceeding the unit cap", checkPlan(courses, none, valid, 3), "over the cap");
        r.expectError("plan checker rejects a term the course is not offered",
                checkPlan(courses, none, List.of(sem(1, Term.SPRING, 4, "A", "F"), sem(2, Term.FALL, 3, "B")), 4),
                "not offered");
        r.expectError("plan checker rejects a course scheduled twice",
                checkPlan(courses, none, List.of(sem(1, Term.FALL, 4, "A", "F"), sem(2, Term.SPRING, 6, "A", "B")), 6),
                "scheduled twice");
        r.expectError("plan checker rejects rescheduling a completed course",
                checkPlan(courses, Set.of("A"), List.of(sem(1, Term.FALL, 7, "A", "B", "F")), 7), "already-completed");
        r.expectError("plan checker rejects a course never scheduled",
                checkPlan(courses, none, List.of(sem(1, Term.FALL, 4, "A", "F")), 4), "never scheduled");
        r.expectError("plan checker rejects a wrong unit total",
                checkPlan(courses, none, List.of(sem(1, Term.FALL, 5, "A", "F"), sem(2, Term.SPRING, 3, "B")), 4),
                "reports");
        r.expectError("plan checker rejects non-alternating terms",
                checkPlan(courses, none, List.of(sem(1, Term.FALL, 4, "A", "F"), sem(2, Term.FALL, 3, "B")), 4),
                "alternate");
        r.expectError("plan checker rejects wrong semester numbering",
                checkPlan(courses, none, List.of(sem(1, Term.FALL, 4, "A", "F"), sem(3, Term.SPRING, 3, "B")), 4),
                "expected 2");
        r.expectError("plan checker rejects an unknown course",
                checkPlan(courses, none, List.of(sem(1, Term.FALL, 4, "A", "F"), sem(2, Term.SPRING, 3, "B", "Z")), 4),
                "unknown");
    }

    private static void cyclePathChecks(Results r) {
        List<Course> cycle = Fixtures.threeCycle();
        r.expectValid("cycle checker accepts [A, B, C, A]", checkCyclePath(cycle, List.of("A", "B", "C", "A")));
        r.expectValid("cycle checker accepts the reverse direction",
                checkCyclePath(cycle, List.of("A", "C", "B", "A")));
        r.expectError("cycle checker rejects an open path", checkCyclePath(cycle, List.of("A", "B", "C")), "does not end");
        r.expectError("cycle checker rejects a non-edge", checkCyclePath(cycle, List.of("A", "C", "A")), "does not follow");
        r.expectError("cycle checker rejects an empty result", checkCyclePath(cycle, List.of()), "too short");
    }

    private static void longestChainChecks(Results r) {
        r.expectEqual("longest chain: 3-course chain", 3, longestChain(Fixtures.chain(), Set.of()));
        r.expectEqual("longest chain: diamond", 3, longestChain(Fixtures.diamond(), Set.of()));
        r.expectEqual("longest chain: first course completed", 2, longestChain(Fixtures.chain(), Set.of("A")));
        r.expectEqual("longest chain: all completed", 0, longestChain(Fixtures.chain(), Set.of("A", "B", "C")));
        r.expectEqual("longest chain: disconnected graph", 3, longestChain(Fixtures.disconnected(), Set.of()));
        r.expectEqual("longest chain: empty catalog", 0, longestChain(List.of(), Set.of()));
        r.expectEqual("longest chain: cycle detected", -1, longestChain(Fixtures.threeCycle(), Set.of()));
        r.expectEqual("longest chain: self-loop detected", -1, longestChain(Fixtures.selfLoop(), Set.of()));
    }

    /** Report Section 4.5: with a 2-unit cap, alphabetical greedy needs 4 terms where 3 suffice. */
    private static void greedyGapChecks(Results r) {
        List<Course> gap = Fixtures.greedyGap();
        List<Semester> greedy = List.of(sem(1, Term.FALL, 2, "A", "B"), sem(2, Term.SPRING, 1, "C"),
                sem(3, Term.FALL, 1, "D"), sem(4, Term.SPRING, 1, "E"));
        List<Semester> shorter = List.of(sem(1, Term.FALL, 2, "A", "C"), sem(2, Term.SPRING, 2, "B", "D"),
                sem(3, Term.FALL, 1, "E"));
        r.expectValid("greedy gap: alphabetical 4-term plan is valid", checkPlan(gap, Set.of(), greedy, 2));
        r.expectValid("greedy gap: 3-term plan is valid", checkPlan(gap, Set.of(), shorter, 2));
        r.expectEqual("greedy gap: lower bound is 3, so 3 terms is optimal", 3, longestChain(gap, Set.of()));
    }

    private static void generatorChecks(Results r) {
        List<Course> graph = Benchmark.randomDag(1000, 4000, 7);
        int edges = graph.stream().mapToInt(c -> c.prerequisites().size()).sum();
        Set<String> distinctEdges = new HashSet<>();
        boolean lowToHigh = true;
        for (Course c : graph) {
            for (String p : c.prerequisites()) {
                distinctEdges.add(p + "->" + c.id());
                lowToHigh &= p.compareTo(c.id()) < 0;
            }
        }
        r.expectEqual("generator: exact vertex count", 1000, graph.size());
        r.expectEqual("generator: exact edge count", 4000, edges);
        r.expectEqual("generator: no duplicate edges", 4000, distinctEdges.size());
        r.check("generator: every edge runs earlier -> later", lowToHigh, "found a later -> earlier edge");
        r.check("generator: graph is acyclic", longestChain(graph, Set.of()) > 0, "cycle found");
        r.expectEqual("generator: same seed gives the same graph", graph, Benchmark.randomDag(1000, 4000, 7));
        r.check("generator: different seed gives a different graph",
                !graph.equals(Benchmark.randomDag(1000, 4000, 8)), "graphs are identical");
        r.expectEqual("median of odd count", 3.0, Benchmark.median(new double[] {5, 1, 3, 9, 2}));
        r.expectEqual("median of even count", 2.5, Benchmark.median(new double[] {4, 1, 3, 2}));
    }

    private static void graphIntegrationChecks(Results r) {
        List<Course> diamond = Fixtures.diamond();
        List<Course> cycle = Fixtures.threeCycle();

        r.run("topologicalOrder: diamond", () -> r.expectValid("topologicalOrder: diamond",
                checkTopologicalOrder(diamond, GraphAlgorithms.topologicalOrder(diamond))));
        r.run("topologicalOrder: disconnected graph", () -> r.expectValid("topologicalOrder: disconnected graph",
                checkTopologicalOrder(Fixtures.disconnected(), GraphAlgorithms.topologicalOrder(Fixtures.disconnected()))));
        r.run("topologicalOrder: empty catalog", () -> r.expectEqual("topologicalOrder: empty catalog",
                List.of(), GraphAlgorithms.topologicalOrder(List.of())));
        r.runRejects("topologicalOrder: rejects a cycle", () -> GraphAlgorithms.topologicalOrder(cycle));

        r.run("findCycle: diamond (no cycle)", () -> r.expectEqual("findCycle: diamond (no cycle)",
                List.of(), GraphAlgorithms.findCycle(diamond)));
        r.run("findCycle: empty catalog", () -> r.expectEqual("findCycle: empty catalog",
                List.of(), GraphAlgorithms.findCycle(List.of())));
        r.run("findCycle: three-node cycle", () -> r.expectValid("findCycle: three-node cycle",
                checkCyclePath(cycle, GraphAlgorithms.findCycle(cycle))));
        r.run("findCycle: self-loop", () -> r.expectValid("findCycle: self-loop",
                checkCyclePath(Fixtures.selfLoop(), GraphAlgorithms.findCycle(Fixtures.selfLoop()))));

        r.run("prerequisiteLowerBound: diamond", () -> r.expectEqual("prerequisiteLowerBound: diamond",
                longestChain(diamond, Set.of()), GraphAlgorithms.prerequisiteLowerBound(diamond, Set.of())));
        r.run("prerequisiteLowerBound: completed course", () -> r.expectEqual(
                "prerequisiteLowerBound: completed course", longestChain(diamond, Set.of("A")),
                GraphAlgorithms.prerequisiteLowerBound(diamond, Set.of("A"))));
        r.run("prerequisiteLowerBound: disconnected graph", () -> r.expectEqual(
                "prerequisiteLowerBound: disconnected graph", longestChain(Fixtures.disconnected(), Set.of()),
                GraphAlgorithms.prerequisiteLowerBound(Fixtures.disconnected(), Set.of())));
        r.run("prerequisiteLowerBound: empty catalog", () -> r.expectEqual("prerequisiteLowerBound: empty catalog",
                0, GraphAlgorithms.prerequisiteLowerBound(List.of(), Set.of())));
    }

    private static void plannerIntegrationChecks(Results r) {
        List<Course> gap = Fixtures.greedyGap();
        r.run("plan: greedy gap", () -> {
            List<Semester> plan = withTimeout(() -> SemesterPlanner.plan(gap, Set.of(), 2, Term.FALL));
            r.expectValid("plan: greedy gap is valid", checkPlan(gap, Set.of(), plan, 2));
            r.expectEqual("plan: greedy gap uses 4 terms (alphabetical greedy)", 4, plan.size());
        });

        List<Course> fallOnly = List.of(Fixtures.course("A", 4), Fixtures.course("B", 4, "A"),
                Fixtures.course("C", 3, "B"), new Course("F", 3, List.of("A"), EnumSet.of(Term.FALL)));
        r.run("plan: Fall-only course starting in Spring", () -> r.expectValid(
                "plan: Fall-only course starting in Spring",
                checkPlan(fallOnly, Set.of(), withTimeout(() -> SemesterPlanner.plan(fallOnly, Set.of(), 18, Term.SPRING)), 18)));

        List<Course> diamond = Fixtures.diamond();
        r.run("plan: completed courses skipped", () -> r.expectValid("plan: completed courses skipped",
                checkPlan(diamond, Set.of("A", "B"),
                        withTimeout(() -> SemesterPlanner.plan(diamond, Set.of("A", "B"), 18, Term.FALL)), 18)));
        r.run("plan: tight cap forces one course per term", () -> r.expectValid(
                "plan: tight cap forces one course per term",
                checkPlan(diamond, Set.of(), withTimeout(() -> SemesterPlanner.plan(diamond, Set.of(), 3, Term.FALL)), 3)));
        r.run("plan: everything completed", () -> r.expectEqual("plan: everything completed",
                List.of(), withTimeout(() -> SemesterPlanner.plan(diamond, Set.of("A", "B", "C", "D"), 18, Term.FALL))));

        r.runTerminates("plan: stops on cyclic input",
                () -> SemesterPlanner.plan(Fixtures.threeCycle(), Set.of(), 18, Term.FALL));
        r.runTerminates("plan: stops when a course is larger than the cap",
                () -> SemesterPlanner.plan(List.of(Fixtures.course("BIG", 6)), Set.of(), 4, Term.FALL));
    }

    private static void datasetIntegrationChecks(Results r) {
        Path csv = Path.of(Main.DEFAULT_DATA_FILE);
        if (!Files.exists(csv)) {
            r.skip("courses.csv end to end (file not in repository yet)");
            return;
        }
        r.run("courses.csv end to end", () -> {
            List<Course> catalog = CourseData.load(csv);
            r.expectEqual("courses.csv: catalog has no cycle", List.of(), GraphAlgorithms.findCycle(catalog));
            r.expectValid("courses.csv: topological order",
                    checkTopologicalOrder(catalog, GraphAlgorithms.topologicalOrder(catalog)));
            List<Semester> plan = withTimeout(
                    () -> SemesterPlanner.plan(catalog, Set.of(), Main.DEFAULT_MAX_UNITS, Term.FALL));
            r.expectValid("courses.csv: 18-unit plan", checkPlan(catalog, Set.of(), plan, Main.DEFAULT_MAX_UNITS));
            int bound = GraphAlgorithms.prerequisiteLowerBound(catalog, Set.of());
            r.check("courses.csv: lower bound <= plan length", bound <= plan.size(),
                    "bound " + bound + ", plan " + plan.size() + " terms");
        });
    }

    // =====================================================================
    // Helpers
    // =====================================================================

    /** Small hand-made catalogs shared by the checks; every course is offered in both terms unless noted. */
    static final class Fixtures {
        private Fixtures() { }

        static Course course(String id, int units, String... prerequisites) {
            return new Course(id, units, List.of(prerequisites), EnumSet.allOf(Term.class));
        }

        static List<Course> chain() {
            return List.of(course("A", 3), course("B", 3, "A"), course("C", 3, "B"));
        }

        static List<Course> diamond() {
            return List.of(course("A", 3), course("B", 3, "A"), course("C", 3, "A"), course("D", 3, "B", "C"));
        }

        static List<Course> disconnected() {
            return List.of(course("A", 3), course("B", 3, "A"), course("C", 3, "B"), course("X", 3), course("Y", 3, "X"));
        }

        static List<Course> threeCycle() {
            return List.of(course("A", 3, "C"), course("B", 3, "A"), course("C", 3, "B"));
        }

        static List<Course> selfLoop() {
            return List.of(course("A", 3, "A"));
        }

        /** 2-unit cap counterexample: A, B, C independent; D needs C; E needs D; all 1 unit. */
        static List<Course> greedyGap() {
            return List.of(course("A", 1), course("B", 1), course("C", 1), course("D", 1, "C"), course("E", 1, "D"));
        }
    }

    private static Semester sem(int number, Term term, int totalUnits, String... ids) {
        return new Semester(number, term, Arrays.asList(ids), totalUnits);
    }

    private static void section(String title) {
        System.out.println();
        System.out.println("== " + title + " ==");
    }

    /** Runs {@code call} on a daemon thread, failing if it does not finish within the timeout. */
    private static <T> T withTimeout(Callable<T> call) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "verifier-call");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<T> future = executor.submit(call);
            return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            throw new RuntimeException(cause);
        } finally {
            executor.shutdownNow();
        }
    }

    private interface Check {
        void run() throws Exception;
    }

    /** Tallies and prints results. */
    private static final class Results {
        private int passed;
        private int failed;
        private int skipped;

        /** Runs an integration check; code that is not implemented yet counts as SKIP. */
        void run(String name, Check check) {
            try {
                check.run();
            } catch (UnsupportedOperationException e) {
                skip(name + " (not implemented yet)");
            } catch (TimeoutException e) {
                check(name, false, "did not finish within " + TIMEOUT_SECONDS + " s (possible infinite loop)");
            } catch (Exception | StackOverflowError e) {
                check(name, false, "threw " + e);
            }
        }

        /** Passes if the call throws an exception or returns an empty result (input rejected). */
        void runRejects(String name, Callable<List<String>> call) {
            try {
                List<String> result = withTimeout(call);
                check(name, result == null || result.isEmpty(), "returned " + result + " instead of rejecting");
            } catch (UnsupportedOperationException e) {
                skip(name + " (not implemented yet)");
            } catch (TimeoutException e) {
                check(name, false, "did not finish within " + TIMEOUT_SECONDS + " s");
            } catch (Exception e) {
                check(name, true, "");
            }
        }

        /** Passes if the call returns or throws within the timeout (any outcome but hanging). */
        void runTerminates(String name, Callable<?> call) {
            try {
                withTimeout(call);
                check(name, true, "");
            } catch (UnsupportedOperationException e) {
                skip(name + " (not implemented yet)");
            } catch (TimeoutException e) {
                check(name, false, "did not finish within " + TIMEOUT_SECONDS + " s (possible infinite loop)");
            } catch (Exception e) {
                check(name, true, "");
            }
        }

        void expectValid(String name, List<String> errors) {
            check(name, errors.isEmpty(), String.join("; ", errors));
        }

        void expectError(String name, List<String> errors, String keyword) {
            check(name, errors.stream().anyMatch(e -> e.contains(keyword)),
                    "expected an error containing '" + keyword + "', got " + errors);
        }

        void expectEqual(String name, Object expected, Object actual) {
            check(name, Objects.equals(expected, actual), "expected " + expected + ", got " + actual);
        }

        void check(String name, boolean ok, String detail) {
            if (ok) {
                passed++;
                System.out.println("PASS  " + name);
            } else {
                failed++;
                System.out.println("FAIL  " + name + " -> " + detail);
            }
        }

        void skip(String name) {
            skipped++;
            System.out.println("SKIP  " + name);
        }
    }
}
