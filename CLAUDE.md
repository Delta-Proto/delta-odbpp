# CLAUDE.md

## Project

Delta ODB++ — Java ODB++ design-archive parser with SVG export and an
ODB++-to-Gerber/Excellon converter. Multi-module Maven build:

- `odbpp-lib` — the published library (`com.deltaproto:delta-odbpp`)
- `odbpp-app` — Spring Boot web viewer (not published)

## Build & Test

```bash
mvn clean test                       # Run all tests
mvn test -pl odbpp-lib -Dtest=ClassName   # Run a specific test class
cd odbpp-app && mvn spring-boot:run  # Run the web viewer on :8080
```

## Deploy

See [DEPLOY.md](DEPLOY.md) for release instructions. The GPG passphrase is in `.mvn-gpg-passphrase`.

```bash
mvn clean deploy -Prelease -Dgpg.passphrase=$(cat .mvn-gpg-passphrase)
```

## Key Conventions

- The parser normalises the whole model to **millimetres at parse time**;
  renderers and exporters assume mm.
- ODB++ tools-file sizes are **mils/microns** (not inches/mm) — see `ToolsParser`.
- Tests run against fixtures in `odbpp-lib/src/test/resources/odb` and the
  openly-available sample archives in `examples/`, both reached through the
  `Fixtures` test helper.

## Browser-optimised realistic view

`MultiLayerSvgRenderer.setBrowserOptimized(true)` writes `renderRealisticJob` for a browser;
the picture is the same. Opt-in; the PNG methods always rasterise the default output. The
default is one element per feature (stroke runs merged) under three board-sized luminance
masks — drills, soldermask, finish — which a browser re-rasterises on every repaint.

- `FeatureGeometry` reads features the way `FeaturePainter` does (it shares its symbol
  resolution, surface rings, font and Code 39 tables) but yields `Geom`s — lines, true arcs,
  Béziers — instead of SVG. `PathMerger` writes them as a few `<path>`s per layer, bucketed on
  a grid, relative, Douglas–Peucker-thinned to 1.5 µm.
- **One fill path = one orientation**: shapes counter-clockwise, holes clockwise, or overlaps
  cancel under non-zero. A mirrored placement reverses an outline, so `FeatureGeometry.fill`
  traces it back.
- **Drills**: outline + through holes are one geometric `clipPath` (`MergedArtwork.boardClip`);
  a clean hole is a reverse-wound subpath, only edge/overlapping holes and non-discs go
  through `Area`. The hole winding is measured on the geometry actually written.
- **Soldermask**: the sheet and legend go down whole, then the openings are painted back as
  fills — the mask artwork in laminate colour, then copper ∩ openings in the finish colour
  (`MergedArtwork.within`). A big `clipPath` of every opening was measured to cost more than it
  saved: Chrome applies a complex clip to every element under it. A feature inside one convex
  opening passes as is; one crossing an edge is cut with `Area`; one meeting crossing
  openings (a hatched opening) is drawn under a small local clip instead.
- **Clears** are resolved as geometry per grid cell (the plan is gerber's: dark features keyed
  by the clear runs that reach them); a set too large keeps a scoped mask.
- Falls back to the default output for text in a job without a stroke font.

`BrowserOptimizedRealisticTest` compares 8 × 8 block-averaged Batik rasters (the default output
accumulates antialiasing; Batik doesn't antialias clips). `BrowserOptimizedCorpusTest` does the
same over every sample and private set, opt-in: `-Drealistic.optimized.corpus=true`.
