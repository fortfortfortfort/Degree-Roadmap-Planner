import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;

/**
 * Runtime experiment for the graph algorithms (owner: Kiran Shanker).
 *
 * <p>Commands:
 * <pre>
 *   javac *.java && java Benchmark graph    # run the experiment
 *   javac *.java && java Benchmark verify   # run the correctness checks (same as java PlanVerifier)
 * </pre>
 *
 * <p>Method: random DAGs are generated with a fixed seed by adding edges only
 * from lower- to higher-numbered vertices, so every graph is acyclic. For
 * V = 100, 500, 1000 and 5000 with E = V, 2V and 4V, each of
 * {@link GraphAlgorithms#findCycle}, {@link GraphAlgorithms#topologicalOrder}
 * and {@link GraphAlgorithms#prerequisiteLowerBound} is warmed up, checked for
 * a correct answer with {@link PlanVerifier}, then timed over five trials;
 * the median is reported. Each trial repeats the call until it lasts at least
 * 20 ms and records the mean time per call, because a single call on these
 * sizes is too short to time reliably.
 *
 * <p>Outputs: {@value #RESULTS_NAME} (one row per algorithm and graph size,
 * with every trial and the environment) and {@value #PLOT_NAME} (median
 * runtime against V + E). A least-squares line per algorithm is printed so
 * the O(V + E) claim can be judged by its R&sup2;.
 */
public final class Benchmark {
    static final int[] VERTEX_COUNTS = {100, 500, 1000, 5000};
    static final int[] EDGES_PER_VERTEX = {1, 2, 4};
    static final int TRIALS = 5;
    static final int WARMUP_ROUNDS = 30;
    /** Each timed trial lasts at least this long (20 ms) so timer resolution and noise stay small. */
    static final long MIN_TRIAL_NANOS = 20_000_000L;
    static final int MAX_REPETITIONS = 10_000;
    static final long BASE_SEED = 482L;
    static final String RESULTS_NAME = "benchmark_results.csv";
    static final String PLOT_NAME = "benchmark_plot.svg";

    /** Stack size for the benchmark thread, so a recursive DFS on 5,000 vertices cannot overflow. */
    private static final long STACK_BYTES = 512L * 1024 * 1024;

    private record Algorithm(String name, Function<List<Course>, Object> run) { }

    private record Row(String algorithm, int v, int e, long seed, int repetitions, double[] trialsMs,
                       double medianMs, String outputCheck) { }

    private static final List<Algorithm> ALGORITHMS = List.of(
            new Algorithm("findCycle", GraphAlgorithms::findCycle),
            new Algorithm("topologicalOrder", GraphAlgorithms::topologicalOrder),
            new Algorithm("prerequisiteLowerBound", c -> GraphAlgorithms.prerequisiteLowerBound(c, Set.of())));

    /** Consumes results so the JIT cannot discard the timed calls as dead code. */
    private static int sink;

    private Benchmark() { }

    public static void main(String[] args) throws Exception {
        String command = args.length == 1 ? args[0] : "";
        switch (command) {
            case "graph" -> runOnLargeStack(Benchmark::runGraphExperiment);
            case "verify" -> PlanVerifier.main(new String[0]);
            default -> {
                System.out.println("Usage:");
                System.out.println("  java Benchmark graph    time the graph algorithms; writes "
                        + RESULTS_NAME + " and " + PLOT_NAME);
                System.out.println("  java Benchmark verify   run the independent correctness checks");
            }
        }
    }

    private interface Task {
        void run() throws Exception;
    }

    private static void runOnLargeStack(Task task) throws Exception {
        Throwable[] failure = new Throwable[1];
        Thread worker = new Thread(null, () -> {
            try {
                task.run();
            } catch (Throwable t) {
                failure[0] = t;
            }
        }, "benchmark", STACK_BYTES);
        worker.start();
        worker.join();
        if (failure[0] instanceof Exception e) {
            throw e;
        }
        if (failure[0] != null) {
            throw new RuntimeException(failure[0]);
        }
    }

    // =====================================================================
    // Experiment
    // =====================================================================

    private static void runGraphExperiment() throws IOException {
        System.out.println("Environment: " + environment());
        System.out.println("Generator self-check: " + (generatorSelfCheck() ? "PASS" : "FAIL"));

        List<Algorithm> available = warmUp();
        if (available.isEmpty()) {
            System.out.println("No graph algorithm is implemented yet; nothing to time.");
            return;
        }

        List<Row> rows = new ArrayList<>();
        System.out.printf("%n%-24s %6s %7s %8s %11s  %s%n", "algorithm", "V", "E", "V+E", "median ms", "output");
        for (int v : VERTEX_COUNTS) {
            for (int perVertex : EDGES_PER_VERTEX) {
                int e = v * perVertex;
                long seed = BASE_SEED + 100L * v + perVertex;
                List<Course> graph = randomDag(v, e, seed);
                for (Algorithm algorithm : available) {
                    Row row = measure(algorithm, graph, v, e, seed);
                    rows.add(row);
                    System.out.printf(Locale.ROOT, "%-24s %6d %7d %8d %11s  %s%n", algorithm.name(), v, e, v + e,
                            Double.isNaN(row.medianMs()) ? "-" : String.format(Locale.ROOT, "%.3f", row.medianMs()),
                            row.outputCheck());
                }
            }
        }

        printLinearFits(rows);
        Path results = Path.of(RESULTS_NAME);
        Path plot = Path.of(PLOT_NAME);
        writeCsv(rows, results);
        writePlot(rows, plot);
        System.out.println();
        System.out.println("Wrote " + results.toAbsolutePath() + " and " + plot.getFileName()
                + " (checksum " + (sink & 0xff) + ")");
        if (rows.stream().anyMatch(r -> !r.outputCheck().equals("PASS"))) {
            System.out.println("WARNING: some outputs failed verification; see the output column.");
        }
    }

    /**
     * Verifies one algorithm's answer on {@code graph}, then times it over {@link #TRIALS} trials.
     * A single call can take well under a millisecond, which the timer cannot measure reliably, so
     * each trial repeats the call enough times to last at least {@link #MIN_TRIAL_NANOS} and records
     * the mean time per call. The reported value is the median of the trials.
     */
    private static Row measure(Algorithm algorithm, List<Course> graph, int v, int e, long seed) {
        double[] trials = new double[TRIALS];
        Arrays.fill(trials, Double.NaN);
        int repetitions = 0;
        String check;
        try {
            check = checkOutput(algorithm.name(), graph, algorithm.run().apply(graph));
            settle();
            long single = timeCalls(algorithm, graph, 1); // calibration run, not recorded; also re-warms caches after GC
            repetitions = (int) Math.max(1, Math.min(MAX_REPETITIONS, MIN_TRIAL_NANOS / Math.max(1, single)));
            for (int t = 0; t < TRIALS; t++) {
                trials[t] = timeCalls(algorithm, graph, repetitions) / 1_000_000.0 / repetitions;
            }
        } catch (RuntimeException | StackOverflowError ex) {
            check = "FAIL: threw " + ex;
        }
        return new Row(algorithm.name(), v, e, seed, repetitions, trials, median(trials), check);
    }

    /** Total nanoseconds for {@code count} back-to-back calls. */
    private static long timeCalls(Algorithm algorithm, List<Course> graph, int count) {
        long start = System.nanoTime();
        for (int i = 0; i < count; i++) {
            sink ^= Objects.hashCode(algorithm.run().apply(graph));
        }
        return System.nanoTime() - start;
    }

    /** Runs each algorithm repeatedly so the JIT compiles it; drops algorithms that are missing or crash. */
    private static List<Algorithm> warmUp() {
        List<Course> graph = randomDag(1000, 2000, BASE_SEED);
        List<Algorithm> available = new ArrayList<>();
        for (Algorithm algorithm : ALGORITHMS) {
            try {
                for (int i = 0; i < WARMUP_ROUNDS; i++) {
                    sink ^= Objects.hashCode(algorithm.run().apply(graph));
                }
                available.add(algorithm);
            } catch (UnsupportedOperationException ex) {
                System.out.println("SKIP  " + algorithm.name() + " (not implemented yet)");
            } catch (RuntimeException | StackOverflowError ex) {
                System.out.println("FAIL  " + algorithm.name() + " threw during warm-up: " + ex);
            }
        }
        return available;
    }

    /** Lets the garbage collector run between measurements so earlier allocations do not skew timings. */
    private static void settle() {
        System.gc();
        try {
            Thread.sleep(20);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static String checkOutput(String name, List<Course> graph, Object output) {
        List<String> errors = new ArrayList<>();
        if (output == null) {
            errors.add("returned null");
        } else {
            switch (name) {
                case "findCycle" -> {
                    if (!((List<?>) output).isEmpty()) {
                        errors.add("reported a cycle in a DAG: " + output);
                    }
                }
                case "topologicalOrder" -> {
                    @SuppressWarnings("unchecked")
                    List<String> order = (List<String>) output;
                    errors.addAll(PlanVerifier.checkTopologicalOrder(graph, order));
                }
                case "prerequisiteLowerBound" -> {
                    int expected = PlanVerifier.longestChain(graph, Set.of());
                    if (!output.equals(expected)) {
                        errors.add("expected " + expected + ", got " + output);
                    }
                }
                default -> errors.add("unknown algorithm " + name);
            }
        }
        return errors.isEmpty() ? "PASS" : "FAIL: " + errors.get(0);
    }

    /** Least-squares line of median time against V + E per algorithm; R^2 near 1 supports linear growth. */
    private static void printLinearFits(List<Row> rows) {
        System.out.println();
        System.out.println("Linear fit, median ms = a * (V+E) + b:");
        for (Map.Entry<String, List<Row>> entry : bySeries(rows).entrySet()) {
            List<Row> points = entry.getValue().stream().filter(r -> !Double.isNaN(r.medianMs())).toList();
            if (points.size() < 3) {
                System.out.printf("  %-24s not enough points%n", entry.getKey());
                continue;
            }
            double n = points.size();
            double sx = 0;
            double sy = 0;
            double sxx = 0;
            double sxy = 0;
            for (Row r : points) {
                double x = r.v() + r.e();
                sx += x;
                sy += r.medianMs();
                sxx += x * x;
                sxy += x * r.medianMs();
            }
            double a = (n * sxy - sx * sy) / (n * sxx - sx * sx);
            double b = (sy - a * sx) / n;
            double meanY = sy / n;
            double ssRes = 0;
            double ssTot = 0;
            for (Row r : points) {
                double predicted = a * (r.v() + r.e()) + b;
                ssRes += Math.pow(r.medianMs() - predicted, 2);
                ssTot += Math.pow(r.medianMs() - meanY, 2);
            }
            double rSquared = ssTot == 0 ? 1 : 1 - ssRes / ssTot;
            System.out.printf(Locale.ROOT, "  %-24s a = %.4f us per element, b = %.3f ms, R^2 = %.3f%n",
                    entry.getKey(), a * 1000, b, rSquared);
        }
    }

    // =====================================================================
    // Graph generation and statistics
    // =====================================================================

    /**
     * Random DAG with exactly {@code v} courses and {@code e} distinct prerequisite edges,
     * each from a lower- to a higher-numbered course. Courses are 3 units, offered in both
     * terms, and returned in shuffled order so the input is not already topologically sorted.
     */
    static List<Course> randomDag(int v, int e, long seed) {
        long maxEdges = (long) v * (v - 1) / 2;
        if (v < 0 || e < 0 || e > maxEdges) {
            throw new IllegalArgumentException("cannot build " + e + " edges on " + v + " vertices");
        }
        Random random = new Random(seed);
        List<List<String>> prerequisites = new ArrayList<>(v);
        for (int i = 0; i < v; i++) {
            prerequisites.add(new ArrayList<>());
        }
        Set<Long> used = new HashSet<>();
        int added = 0;
        while (added < e) {
            int a = random.nextInt(v);
            int b = random.nextInt(v);
            if (a == b) {
                continue;
            }
            int low = Math.min(a, b);
            int high = Math.max(a, b);
            if (used.add((long) low * v + high)) {
                prerequisites.get(high).add(courseId(low));
                added++;
            }
        }
        List<Course> courses = new ArrayList<>(v);
        for (int i = 0; i < v; i++) {
            courses.add(new Course(courseId(i), 3, List.copyOf(prerequisites.get(i)), EnumSet.allOf(Term.class)));
        }
        Collections.shuffle(courses, random);
        return courses;
    }

    /** Zero-padded so alphabetical order matches numeric order. */
    private static String courseId(int index) {
        return String.format("C%05d", index);
    }

    static double median(double[] values) {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2;
    }

    private static boolean generatorSelfCheck() {
        for (int v : VERTEX_COUNTS) {
            for (int perVertex : EDGES_PER_VERTEX) {
                List<Course> graph = randomDag(v, v * perVertex, BASE_SEED);
                int edges = graph.stream().mapToInt(c -> c.prerequisites().size()).sum();
                if (graph.size() != v || edges != v * perVertex || PlanVerifier.longestChain(graph, Set.of()) < 0) {
                    return false;
                }
            }
        }
        return randomDag(100, 200, 7).equals(randomDag(100, 200, 7));
    }

    private static String environment() {
        return "Java " + System.getProperty("java.version")
                + " (" + System.getProperty("java.vm.name") + "); "
                + System.getProperty("os.name") + " " + System.getProperty("os.arch") + "; "
                + Runtime.getRuntime().availableProcessors() + " cores";
    }

    private static Map<String, List<Row>> bySeries(List<Row> rows) {
        Map<String, List<Row>> series = new LinkedHashMap<>();
        for (Row r : rows) {
            series.computeIfAbsent(r.algorithm(), k -> new ArrayList<>()).add(r);
        }
        return series;
    }

    // =====================================================================
    // Output files
    // =====================================================================

    private static void writeCsv(List<Row> rows, Path file) throws IOException {
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(file, StandardCharsets.UTF_8))) {
            StringBuilder header = new StringBuilder("algorithm,V,E,V_plus_E,seed,calls_per_trial");
            for (int t = 1; t <= TRIALS; t++) {
                header.append(",trial").append(t).append("_ms");
            }
            header.append(",median_ms,output_check,java_version,os,cpu_cores");
            out.println(header);
            String java = System.getProperty("java.version");
            String os = (System.getProperty("os.name") + " " + System.getProperty("os.arch")).replace(',', ' ');
            int cores = Runtime.getRuntime().availableProcessors();
            for (Row r : rows) {
                StringBuilder line = new StringBuilder();
                line.append(r.algorithm()).append(',').append(r.v()).append(',').append(r.e()).append(',')
                        .append(r.v() + r.e()).append(',').append(r.seed()).append(',').append(r.repetitions());
                for (double t : r.trialsMs()) {
                    line.append(',').append(formatMs(t));
                }
                line.append(',').append(formatMs(r.medianMs()))
                        .append(',').append(r.outputCheck().replace(',', ';'))
                        .append(',').append(java).append(',').append(os).append(',').append(cores);
                out.println(line);
            }
        }
    }

    private static String formatMs(double ms) {
        return Double.isNaN(ms) ? "" : String.format(Locale.ROOT, "%.4f", ms);
    }

    /** Line chart of median runtime against V + E, one line per algorithm, as a standalone SVG. */
    private static void writePlot(List<Row> rows, Path file) throws IOException {
        final int width = 760;
        final int height = 480;
        final int left = 80;
        final int right = 200;
        final int top = 50;
        final int bottom = 70;
        final int plotW = width - left - right;
        final int plotH = height - top - bottom;
        final String[] colors = {"#2a6fdb", "#e0732b", "#2a9d5c"};

        List<Row> measured = rows.stream().filter(r -> !Double.isNaN(r.medianMs())).toList();
        double maxX = measured.stream().mapToInt(r -> r.v() + r.e()).max().orElse(1);
        double maxY = measured.stream().mapToDouble(Row::medianMs).max().orElse(1);
        double stepX = niceStep(maxX / 5);
        double stepY = niceStep(maxY / 5);
        maxX = Math.ceil(maxX / stepX) * stepX;
        maxY = Math.ceil(maxY / stepY) * stepY;

        StringBuilder svg = new StringBuilder();
        svg.append(String.format(Locale.ROOT,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"%d\" height=\"%d\" viewBox=\"0 0 %d %d\" "
                        + "font-family=\"Helvetica, Arial, sans-serif\" font-size=\"12\">%n",
                width, height, width, height));
        svg.append("<rect width=\"100%\" height=\"100%\" fill=\"white\"/>\n");
        svg.append(String.format(Locale.ROOT,
                "<text x=\"%d\" y=\"28\" font-size=\"16\" font-weight=\"bold\">"
                        + "Graph algorithm runtime vs. input size (median of %d trials)</text>%n", left, TRIALS));

        for (double x = 0; x <= maxX + 1e-9; x += stepX) {
            double px = left + x / maxX * plotW;
            svg.append(String.format(Locale.ROOT,
                    "<line x1=\"%.1f\" y1=\"%d\" x2=\"%.1f\" y2=\"%d\" stroke=\"#e5e5e5\"/>%n", px, top, px, top + plotH));
            svg.append(String.format(Locale.ROOT,
                    "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\" fill=\"#444\">%s</text>%n",
                    px, top + plotH + 18, formatTick(x)));
        }
        for (double y = 0; y <= maxY + 1e-12; y += stepY) {
            double py = top + plotH - y / maxY * plotH;
            svg.append(String.format(Locale.ROOT,
                    "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"#e5e5e5\"/>%n", left, py, left + plotW, py));
            svg.append(String.format(Locale.ROOT,
                    "<text x=\"%d\" y=\"%.1f\" text-anchor=\"end\" fill=\"#444\">%s</text>%n",
                    left - 8, py + 4, formatTick(y)));
        }
        svg.append(String.format(Locale.ROOT,
                "<rect x=\"%d\" y=\"%d\" width=\"%d\" height=\"%d\" fill=\"none\" stroke=\"#888\"/>%n",
                left, top, plotW, plotH));
        svg.append(String.format(Locale.ROOT,
                "<text x=\"%d\" y=\"%d\" text-anchor=\"middle\">V + E (courses + prerequisite edges)</text>%n",
                left + plotW / 2, height - 22));
        svg.append(String.format(Locale.ROOT,
                "<text transform=\"translate(22,%d) rotate(-90)\" text-anchor=\"middle\">Median runtime (ms)</text>%n",
                top + plotH / 2));

        int index = 0;
        for (Map.Entry<String, List<Row>> entry : bySeries(measured).entrySet()) {
            String color = colors[index % colors.length];
            List<Row> points = new ArrayList<>(entry.getValue());
            points.sort((a, b) -> Integer.compare(a.v() + a.e(), b.v() + b.e()));
            StringBuilder path = new StringBuilder();
            for (Row r : points) {
                double px = left + (r.v() + r.e()) / maxX * plotW;
                double py = top + plotH - r.medianMs() / maxY * plotH;
                path.append(String.format(Locale.ROOT, "%.1f,%.1f ", px, py));
                svg.append(String.format(Locale.ROOT,
                        "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"3.5\" fill=\"%s\">"
                                + "<title>%s: V=%d, E=%d, %.3f ms</title></circle>%n",
                        px, py, color, r.algorithm(), r.v(), r.e(), r.medianMs()));
            }
            svg.append(String.format(Locale.ROOT,
                    "<polyline points=\"%s\" fill=\"none\" stroke=\"%s\" stroke-width=\"2\"/>%n",
                    path.toString().trim(), color));
            int legendY = top + 10 + index * 22;
            svg.append(String.format(Locale.ROOT,
                    "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"%s\" stroke-width=\"2\"/>%n",
                    left + plotW + 16, legendY, left + plotW + 36, legendY, color));
            svg.append(String.format(Locale.ROOT, "<text x=\"%d\" y=\"%d\">%s</text>%n",
                    left + plotW + 42, legendY + 4, entry.getKey()));
            index++;
        }
        svg.append("</svg>\n");
        Files.writeString(file, svg.toString(), StandardCharsets.UTF_8);
    }

    private static double niceStep(double raw) {
        if (raw <= 0) {
            return 1;
        }
        double magnitude = Math.pow(10, Math.floor(Math.log10(raw)));
        double n = raw / magnitude;
        double nice = n <= 1 ? 1 : n <= 2 ? 2 : n <= 5 ? 5 : 10;
        return nice * magnitude;
    }

    private static String formatTick(double value) {
        if (value == Math.rint(value)) {
            return String.format(Locale.ROOT, "%,d", (long) value);
        }
        return String.format(Locale.ROOT, "%.3f", value).replaceAll("0+$", "");
    }
}
