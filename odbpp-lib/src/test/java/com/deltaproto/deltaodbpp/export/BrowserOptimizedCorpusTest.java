package com.deltaproto.deltaodbpp.export;

import com.deltaproto.deltaodbpp.OdbArchiveExtractor;
import com.deltaproto.deltaodbpp.model.Job;
import com.deltaproto.deltaodbpp.parser.OdbParser;
import com.deltaproto.deltaodbpp.testutil.Fixtures;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link BrowserOptimizedRealisticTest}'s picture comparison over every board at hand: the
 * openly available samples and, where present, the private reference sets and pair corpus.
 * Opt-in ({@code -Drealistic.optimized.corpus=true}): it renders and rasterises both outputs
 * of some 130 board sides.
 */
class BrowserOptimizedCorpusTest {

    @TempDir
    Path tmp;

    @TestFactory
    Stream<DynamicTest> everyBoardLooksTheSame() throws IOException {
        assumeTrue(Boolean.getBoolean("realistic.optimized.corpus"),
                "opt-in: -Drealistic.optimized.corpus=true");
        List<DynamicTest> tests = new ArrayList<>();
        for (String archive : List.of("sandbox-odb_wifi.tgz", "sandbox-odb_pc4.tgz", "designodb_rigidflex.tgz",
                "video-odb.tgz", "flat_hierarchy-odb.tgz")) {
            if (Fixtures.hasSample(archive)) {
                tests.add(board(archive, () -> new OdbParser().parse(
                        new OdbArchiveExtractor().extract(Fixtures.EXAMPLES.resolve(archive),
                                tmp.resolve(archive)))));
            }
        }
        for (Path corpus : List.of(Fixtures.GERBER_REFERENCE_SETS, Fixtures.ODB_GERBER_PAIRS)) {
            if (!Fixtures.hasPrivate(corpus)) {
                continue;
            }
            try (Stream<Path> sets = Files.list(corpus)) {
                for (Path odb : sets.sorted().map(d -> d.resolve("odb")).filter(Files::isDirectory).toList()) {
                    tests.add(board(odb.getParent().getFileName().toString(), () -> new OdbParser().parse(odb)));
                }
            }
        }
        return tests.stream();
    }

    private interface JobSource {
        Job load() throws IOException;
    }

    private static DynamicTest board(String name, JobSource source) {
        return DynamicTest.dynamicTest(name, () -> {
            Job job = source.load();
            for (boolean top : new boolean[] {true, false}) {
                String plain = BrowserOptimizedRealisticTest.render(job, top, false);
                if (plain.contains("<!-- Empty design -->")) {
                    continue;
                }
                String optimized = BrowserOptimizedRealisticTest.render(job, top, true);
                assertTrue(BrowserOptimizedRealisticTest.count(optimized, "<")
                        < BrowserOptimizedRealisticTest.count(plain, "<"), name + ": fewer elements");
                String what = name + (top ? " top" : " bottom");
                String failure = BrowserOptimizedRealisticTest.pictureDifference(plain, optimized, 1600, what);
                if (failure != null) {
                    // A legend hatched with strokes closer than a pixel looks lighter in the
                    // default output, which antialiases each stroke on its own. Such a difference
                    // shrinks as the resolution grows; one of geometry does not.
                    failure = BrowserOptimizedRealisticTest.pictureDifference(plain, optimized, 4800, what);
                }
                assertNull(failure, failure);
            }
        });
    }
}
