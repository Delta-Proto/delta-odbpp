package com.deltaproto.deltaodbpp.export;

import com.deltaproto.deltaodbpp.model.Job;
import com.deltaproto.deltaodbpp.parser.OdbParser;
import com.deltaproto.deltaodbpp.testutil.Fixtures;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link MultiLayerSvgRenderer#setBrowserOptimized} changes how the realistic view is written,
 * never what it shows: merged paths, a geometric board clip and openings painted back in place
 * of one element per feature under drill, soldermask and finish masks. The picture is pinned by
 * rasterising both outputs and comparing block averages — not pixels: the default output
 * accumulates antialiasing where it draws a pad twice under a mask, and Batik does not
 * antialias a clip path — on a synthetic board holding every construct the merged writer
 * treats specially, and on two openly available sample archives.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BrowserOptimizedRealisticTest {

    private Path withFont;
    private Path withoutFont;
    private Path negative;
    private Job sample;
    private Job rigidflex;

    @BeforeAll
    void setUp(@TempDir Path tmp) throws IOException {
        Path wifi = Fixtures.extractSample(Fixtures.SMALL_SAMPLE, tmp.resolve("wifi"));
        sample = new OdbParser().parse(wifi);
        rigidflex = Fixtures.parseSample(Fixtures.MULTILAYER_SAMPLE, tmp.resolve("rigidflex"));
        withFont = writeBoard(tmp.resolve("board"), "POSITIVE");
        Files.createDirectories(withFont.resolve("fonts"));
        Files.copy(wifi.resolve("fonts").resolve("standard"), withFont.resolve("fonts").resolve("standard"));
        withoutFont = writeBoard(tmp.resolve("board-no-font"), "POSITIVE");
        negative = writeBoard(tmp.resolve("board-negative"), "NEGATIVE");
        Files.createDirectories(negative.resolve("fonts"));
        Files.copy(wifi.resolve("fonts").resolve("standard"), negative.resolve("fonts").resolve("standard"));
    }

    // ---- the picture ---------------------------------------------------------------------------

    @Test
    void syntheticBoardLooksTheSameOnBothSides() throws IOException {
        Job job = new OdbParser().parse(withFont);
        for (boolean top : new boolean[] {true, false}) {
            String plain = render(job, top, false);
            String optimized = render(job, top, true);
            assertNotEquals(plain, optimized, "the optimised structure was used, not the fallback");
            assertSamePicture(plain, optimized, 1600, (top ? "top" : "bottom"));
        }
    }

    @Test
    void negativeCopperLayerLooksTheSame() throws IOException {
        Job job = new OdbParser().parse(negative);
        String plain = render(job, true, false);
        String optimized = render(job, true, true);
        assertNotEquals(plain, optimized);
        assertSamePicture(plain, optimized, 1600, "negative top");
    }

    /**
     * The rigid-flex sample's top side is left to {@link BrowserOptimizedCorpusTest}: its hatched
     * mask opening is drawn under local clip paths, which Batik — clipping with {@code Area} —
     * takes a minute to rasterise. A browser takes milliseconds.
     */
    @Test
    void sampleArchivesLookTheSame() throws IOException {
        assertSamePicture(render(sample, true, false), render(sample, true, true), 1600, "wifi top");
        assertSamePicture(render(sample, false, false), render(sample, false, true), 1600, "wifi bottom");
        assertSamePicture(render(rigidflex, false, false), render(rigidflex, false, true), 1600,
                "rigidflex bottom");
    }

    // ---- the structure -------------------------------------------------------------------------

    @Test
    void masksAreGoneAndElementsFew() throws IOException {
        Job job = new OdbParser().parse(withFont);
        String plain = render(job, true, false);
        String optimized = render(job, true, true);
        assertFalse(optimized.contains("mech-mask"), "drill holes are in the board clip, not a mask");
        assertFalse(optimized.contains("sm-top-mask"), "the soldermask is painted over, not cut out");
        assertFalse(optimized.contains("cf-top-mask"), "the finish is cut to the openings, not masked");
        assertEquals(1, count(optimized, "<mask "), "only the hidden stencil sheet is masked: clears are geometry");
        Matcher clip = Pattern.compile("<clipPath id=\"board-outline\"[^>]*>\\s*<path d=\"[^\"]+\"/>\\s*</clipPath>")
                .matcher(optimized);
        assertTrue(clip.find(), "the board clip is a single path, or Chrome rasterises it as a mask");
        assertEquals(0, count(optimized, "<circle "), "no per-feature pads");
        assertEquals(4, count(optimized, "<rect "), "substrate, mask sheet, stencil foil and its mask");
        assertTrue(count(optimized, "<") < count(plain, "<"),
                "fewer elements than the default output: " + count(optimized, "<") + " vs " + count(plain, "<"));

        for (Job j : new Job[] {sample, rigidflex}) {
            String p = render(j, true, false);
            String o = render(j, true, true);
            assertTrue(count(o, "<") * 5 < count(p, "<"),
                    "a fifth of the elements at most: " + count(o, "<") + " vs " + count(p, "<"));
            assertEquals(1, count(o, "<mask "));
        }
    }

    @Test
    void keepsTheHooksViewersUse() throws IOException {
        Job job = new OdbParser().parse(withFont);
        String svg = render(job, true, true);
        assertTrue(svg.contains("<g id=\"viewport\""));
        assertTrue(svg.contains("<g id=\"board\" clip-path=\"url(#board-outline)\">"));
        assertEquals(1, count(svg, "class=\"pcb-soldermask\""), "one rect to recolour");
        assertTrue(Pattern.compile("<rect class=\"pcb-soldermask\"[^>]* fill=\"[^\"]+\" opacity=\"0.75\"/>")
                .matcher(svg).find());
        assertTrue(svg.contains("class=\"pcb-silkscreen\" data-stack-layer=\"silkscreen\""));
        assertTrue(svg.contains("<g class=\"pcb-paste\" data-stack-layer=\"paste\" display=\"none\">"));
        assertTrue(svg.contains("<g class=\"pcb-stencil\" data-stack-layer=\"stencil\" display=\"none\">"));
        assertTrue(svg.contains("data-stack-layer=\"blind-holes\""), "the blind via is drawn");
        assertTrue(svg.endsWith("</g>\n</svg>\n"), "the assembly view inserts before the closing tags");

        Matcher refs = Pattern.compile("url\\(#([^)]+)\\)|href=\"#([^\"]+)\"").matcher(svg);
        int n = 0;
        while (refs.find()) {
            String ref = refs.group(1) != null ? refs.group(1) : refs.group(2);
            assertTrue(svg.contains(" id=\"" + ref + "\""), "dangling reference " + ref);
            n++;
        }
        assertTrue(n >= 4, "board clip, paste, stencil references");
    }

    @Test
    void recolouringTheLegendStillReachesEveryShape() throws IOException {
        String svg = render(new OdbParser().parse(withFont), true, true);
        Matcher legend = Pattern.compile("<g class=\"pcb-silkscreen\"[^>]*>(.*?)\n      </g>", Pattern.DOTALL)
                .matcher(svg);
        assertTrue(legend.find());
        // The viewer rewrites every fill and stroke under the group that is not "none".
        Matcher paint = Pattern.compile("(fill|stroke)=\"([^\"]*)\"").matcher(legend.group(1));
        while (paint.find()) {
            String v = paint.group(2);
            assertTrue(v.equals("none") || v.equals("currentColor"), "legend paint " + v);
        }
    }

    // ---- what it leaves alone ------------------------------------------------------------------

    @Test
    void offByDefault() {
        assertFalse(new MultiLayerSvgRenderer().isBrowserOptimized());
    }

    @Test
    void textWithoutAStrokeFontFallsBackToTheDefaultOutput() throws IOException {
        Job job = new OdbParser().parse(withoutFont);
        assertEquals(render(job, true, false), render(job, true, true));
    }

    @Test
    void pngsRasteriseTheDefaultOutput() throws IOException {
        Job job = new OdbParser().parse(withFont);
        byte[] plain = new MultiLayerSvgRenderer().renderRealisticSidePng(job, true, 300);
        byte[] optimized = new MultiLayerSvgRenderer().setBrowserOptimized(true)
                .renderRealisticSidePng(job, true, 300);
        assertArrayEquals(plain, optimized);
        assertArrayEquals(new MultiLayerSvgRenderer().renderAssemblySidePng(job, true, 300),
                new MultiLayerSvgRenderer().setBrowserOptimized(true).renderAssemblySidePng(job, true, 300));
    }

    // ---- helpers -------------------------------------------------------------------------------

    static String render(Job job, boolean top, boolean optimized) throws IOException {
        StringWriter w = new StringWriter();
        new MultiLayerSvgRenderer().setBrowserOptimized(optimized).renderRealisticJob(job, top, w);
        return w.toString();
    }

    private static final int BLOCK = 8;
    /** A block this far off (0-255, any channel) is a difference; antialiasing stays well under it. */
    private static final int OFF = 24;
    /** No block may be this far off: a missing hole or a mask ring left over is ~150. */
    private static final int WRONG = 72;

    /** Rasterises both and compares 8 × 8 block averages. */
    static void assertSamePicture(String plain, String optimized, int width, String what) {
        String failure = pictureDifference(plain, optimized, width, what);
        assertNull(failure, failure);
    }

    /** As {@link #assertSamePicture}, the failure as a message; null when the pictures agree. */
    static String pictureDifference(String plain, String optimized, int width, String what) {
        Matcher vb = Pattern.compile("viewBox=\"[-\\d.]+ [-\\d.]+ ([\\d.]+) ([\\d.]+)\"").matcher(plain);
        assertTrue(vb.find(), "viewBox");
        int height = (int) Math.round(width * Double.parseDouble(vb.group(2)) / Double.parseDouble(vb.group(1)));
        BufferedImage a = image(plain, width, height);
        BufferedImage b = image(optimized, width, height);
        assertEquals(a.getWidth(), b.getWidth());
        assertEquals(a.getHeight(), b.getHeight());
        long blocks = 0;
        long off = 0;
        double worst = 0;
        for (int y = 0; y + BLOCK <= a.getHeight(); y += BLOCK) {
            for (int x = 0; x + BLOCK <= a.getWidth(); x += BLOCK) {
                double d = 0;
                for (int shift = 0; shift <= 16; shift += 8) {
                    d = Math.max(d, Math.abs(average(a, x, y, shift) - average(b, x, y, shift)));
                }
                worst = Math.max(worst, d);
                off += d > OFF ? 1 : 0;
                blocks++;
            }
        }
        if (worst >= WRONG) {
            return what + " at " + width + " px: a block differs by " + worst;
        }
        if (off >= blocks / 100) {
            return what + " at " + width + " px: " + off + " of " + blocks + " blocks differ";
        }
        return null;
    }

    private static double average(BufferedImage img, int x0, int y0, int shift) {
        double sum = 0;
        for (int y = y0; y < y0 + BLOCK; y++) {
            for (int x = x0; x < x0 + BLOCK; x++) {
                sum += (img.getRGB(x, y) >> shift) & 0xff;
            }
        }
        return sum / (BLOCK * BLOCK);
    }

    private static BufferedImage image(String svg, int width, int height) {
        try {
            return ImageIO.read(new ByteArrayInputStream(
                    MultiLayerSvgRenderer.rasterizeSvgToPng(svg, width, height)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static int count(String s, String needle) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + 1)) {
            n++;
        }
        return n;
    }

    // ---- the synthetic board -------------------------------------------------------------------

    /**
     * A 40 × 30 mm three-copper-layer board. Top copper: every shape the painter draws itself,
     * rotated and mirrored (a mirrored donut among them), an outline symbol and a user symbol
     * mirrored, traces with a round and a square symbol, an arc, a full circle and a dot, a
     * clockwise surface with a hole, clears over a pour followed by a dark pad inside the clear,
     * text and a barcode. Mask openings over the pads (one with a clear dam in it, a mirrored
     * donut over a round one — a reversed outline cancels what it overlaps in a merged path —
     * one a stroke, one a big window over part of the pour) and a mask on the bottom; a legend with a
     * clear; paste; through holes inside the board, on its edge, overlapping and a slot, a
     * routed cut-out, and a blind via.
     */
    private static Path writeBoard(Path root, String topPolarity) throws IOException {
        write(root, "matrix/matrix", """
                STEP {
                    COL=1
                    NAME=pcb
                }
                """
                + layer(1, "sst", "SILK_SCREEN", "POSITIVE", "", "")
                + layer(2, "spt", "SOLDER_PASTE", "POSITIVE", "", "")
                + layer(3, "smt", "SOLDER_MASK", "POSITIVE", "", "")
                + layer(4, "top", "SIGNAL", topPolarity, "", "")
                + layer(5, "in1", "SIGNAL", "POSITIVE", "", "")
                + layer(6, "bot", "SIGNAL", "POSITIVE", "", "")
                + layer(7, "smb", "SOLDER_MASK", "POSITIVE", "", "")
                + layer(8, "drill", "DRILL", "POSITIVE", "top", "bot")
                + layer(9, "blind", "DRILL", "POSITIVE", "top", "in1")
                + layer(10, "rout", "ROUT", "POSITIVE", "top", "bot"));
        write(root, "misc/info", "PRODUCT_MODEL_NAME=synthetic\nODB_VERSION_MAJOR=8\nODB_VERSION_MINOR=1\nUNITS=MM\n");
        write(root, "steps/pcb/stephdr", "UNITS=MM\nX_DATUM=0\nY_DATUM=0\n");
        write(root, "steps/pcb/profile", """
                UNITS=MM
                S P 0
                OB 0 0 I
                OS 40 0
                OS 40 30
                OS 0 30
                OS 0 0
                OE
                SE
                """);
        write(root, "symbols/usym/features", """
                UNITS=MM
                $0 r500
                $1 rect1000x400
                P 0 0 0 P 0 0
                P 0.8 0 1 P 0 8 30
                L -0.8 -0.5 0.8 -0.5 0 P 0
                P 0 0.1 0 N 0 0
                """);
        write(root, "steps/pcb/layers/top/features", """
                UNITS=MM
                $0 r1600
                $1 rect2400x1200
                $2 oval2600x1000
                $3 r300
                $4 donut_r2000x800
                $5 thr2400x1600x45x4x300
                $6 rect2000x1500xr400
                $7 rect2000x1500xc400x13
                $8 s600
                $9 hex_l2000x1500x400
                $10 usym
                $11 donut_rc2000x1500x300xr300
                $12 r400
                P 5 5 0 P 0 0
                P 10 5 1 P 0 0
                P 16 5 2 P 0 1
                P 22 5 6 P 0 9 30
                P 28 5 7 P 0 8 15
                P 34 5 4 P 0 4
                P 5 10 5 P 0 0
                P 10 10 9 P 0 9 20
                P 16 10 11 P 0 5
                P 22 10 10 P 0 9 45
                P 28 10 10 P 0 0
                L 5 5 5 14 3 P 0
                L 5 14 12 20 3 P 0
                L 12 20 30 20 3 P 0
                L 30 22 36 26 8 P 0
                A 30 20 34 16 30 16 3 P 0 Y
                A 36 12 36 12 34 12 3 P 0 N
                L 20 14 20 14 3 P 0
                S P 0
                OB 4 22 I
                OS 4 28
                OS 20 28
                OS 20 22
                OS 4 22
                OE
                OB 6 24 H
                OS 10 24
                OS 10 26
                OS 6 26
                OS 6 24
                OE
                SE
                S P 0
                OB 22 23 I
                OS 30 23
                OC 30 28 30 25.5 N
                OS 22 28
                OS 22 23
                OE
                SE
                P 18 26 0 N 0 0
                L 12 23 16 27 3 N 0
                P 18 26 12 P 0 0
                T 24 14 standard P 0 2 2 1 'AB12'
                B 32 7.5 UPC39 standard P 0 E 0.2 2 N N N N T 'X1'
                """);
        write(root, "steps/pcb/layers/in1/features", """
                UNITS=MM
                $0 r1000
                P 20 15 0 P 0 0
                """);
        write(root, "steps/pcb/layers/bot/features", """
                UNITS=MM
                $0 r1600
                $1 rect2400x1200
                $2 donut_r2000x800
                P 5 5 0 P 0 0
                P 10 25 1 P 0 9 30
                P 34 5 2 P 0 4
                L 5 5 30 25 0 P 0
                """);
        write(root, "steps/pcb/layers/smt/features", """
                UNITS=MM
                $0 r1800
                $1 rect2600x1400
                $2 oval2800x1200
                $3 r2600
                $4 donut_r2400x600
                $5 rect2200x1700
                $6 r3000
                $7 r1000
                $8 r800
                P 5 5 0 P 0 0
                P 10 5 1 P 0 0
                P 16 5 2 P 0 1
                P 22 5 5 P 0 9 30
                P 28 5 5 P 0 8 15
                P 34 5 4 P 0 4
                P 34 5 3 P 0 0
                P 5 10 3 P 0 0
                P 10 10 6 P 0 0
                P 10 10 7 N 0 0
                P 16 10 3 P 0 0
                P 22 10 3 P 0 0
                L 30 22 36 26 8 P 0
                S P 0
                OB 14 21 I
                OS 26 21
                OS 26 29
                OS 14 29
                OS 14 21
                OE
                SE
                """);
        write(root, "steps/pcb/layers/smb/features", """
                UNITS=MM
                $0 r1800
                $1 rect2600x1400
                $2 donut_r2400x600
                P 5 5 0 P 0 0
                P 10 25 1 P 0 9 30
                P 34 5 2 P 0 4
                """);
        write(root, "steps/pcb/layers/sst/features", """
                UNITS=MM
                $0 r200
                $1 r600
                L 2 18 38 18 0 P 0
                L 2 19 38 19 0 P 0
                L 20 16 20 21 1 N 0
                A 30 12 30 12 31 12 0 P 0 N
                T 2 15 standard P 0 1.5 1.5 0.8 'LEGEND'
                """);
        write(root, "steps/pcb/layers/spt/features", """
                UNITS=MM
                $0 r1400
                $1 rect2200x1000
                P 5 5 0 P 0 0
                P 10 5 1 P 0 0
                """);
        write(root, "steps/pcb/layers/drill/features", """
                UNITS=MM
                $0 r800
                $1 r1500
                $2 r1000
                P 5 5 0 P 0 0
                P 5 10 0 P 0 0
                P 40 15 1 P 0 0
                P 20 2 0 P 0 0
                P 20.6 2 0 P 0 0
                L 25 2 28 2 2 P 0
                """);
        write(root, "steps/pcb/layers/blind/features", """
                UNITS=MM
                $0 r300
                P 16 10 0 P 0 0
                """);
        write(root, "steps/pcb/layers/rout/features", """
                UNITS=MM
                $0 r100
                S P 0
                OB 32 14 I
                OS 36 14
                OS 36 17
                OS 32 17
                OS 32 14
                OE
                SE
                """);
        return root;
    }

    private static String layer(int row, String name, String type, String polarity, String start, String end) {
        return "\nLAYER {\n    ROW=" + row + "\n    CONTEXT=BOARD\n    TYPE=" + type + "\n    NAME=" + name
                + "\n    POLARITY=" + polarity + "\n    START_NAME=" + start + "\n    END_NAME=" + end
                + "\n    OLD_NAME=\n}\n";
    }

    private static void write(Path root, String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
