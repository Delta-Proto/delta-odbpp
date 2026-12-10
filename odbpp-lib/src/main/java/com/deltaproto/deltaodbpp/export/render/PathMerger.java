package com.deltaproto.deltaodbpp.export.render;

import java.awt.BasicStroke;
import java.awt.Shape;
import java.awt.geom.Area;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Writes a run of same-coloured primitives as a handful of {@code <path>} elements instead
 * of one element each — what the browser-optimised realistic view is made of.
 *
 * <p>A browser pays per element (a DOM node, a style, a paint record), and a copper layer is
 * thousands of features in one colour. So every fill goes into one path, and every round
 * stroke into one path per width. One fill path means non-zero winding and <b>one
 * orientation</b>: every shape counter-clockwise, its holes clockwise, so overlapping shapes
 * union instead of cancelling. {@link FeatureGeometry} hands shapes over oriented that way.
 *
 * <p><b>Paths are bucketed on a grid</b> by the centre of each primitive. A single path for a
 * whole layer is culled as one object: zoomed in on a corner, the browser would still walk
 * every segment of the board for every tile. A few hundred primitives per path keeps the
 * element count orders below the per-feature output and leaves culling something to cull.
 *
 * <p>Coordinates are relative, in the painter's fixed-point quantum (0.1 µm in mm output),
 * trailing zeros dropped; deltas are taken between rounded values, so a chain of relative
 * moves lands exactly where the absolute coordinates would.
 *
 * <p>In {@code fillOnly} mode strokes become their outlines and nothing is bucketed: the result
 * is one fill path, which is what a {@code <clipPath>} needs to stay geometric.
 */
final class PathMerger {

    private static final int TARGET_PRIMS_PER_CELL = 400;
    private static final int MAX_CELLS_PER_AXIS = 12;
    /** How far a dropped vertex may lie from the outline that replaces it, mm. */
    private static final double SIMPLIFY_MM = 0.0015;

    private final long pow;
    private final double simplifyUnits;
    private final boolean fillOnly;
    private final Bucket[] grid;
    private final int cells;
    private final double originX;
    private final double originY;
    private final double cellW;
    private final double cellH;

    private static final class Bucket {
        Pen fill;
        TreeMap<Long, Pen> strokes;
    }

    private PathMerger(FeaturePainter painter, double[] extent, int count, boolean fillOnly) {
        this.pow = painter.pow;
        this.simplifyUnits = SIMPLIFY_MM * painter.u * painter.pow;
        this.fillOnly = fillOnly;
        boolean gridded = !fillOnly && extent != null && extent[2] > extent[0] && extent[3] > extent[1];
        this.cells = gridded
                ? Math.max(1, Math.min(MAX_CELLS_PER_AXIS,
                        (int) Math.ceil(Math.sqrt(count / (double) TARGET_PRIMS_PER_CELL))))
                : 1;
        this.originX = gridded ? extent[0] : 0;
        this.originY = gridded ? extent[1] : 0;
        this.cellW = gridded ? (extent[2] - extent[0]) / cells : 1;
        this.cellH = gridded ? (extent[3] - extent[1]) / cells : 1;
        this.grid = new Bucket[cells * cells];
    }

    /** Merges {@code prims} (all of one polarity) and writes them at {@code indent} in {@code currentColor}. */
    static void write(StringBuilder svg, FeaturePainter painter, List<FeatureGeometry.Prim> prims,
                      String indent) {
        double[] extent = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        for (FeatureGeometry.Prim p : prims) {
            if (p.bounded()) {
                extent[0] = Math.min(extent[0], p.minX);
                extent[1] = Math.min(extent[1], p.minY);
                extent[2] = Math.max(extent[2], p.maxX);
                extent[3] = Math.max(extent[3], p.maxY);
            }
        }
        PathMerger merger = new PathMerger(painter, extent, prims.size(), false);
        for (FeatureGeometry.Prim p : prims) {
            merger.add(p);
        }
        merger.writeTo(svg, indent);
    }

    /** {@code prims} as the data of one non-zero fill path; empty when they ink nothing. */
    static String fillPath(FeaturePainter painter, List<FeatureGeometry.Prim> prims) {
        PathMerger merger = new PathMerger(painter, null, prims.size(), true);
        for (FeatureGeometry.Prim p : prims) {
            merger.add(p);
        }
        Bucket b = merger.grid[0];
        return b == null || b.fill == null ? "" : b.fill.data().toString();
    }

    /** A geometry as path data, written as it is (its orientation is the caller's business). */
    static String pathData(FeaturePainter painter, Geom geom) {
        PathMerger merger = new PathMerger(painter, null, 1, true);
        Pen pen = merger.new Pen();
        merger.emit(pen, geom, false);
        return pen.data().toString();
    }

    /**
     * The outline of a round stroke as counter-clockwise shapes that union under the non-zero
     * rule: each straight segment a capsule, each arc a band with round ends. Round joins are
     * the caps of the segments either side, so nothing has to be resolved — and arcs stay arcs,
     * where a Java2D stroker would write them as Béziers.
     */
    static Geom strokeOutline(FeatureGeometry.Prim prim) {
        return strokeOutline(prim, 0);
    }

    /**
     * As {@link #strokeOutline(FeatureGeometry.Prim)}, straight runs of the centre line first
     * thinned to {@code tolerance} (Douglas–Peucker): a polyline drawn in steps of a few
     * micrometres would otherwise be a capsule per step.
     */
    static Geom strokeOutline(FeatureGeometry.Prim prim, double tolerance) {
        Geom g = tolerance > 0 ? thinned(prim.geom, tolerance) : prim.geom;
        double h = prim.width / 2;
        Geom out = new Geom();
        double x = 0;
        double y = 0;
        for (int i = 0, k = 0; i < g.nOps; i++) {
            switch (g.ops[i]) {
                case Geom.MOVE -> {
                    x = g.c[k];
                    y = g.c[k + 1];
                    k += 2;
                }
                case Geom.LINE -> {
                    capsule(out, x, y, g.c[k], g.c[k + 1], h);
                    x = g.c[k];
                    y = g.c[k + 1];
                    k += 2;
                }
                case Geom.ARC -> {
                    double cx = g.c[k];
                    double cy = g.c[k + 1];
                    double ex = g.c[k + 2];
                    double ey = g.c[k + 3];
                    boolean ccw = g.c[k + 4] != 0;
                    if (!band(out, x, y, cx, cy, ex, ey, ccw, h)) {
                        // An arc tighter than its own width: let Java2D work out the outline.
                        Geom arc = new Geom().moveTo(x, y).arcTo(cx, cy, ex, ey, ccw);
                        Shape s = new BasicStroke((float) prim.width, BasicStroke.CAP_ROUND,
                                BasicStroke.JOIN_ROUND).createStrokedShape(arc.toShape());
                        out.append(Geom.of(new Area(s)).normalized());
                    }
                    x = ex;
                    y = ey;
                    k += 5;
                }
                default -> throw new IllegalStateException("not a stroke: " + g.ops[i]);
            }
        }
        return out;
    }

    /** The geometry with each run of straight segments thinned (Douglas–Peucker). */
    private static Geom thinned(Geom g, double tolerance) {
        Geom out = new Geom();
        double[] xs = new double[16];
        double[] ys = new double[16];
        int n = 0;   // points in the open run, its first the point it starts from
        for (int i = 0, k = 0; i < g.nOps; i++) {
            byte op = g.ops[i];
            if (op == Geom.LINE) {
                if (n == xs.length) {
                    xs = Arrays.copyOf(xs, n * 2);
                    ys = Arrays.copyOf(ys, n * 2);
                }
                xs[n] = g.c[k];
                ys[n] = g.c[k + 1];
                n++;
                k += 2;
                continue;
            }
            flushRun(out, xs, ys, n, tolerance);
            n = 0;
            switch (op) {
                case Geom.MOVE -> {
                    out.moveTo(g.c[k], g.c[k + 1]);
                    xs[0] = g.c[k];
                    ys[0] = g.c[k + 1];
                    n = 1;
                    k += 2;
                }
                case Geom.ARC -> {
                    out.arcTo(g.c[k], g.c[k + 1], g.c[k + 2], g.c[k + 3], g.c[k + 4] != 0);
                    xs[0] = g.c[k + 2];
                    ys[0] = g.c[k + 3];
                    n = 1;
                    k += 5;
                }
                default -> throw new IllegalStateException("not a stroke: " + op);
            }
        }
        flushRun(out, xs, ys, n, tolerance);
        return out;
    }

    /** Lines to points 1..n-1 of a run that starts at point 0, thinned. */
    private static void flushRun(Geom out, double[] xs, double[] ys, int n, double tolerance) {
        if (n < 2) {
            return;
        }
        boolean[] keep = new boolean[n];
        keep[0] = true;
        keep[n - 1] = true;
        int[] stack = {0, n - 1};
        int top = 2;
        double tol2 = tolerance * tolerance;
        while (top > 0) {
            int hi = stack[--top];
            int lo = stack[--top];
            if (hi - lo < 2) {
                continue;
            }
            double dx = xs[hi] - xs[lo];
            double dy = ys[hi] - ys[lo];
            double len2 = dx * dx + dy * dy;
            double worst = -1;
            int at = -1;
            for (int i = lo + 1; i < hi; i++) {
                double ex = xs[i] - xs[lo];
                double ey = ys[i] - ys[lo];
                double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, (ex * dx + ey * dy) / len2));
                double qx = ex - t * dx;
                double qy = ey - t * dy;
                double d2 = qx * qx + qy * qy;
                if (d2 > worst) {
                    worst = d2;
                    at = i;
                }
            }
            if (worst > tol2) {
                keep[at] = true;
                if (top + 4 > stack.length) {
                    stack = Arrays.copyOf(stack, stack.length * 2 + 4);
                }
                stack[top++] = lo;
                stack[top++] = at;
                stack[top++] = at;
                stack[top++] = hi;
            }
        }
        for (int i = 1; i < n; i++) {
            if (keep[i]) {
                out.lineTo(xs[i], ys[i]);
            }
        }
    }

    /** A disc of radius h swept from one point to the other, counter-clockwise. */
    private static void capsule(Geom out, double x1, double y1, double x2, double y2, double h) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double len = Math.hypot(dx, dy);
        if (len == 0) {
            out.circle(x1, y1, h, true);
            return;
        }
        double nx = -dy / len * h;   // left of the direction of travel
        double ny = dx / len * h;
        out.moveTo(x1 - nx, y1 - ny).lineTo(x2 - nx, y2 - ny)
                .arcTo(x2, y2, x2 + nx, y2 + ny, true)
                .lineTo(x1 + nx, y1 + ny)
                .arcTo(x1, y1, x1 - nx, y1 - ny, true).close();
    }

    /**
     * An arc stroke of half-width h as a counter-clockwise band: outer arc, round end, inner arc
     * back, round start. False when the arc's radius is not larger than h.
     */
    private static boolean band(Geom out, double sx, double sy, double cx, double cy,
                                double ex, double ey, boolean ccw, double h) {
        double r = (Math.hypot(sx - cx, sy - cy) + Math.hypot(ex - cx, ey - cy)) / 2;
        if (r <= h) {
            return false;
        }
        if (sx == ex && sy == ey) {
            out.circle(cx, cy, r + h, true);
            out.circle(cx, cy, r - h, false);
            return true;
        }
        if (!ccw) {
            // The same band, traced from the other end.
            double t = sx;
            sx = ex;
            ex = t;
            t = sy;
            sy = ey;
            ey = t;
        }
        double a0 = Math.atan2(sy - cy, sx - cx);
        double a1 = Math.atan2(ey - cy, ex - cx);
        double ro = r + h;
        double ri = r - h;
        double ux0 = Math.cos(a0);
        double uy0 = Math.sin(a0);
        double ux1 = Math.cos(a1);
        double uy1 = Math.sin(a1);
        out.moveTo(cx + ro * ux0, cy + ro * uy0)
                .arcTo(cx, cy, cx + ro * ux1, cy + ro * uy1, true)
                .arcTo(ex, ey, cx + ri * ux1, cy + ri * uy1, true)
                .arcTo(cx, cy, cx + ri * ux0, cy + ri * uy0, false)
                .arcTo(sx, sy, cx + ro * ux0, cy + ro * uy0, true)
                .close();
        return true;
    }

    private void add(FeatureGeometry.Prim p) {
        if (p.width > 0 && Math.round(p.width * pow) == 0) {
            return;   // narrower than the output can state: the per-feature output draws nothing either
        }
        Bucket b = bucket(p);
        if (p.width > 0 && !fillOnly) {
            if (b.strokes == null) {
                b.strokes = new TreeMap<>();
            }
            Pen pen = b.strokes.computeIfAbsent(Math.round(p.width * pow), k -> new Pen());
            emit(pen, p.geom, true);
            return;
        }
        if (b.fill == null) {
            b.fill = new Pen();
        }
        emit(b.fill, p.width > 0 ? strokeOutline(p, simplifyUnits / pow) : p.geom, false);
    }

    private void writeTo(StringBuilder svg, String indent) {
        boolean anyFill = false;
        boolean anyStroke = false;
        for (Bucket b : grid) {
            if (b == null) {
                continue;
            }
            anyFill |= b.fill != null && !b.fill.isEmpty();
            anyStroke |= b.strokes != null;
        }
        if (anyFill) {
            svg.append(indent).append("<g fill=\"currentColor\" stroke=\"none\">\n");
            for (Bucket b : grid) {
                if (b != null && b.fill != null && !b.fill.isEmpty()) {
                    svg.append(indent).append("  <path d=\"").append(b.fill.data()).append("\"/>\n");
                }
            }
            svg.append(indent).append("</g>\n");
        }
        if (anyStroke) {
            svg.append(indent).append("<g fill=\"none\" stroke=\"currentColor\">\n");
            for (Bucket b : grid) {
                if (b == null || b.strokes == null) {
                    continue;
                }
                for (Map.Entry<Long, Pen> e : b.strokes.entrySet()) {
                    svg.append(indent).append("  <path stroke-width=\"");
                    number(svg, e.getKey());
                    svg.append("\" d=\"").append(e.getValue().data()).append("\"/>\n");
                }
            }
            svg.append(indent).append("</g>\n");
        }
    }

    private Bucket bucket(FeatureGeometry.Prim p) {
        int index = 0;
        if (cells > 1 && p.bounded()) {
            int cx = cell((p.minX + p.maxX) / 2, originX, cellW);
            int cy = cell((p.minY + p.maxY) / 2, originY, cellH);
            index = cy * cells + cx;
        }
        Bucket bucket = grid[index];
        if (bucket == null) {
            bucket = new Bucket();
            grid[index] = bucket;
        }
        return bucket;
    }

    private int cell(double v, double origin, double size) {
        return Math.max(0, Math.min(cells - 1, (int) ((v - origin) / size)));
    }

    private long units(double v) {
        return Math.round(v * pow);
    }

    // ---- geometry to path data ---------------------------------------------------------------

    /**
     * Writes a geometry into a pen. A stroke that starts where the pen stands continues its
     * subpath, so a chain of traces becomes one polyline with round joins.
     */
    private void emit(Pen pen, Geom g, boolean stroke) {
        double x = 0;
        double y = 0;
        double[] c = g.c;
        for (int i = 0, k = 0; i < g.nOps; i++) {
            switch (g.ops[i]) {
                case Geom.MOVE -> {
                    x = c[k];
                    y = c[k + 1];
                    long ux = units(x);
                    long uy = units(y);
                    if (!(stroke && pen.at(ux, uy))) {
                        pen.moveTo(ux, uy);
                    }
                    k += 2;
                }
                case Geom.LINE -> {
                    x = c[k];
                    y = c[k + 1];
                    pen.lineTo(units(x), units(y));
                    k += 2;
                }
                case Geom.ARC -> {
                    arc(pen, x, y, c[k], c[k + 1], c[k + 2], c[k + 3], c[k + 4] != 0);
                    x = c[k + 2];
                    y = c[k + 3];
                    k += 5;
                }
                case Geom.QUAD -> {
                    pen.quadTo(units(c[k]), units(c[k + 1]), units(c[k + 2]), units(c[k + 3]));
                    x = c[k + 2];
                    y = c[k + 3];
                    k += 4;
                }
                case Geom.CUBIC -> {
                    pen.cubicTo(units(c[k]), units(c[k + 1]), units(c[k + 2]), units(c[k + 3]),
                            units(c[k + 4]), units(c[k + 5]));
                    x = c[k + 4];
                    y = c[k + 5];
                    k += 6;
                }
                default -> pen.close();
            }
        }
    }

    /**
     * An arc from the pen's position. The sweep flag is the y-up one: the viewport's flip
     * turns an SVG-clockwise arc into the counter-clockwise one the file means.
     */
    private void arc(Pen pen, double sx, double sy, double cx, double cy, double ex, double ey,
                     boolean ccw) {
        double radius = (Math.hypot(sx - cx, sy - cy) + Math.hypot(ex - cx, ey - cy)) / 2;
        long r = units(radius);
        if (r <= 0) {
            pen.lineTo(units(ex), units(ey));
            return;
        }
        if (sx == ex && sy == ey) {
            // An arc command whose ends coincide draws nothing; go by way of the antipode.
            pen.arcTo(r, true, ccw, units(2 * cx - sx), units(2 * cy - sy));
            pen.arcTo(r, true, ccw, units(ex), units(ey));
            return;
        }
        double sweep = Math.abs(FeaturePainter.sweep(sx, sy, ex, ey, cx, cy, !ccw));
        long tx = units(ex);
        long ty = units(ey);
        if (pen.at(tx, ty)) {
            // Distinct ends that round to one point: a sliver of arc, or all but a sliver.
            if (sweep > Math.PI) {
                pen.arcTo(r, false, ccw, units(2 * cx - sx), units(2 * cy - sy));
                pen.arcTo(r, false, ccw, tx, ty);
            }
            return;
        }
        pen.arcTo(r, sweep > Math.PI, ccw, tx, ty);
    }

    /** A value in fixed-point units, without trailing zeros. */
    private void number(StringBuilder out, long value) {
        if (value < 0) {
            out.append('-');
            value = -value;
        }
        out.append(value / pow);
        long fraction = value % pow;
        if (fraction != 0) {
            out.append('.');
            long digit = pow / 10;
            while (fraction != 0) {
                out.append((char) ('0' + fraction / digit));
                fraction %= digit;
                digit /= 10;
            }
        }
    }

    /**
     * Path data under construction, the current point in fixed-point units.
     *
     * <p>Straight runs are held back and thinned before they are written: a vertex nearer than
     * {@link #SIMPLIFY_MM} to the segment between the vertices kept either side of it is dropped
     * (Douglas–Peucker). CAD tools flatten glyphs and pour edges into segments a few
     * micrometres long, and every one is an edge the rasteriser walks for every tile, to move
     * the outline by less than a pixel at any zoom a board is looked at.
     */
    private final class Pen {
        private final StringBuilder d = new StringBuilder();
        private long x;
        private long y;
        private boolean placed;
        private long[] runX = new long[16];
        private long[] runY = new long[16];
        private int run;
        private long lastX;
        private long lastY;

        StringBuilder data() {
            flush();
            return d;
        }

        boolean isEmpty() {
            return run == 0 && d.length() == 0;
        }

        boolean at(long px, long py) {
            return placed && x == px && y == py;
        }

        void moveTo(long nx, long ny) {
            flush();
            d.append('M');
            number(d, nx);
            d.append(' ');
            number(d, ny);
            set(nx, ny);
        }

        void lineTo(long nx, long ny) {
            if (nx == x && ny == y) {
                return;
            }
            if (run == runX.length) {
                runX = Arrays.copyOf(runX, run * 2);
                runY = Arrays.copyOf(runY, run * 2);
            }
            runX[run] = nx;
            runY[run] = ny;
            run++;
            x = nx;
            y = ny;
            placed = true;
        }

        private void flush() {
            if (run == 0) {
                return;
            }
            int n = run;
            run = 0;
            long px = lastX;
            long py = lastY;
            boolean[] keep = new boolean[n];
            keep[n - 1] = true;
            if (n > 1) {
                int[] stack = new int[64];
                int top = 0;
                stack[top++] = -1;
                stack[top++] = n - 1;
                double tol2 = simplifyUnits * simplifyUnits;
                while (top > 0) {
                    int hi = stack[--top];
                    int lo = stack[--top];
                    if (hi - lo < 2) {
                        continue;
                    }
                    long ax = lo < 0 ? px : runX[lo];
                    long ay = lo < 0 ? py : runY[lo];
                    double dx = runX[hi] - ax;
                    double dy = runY[hi] - ay;
                    double len2 = dx * dx + dy * dy;
                    double worst = -1;
                    int at = -1;
                    for (int i = lo + 1; i < hi; i++) {
                        double ex = runX[i] - ax;
                        double ey = runY[i] - ay;
                        double dist2;
                        if (len2 == 0) {
                            dist2 = ex * ex + ey * ey;
                        } else {
                            // Distance to the segment, not the line: a spur that runs back along
                            // its own path is a feature, not noise.
                            double t = Math.max(0, Math.min(1, (ex * dx + ey * dy) / len2));
                            double qx = ex - t * dx;
                            double qy = ey - t * dy;
                            dist2 = qx * qx + qy * qy;
                        }
                        if (dist2 > worst) {
                            worst = dist2;
                            at = i;
                        }
                    }
                    if (worst > tol2) {
                        keep[at] = true;
                        if (top + 4 > stack.length) {
                            stack = Arrays.copyOf(stack, stack.length * 2);
                        }
                        stack[top++] = lo;
                        stack[top++] = at;
                        stack[top++] = at;
                        stack[top++] = hi;
                    }
                }
            }
            for (int i = 0; i < n; i++) {
                if (keep[i]) {
                    writeLine(px, py, runX[i], runY[i]);
                    px = runX[i];
                    py = runY[i];
                }
            }
            lastX = px;
            lastY = py;
        }

        private void writeLine(long fx, long fy, long nx, long ny) {
            long dx = nx - fx;
            long dy = ny - fy;
            if (dx == 0 && dy == 0) {
                return;
            }
            if (dy == 0) {
                d.append('h');
                number(d, dx);
            } else if (dx == 0) {
                d.append('v');
                number(d, dy);
            } else {
                d.append('l');
                number(d, dx);
                if (dy >= 0) {
                    d.append(' ');
                }
                number(d, dy);
            }
        }

        void arcTo(long r, boolean large, boolean sweep, long nx, long ny) {
            flush();
            d.append('a');
            number(d, r);
            d.append(' ');
            number(d, r);
            d.append(" 0 ").append(large ? '1' : '0').append(' ').append(sweep ? '1' : '0').append(' ');
            number(d, nx - x);
            d.append(' ');
            number(d, ny - y);
            set(nx, ny);
        }

        void quadTo(long cx, long cy, long nx, long ny) {
            flush();
            d.append('q');
            pair(cx, cy);
            d.append(' ');
            pair(nx, ny);
            set(nx, ny);
        }

        void cubicTo(long c1x, long c1y, long c2x, long c2y, long nx, long ny) {
            flush();
            d.append('c');
            pair(c1x, c1y);
            d.append(' ');
            pair(c2x, c2y);
            d.append(' ');
            pair(nx, ny);
            set(nx, ny);
        }

        void close() {
            flush();
            d.append('z');
            placed = false;
        }

        private void pair(long px, long py) {
            number(d, px - x);
            d.append(' ');
            number(d, py - y);
        }

        private void set(long nx, long ny) {
            x = nx;
            y = ny;
            lastX = nx;
            lastY = ny;
            placed = true;
        }
    }
}
