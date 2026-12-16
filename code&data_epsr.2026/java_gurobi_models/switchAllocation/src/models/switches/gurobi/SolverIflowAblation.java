package models.switches.gurobi;

import instances.Instance;
import instances.InstanceParameters.OBJECTIVES;
import instances.networks.edges.E;
import instances.networks.edges.E.SwitchType;
import instances.networks.vertices.V;
import edu.uci.ics.jung.graph.Graph;
import com.gurobi.gurobi.*;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Scanner;

/** Four-way ablation of the SSAP iflow formulation (ENS, fixed switch budget).
 *  Run from the Java project directory (parameters/parameters.txt is required):
 *    SolverIflowAblation ALL instancias/R4.switch
 *    SolverIflowAblation B   instancias/R4.switch
 *  If the instance path is omitted, read the legacy instancias.txt list.
 *  Its first integer is retained for compatibility, but all feasible budgets
 *  0,...,number of candidate edges are evaluated, as in the original driver.
 */
public class SolverIflowAblation {
    public enum Variant {
        A(false, false), // ILP-Iflows
        B(true,  false), // static singleton inequalities (15)
        C(false, true),  // dynamic separation of (16), including singleton sets
        D(true,  true);  // complete ILP-Cuts

        final boolean singleton, extended;
        Variant(boolean singleton, boolean extended) {
            this.singleton = singleton;
            this.extended = extended;
        }
    }

    // Same SSAP data and reliability constants as the original implementation.
    public final Instance inst;
    final Graph<V, E> g;
    final E[] candidates;
    public GRBVar[] x, f;
    static final double CUT_EPS = 1e-6;
    static final double OBJ_ABS_TOL = 1e-6;
    static final double OBJ_REL_TOL = 1e-8;

    public SolverIflowAblation(String filename) {
        if (!Files.isRegularFile(Paths.get(filename))) {
            throw new IllegalArgumentException("Instance file not found: " + filename);
        }
        if (!Files.isRegularFile(Paths.get("parameters/parameters.txt"))) {
            throw new IllegalArgumentException("Missing parameters/parameters.txt (run from the project directory).");
        }
        inst = new Instance(filename);
        g = inst.net.getG();
        // This diagnostic deliberately targets the base SSAP, not the COST,
        // constrained-reliability or tie-line-transfer variants of the old class.
        if (inst.parameters.getOBJ() != OBJECTIVES.ENS || inst.parameters.isTransfer()
                || inst.parameters.getLimENS() < Double.MAX_VALUE
                || inst.parameters.getLimSAIDI() < Double.MAX_VALUE
                || inst.parameters.getLimCost() < Double.MAX_VALUE) {
            throw new IllegalArgumentException("Ablation requires ENS, transfer=FALSE and no additional cost/ENS/SAIDI limits.");
        }
        candidates = new E[inst.net.getNumNoProt()];
        for (E e : g.getEdges()) {
            if (e.status == SwitchType.PROT) continue;
            int id = e.idNoProt;
            if (id < 0 || id >= candidates.length || candidates[id] != null) {
                throw new IllegalStateException("Invalid or duplicate candidate edge index: " + id);
            }
            candidates[id] = e;
            double coef = e.node1.demandSum - e.node2.demandSum;
            if (!Double.isFinite(e.node2.thetaR) || e.node2.thetaR < 0
                    || !Double.isFinite(e.node2.M) || e.node2.M < 0
                    || !Double.isFinite(coef) || coef < 0.0) {
                throw new IllegalArgumentException("Invalid interruption parameter or load coefficient at edge " + e);
            }
        }
        for (E e : candidates) {
            if (e == null) throw new IllegalStateException("Missing candidate edge index.");
        }
        if (candidates.length == 0) throw new IllegalArgumentException("No candidate edges in instance.");
        if (!Double.isFinite(objectiveConstant())) throw new IllegalArgumentException("Nonfinite ENS constant.");
    }

    private double objectiveConstant() {
        return inst.reliability.getPtheta() + inst.reliability.getSumPFl();
    }

    /** The common base model is identical in A/B/C/D; only (15) is optional. */
    private int populateNewModel(GRBModel model, int budget, Variant variant) throws GRBException {
        int n = candidates.length;
        x = new GRBVar[n];
        f = new GRBVar[n];
        GRBLinExpr objective = new GRBLinExpr();
        objective.addConstant(objectiveConstant());
        for (E e : candidates) {
            int i = e.idNoProt;
            String name = "[" + e.node1.label + "," + e.node2.label + "]";
            x[i] = model.addVar(0, 1, 0, GRB.BINARY, "x" + name);
        }
        for (E e : candidates) {
            int i = e.idNoProt;
            String name = "[" + e.node1.label + "," + e.node2.label + "]";
            f[i] = model.addVar(0, GRB.INFINITY, 0, GRB.CONTINUOUS, "f" + name);
            objective.addTerm(e.node1.demandSum - e.node2.demandSum, f[i]);
        }
        model.update();
        model.setObjective(objective, GRB.MINIMIZE);

        // Eq. (11): exact budget (the previous driver used <=).
        GRBLinExpr cardinality = new GRBLinExpr();
        for (GRBVar v : x) cardinality.addTerm(1, v);
        model.addConstr(cardinality, GRB.EQUAL, budget, "c0");

        // Eq. (12): retain the original thetaR and big-M definitions.
        for (E e : candidates) {
            int i = e.idNoProt;
            GRBLinExpr expr = new GRBLinExpr();
            expr.addTerm(1, f[i]);
            expr.addTerm(e.node2.M, x[i]);
            for (E child : g.getOutEdges(e.node2)) {
                if (child.status != SwitchType.PROT) expr.addTerm(-1, f[child.idNoProt]);
            }
            model.addConstr(expr, GRB.GREATER_EQUAL, e.node2.thetaR, "c1[" + i + "]");
        }

        int singletonCount = 0;
        if (variant.singleton) {
            // Eq. (15): f_i + theta_i*x_i >= theta_i.
            // Include all candidate edges, even when theta_i=0 (redundant).
            for (E e : candidates) {
                int i = e.idNoProt;
                GRBLinExpr expr = new GRBLinExpr();
                expr.addTerm(1, f[i]);
                expr.addTerm(e.node2.thetaR, x[i]);
                model.addConstr(expr, GRB.GREATER_EQUAL, e.node2.thetaR, "singleton[" + i + "]");
                singletonCount++;
            }
        }
        model.update();
        return singletonCount;
    }

    /** Same settings in every run. Explicit settings avoid the old helper's
     *  silent failures and its setIntfeastol method (which only stored a field).
     *  Zero stopping gaps request optimization to solver numerical tolerances. */
    private static void configure(GRBModel model) throws GRBException {
        model.set(GRB.IntParam.Threads, 1);
        model.set(GRB.DoubleParam.TimeLimit, 3600.0);
        model.set(GRB.DoubleParam.NodefileStart, 3.0);
        model.set(GRB.IntParam.PreCrush, 1);
        model.set(GRB.IntParam.MIPFocus, 2);
        model.set(GRB.IntParam.Cuts, 0);
        model.set(GRB.IntParam.CutPasses, -1);
        model.set(GRB.IntParam.Seed, 0);
        model.set(GRB.DoubleParam.IntFeasTol, 1e-9);
        model.set(GRB.DoubleParam.FeasibilityTol, 1e-6);
        model.set(GRB.DoubleParam.OptimalityTol, 1e-6);
        model.set(GRB.DoubleParam.MIPGap, 0.0);
        model.set(GRB.DoubleParam.MIPGapAbs, 0.0);
    }

    private static boolean finiteBound(double v) {
        return Double.isFinite(v) && Math.abs(v) < GRB.INFINITY;
    }

    static boolean sameObjective(double a, double b) {
        return Double.isFinite(a) && Double.isFinite(b)
                && Math.abs(a-b) <= OBJ_ABS_TOL + OBJ_REL_TOL * Math.max(Math.abs(a), Math.abs(b));
    }

    private static double rootGap(double obj, double bound) {
        if (!finiteBound(obj) || !finiteBound(bound)) return Double.NaN;
        if (bound > obj && !sameObjective(obj, bound)) return Double.NaN;
        if (Math.abs(obj) <= OBJ_ABS_TOL) return sameObjective(obj, bound) ? 0.0 : Double.NaN;
        return 100.0 * Math.max(0.0, obj-bound) / Math.abs(obj);
    }

    private static final class Result {
        int k, status, singletonCuts, selected = -1;
        long bnbNodes, extendedCuts, dynamicSingletonCuts;
        double objective = Double.NaN, bound = Double.NaN, mipGapPct = Double.NaN;
        double rootInitial = Double.NaN, rootFinal = Double.NaN, rootGapPct = Double.NaN;
        double separationTime, totalTime;
        String rootSource = "unavailable", locations = "";
        boolean optimal() { return status == GRB.OPTIMAL && Double.isFinite(objective); }
    }

    private Result solve(GRBEnv env, Variant variant, int k, boolean exportModels, Path output)
            throws GRBException {
        GRBModel model = new GRBModel(env);
        try {
            configure(model);
            inst.parameters.setNumSwitches(k);
            Result r = new Result();
            r.k = k;
            r.singletonCuts = populateNewModel(model, k, variant);
            // Fresh callback for every budget: no stale counters or cut state.
            CallbackIflowAblation callback = new CallbackIflowAblation(this, variant.extended);
            model.setCallback(callback);
            String stem = variant.name() + "_k" + k;
            if (exportModels) model.write(output.resolve(stem + ".lp").toString());
            model.optimize();
            if (callback.failure != null) {
                throw new IllegalStateException("Callback failed for " + stem, callback.failure);
            }
            r.status = model.get(GRB.IntAttr.Status);
            r.totalTime = model.get(GRB.DoubleAttr.Runtime);
            r.bnbNodes = Math.round(model.get(GRB.DoubleAttr.NodeCount));
            r.bound = model.get(GRB.DoubleAttr.ObjBound);
            if (!finiteBound(r.bound)) r.bound = Double.NaN;
            r.extendedCuts = callback.extendedCuts;
            r.dynamicSingletonCuts = callback.dynamicSingletonCuts;
            r.separationTime = callback.separationNanos / 1e9;
            r.rootInitial = callback.rootInitial;
            r.rootFinal = callback.rootFinal;
            if (finiteBound(r.rootFinal)) r.rootSource = "last_root_callback";

            if (model.get(GRB.IntAttr.SolCount) > 0) {
                r.objective = model.get(GRB.DoubleAttr.ObjVal);
                double gap = model.get(GRB.DoubleAttr.MIPGap);
                if (finiteBound(gap)) r.mipGapPct = 100 * gap;
                double[] xv = model.get(GRB.DoubleAttr.X, x);
                StringBuilder locations = new StringBuilder();
                r.selected = 0;
                for (E e : candidates) {
                    if (xv[e.idNoProt] > 0.5) {
                        r.selected++;
                        locations.append(" (").append(e.node1.label).append(',').append(e.node2.label).append(')');
                    }
                }
                r.locations = locations.toString();
                if (r.selected != k) throw new IllegalStateException("Invalid switch cardinality for " + stem);
                if (exportModels) model.write(output.resolve(stem + ".sol").toString());
            }

            // Presolve or root closure may not produce an optimal MIPNODE
            // callback at all. The proven final bound is then the root-closure
            // bound (NOT an independently measured raw LP relaxation).
            if (r.optimal() && r.bnbNodes <= 1 && finiteBound(r.bound)) {
                r.rootFinal = r.bound;
                r.rootSource = "optimal_at_presolve_or_root";
            }
            // Never substitute a time-limited incumbent for the true optimum.
            if (r.optimal()) r.rootGapPct = rootGap(r.objective, r.rootFinal);
            return r;
        } finally {
            model.dispose();
        }
    }

    private static final String METRICS_HEADER =
            "variant,k,objective,root_relax_initial,root_relax_final,root_gap_pct,bnb_nodes,extended_cuts,separation_time_s,total_time_s,"
            + "static_singleton_cuts,dynamic_singleton_cuts,status,optimal,selected_switches,final_bound,final_mip_gap_pct,root_bound_source\n";
    private static final String SUMMARY_HEADER =
            "variant,budgets,optimal_budgets,root_gaps_available,mean_root_gap_pct,bnb_nodes,extended_cuts,separation_time_s,total_time_s,"
            + "static_singleton_cuts,dynamic_singleton_cuts,mean_root_gap_observed_pct,objective_matches_A\n";

    private static final class Summary {
        int budgets, optimal, rootGaps;
        long nodes, cuts, singletonCuts, dynamicSingletonCuts;
        double gapSum, sepTime, totalTime;
        void add(Result r) {
            budgets++;
            if (r.optimal()) optimal++;
            if (Double.isFinite(r.rootGapPct)) { rootGaps++; gapSum += r.rootGapPct; }
            nodes += r.bnbNodes; cuts += r.extendedCuts;
            singletonCuts += r.singletonCuts; dynamicSingletonCuts += r.dynamicSingletonCuts;
            sepTime += r.separationTime; totalTime += r.totalTime;
        }
        String csv(Variant v, String matches) {
            double observedMean = rootGaps == 0 ? Double.NaN : gapSum/rootGaps;
            double completeMean = rootGaps == budgets ? observedMean : Double.NaN;
            return String.format(Locale.US, "%s,%d,%d,%d,%.8f,%d,%d,%.9f,%.9f,%d,%d,%.8f,%s%n",
                    v, budgets, optimal, rootGaps, completeMean, nodes, cuts, sepTime, totalTime,
                    singletonCuts, dynamicSingletonCuts, observedMean, matches);
        }
    }

    private void run(Variant[] variants, Path output, boolean exportModels) throws IOException, GRBException {
        Files.createDirectories(output);
        int n = candidates.length;
        // Baseline objective for every budget, used to check the validity of
        // the three strengthened formulations when running ALL.
        double[] baseline = new double[n+1];
        Arrays.fill(baseline, Double.NaN);
        String instanceName = Paths.get(inst.parameters.getInstanceName()).getFileName().toString();
        // Preserve exact instance and parameters alongside the results.
        Files.copy(Paths.get(inst.parameters.getInstanceName()), output.resolve("input.switch"));
        Files.copy(Paths.get("parameters/parameters.txt"), output.resolve("parameters.txt"));
        try (BufferedWriter info = writer(output.resolve("experiment.txt"));
             BufferedWriter summary = writer(output.resolve("summary.csv"))) {
            info.write("Instance: " + instanceName + "\nCandidates: " + n + "\nBudgets: 0.." + n + "\n");
            info.write("Graph edges (including fixed protection): " + g.getEdgeCount() + "\nGraph vertices: " + g.getVertexCount() + "\n");
            info.write("Fixed protected edges excluded from candidate set: " + (g.getEdgeCount()-n) + "\n");
            info.write("Gurobi Java API: " + GRB.VERSION_MAJOR + "." + GRB.VERSION_MINOR + "." + GRB.VERSION_TECHNICAL + "\n");
            info.write("Java: " + System.getProperty("java.version") + "\nOS: " + System.getProperty("os.name") + " " + System.getProperty("os.arch") + "\n");
            info.write("Threads=1, TimeLimit=3600, NodefileStart=3, PreCrush=1, MIPFocus=2, Cuts=0, CutPasses=-1, Seed=0, IntFeasTol=1e-9, FeasibilityTol=1e-6, OptimalityTol=1e-6, MIPGap=0, MIPGapAbs=0\n");
            info.write("Budget equality; ENS; no transfer; no cumulative time limit. Separation tolerance=" + CUT_EPS + "\n");
            info.write("A: none; B: static singleton; C: dynamic extended (including singletons); D: both.\n");
            info.write("Root metrics are bounds at MIPNODE (not raw LP objectives); root closure uses the proven final bound. Initial missing observations are NaN.\n");
            info.write("Dynamic cuts = addCut calls (not necessarily accepted or distinct). Static cuts are counted separately.\n");
            info.write("Objective comparison tolerance: abs=" + OBJ_ABS_TOL + ", rel=" + OBJ_REL_TOL + "\n");
            info.flush();
            summary.write(SUMMARY_HEADER);
            summary.flush();
            boolean hasA = Arrays.asList(variants).contains(Variant.A);
            for (Variant variant : variants) {
                Summary stats = new Summary();
                boolean consistent = true;
                boolean comparisonComplete = true;
                Path vdir = output.resolve(variant.name());
                Files.createDirectories(vdir);
                GRBEnv env = new GRBEnv(vdir.resolve("gurobi.log").toString());
                try (BufferedWriter metrics = writer(vdir.resolve(instanceName + "_" + variant + "_metrics.csv"));
                     BufferedWriter solutions = writer(vdir.resolve(instanceName + "_" + variant + "_solutions.txt"));
                     BufferedWriter table = writer(vdir.resolve(instanceName + "_" + variant + "_ablation.txt"))) {
                    metrics.write(METRICS_HEADER);
                    table.write(String.format(Locale.US, "%5s %16s %14s %12s %14s %12s %14s %14s %8s%n",
                            "k", "Objective", "Root bound", "Root gap %", "B&B nodes", "Dyn. cuts", "Sep. (s)", "Time (s)", "Status"));
                    for (int k=0; k<=n; k++) {
                        Result r = solve(env, variant, k, exportModels, vdir);
                        stats.add(r);
                        metrics.write(String.format(Locale.US,
                                "%s,%d,%.12f,%.12f,%.12f,%.8f,%d,%d,%.9f,%.9f,%d,%d,%d,%b,%d,%.12f,%.8f,%s%n",
                                variant, k, r.objective, r.rootInitial, r.rootFinal, r.rootGapPct, r.bnbNodes,
                                r.extendedCuts, r.separationTime, r.totalTime, r.singletonCuts, r.dynamicSingletonCuts,
                                r.status, r.optimal(), r.selected, r.bound, r.mipGapPct, r.rootSource));
                        metrics.flush();
                        String line = String.format(Locale.US, "%5d %16.6f %14.6f %12.4f %14d %12d %14.6f %14.6f %8d%n",
                                k, r.objective, r.rootFinal, r.rootGapPct, r.bnbNodes, r.extendedCuts,
                                r.separationTime, r.totalTime, r.status);
                        table.write(line); table.flush();
                        solutions.write(String.format(Locale.US, "k = %d ENS = %.12f :%s  time: %.9f secs  status: %d%n",
                                k, r.objective, r.locations, r.totalTime, r.status));
                        solutions.flush();
                        if (variant == Variant.A && r.optimal()) baseline[k] = r.objective;
                        if (variant != Variant.A && hasA) {
                            if (!r.optimal() || !Double.isFinite(baseline[k])) comparisonComplete = false;
                            else if (!sameObjective(baseline[k], r.objective)) {
                                consistent = false;
                                String warning = String.format(Locale.US,
                                        "WARNING objective mismatch: %s k=%d, A=%.12f, this=%.12f%n", variant, k, baseline[k], r.objective);
                                System.err.print(warning); info.write(warning); info.flush();
                            }
                        }
                        if (!r.optimal() || !Double.isFinite(r.rootGapPct)) {
                            String warning = "WARNING " + variant + " k=" + k + " status=" + r.status + " root gap=" + r.rootGapPct + "\n";
                            System.err.print(warning); info.write(warning); info.flush();
                        }
                    }
                    String matches = variant == Variant.A ? "reference" : !hasA ? "not_checked"
                            : !consistent ? "false" : comparisonComplete ? "true" : "incomplete";
                    String row = stats.csv(variant, matches);
                    summary.write(row); summary.flush();
                    table.write("\n" + SUMMARY_HEADER + row);
                    solutions.write(String.format(Locale.US, "Total time: %.9f secs%n", stats.totalTime));
                    System.out.println(SUMMARY_HEADER + row);
                } finally {
                    env.dispose();
                }
            }
        }
    }

    private static BufferedWriter writer(Path p) throws IOException {
        return Files.newBufferedWriter(p, StandardCharsets.UTF_8);
    }

    public static void main(String[] args) throws IOException, GRBException {
        String choice = args.length == 0 ? "ALL" : args[0].toUpperCase(Locale.ROOT);
        Variant[] variants;
        try {
            variants = choice.equals("ALL") ? Variant.values() : new Variant[]{Variant.valueOf(choice)};
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Use A, B, C, D or ALL. Old M0/M4 names are intentionally not reused.", ex);
        }
        boolean export = false;
        List<Path> instances = new ArrayList<>();
        for (int a=1; a<args.length; a++) {
            if (args[a].equals("--export-models")) export = true;
            else instances.add(Paths.get(args[a]));
        }
        if (instances.isEmpty()) {
            try (Scanner scanner = new Scanner(Paths.get("instancias.txt"), "UTF-8")) {
                if (!scanner.hasNextInt()) throw new IllegalArgumentException("Expected the legacy integer on the first line of instancias.txt.");
                scanner.nextInt(); // legacy field; intentionally ignored
                while (scanner.hasNext()) instances.add(Paths.get("instancias", scanner.next()));
            }
        }
        if (instances.isEmpty()) throw new IllegalArgumentException("No instance paths supplied.");
        Path base = Paths.get("ablation_r2");
        Files.createDirectories(base);
        Path run = Files.createTempDirectory(base, "run-"); // never overwrite an earlier experiment
        for (int i=0; i<instances.size(); i++) {
            Path p = instances.get(i);
            SolverIflowAblation solver = new SolverIflowAblation(p.toString());
            solver.run(variants, run.resolve(String.format(Locale.US, "%02d_%s", i+1, p.getFileName())), export);
        }
        System.out.println("Results: " + run.toAbsolutePath());
    }
}
