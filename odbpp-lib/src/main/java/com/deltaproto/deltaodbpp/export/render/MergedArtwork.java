package com.deltaproto.deltaodbpp.export.render;

import com.deltaproto.deltaodbpp.model.Features;

import java.awt.Shape;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.FlatteningPathIterator;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One layer's artwork for the browser-optimised realistic view: its features as a few merged
 * paths ({@link PathMerger}) instead of one element each, with clear polarity resolved as
 * geometry instead of a luminance mask wherever that is affordable.
 *
 * <p>The per-feature output paints a layer with clears through a mask of the whole layer,
 * which a browser rasterises into an offscreen buffer the size of the board on every repaint.
 * Here a clear only matters to the dark features before it that it overlaps — most are
 * touched by none — so the dark features are grouped by the clear runs that reach them, the
 * untouched ones are written bare, and each group is cut with {@link Area} cell by cell. A
 * group too large to cut in reasonable time keeps a mask, scoped to its own extent.
 */
public final class MergedArtwork {

    /** Something the merged output cannot express; the caller writes the per-feature output. */
    public static final class UnsupportedException extends RuntimeException {
        UnsupportedException(String message) {
            super(message, null, false, false);
        }
    }

    /** Above this many path segments in one cell, a masked set keeps its mask. */
    private static final int RESOLVE_LIMIT_SEGMENTS = 150_000;
    /** Dark primitives per cell when a masked set is cut as geometry. */
    private static final int CUT_PRIMS_PER_CELL = 200;
    /** How far a kept mask's region reaches beyond what it masks, mm. */
    private static final double MASK_REGION_MARGIN_MM = 1.0;

    private final FeaturePainter painter;
    private final List<FeatureGeometry.Prim> prims;
    /**
     * Primitives drawn under a clip of the openings near them, because cutting them to those
     * openings would cost too much (see {@link #within}); with the openings each one meets.
     */
    private final List<FeatureGeometry.Prim> clipped = new ArrayList<>();
    private final List<List<Integer>> clippedNear = new ArrayList<>();
    private Openings clipOpenings;

    private MergedArtwork(FeaturePainter painter, List<FeatureGeometry.Prim> prims) {
        this.painter = painter;
        this.prims = prims;
    }

    /**
     * @throws UnsupportedException when a feature has no geometry here (text in a job with no
     *                              stroke font)
     */
    public static MergedArtwork of(FeaturePainter painter, Features features) {
        try {
            return new MergedArtwork(painter, FeatureGeometry.of(painter, features));
        } catch (FeatureGeometry.UnsupportedException e) {
            throw new UnsupportedException(e.getMessage());
        }
    }

    /**
     * A layer the matrix marks negative: material over the rectangle (x, y, w, h, in output
     * units) except where its features are — the same picture as a positive layer of that
     * rectangle followed by every feature in the opposite polarity.
     */
    public static MergedArtwork negative(FeaturePainter painter, Features features,
                                         double x, double y, double w, double h) {
        MergedArtwork positive = of(painter, features);
        List<FeatureGeometry.Prim> prims = new ArrayList<>(positive.prims.size() + 1);
        prims.add(new FeatureGeometry.Prim(false, 0,
                new Geom().moveTo(x, y).lineTo(x + w, y).lineTo(x + w, y + h).lineTo(x, y + h).close()));
        for (FeatureGeometry.Prim p : positive.prims) {
            FeatureGeometry.Prim flipped = new FeatureGeometry.Prim(!p.clear, p.width, p.geom);
            flipped.disc = p.disc;
            flipped.cx = p.cx;
            flipped.cy = p.cy;
            flipped.r = p.r;
            prims.add(flipped);
        }
        return new MergedArtwork(painter, prims);
    }

    public boolean isEmpty() {
        return prims.isEmpty() && clipped.isEmpty();
    }

    private static int cell(double v, double origin, double size, int cells) {
        return Math.max(0, Math.min(cells - 1, (int) ((v - origin) / size)));
    }

    // ---- polarity plan -----------------------------------------------------------------------

    /** Dark primitives that share the clear runs reaching them, and those clears. */
    private static final class MaskedSet {
        final List<FeatureGeometry.Prim> darks = new ArrayList<>();
        final List<FeatureGeometry.Prim> clears = new ArrayList<>();
        final List<Integer> runs;
        final double[] extent = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        boolean unbounded;

        MaskedSet(List<Integer> runs) {
            this.runs = runs;
        }
    }

    private static final class Plan {
        final List<FeatureGeometry.Prim> bare = new ArrayList<>();
        final List<MaskedSet> sets = new ArrayList<>();
    }

    /**
     * Which clears can reach which dark primitives: a clear erases only what was drawn before
     * it and lies under it. Dark primitives are keyed by the clear <em>runs</em> (consecutive
     * clears) that reach them, so a run of a thousand knock-outs masks what it touches once.
     */
    private Plan plan() {
        Plan plan = new Plan();
        List<Integer> clearSeq = new ArrayList<>();
        List<Integer> clearRun = new ArrayList<>();
        List<FeatureGeometry.Prim> clears = new ArrayList<>();
        List<List<FeatureGeometry.Prim>> runs = new ArrayList<>();
        boolean inRun = false;
        for (int i = 0; i < prims.size(); i++) {
            FeatureGeometry.Prim p = prims.get(i);
            if (p.clear) {
                if (!inRun) {
                    runs.add(new ArrayList<>());
                    inRun = true;
                }
                runs.get(runs.size() - 1).add(p);
                clears.add(p);
                clearSeq.add(i);
                clearRun.add(runs.size() - 1);
            } else {
                inRun = false;
            }
        }
        if (clears.isEmpty()) {
            plan.bare.addAll(prims);
            return plan;
        }

        // A grid over the clears, so each dark primitive only tests its neighbourhood.
        double gx0 = Double.POSITIVE_INFINITY;
        double gy0 = Double.POSITIVE_INFINITY;
        double gx1 = Double.NEGATIVE_INFINITY;
        double gy1 = Double.NEGATIVE_INFINITY;
        for (FeatureGeometry.Prim c : clears) {
            gx0 = Math.min(gx0, c.minX);
            gy0 = Math.min(gy0, c.minY);
            gx1 = Math.max(gx1, c.maxX);
            gy1 = Math.max(gy1, c.maxY);
        }
        boolean gridded = gx0 < gx1 && gy0 < gy1;
        int cells = gridded ? Math.max(1, Math.min(64, (int) Math.sqrt(clears.size()))) : 1;
        double cw = gridded ? (gx1 - gx0) / cells : 1;
        double ch = gridded ? (gy1 - gy0) / cells : 1;
        @SuppressWarnings("unchecked")
        List<Integer>[] grid = new List[cells * cells];
        for (int j = 0; j < clears.size(); j++) {
            FeatureGeometry.Prim c = clears.get(j);
            if (!c.bounded()) {
                continue;
            }
            int x0 = gridded ? cell(c.minX, gx0, cw, cells) : 0;
            int x1 = gridded ? cell(c.maxX, gx0, cw, cells) : 0;
            int y0 = gridded ? cell(c.minY, gy0, ch, cells) : 0;
            int y1 = gridded ? cell(c.maxY, gy0, ch, cells) : 0;
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) {
                    if (grid[y * cells + x] == null) {
                        grid[y * cells + x] = new ArrayList<>();
                    }
                    grid[y * cells + x].add(j);
                }
            }
        }

        Map<List<Integer>, MaskedSet> sets = new LinkedHashMap<>();
        for (int i = 0; i < prims.size(); i++) {
            FeatureGeometry.Prim p = prims.get(i);
            if (p.clear) {
                continue;
            }
            List<Integer> key = new ArrayList<>();
            if (!p.bounded()) {
                for (int j = 0; j < clears.size(); j++) {
                    if (clearSeq.get(j) > i && !key.contains(clearRun.get(j))) {
                        key.add(clearRun.get(j));
                    }
                }
            } else if (p.meets(gx0, gy0, gx1, gy1)) {
                int x0 = gridded ? cell(p.minX, gx0, cw, cells) : 0;
                int x1 = gridded ? cell(p.maxX, gx0, cw, cells) : 0;
                int y0 = gridded ? cell(p.minY, gy0, ch, cells) : 0;
                int y1 = gridded ? cell(p.maxY, gy0, ch, cells) : 0;
                for (int y = y0; y <= y1; y++) {
                    for (int x = x0; x <= x1; x++) {
                        List<Integer> list = grid[y * cells + x];
                        if (list == null) {
                            continue;
                        }
                        for (int j : list) {
                            FeatureGeometry.Prim c = clears.get(j);
                            if (clearSeq.get(j) > i && !key.contains(clearRun.get(j))
                                    && p.meets(c.minX, c.minY, c.maxX, c.maxY)) {
                                key.add(clearRun.get(j));
                            }
                        }
                    }
                }
            }
            if (key.isEmpty()) {
                plan.bare.add(p);
                continue;
            }
            key.sort(null);
            MaskedSet set = sets.computeIfAbsent(key, MaskedSet::new);
            set.darks.add(p);
            if (!p.bounded()) {
                set.unbounded = true;
            } else {
                set.extent[0] = Math.min(set.extent[0], p.minX);
                set.extent[1] = Math.min(set.extent[1], p.minY);
                set.extent[2] = Math.max(set.extent[2], p.maxX);
                set.extent[3] = Math.max(set.extent[3], p.maxY);
            }
        }
        // A set's mask holds the clears of its runs that can reach its dark primitives.
        for (MaskedSet set : sets.values()) {
            for (int run : set.runs) {
                for (FeatureGeometry.Prim c : runs.get(run)) {
                    if (set.unbounded || !c.bounded()
                            || c.meets(set.extent[0], set.extent[1], set.extent[2], set.extent[3])) {
                        set.clears.add(c);
                    }
                }
            }
        }
        plan.sets.addAll(sets.values());
        return plan;
    }

    // ---- writing -----------------------------------------------------------------------------

    /**
     * Writes the artwork at {@code indent} in {@code currentColor}. A set whose clears could not
     * be resolved defines its mask in {@code defs}, numbered from {@code maskId}.
     *
     * @param frame the rectangle a mask covers when its set's extent is unknown: x, y, w, h
     */
    public void write(StringBuilder out, StringBuilder defs, String indent, String maskId,
                      double[] frame) {
        if (!clipped.isEmpty()) {
            writeClipped(out, defs, indent, maskId);
        }
        Plan plan = plan();
        if (!plan.bare.isEmpty()) {
            PathMerger.write(out, painter, plan.bare, indent);
        }
        List<String> resolved = new ArrayList<>();
        int masks = 0;
        for (MaskedSet set : plan.sets) {
            List<Geom> cut = cut(set, RESOLVE_LIMIT_SEGMENTS);
            if (cut != null) {
                for (Geom g : cut) {
                    String d = PathMerger.pathData(painter, g);
                    if (!d.isEmpty()) {
                        resolved.add(d);
                    }
                }
                continue;
            }
            String id = maskId + masks++;
            double m = MASK_REGION_MARGIN_MM * painter.u;
            double[] r = set.unbounded ? frame : new double[] {set.extent[0] - m, set.extent[1] - m,
                set.extent[2] - set.extent[0] + 2 * m, set.extent[3] - set.extent[1] + 2 * m};
            String rect = String.format(Locale.US, "x=\"%.4f\" y=\"%.4f\" width=\"%.4f\" height=\"%.4f\"",
                    r[0], r[1], r[2], r[3]);
            defs.append("  <mask id=\"").append(id).append("\" maskUnits=\"userSpaceOnUse\" ")
                    .append(rect).append(" maskContentUnits=\"userSpaceOnUse\">\n");
            defs.append("    <rect ").append(rect).append(" fill=\"white\"/>\n");
            defs.append("    <g color=\"black\">\n");
            PathMerger.write(defs, painter, set.clears, "      ");
            defs.append("    </g>\n");
            defs.append("  </mask>\n");
            out.append(indent).append("<g mask=\"url(#").append(id).append(")\">\n");
            PathMerger.write(out, painter, set.darks, indent + "  ");
            out.append(indent).append("</g>\n");
        }
        if (!resolved.isEmpty()) {
            out.append(indent).append("<g fill=\"currentColor\" stroke=\"none\">\n");
            for (String d : resolved) {
                out.append(indent).append("  <path d=\"").append(d).append("\"/>\n");
            }
            out.append(indent).append("</g>\n");
        }
    }

    /**
     * A masked set as the geometry its clears leave, one piece per cell, or null to keep the
     * mask. Subtraction distributes over the union, so the pieces add up to the whole, each
     * boolean stays small, and the result is several paths a browser can cull.
     */
    private List<Geom> cut(MaskedSet set, int limitSegments) {
        if (set.unbounded) {
            if (limitSegments != Integer.MAX_VALUE) {
                return null;
            }
            Area area = area(set.darks);
            area.subtract(area(set.clears));
            return area.isEmpty() ? List.of() : List.of(Geom.of(area).normalized());
        }
        int cells = Math.max(1, Math.min(16,
                (int) Math.ceil(Math.sqrt(set.darks.size() / (double) CUT_PRIMS_PER_CELL))));
        double cw = Math.max((set.extent[2] - set.extent[0]) / cells, 1e-9);
        double ch = Math.max((set.extent[3] - set.extent[1]) / cells, 1e-9);
        @SuppressWarnings("unchecked")
        List<FeatureGeometry.Prim>[] grid = new List[cells * cells];
        double[][] extents = new double[cells * cells][];
        for (FeatureGeometry.Prim p : set.darks) {
            int i = cell((p.minY + p.maxY) / 2, set.extent[1], ch, cells) * cells
                    + cell((p.minX + p.maxX) / 2, set.extent[0], cw, cells);
            if (grid[i] == null) {
                grid[i] = new ArrayList<>();
                extents[i] = new double[] {p.minX, p.minY, p.maxX, p.maxY};
            }
            grid[i].add(p);
            double[] e = extents[i];
            e[0] = Math.min(e[0], p.minX);
            e[1] = Math.min(e[1], p.minY);
            e[2] = Math.max(e[2], p.maxX);
            e[3] = Math.max(e[3], p.maxY);
        }
        List<Geom> pieces = new ArrayList<>();
        for (int i = 0; i < grid.length; i++) {
            if (grid[i] == null) {
                continue;
            }
            double[] e = extents[i];
            List<FeatureGeometry.Prim> reaching = new ArrayList<>();
            for (FeatureGeometry.Prim c : set.clears) {
                if (!c.bounded() || c.meets(e[0], e[1], e[2], e[3])) {
                    reaching.add(c);
                }
            }
            if (reaching.isEmpty()) {
                Geom g = new Geom();
                for (FeatureGeometry.Prim p : grid[i]) {
                    g.append(p.width > 0 ? PathMerger.strokeOutline(p) : p.geom);
                }
                pieces.add(g);
                continue;
            }
            if (segments(grid[i]) + segments(reaching) > limitSegments) {
                return null;
            }
            Area area = area(grid[i]);
            area.subtract(area(reaching));
            if (!area.isEmpty()) {
                pieces.add(Geom.of(area).normalized());
            }
        }
        return pieces;
    }

    // ---- what shows through the soldermask ---------------------------------------------------

    /**
     * The soldermask openings of one side as geometry: each opening a piece, indexed on a grid,
     * so that the copper finish can be computed as copper ∩ openings and painted as plain
     * fills. A clip path holding every opening does the same in one line of SVG, but a browser
     * applies a clip that complex to every element drawn under it, on every tile.
     */
    public static final class Openings {
        private final List<Shape> shapes = new ArrayList<>();
        private final List<Geom> geoms = new ArrayList<>();
        private final List<double[]> boxes = new ArrayList<>();
        private final List<Boolean> convex = new ArrayList<>();
        /** How many other openings each one's box meets: openings that cross make costly unions. */
        private int[] neighbours;
        private final double flatness;
        private double[] extent = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        private List<Integer>[] grid;
        private int cells;
        private double cw;
        private double ch;

        private Openings(double flatness) {
            this.flatness = flatness;
        }

        /** What the soldermask layers ink, clears applied: where the mask is open. */
        public static Openings of(FeaturePainter painter, List<MergedArtwork> soldermask) {
            Openings o = new Openings(FLATNESS_MM * painter.u);
            for (MergedArtwork sm : soldermask) {
                Plan plan = sm.plan();
                for (FeatureGeometry.Prim p : plan.bare) {
                    o.add(p.width > 0 ? PathMerger.strokeOutline(p) : p.geom);
                }
                for (MaskedSet set : plan.sets) {
                    for (Geom g : sm.cut(set, Integer.MAX_VALUE)) {
                        o.add(g);
                    }
                }
            }
            o.index();
            return o;
        }

        public boolean isEmpty() {
            return shapes.isEmpty();
        }

        private void add(Geom g) {
            if (g.isEmpty()) {
                return;
            }
            double[] box = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
            g.addBounds(box);
            Shape s = g.toShape();
            shapes.add(s);
            geoms.add(g);
            boxes.add(box);
            convex.add(isConvex(s, flatness));
            extent[0] = Math.min(extent[0], box[0]);
            extent[1] = Math.min(extent[1], box[1]);
            extent[2] = Math.max(extent[2], box[2]);
            extent[3] = Math.max(extent[3], box[3]);
        }

        @SuppressWarnings("unchecked")
        private void index() {
            cells = Math.max(1, Math.min(128, (int) Math.sqrt(shapes.size())));
            cw = Math.max((extent[2] - extent[0]) / cells, 1e-9);
            ch = Math.max((extent[3] - extent[1]) / cells, 1e-9);
            grid = new List[cells * cells];
            for (int i = 0; i < boxes.size(); i++) {
                double[] b = boxes.get(i);
                for (int y = cell(b[1], extent[1], ch, cells); y <= cell(b[3], extent[1], ch, cells); y++) {
                    for (int x = cell(b[0], extent[0], cw, cells); x <= cell(b[2], extent[0], cw, cells); x++) {
                        if (grid[y * cells + x] == null) {
                            grid[y * cells + x] = new ArrayList<>();
                        }
                        grid[y * cells + x].add(i);
                    }
                }
            }
            neighbours = new int[boxes.size()];
            java.util.Set<Long> counted = new java.util.HashSet<>();
            for (List<Integer> list : grid) {
                if (list == null) {
                    continue;
                }
                for (int a = 0; a < list.size(); a++) {
                    double[] p = boxes.get(list.get(a));
                    for (int b = a + 1; b < list.size(); b++) {
                        double[] q = boxes.get(list.get(b));
                        int i = Math.min(list.get(a), list.get(b));
                        int j = Math.max(list.get(a), list.get(b));
                        if (p[0] <= q[2] && q[0] <= p[2] && p[1] <= q[3] && q[1] <= p[3]
                                && counted.add((long) i << 32 | j)) {
                            neighbours[i]++;
                            neighbours[j]++;
                        }
                    }
                }
            }
        }

        /** The openings whose box meets the given one. */
        private List<Integer> near(double x0, double y0, double x1, double y1) {
            List<Integer> found = new ArrayList<>();
            if (shapes.isEmpty() || x1 < extent[0] || x0 > extent[2] || y1 < extent[1] || y0 > extent[3]) {
                return found;
            }
            java.util.Set<Integer> seen = new java.util.HashSet<>();
            for (int y = cell(y0, extent[1], ch, cells); y <= cell(y1, extent[1], ch, cells); y++) {
                for (int x = cell(x0, extent[0], cw, cells); x <= cell(x1, extent[0], cw, cells); x++) {
                    List<Integer> list = grid[y * cells + x];
                    if (list == null) {
                        continue;
                    }
                    for (int i : list) {
                        double[] b = boxes.get(i);
                        if (b[0] <= x1 && x0 <= b[2] && b[1] <= y1 && y0 <= b[3] && seen.add(i)) {
                            found.add(i);
                        }
                    }
                }
            }
            return found;
        }

        /** Whether one opening holds all of {@code outline}: a convex one holds all its vertices. */
        private boolean holds(List<Integer> candidates, Geom outline, double[] box) {
            double[] pts = null;
            for (int i : candidates) {
                double[] b = boxes.get(i);
                if (b[0] > box[0] || b[1] > box[1] || b[2] < box[2] || b[3] < box[3]) {
                    continue;
                }
                Shape s = shapes.get(i);
                if (!convex.get(i)) {
                    if (s.contains(box[0], box[1], box[2] - box[0], box[3] - box[1])) {
                        return true;
                    }
                    continue;
                }
                if (pts == null) {
                    pts = vertices(outline.toShape(), flatness);
                }
                boolean all = true;
                for (int k = 0; k < pts.length && all; k += 2) {
                    all = s.contains(pts[k], pts[k + 1]);
                }
                if (all) {
                    return true;
                }
            }
            return false;
        }

        private boolean cheapToCut(List<Integer> pieces) {
            int n = 0;
            int touching = 0;
            for (int i : pieces) {
                n += geoms.get(i).nOps;
                touching += neighbours[i];
            }
            if (pieces.size() <= CUT_TO_OPENINGS_MAX && n <= CUT_TO_OPENINGS_SEGMENTS) {
                return true;
            }
            // Openings that mostly keep clear of one another — the pads in a pour, a few of
            // them merging at a fine pitch — union in one sweep; crossing strokes do not.
            return touching <= pieces.size() && n <= CUT_TO_SEPARATE_OPENINGS_SEGMENTS;
        }

        private Area union(List<Integer> pieces) {
            Path2D.Double p = new Path2D.Double(Path2D.WIND_NON_ZERO);
            for (int i : pieces) {
                p.append(shapes.get(i), false);
            }
            return new Area(p);
        }
    }

    /**
     * What of this artwork lies in the openings — inked, clears applied — as artwork of its
     * own: the copper the finish shows on. A feature wholly inside an opening (most pads) comes
     * through as it is, strokes still strokes; one that crosses an opening's edge is cut to it.
     */
    public MergedArtwork within(Openings openings) {
        List<FeatureGeometry.Prim> out = new ArrayList<>();
        MergedArtwork result = new MergedArtwork(painter, out);
        result.clipOpenings = openings;
        if (openings.isEmpty()) {
            return result;
        }
        Plan plan = plan();
        for (FeatureGeometry.Prim p : plan.bare) {
            List<Integer> near = openings.near(p.minX, p.minY, p.maxX, p.maxY);
            if (near.isEmpty()) {
                continue;
            }
            Geom outline = p.width > 0 ? PathMerger.strokeOutline(p) : p.geom;
            if (openings.holds(near, outline, new double[] {p.minX, p.minY, p.maxX, p.maxY})) {
                out.add(p);
            } else if (!openings.cheapToCut(near)) {
                result.clipped.add(p);
                result.clippedNear.add(near);
            } else {
                clipInto(out, outline, openings, near);
            }
        }
        for (MaskedSet set : plan.sets) {
            if (openings.near(set.extent[0], set.extent[1], set.extent[2], set.extent[3]).isEmpty()
                    && !set.unbounded) {
                continue;
            }
            for (Geom piece : cut(set, Integer.MAX_VALUE)) {
                double[] box = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
                    Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
                piece.addBounds(box);
                List<Integer> near = openings.near(box[0], box[1], box[2], box[3]);
                if (near.isEmpty()) {
                    continue;
                }
                if (!openings.cheapToCut(near)) {
                    result.clipped.add(new FeatureGeometry.Prim(false, 0, piece));
                    result.clippedNear.add(near);
                } else {
                    clipInto(out, piece, openings, near);
                }
            }
        }
        return result;
    }

    /**
     * A feature is cut to the openings it meets when they are few and simple — a trace running
     * into a pad meets one or two — or when they mostly keep clear of one another, as the pad
     * openings in a pour do. Otherwise it is drawn under a clip of them: a hatched opening is thousands
     * of crossing strokes, and their union a net of as many holes.
     */
    private static final int CUT_TO_OPENINGS_MAX = 4;
    private static final int CUT_TO_OPENINGS_SEGMENTS = 200;
    private static final int CUT_TO_SEPARATE_OPENINGS_SEGMENTS = 50_000;
    /** Clipped primitives per clip, roughly. */
    private static final int CLIPPED_PER_CLIP = 50;
    private static final int MAX_CLIPS_PER_AXIS = 8;

    /** The clipped primitives, bucketed on a grid, each bucket under a clip of the openings it meets. */
    private void writeClipped(StringBuilder out, StringBuilder defs, String indent, String idPrefix) {
        double[] e = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        for (FeatureGeometry.Prim p : clipped) {
            e[0] = Math.min(e[0], p.minX);
            e[1] = Math.min(e[1], p.minY);
            e[2] = Math.max(e[2], p.maxX);
            e[3] = Math.max(e[3], p.maxY);
        }
        int cells = Math.max(1, Math.min(MAX_CLIPS_PER_AXIS,
                (int) Math.ceil(Math.sqrt(clipped.size() / (double) CLIPPED_PER_CLIP))));
        double cw = Math.max((e[2] - e[0]) / cells, 1e-9);
        double ch = Math.max((e[3] - e[1]) / cells, 1e-9);
        @SuppressWarnings("unchecked")
        List<Integer>[] grid = new List[cells * cells];
        for (int i = 0; i < clipped.size(); i++) {
            FeatureGeometry.Prim p = clipped.get(i);
            int k = cell((p.minY + p.maxY) / 2, e[1], ch, cells) * cells + cell((p.minX + p.maxX) / 2, e[0], cw, cells);
            if (grid[k] == null) {
                grid[k] = new ArrayList<>();
            }
            grid[k].add(i);
        }
        int n = 0;
        for (List<Integer> bucket : grid) {
            if (bucket == null) {
                continue;
            }
            java.util.Set<Integer> openingsHere = new java.util.TreeSet<>();
            List<FeatureGeometry.Prim> here = new ArrayList<>();
            for (int i : bucket) {
                here.add(clipped.get(i));
                openingsHere.addAll(clippedNear.get(i));
            }
            // The openings are counter-clockwise shapes, so as one path they union.
            Geom clip = new Geom();
            for (int i : openingsHere) {
                clip.append(clipOpenings.geoms.get(i));
            }
            String id = idPrefix + "c" + n++;
            defs.append("  <clipPath id=\"").append(id).append("\" clipPathUnits=\"userSpaceOnUse\">\n")
                    .append("    <path d=\"").append(PathMerger.pathData(painter, clip)).append("\"/>\n")
                    .append("  </clipPath>\n");
            out.append(indent).append("<g clip-path=\"url(#").append(id).append(")\">\n");
            PathMerger.write(out, painter, here, indent + "  ");
            out.append(indent).append("</g>\n");
        }
    }

    private static void clipInto(List<FeatureGeometry.Prim> out, Geom outline, Openings openings,
                                 List<Integer> near) {
        Area a = new Area(outline.toShape());
        a.intersect(openings.union(near));
        if (!a.isEmpty()) {
            out.add(new FeatureGeometry.Prim(false, 0, Geom.of(a).normalized()));
        }
    }

    /** The vertices of a shape flattened to {@code flatness}, as x, y pairs. */
    private static double[] vertices(Shape shape, double flatness) {
        double[] pts = new double[64];
        int n = 0;
        double[] c = new double[6];
        for (PathIterator it = new FlatteningPathIterator(shape.getPathIterator(null), flatness);
             !it.isDone(); it.next()) {
            if (it.currentSegment(c) != PathIterator.SEG_CLOSE) {
                if (n + 2 > pts.length) {
                    pts = java.util.Arrays.copyOf(pts, pts.length * 2);
                }
                pts[n++] = c[0];
                pts[n++] = c[1];
            }
        }
        return java.util.Arrays.copyOf(pts, n);
    }

    /** Whether a shape is one convex outline: every turn of its flattened boundary the same way. */
    private static boolean isConvex(Shape shape, double flatness) {
        double[] c = new double[6];
        List<double[]> pts = new ArrayList<>();
        int subpaths = 0;
        for (PathIterator it = new FlatteningPathIterator(shape.getPathIterator(null), flatness);
             !it.isDone(); it.next()) {
            int t = it.currentSegment(c);
            if (t == PathIterator.SEG_MOVETO && ++subpaths > 1) {
                return false;
            }
            if (t != PathIterator.SEG_CLOSE) {
                double[] last = pts.isEmpty() ? null : pts.get(pts.size() - 1);
                if (last == null || last[0] != c[0] || last[1] != c[1]) {
                    pts.add(new double[] {c[0], c[1]});
                }
            }
        }
        int n = pts.size();
        if (n > 1 && pts.get(0)[0] == pts.get(n - 1)[0] && pts.get(0)[1] == pts.get(n - 1)[1]) {
            n--;
        }
        if (n < 3) {
            return false;
        }
        int sign = 0;
        double turned = 0;
        for (int i = 0; i < n; i++) {
            double[] a = pts.get(i);
            double[] b = pts.get((i + 1) % n);
            double[] d = pts.get((i + 2) % n);
            double cross = (b[0] - a[0]) * (d[1] - b[1]) - (b[1] - a[1]) * (d[0] - b[0]);
            if (cross != 0) {
                int s = cross > 0 ? 1 : -1;
                if (sign != 0 && s != sign) {
                    return false;
                }
                sign = s;
            }
            turned += Math.atan2(cross, (b[0] - a[0]) * (d[0] - b[0]) + (b[1] - a[1]) * (d[1] - b[1]));
        }
        // A star turns the same way at every vertex too, but all the way round more than once.
        return Math.abs(Math.abs(turned) - 2 * Math.PI) < 1e-6;
    }

    private static int segments(List<FeatureGeometry.Prim> prims) {
        int n = 0;
        for (FeatureGeometry.Prim p : prims) {
            n += p.geom.nOps;
        }
        return n;
    }

    /** The union of the primitives, strokes as outlines. */
    private static Area area(List<FeatureGeometry.Prim> prims) {
        Path2D.Double path = new Path2D.Double(Path2D.WIND_NON_ZERO);
        for (FeatureGeometry.Prim p : prims) {
            path.append((p.width > 0 ? PathMerger.strokeOutline(p) : p.geom).toShape(), false);
        }
        return new Area(path);
    }

    /** What the artwork inks, clears applied, as one Java2D shape. */
    private Area inkedArea() {
        Plan plan = plan();
        Area area = area(plan.bare);
        for (MaskedSet set : plan.sets) {
            Area a = area(set.darks);
            a.subtract(area(set.clears));
            area.add(a);
        }
        return area;
    }

    // ---- the board clip ----------------------------------------------------------------------

    private static final double CONTAIN_MARGIN_MM = 1e-3;
    private static final double FLATNESS_MM = 1e-3;

    /**
     * The board with its through holes in it, as the data of one non-zero path — the clip the
     * browser-optimised realistic view draws everything through, in place of a clip to the
     * outline under a luminance mask punched by the drill layers.
     *
     * <p>Nearly every hole is a disc wholly inside the board touching no other, and such a hole
     * needs no boolean: written as one more subpath wound against the material around it, it
     * cancels the winding there and nowhere else. Only what that argument does not cover is
     * subtracted with {@link Area}: a hole straddling the edge, holes that overlap one another,
     * and everything that is not a disc (slots, routed cut-outs).
     *
     * @param board      the material, under the non-zero rule
     * @param boardPath  {@code board} as path data, kept verbatim while nothing is subtracted
     * @param drills     the through-drill and rout layers
     */
    public static String boardClip(FeaturePainter painter, Shape board, String boardPath,
                                   List<MergedArtwork> drills) {
        double margin = CONTAIN_MARGIN_MM * painter.u;
        Map<Long, double[]> byCentre = new HashMap<>();
        List<Shape> others = new ArrayList<>();
        for (MergedArtwork drill : drills) {
            boolean anyClear = false;
            for (FeatureGeometry.Prim p : drill.prims) {
                anyClear |= p.clear;
            }
            if (anyClear) {
                others.add(drill.inkedArea());
                continue;
            }
            for (FeatureGeometry.Prim p : drill.prims) {
                if (p.disc) {
                    long key = Math.round(p.cx * painter.pow) * 0x1_0000_0000L + Math.round(p.cy * painter.pow);
                    double[] known = byCentre.get(key);
                    if (known == null) {
                        byCentre.put(key, new double[] {p.cx, p.cy, p.r});
                    } else if (p.r > known[2]) {
                        known[2] = p.r;
                    }
                } else {
                    others.add((p.width > 0 ? PathMerger.strokeOutline(p) : p.geom).toShape());
                }
            }
        }
        List<double[]> circles = new ArrayList<>(byCentre.values());
        circles.sort((a, b) -> a[0] != b[0] ? Double.compare(a[0], b[0]) : Double.compare(a[1], b[1]));
        int n = circles.size();
        boolean[] awkward = new boolean[n];
        boolean[] dropped = new boolean[n];
        double maxR = 0;
        for (double[] c : circles) {
            maxR = Math.max(maxR, c[2]);
        }
        for (int i = 0; i < n; i++) {
            double[] a = circles.get(i);
            for (int j = i + 1; j < n && circles.get(j)[0] - a[0] < a[2] + maxR + margin; j++) {
                double[] b = circles.get(j);
                double reach = a[2] + b[2] + margin;
                double dx = a[0] - b[0];
                double dy = a[1] - b[1];
                if (dx * dx + dy * dy < reach * reach) {
                    awkward[i] = true;
                    awkward[j] = true;
                }
            }
        }
        List<Rectangle2D> otherBounds = new ArrayList<>();
        for (Shape s : others) {
            otherBounds.add(s.getBounds2D());
        }
        boolean anyAwkward = !others.isEmpty();
        for (int i = 0; i < n; i++) {
            double[] c = circles.get(i);
            double r = c[2] + margin;
            Rectangle2D box = new Rectangle2D.Double(c[0] - r, c[1] - r, 2 * r, 2 * r);
            if (!awkward[i]) {
                for (Rectangle2D o : otherBounds) {
                    if (o.intersects(box)) {
                        awkward[i] = true;
                        break;
                    }
                }
            }
            if (!board.contains(box)) {
                if (board.intersects(box)) {
                    awkward[i] = true;
                } else {
                    dropped[i] = true;     // off the board: nothing to punch
                }
            }
            anyAwkward |= awkward[i] && !dropped[i];
        }

        StringBuilder d = new StringBuilder();
        Shape material = board;
        if (anyAwkward) {
            Path2D.Double cut = new Path2D.Double(Path2D.WIND_NON_ZERO);
            for (int i = 0; i < n; i++) {
                if (awkward[i] && !dropped[i]) {
                    double[] c = circles.get(i);
                    cut.append(new Ellipse2D.Double(c[0] - c[2], c[1] - c[2], 2 * c[2], 2 * c[2]), false);
                }
            }
            for (Shape s : others) {
                cut.append(s, false);
            }
            Area area = new Area(board);
            area.subtract(new Area(cut));
            // The winding below must be that of what is written, so measure the written geometry.
            Geom written = Geom.of(area).normalized();
            material = written.toShape();
            d.append(PathMerger.pathData(painter, written));
        } else {
            d.append(boardPath);
        }

        // A clean hole cancels the winding of the material it sits in: wound the other way,
        // once per turn of that winding.
        double[][] edges = flatten(material, FLATNESS_MM * painter.u);
        for (int i = 0; i < n; i++) {
            if (awkward[i] || dropped[i]) {
                continue;
            }
            double[] c = circles.get(i);
            int winding = winding(edges, c[0], c[1]);
            for (int k = Math.abs(winding); k > 0; k--) {
                d.append(PathMerger.pathData(painter, new Geom().circle(c[0], c[1], c[2], winding < 0)));
            }
        }
        return d.toString();
    }

    /** Every edge of the shape as {x1, y1, x2, y2}, subpaths closed. */
    private static double[][] flatten(Shape shape, double flatness) {
        List<double[]> edges = new ArrayList<>();
        double[] c = new double[6];
        double sx = 0;
        double sy = 0;
        double x = 0;
        double y = 0;
        for (PathIterator it = new FlatteningPathIterator(shape.getPathIterator(null), flatness);
             !it.isDone(); it.next()) {
            switch (it.currentSegment(c)) {
                case PathIterator.SEG_MOVETO -> {
                    if (x != sx || y != sy) {
                        edges.add(new double[] {x, y, sx, sy});
                    }
                    sx = x = c[0];
                    sy = y = c[1];
                }
                case PathIterator.SEG_LINETO -> {
                    edges.add(new double[] {x, y, c[0], c[1]});
                    x = c[0];
                    y = c[1];
                }
                default -> {
                    if (x != sx || y != sy) {
                        edges.add(new double[] {x, y, sx, sy});
                    }
                    x = sx;
                    y = sy;
                }
            }
        }
        if (x != sx || y != sy) {
            edges.add(new double[] {x, y, sx, sy});
        }
        return edges.toArray(new double[0][]);
    }

    /** Winding number of the edges about a point: positive counter-clockwise, y up. */
    private static int winding(double[][] edges, double px, double py) {
        int winding = 0;
        for (double[] e : edges) {
            double cross = (e[2] - e[0]) * (py - e[1]) - (px - e[0]) * (e[3] - e[1]);
            if (e[1] <= py) {
                if (e[3] > py && cross > 0) {
                    winding++;
                }
            } else if (e[3] <= py && cross < 0) {
                winding--;
            }
        }
        return winding;
    }
}
