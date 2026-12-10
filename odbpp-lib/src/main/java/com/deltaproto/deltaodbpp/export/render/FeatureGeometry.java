package com.deltaproto.deltaodbpp.export.render;

import com.deltaproto.deltaodbpp.export.gerber.OdbSymbolShape;
import com.deltaproto.deltaodbpp.model.Arc;
import com.deltaproto.deltaodbpp.model.Barcode;
import com.deltaproto.deltaodbpp.model.Feature;
import com.deltaproto.deltaodbpp.model.Features;
import com.deltaproto.deltaodbpp.model.Line;
import com.deltaproto.deltaodbpp.model.Pad;
import com.deltaproto.deltaodbpp.model.Polarity;
import com.deltaproto.deltaodbpp.model.StandardFont;
import com.deltaproto.deltaodbpp.model.Surface;
import com.deltaproto.deltaodbpp.model.Text;

import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * The features of one features file as plain geometry: each record a filled outline or a
 * round stroke, in file order, with its polarity — what {@link FeaturePainter} draws, read
 * the same way (symbols, nesting, polarity inversion, rotation before mirror, text in the
 * stroke font), but as shapes a path writer can merge instead of SVG elements.
 */
final class FeatureGeometry {

    /** Something that has no geometry here: the caller keeps the per-feature output. */
    static final class UnsupportedException extends RuntimeException {
        UnsupportedException(String message) {
            super(message, null, false, false);
        }
    }

    /** One drawn record: a filled outline, or a round-capped stroke of {@code width}. */
    static final class Prim {
        final boolean clear;
        /** Stroke width in output units; 0 for a fill. */
        final double width;
        final Geom geom;
        double minX;
        double minY;
        double maxX;
        double maxY;
        /** A plain disc (a round pad): centre and radius, for the drill clip. */
        boolean disc;
        double cx;
        double cy;
        double r;

        Prim(boolean clear, double width, Geom geom) {
            this.clear = clear;
            this.width = width;
            this.geom = geom;
            double[] box = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
            geom.addBounds(box);
            double h = width / 2;
            minX = box[0] - h;
            minY = box[1] - h;
            maxX = box[2] + h;
            maxY = box[3] + h;
        }

        boolean bounded() {
            return minX <= maxX && minY <= maxY;
        }

        boolean meets(double x0, double y0, double x1, double y1) {
            return minX <= x1 && x0 <= maxX && minY <= y1 && y0 <= maxY;
        }
    }

    private final FeaturePainter painter;
    private final List<Prim> out = new ArrayList<>();
    private final Map<FeaturePainter.SymbolInfo, Geom> outlines = new IdentityHashMap<>();
    private final double quantum;

    private FeatureGeometry(FeaturePainter painter) {
        this.painter = painter;
        this.quantum = 1.0 / painter.pow;
    }

    /**
     * @throws UnsupportedException for text the job has no stroke font for (drawn by the
     *                              viewer's own font in the per-feature output)
     */
    static List<Prim> of(FeaturePainter painter, Features features) {
        FeatureGeometry g = new FeatureGeometry(painter);
        if (features != null) {
            g.walk(features, AffineTransform.getScaleInstance(painter.u, painter.u), false, 0);
        }
        return g.out;
    }

    private void walk(Features features, AffineTransform at, boolean invert, int depth) {
        Map<Integer, FeaturePainter.SymbolInfo> symbols = painter.symbolsOf(features);
        for (Feature feature : features.getFeatures()) {
            if (feature instanceof Line line) {
                line(line, painter.info(features, symbols, line.getSymbolNumber()), at, invert);
            } else if (feature instanceof Arc arc) {
                arc(arc, painter.info(features, symbols, arc.getSymbolNumber()), at, invert);
            } else if (feature instanceof Pad pad) {
                pad(pad, painter.info(features, symbols, pad.getSymbolNumber()), at, invert, depth);
            } else if (feature instanceof Surface surface) {
                surface(surface, at, invert);
            } else if (feature instanceof Text text) {
                text(text, at, invert);
            } else if (feature instanceof Barcode barcode) {
                barcode(barcode, at, invert);
            }
        }
    }

    private void emit(boolean clear, double width, Geom geom) {
        if (!geom.isEmpty()) {
            out.add(new Prim(clear, width, geom));
        }
    }

    /**
     * A counter-clockwise shape (holes clockwise) placed by {@code at}. A mirror turns every
     * outline the other way, so a mirrored shape is traced back to keep the orientation one
     * merged fill path depends on.
     */
    private void fill(boolean clear, Geom g, AffineTransform at) {
        Geom placed = g.transformed(at);
        emit(clear, 0, at.getDeterminant() < 0 ? placed.reversed() : placed);
    }

    private static double scaleOf(AffineTransform at) {
        return Math.sqrt(Math.abs(at.getDeterminant()));
    }

    private boolean samePoint(double x0, double y0, double x1, double y1) {
        return Math.abs(x0 - x1) < quantum / 2 && Math.abs(y0 - y1) < quantum / 2;
    }

    /** The placement of a pad's (or a text's) local frame: rotated clockwise, mirrored, moved. */
    private static AffineTransform place(AffineTransform at, double x, double y, double rotCw,
                                         boolean mirror, double scale) {
        AffineTransform t = new AffineTransform(at);
        t.translate(x, y);
        if (mirror) {
            t.scale(-1, 1);
        }
        if (rotCw != 0) {
            t.rotate(Math.toRadians(-rotCw));
        }
        if (scale != 1.0) {
            t.scale(scale, scale);
        }
        return t;
    }

    // ---- lines and arcs ----------------------------------------------------------------------

    private void line(Line line, FeaturePainter.SymbolInfo info, AffineTransform at, boolean invert) {
        boolean clear = (line.getPolarity() == Polarity.NEGATIVE) ^ invert;
        double xs = line.getXs();
        double ys = line.getYs();
        double xe = line.getXe();
        double ye = line.getYe();
        OdbSymbolShape shape = info.shape;
        if (shape != null && (shape.kind == OdbSymbolShape.Kind.SQUARE
                || shape.kind == OdbSymbolShape.Kind.RECT)
                && !(painter.hairlineMm > 0 && info.strokeMm < FeaturePainter.HAIRLINE_BELOW_MM)) {
            // A square or rectangular symbol sweeps the hull of its two end positions.
            double hw = shape.width / 2;
            double hh = (shape.kind == OdbSymbolShape.Kind.SQUARE ? shape.width : shape.height) / 2;
            double sx = xe >= xs ? hw : -hw;
            double sy = ye >= ys ? hh : -hh;
            Geom g = new Geom().moveTo(xs - sx, ys - sy).lineTo(xs + sx, ys - sy)
                    .lineTo(xe + sx, ye - sy).lineTo(xe + sx, ye + sy)
                    .lineTo(xe - sx, ye + sy).lineTo(xs - sx, ys + sy).close();
            fill(clear, g.normalized(), at);
            return;
        }
        double width = painter.strokeWidth(info) / painter.u * scaleOf(at);
        if (width <= 0) {
            return;
        }
        double[] p = {xs, ys, xe, ye};
        at.transform(p, 0, p, 0, 2);
        if (samePoint(p[0], p[1], p[2], p[3])) {
            // A dot: as a zero-length stroke it depends on the renderer drawing its caps.
            emitDisc(clear, p[0], p[1], width / 2);
            return;
        }
        emit(clear, width, new Geom().moveTo(p[0], p[1]).lineTo(p[2], p[3]));
    }

    private void arc(Arc arc, FeaturePainter.SymbolInfo info, AffineTransform at, boolean invert) {
        boolean clear = (arc.getPolarity() == Polarity.NEGATIVE) ^ invert;
        double width = painter.strokeWidth(info) / painter.u * scaleOf(at);
        if (width <= 0) {
            return;
        }
        boolean clockwise = "Y".equalsIgnoreCase(arc.getCw());
        Geom g = new Geom().moveTo(arc.getXs(), arc.getYs())
                .arcTo(arc.getXc(), arc.getYc(), arc.getXe(), arc.getYe(), !clockwise);
        emit(clear, width, g.transformed(at));
    }

    private void emitDisc(boolean clear, double cx, double cy, double r) {
        if (r <= 0) {
            return;
        }
        Prim prim = new Prim(clear, 0, new Geom().circle(cx, cy, r, true));
        prim.disc = true;
        prim.cx = cx;
        prim.cy = cy;
        prim.r = r;
        out.add(prim);
    }

    // ---- pads --------------------------------------------------------------------------------

    private void pad(Pad pad, FeaturePainter.SymbolInfo info, AffineTransform at, boolean invert,
                     int depth) {
        boolean clear = "N".equalsIgnoreCase(pad.getPolarity()) ^ invert;
        double rotCw = FeaturePainter.padRotationCw(pad);
        boolean mirror = FeaturePainter.padMirrored(pad);
        double resize = pad.getResizeFactor() != null && pad.getResizeFactor() > 0
                ? pad.getResizeFactor() : 1.0;
        AffineTransform local = place(at, pad.getX(), pad.getY(), rotCw, mirror, resize);

        if (info.shape != null) {
            OdbSymbolShape shape = info.shape;
            if (shape.kind == OdbSymbolShape.Kind.ROUND) {
                if (shape.width > 0) {
                    double[] c = {0, 0};
                    local.transform(c, 0, c, 0, 1);
                    emitDisc(clear, c[0], c[1], shape.width / 2 * scaleOf(local));
                }
                return;
            }
            Geom g = shapeGeom(shape);
            if (g != null) {
                fill(clear, g, local);
            }
            return;
        }
        if (info.user != null) {
            Features inner = info.user.getFeatures();
            if (inner == null || inner.getFeatures().isEmpty()
                    || depth >= FeaturePainter.MAX_SYMBOL_NESTING) {
                return;
            }
            walk(inner, local, clear, depth + 1);
            return;
        }
        if (info.outline != null) {
            if (info.outline.isEmpty()) {
                return;
            }
            Geom g = outlines.computeIfAbsent(info, i -> outlineGeom(i.outlineShape, i.outlineHasHoles));
            fill(clear, g, local);
            return;
        }
        if (painter.defaultPadSizeMm > 0) {
            double[] c = {pad.getX(), pad.getY()};
            at.transform(c, 0, c, 0, 1);
            emitDisc(clear, c[0], c[1], painter.defaultPadSizeMm * resize / 2 * scaleOf(at));
        }
    }

    /**
     * Any other standard symbol's outline, counter-clockwise. The per-feature output fills one
     * of several subpaths even-odd, so such an outline is resolved under that rule first.
     */
    private static Geom outlineGeom(Shape shape, boolean hasHoles) {
        if (hasHoles) {
            Path2D.Double p = new Path2D.Double(Path2D.WIND_EVEN_ODD);
            p.append(shape, false);
            return Geom.of(new Area(p)).normalized();
        }
        return Geom.of(shape).normalized();
    }

    /** One of the standard shapes the painter draws itself, unrotated about its origin, in mm. */
    private static Geom shapeGeom(OdbSymbolShape shape) {
        switch (shape.kind) {
            case DONUT -> {
                double ro = shape.width / 2;
                double ri = shape.innerDiameter / 2;
                if (ri >= ro) {
                    return null;
                }
                Geom g = new Geom().circle(0, 0, ro, true);
                return ri > 0 ? g.circle(0, 0, ri, false) : g;
            }
            case THERMAL -> {
                return thermal(shape);
            }
            case SQUARE, RECT, OVAL -> {
                double w = shape.width;
                double h = shape.kind == OdbSymbolShape.Kind.SQUARE ? shape.width : shape.height;
                if (w <= 0 || h <= 0) {
                    return null;
                }
                double r = shape.kind == OdbSymbolShape.Kind.OVAL ? Math.min(w, h) / 2 : 0;
                return cornered(w, h, r, r, r, r, true);
            }
            case ROUNDED_RECT, CHAMFERED_RECT -> {
                double w = shape.width;
                double h = shape.height;
                if (w <= 0 || h <= 0) {
                    return null;
                }
                double c = Math.min(shape.cornerSize, Math.min(w, h) / 2);
                if (c <= 0) {
                    return cornered(w, h, 0, 0, 0, 0, true);
                }
                boolean rounded = shape.kind == OdbSymbolShape.Kind.ROUNDED_RECT;
                return cornered(w, h, shape.hasCorner(1) ? c : 0, shape.hasCorner(2) ? c : 0,
                        shape.hasCorner(3) ? c : 0, shape.hasCorner(4) ? c : 0, rounded);
            }
            default -> {
                return null;
            }
        }
    }

    /**
     * A w × h rectangle about the origin, counter-clockwise, its corners (numbered
     * counter-clockwise from the top right) rounded or chamfered by their own size.
     */
    private static Geom cornered(double w, double h, double c1, double c2, double c3, double c4,
                                 boolean rounded) {
        double hw = w / 2;
        double hh = h / 2;
        Geom g = new Geom().moveTo(hw, -hh + c4).lineTo(hw, hh - c1);
        corner(g, rounded, c1, hw - c1, hh, hw - c1, hh - c1);
        g.lineTo(-hw + c2, hh);
        corner(g, rounded, c2, -hw, hh - c2, -hw + c2, hh - c2);
        g.lineTo(-hw, -hh + c3);
        corner(g, rounded, c3, -hw + c3, -hh, -hw + c3, -hh + c3);
        g.lineTo(hw - c4, -hh);
        corner(g, rounded, c4, hw, -hh + c4, hw - c4, -hh + c4);
        return g.close();
    }

    private static void corner(Geom g, boolean rounded, double c, double x, double y,
                               double cx, double cy) {
        if (c <= 0) {
            return;
        }
        if (rounded) {
            g.arcTo(cx, cy, x, y, true);
        } else {
            g.lineTo(x, y);
        }
    }

    /** The painter's round thermal, unrotated: a ring cut by parallel-sided gaps. */
    private static Geom thermal(OdbSymbolShape shape) {
        double ro = shape.width / 2;
        double ri = Math.max(shape.innerDiameter / 2, 0);
        if (ro <= 0 || ri >= ro) {
            return null;
        }
        int n = shape.spokes;
        double halfGap = shape.gap / 2;
        if (n <= 0 || halfGap <= 0) {
            Geom g = new Geom().circle(0, 0, ro, true);
            return ri > 0 ? g.circle(0, 0, ri, false) : g;
        }
        double pitch = 2 * Math.PI / n;
        double apex = n > 1 ? halfGap / Math.sin(pitch / 2) : 0;
        if (halfGap >= ro || apex >= ro) {
            return null;
        }
        double outerHalf = Math.asin(halfGap / ro);
        boolean pointed = n > 1 && ri <= apex;
        double innerHalf = pointed || ri <= halfGap ? 0 : Math.asin(halfGap / ri);
        double first = Math.toRadians(shape.gapAngle);
        Geom g = new Geom();
        for (int k = 0; k < n; k++) {
            double from = first + k * pitch;
            double to = from + pitch;
            g.moveTo(ro * Math.cos(from + outerHalf), ro * Math.sin(from + outerHalf));
            g.arcTo(0, 0, ro * Math.cos(to - outerHalf), ro * Math.sin(to - outerHalf), true);
            if (pointed) {
                double mid = (from + to) / 2;
                g.lineTo(apex * Math.cos(mid), apex * Math.sin(mid));
            } else if (ri <= halfGap) {
                g.lineTo(halfGap * Math.sin(to), -halfGap * Math.cos(to));
                g.lineTo(-halfGap * Math.sin(from), halfGap * Math.cos(from));
            } else {
                g.lineTo(ri * Math.cos(to - innerHalf), ri * Math.sin(to - innerHalf));
                g.arcTo(0, 0, ri * Math.cos(from + innerHalf), ri * Math.sin(from + innerHalf), false);
            }
            g.close();
        }
        return g;
    }

    // ---- surfaces ----------------------------------------------------------------------------

    private void surface(Surface surface, AffineTransform at, boolean invert) {
        List<FeaturePainter.Ring> rings = FeaturePainter.rings(surface);
        if (rings.isEmpty()) {
            return;
        }
        boolean dark = (surface.getPolarity() != Polarity.NEGATIVE) ^ invert;
        boolean onlyHoles = FeaturePainter.onlyHoles(rings);
        if (onlyHoles) {
            dark = !dark;
        }
        Geom g = new Geom();
        for (FeaturePainter.Ring ring : rings) {
            boolean wantCcw = onlyHoles || !ring.hole;
            ring(g, ring, (ring.area > 0) != wantCcw);
        }
        fill(!dark, g, at);
    }

    private static void ring(Geom g, FeaturePainter.Ring ring, boolean reversed) {
        int n = ring.segments;
        if (!reversed) {
            g.moveTo(ring.x[0], ring.y[0]);
            for (int i = 0; i < n; i++) {
                segment(g, ring, i, i + 1, !ring.cw[i]);
            }
        } else {
            g.moveTo(ring.x[n], ring.y[n]);
            for (int i = n - 1; i >= 0; i--) {
                segment(g, ring, i, i, ring.cw[i]);
            }
        }
        g.close();
    }

    private static void segment(Geom g, FeaturePainter.Ring ring, int i, int to, boolean ccw) {
        if (ring.isArc[i]) {
            g.arcTo(ring.cx[i], ring.cy[i], ring.x[to], ring.y[to], ccw);
        } else {
            g.lineTo(ring.x[to], ring.y[to]);
        }
    }

    // ---- text and barcodes -------------------------------------------------------------------

    private void text(Text text, AffineTransform at, boolean invert) {
        String value = text.getText();
        if (painter.skipText || value == null || value.isEmpty()) {
            return;
        }
        boolean clear = (text.getPolarity() == Polarity.NEGATIVE) ^ invert;
        boolean sized = text.getXsize() > 0 && text.getYsize() > 0;
        if (painter.glyphs.isEmpty() || painter.fontXSize <= 0 || painter.fontYSize <= 0 || !sized) {
            throw new UnsupportedException("text without a stroke font");
        }
        double[] orient = FeaturePainter.orientation(text.getOrientDef());
        AffineTransform local = place(at, text.getX(), text.getY(), orient[0], orient[1] != 0, 1.0);
        double scaleX = text.getXsize() / painter.fontXSize;
        double scaleY = text.getYsize() / painter.fontYSize;
        double width = Math.max(text.getWidthFactor() * 12 * 0.0254, 0.01) * scaleOf(local);
        double advance = 0;
        Geom g = new Geom();
        double lastX = Double.NaN;
        double lastY = Double.NaN;
        double[] p = new double[4];
        for (int i = 0; i < value.length(); i++) {
            StandardFont.CharacterDefinition def = painter.glyphs.get(value.charAt(i));
            if (def != null && def.getLines() != null) {
                for (StandardFont.LineDefinition stroke : def.getLines()) {
                    p[0] = advance + stroke.getXs() * scaleX;
                    p[1] = stroke.getYs() * scaleY;
                    p[2] = advance + stroke.getXe() * scaleX;
                    p[3] = stroke.getYe() * scaleY;
                    local.transform(p, 0, p, 0, 2);
                    if (samePoint(p[0], p[1], p[2], p[3])) {
                        emitDisc(clear, p[0], p[1], width / 2);
                        continue;
                    }
                    if (!(p[0] == lastX && p[1] == lastY)) {
                        g.moveTo(p[0], p[1]);
                    }
                    g.lineTo(p[2], p[3]);
                    lastX = p[2];
                    lastY = p[3];
                }
            }
            advance += text.getXsize();
        }
        emit(clear, width, g);
    }

    /** As {@link FeaturePainter}'s barcode: Code 39 bars, wide elements three narrow ones. */
    private void barcode(Barcode barcode, AffineTransform at, boolean invert) {
        double element = barcode.getWidth();
        double height = barcode.getHeight();
        if (element <= 0 || height <= 0) {
            return;
        }
        boolean clear = (barcode.getPolarity() == Polarity.NEGATIVE) ^ invert;
        int type = barcode.getOrientDef();
        double rotCw = type >= 8 || barcode.getOrientDefRotation() != 0
                ? barcode.getOrientDefRotation() : (type % 4) * 90.0;
        boolean mirror = (type >= 4 && type <= 7) || type == 9;
        AffineTransform local = place(at, barcode.getX(), barcode.getY(), rotCw, mirror, 1.0);
        String text = barcode.getText() == null ? ""
                : barcode.getText().toUpperCase(java.util.Locale.ROOT);
        Geom g = new Geom();
        double x = 0;
        String framed = "*" + text + "*";
        for (int i = 0; i < framed.length(); i++) {
            int index = FeaturePainter.CODE39_CHARS.indexOf(framed.charAt(i));
            if (index < 0 || (framed.charAt(i) == '*' && i > 0 && i < framed.length() - 1)) {
                continue;
            }
            String widths = FeaturePainter.CODE39_WIDTHS[index];
            for (int k = 0; k < widths.length(); k++) {
                double w = (widths.charAt(k) == 'w' ? FeaturePainter.CODE39_WIDE : 1) * element;
                if (k % 2 == 0) {
                    g.moveTo(x, 0).lineTo(x + w, 0).lineTo(x + w, height).lineTo(x, height).close();
                }
                x += w;
            }
            x += element;
        }
        fill(clear, g, local);
    }
}
