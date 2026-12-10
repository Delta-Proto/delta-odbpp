package com.deltaproto.deltaodbpp.export.render;

import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.util.Arrays;

/**
 * Path geometry in the renderer's output units, y up: subpaths of straight lines, circular
 * arcs and Bézier curves. Arcs are kept as arcs — a round pad is two SVG arc commands, not
 * four cubics — and every transform the format applies (rotation, mirror, uniform resize,
 * placement) maps an arc to an arc.
 *
 * <p>An arc runs from the current point to its end around a centre, counter-clockwise or not;
 * one that ends where it starts is a full circle, as in ODB++.
 */
final class Geom {

    static final byte MOVE = 0;
    static final byte LINE = 1;
    /** cx, cy, x, y, ccw (1 or 0). */
    static final byte ARC = 2;
    static final byte QUAD = 3;
    static final byte CUBIC = 4;
    static final byte CLOSE = 5;

    private static final int[] ARGS = {2, 2, 5, 4, 6, 0};

    byte[] ops = new byte[8];
    int nOps;
    double[] c = new double[32];
    int nC;

    boolean isEmpty() {
        return nOps == 0;
    }

    private void op(byte type, double... args) {
        if (nOps == ops.length) {
            ops = Arrays.copyOf(ops, nOps * 2);
        }
        ops[nOps++] = type;
        if (nC + args.length > c.length) {
            c = Arrays.copyOf(c, Math.max(c.length * 2, nC + args.length));
        }
        System.arraycopy(args, 0, c, nC, args.length);
        nC += args.length;
    }

    Geom moveTo(double x, double y) {
        op(MOVE, x, y);
        return this;
    }

    Geom lineTo(double x, double y) {
        op(LINE, x, y);
        return this;
    }

    Geom arcTo(double cx, double cy, double x, double y, boolean ccw) {
        op(ARC, cx, cy, x, y, ccw ? 1 : 0);
        return this;
    }

    Geom quadTo(double x1, double y1, double x, double y) {
        op(QUAD, x1, y1, x, y);
        return this;
    }

    Geom cubicTo(double x1, double y1, double x2, double y2, double x, double y) {
        op(CUBIC, x1, y1, x2, y2, x, y);
        return this;
    }

    Geom close() {
        op(CLOSE);
        return this;
    }

    /** Appends another geometry's subpaths. */
    Geom append(Geom other) {
        for (int i = 0, k = 0; i < other.nOps; i++) {
            byte t = other.ops[i];
            op(t, Arrays.copyOfRange(other.c, k, k + ARGS[t]));
            k += ARGS[t];
        }
        return this;
    }

    /** A full circle about (cx, cy), counter-clockwise when {@code ccw}. */
    Geom circle(double cx, double cy, double r, boolean ccw) {
        return moveTo(cx + r, cy).arcTo(cx, cy, cx + r, cy, ccw).close();
    }

    // ---- transforms ------------------------------------------------------------------------

    /**
     * The geometry under a conformal transform (rotation, mirror, uniform scale, translation).
     * A mirroring transform reverses the sense of every arc.
     */
    Geom transformed(AffineTransform at) {
        if (at == null || at.isIdentity()) {
            return this;
        }
        boolean flip = at.getDeterminant() < 0;
        Geom g = new Geom();
        g.ops = Arrays.copyOf(ops, Math.max(nOps, 1));
        g.nOps = nOps;
        g.c = new double[Math.max(nC, 1)];
        g.nC = nC;
        double[] p = new double[2];
        for (int i = 0, k = 0; i < nOps; i++) {
            byte t = ops[i];
            int n = ARGS[t];
            if (t == ARC) {
                at.transform(c, k, g.c, k, 2);
                g.c[k + 4] = flip ? 1 - c[k + 4] : c[k + 4];
            } else if (n > 0) {
                at.transform(c, k, g.c, k, n / 2);
            }
            k += n;
        }
        return g;
    }

    /** Every subpath traced the other way; the order of the subpaths is kept. */
    Geom reversed() {
        Geom g = new Geom();
        int i = 0;
        int k = 0;
        while (i < nOps) {
            // One subpath: a move, its segments, and maybe a close.
            int start = i;
            int startK = k;
            k += ARGS[ops[i]];
            i++;
            while (i < nOps && ops[i] != MOVE) {
                k += ARGS[ops[i]];
                i++;
            }
            reverseSubpath(start, startK, i, g);
        }
        return g;
    }

    private void reverseSubpath(int from, int fromK, int to, Geom g) {
        if (ops[from] != MOVE) {
            return;
        }
        boolean closed = ops[to - 1] == CLOSE;
        int end = closed ? to - 1 : to;
        // End point of each op.
        int count = end - from;
        double[] ex = new double[count];
        double[] ey = new double[count];
        int[] at = new int[count];
        for (int i = from, k = fromK, j = 0; i < end; i++, j++) {
            at[j] = k;
            int n = ARGS[ops[i]];
            ex[j] = c[k + n - (ops[i] == ARC ? 3 : 2)];
            ey[j] = c[k + n - (ops[i] == ARC ? 2 : 1)];
            k += n;
        }
        g.moveTo(ex[count - 1], ey[count - 1]);
        for (int j = count - 1; j >= 1; j--) {
            int k = at[j];
            double px = ex[j - 1];
            double py = ey[j - 1];
            switch (ops[from + j]) {
                case LINE -> g.lineTo(px, py);
                case ARC -> g.arcTo(c[k], c[k + 1], px, py, c[k + 4] == 0);
                case QUAD -> g.quadTo(c[k], c[k + 1], px, py);
                case CUBIC -> g.cubicTo(c[k + 2], c[k + 3], c[k], c[k + 1], px, py);
                default -> { }
            }
        }
        if (closed) {
            g.close();
        }
    }

    /**
     * Turned so that the subpath enclosing the most area runs counter-clockwise, and every
     * other with it: what a shape needs to join others in one non-zero fill.
     */
    Geom normalized() {
        double dominant = 0;
        for (double a : subpathAreas()) {
            if (Math.abs(a) > Math.abs(dominant)) {
                dominant = a;
            }
        }
        return dominant < 0 ? reversed() : this;
    }

    /** Signed area of each subpath, positive counter-clockwise. */
    double[] subpathAreas() {
        double[] areas = new double[8];
        int n = -1;
        double sx = 0;
        double sy = 0;
        double x = 0;
        double y = 0;
        for (int i = 0, k = 0; i < nOps; i++) {
            byte t = ops[i];
            switch (t) {
                case MOVE -> {
                    if (n >= 0) {
                        areas[n] += (x * sy - sx * y) / 2;
                    }
                    n++;
                    if (n == areas.length) {
                        areas = Arrays.copyOf(areas, n * 2);
                    }
                    sx = x = c[k];
                    sy = y = c[k + 1];
                }
                case LINE -> {
                    areas[n] += (x * c[k + 1] - c[k] * y) / 2;
                    x = c[k];
                    y = c[k + 1];
                }
                case ARC -> {
                    double cx = c[k];
                    double cy = c[k + 1];
                    double ex = c[k + 2];
                    double ey = c[k + 3];
                    double r = (Math.hypot(x - cx, y - cy) + Math.hypot(ex - cx, ey - cy)) / 2;
                    double sweep = FeaturePainter.sweep(x, y, ex, ey, cx, cy, c[k + 4] == 0);
                    areas[n] += (x * ey - ex * y) / 2 + r * r / 2 * (sweep - Math.sin(sweep));
                    x = ex;
                    y = ey;
                }
                case QUAD, CUBIC -> {
                    // The control polygon is close enough for the sign of a closed figure.
                    int m = ARGS[t];
                    for (int j = 0; j < m; j += 2) {
                        areas[n] += (x * c[k + j + 1] - c[k + j] * y) / 2;
                        x = c[k + j];
                        y = c[k + j + 1];
                    }
                }
                default -> {
                    areas[n] += (x * sy - sx * y) / 2;
                    x = sx;
                    y = sy;
                }
            }
            k += ARGS[t];
        }
        if (n >= 0 && (x != sx || y != sy)) {
            areas[n] += (x * sy - sx * y) / 2;
        }
        return Arrays.copyOf(areas, n + 1);
    }

    /** Adds the box this geometry covers to {@code box} = {minX, minY, maxX, maxY}. */
    void addBounds(double[] box) {
        double x = 0;
        double y = 0;
        for (int i = 0, k = 0; i < nOps; i++) {
            byte t = ops[i];
            switch (t) {
                case ARC -> {
                    double cx = c[k];
                    double cy = c[k + 1];
                    double ex = c[k + 2];
                    double ey = c[k + 3];
                    double r = Math.max(Math.hypot(x - cx, y - cy), Math.hypot(ex - cx, ey - cy));
                    double sweep = FeaturePainter.sweep(x, y, ex, ey, cx, cy, c[k + 4] == 0);
                    double a0 = Math.atan2(y - cy, x - cx);
                    // The axis points the arc passes through.
                    for (int q = 0; q < 4; q++) {
                        double a = q * Math.PI / 2;
                        double d = sweep >= 0 ? a - a0 : a0 - a;
                        d = d % (2 * Math.PI);
                        if (d < 0) {
                            d += 2 * Math.PI;
                        }
                        if (d <= Math.abs(sweep)) {
                            add(box, cx + r * Math.cos(a), cy + r * Math.sin(a));
                        }
                    }
                    add(box, ex, ey);
                    x = ex;
                    y = ey;
                }
                case CLOSE -> { }
                default -> {
                    for (int j = 0; j < ARGS[t]; j += 2) {
                        add(box, c[k + j], c[k + j + 1]);
                    }
                    x = c[k + ARGS[t] - 2];
                    y = c[k + ARGS[t] - 1];
                }
            }
            k += ARGS[t];
        }
    }

    private static void add(double[] box, double x, double y) {
        box[0] = Math.min(box[0], x);
        box[1] = Math.min(box[1], y);
        box[2] = Math.max(box[2], x);
        box[3] = Math.max(box[3], y);
    }

    // ---- Java2D ------------------------------------------------------------------------------

    /** As a Java2D path under the non-zero rule, arcs as cubic Béziers. */
    Path2D.Double toShape() {
        Path2D.Double p = new Path2D.Double(Path2D.WIND_NON_ZERO);
        double x = 0;
        double y = 0;
        boolean open = false;
        for (int i = 0, k = 0; i < nOps; i++) {
            byte t = ops[i];
            switch (t) {
                case MOVE -> {
                    x = c[k];
                    y = c[k + 1];
                    p.moveTo(x, y);
                    open = true;
                }
                case LINE -> {
                    x = c[k];
                    y = c[k + 1];
                    p.lineTo(x, y);
                }
                case ARC -> {
                    double cx = c[k];
                    double cy = c[k + 1];
                    double ex = c[k + 2];
                    double ey = c[k + 3];
                    double r = (Math.hypot(x - cx, y - cy) + Math.hypot(ex - cx, ey - cy)) / 2;
                    double sweep = FeaturePainter.sweep(x, y, ex, ey, cx, cy, c[k + 4] == 0);
                    if (r > 0) {
                        cubicArc(p, cx, cy, r, Math.atan2(y - cy, x - cx), sweep);
                    }
                    p.lineTo(ex, ey);
                    x = ex;
                    y = ey;
                }
                case QUAD -> {
                    p.quadTo(c[k], c[k + 1], c[k + 2], c[k + 3]);
                    x = c[k + 2];
                    y = c[k + 3];
                }
                case CUBIC -> {
                    p.curveTo(c[k], c[k + 1], c[k + 2], c[k + 3], c[k + 4], c[k + 5]);
                    x = c[k + 4];
                    y = c[k + 5];
                }
                default -> {
                    if (open) {
                        p.closePath();
                    }
                }
            }
            k += ARGS[t];
        }
        return p;
    }

    /** An arc as cubics of at most a quarter turn each, from the current point. */
    private static void cubicArc(Path2D p, double cx, double cy, double r, double a0, double sweep) {
        int steps = Math.max(1, (int) Math.ceil(Math.abs(sweep) / (Math.PI / 2) - 1e-9));
        double step = sweep / steps;
        double k = 4.0 / 3.0 * Math.tan(step / 4);
        double a = a0;
        for (int i = 0; i < steps; i++) {
            double b = a + step;
            double ca = Math.cos(a);
            double sa = Math.sin(a);
            double cb = Math.cos(b);
            double sb = Math.sin(b);
            p.curveTo(cx + r * (ca - k * sa), cy + r * (sa + k * ca),
                    cx + r * (cb + k * sb), cy + r * (sb - k * cb),
                    cx + r * cb, cy + r * sb);
            a = b;
        }
    }

    /** A Java2D shape's outline, read under its own winding rule as plain segments. */
    static Geom of(Shape shape) {
        Geom g = new Geom();
        double[] s = new double[6];
        boolean open = false;
        for (PathIterator it = shape.getPathIterator(null); !it.isDone(); it.next()) {
            switch (it.currentSegment(s)) {
                case PathIterator.SEG_MOVETO -> {
                    g.moveTo(s[0], s[1]);
                    open = true;
                }
                case PathIterator.SEG_LINETO -> g.lineTo(s[0], s[1]);
                case PathIterator.SEG_QUADTO -> g.quadTo(s[0], s[1], s[2], s[3]);
                case PathIterator.SEG_CUBICTO -> g.cubicTo(s[0], s[1], s[2], s[3], s[4], s[5]);
                default -> {
                    if (open) {
                        g.close();
                    }
                    open = false;
                }
            }
        }
        return g;
    }
}
