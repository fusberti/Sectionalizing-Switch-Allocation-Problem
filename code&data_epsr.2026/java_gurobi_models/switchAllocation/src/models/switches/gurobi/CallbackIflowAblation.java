package models.switches.gurobi;

import com.gurobi.gurobi.*;
import instances.networks.edges.E;
import instances.networks.edges.E.SwitchType;

/** Diagnostics and dynamic separation of (16)/(18), for the four-way ablation.
 *  A fresh object is constructed for every MIP. C and D use precisely the
 *  same separator. The family includes S={i}; do not exclude these sets in C.
 */
public final class CallbackIflowAblation extends GRBCallback {
    private final SolverIflowAblation solver;
    private final boolean useExtended;
    long extendedCuts, dynamicSingletonCuts, separationNanos;
    double rootInitial = Double.NaN, rootFinal = Double.NaN;
    Exception failure;

    public CallbackIflowAblation(SolverIflowAblation solver, boolean useExtended) {
        this.solver = solver;
        this.useExtended = useExtended;
    }

    @Override
    protected void callback() {
        if (failure != null) { abort(); return; }
        try {
            if (where != GRB.CB_MIPNODE || getIntInfo(GRB.CB_MIPNODE_STATUS) != GRB.OPTIMAL) return;
            if (getDoubleInfo(GRB.CB_MIPNODE_NODCNT) < 0.5) {
                // The callback's best bound is not the raw LP objective.
                double b = getDoubleInfo(GRB.CB_MIPNODE_OBJBND);
                if (Double.isFinite(b) && Math.abs(b) < GRB.INFINITY) {
                    if (Double.isNaN(rootInitial)) rootInitial = b;
                    rootFinal = b;
                }
            }
            if (!useExtended) return;
            long start = System.nanoTime();
            try {
                double[] xv = getNodeRel(solver.x);
                double[] fv = getNodeRel(solver.f);
                for (E e : solver.candidates) {
                    int id = e.idNoProt;
                    // x_i=0 is also eligible for separation; do not restrict
                    // the root of the DFS to fractional x_i, as the old callback did.
                    double phi = evaluate(e, 0.0, xv);
                    if (phi <= fv[id] + SolverIflowAblation.CUT_EPS) continue;
                    GRBLinExpr cut = new GRBLinExpr();
                    cut.addTerm(1, solver.f[id]);
                    int[] count = {0};
                    double rhs = build(e, 0.0, xv, cut, count);
                    addCut(cut, GRB.GREATER_EQUAL, rhs);
                    extendedCuts++;
                    if (count[0] == 1) dynamicSingletonCuts++;
                }
            } finally {
                separationNanos += System.nanoTime() - start;
            }
        } catch (GRBException | RuntimeException ex) {
            // Fail the experiment rather than silently accepting incomplete separation.
            failure = ex;
            abort();
        }
    }

    /** Eq. (17), selecting all reachable nodes with positive path residual.
     *  Fixed protected edges terminate interruption propagation in the input model.
     */
    private double evaluate(E edge, double prefix, double[] xv) {
        double sigma = prefix + xv[edge.idNoProt];
        if (sigma >= 1.0) return 0.0;
        double value = edge.node2.thetaR * (1.0 - sigma);
        for (E child : solver.g.getOutEdges(edge.node2)) {
            if (child.status != SwitchType.PROT) value += evaluate(child, sigma, xv);
        }
        return value;
    }

    /** Construct (18) with repeated coefficients collected bottom-up.
     *  For each visited arc, the coefficient of x is the sum of theta over
     *  selected descendants (including its own downstream node). The returned
     *  value is the RHS for this subtree. The visited node set is the same as
     *  in evaluate(); theta=0 nodes are allowed, as in Algorithm 1.
     */
    private double build(E edge, double prefix, double[] xv, GRBLinExpr cut, int[] count) {
        int id = edge.idNoProt;
        double sigma = prefix + xv[id];
        if (sigma >= 1.0) return 0.0;
        count[0]++;
        double theta = edge.node2.thetaR;
        for (E child : solver.g.getOutEdges(edge.node2)) {
            if (child.status != SwitchType.PROT) theta += build(child, sigma, xv, cut, count);
        }
        if (theta != 0.0) cut.addTerm(theta, solver.x[id]);
        return theta;
    }
}
