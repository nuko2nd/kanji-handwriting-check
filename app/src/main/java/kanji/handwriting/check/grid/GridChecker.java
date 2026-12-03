package kanji.handwriting.check.grid;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.imageio.ImageIO;
import kanji.handwriting.check.checker.CheckResult;
import kanji.handwriting.check.checker.CheckerConfig;
import kanji.handwriting.check.checker.KanjiChecker;
import kanji.handwriting.check.checker.align.SimilarityTransform;
import kanji.handwriting.check.service.ReferenceRepository;

/**
 * Checks a filled-in kanji practice sheet (see {@link KanjiGrid}) against the text that was meant
 * to be written on it.
 *
 * <p>The text is laid out one character per cell, in reading order (left to right, then top to
 * bottom), as on Japanese manuscript paper: character {@code i} of the text belongs in cell
 * {@code i}, so the first {@code n} cells are used for a text of {@code n} characters. Only the
 * kanji are checked; every other character (kana, punctuation, Latin letters, spaces) still takes
 * its cell but is skipped.
 */
public final class GridChecker {
    private final KanjiChecker checker;
    private final ReferenceRepository repository;

    /**
     * Creates a sheet checker.
     *
     * @param repository source of KanjiVG data
     */
    public GridChecker(ReferenceRepository repository) {
        this.repository = repository;
        this.checker = new KanjiChecker(repository);
    }

    /**
     * The result for one kanji of the text.
     *
     * @param position 0-based index of the character among the written characters of the text
     *     (counting code points, not counting line breaks)
     * @param kanji the kanji that belongs in the cell
     * @param cell the cell it was written in
     * @param result the checker's result for that cell
     */
    public record CellResult(int position, String kanji, KanjiGrid.Cell cell, CheckResult result) {}

    /**
     * Checks a sheet stored as an image file.
     *
     * @param sheet the filled-in sheet (PNG or another ImageIO format)
     * @param text the characters that were meant to be written, one per cell
     * @param config checker settings
     * @return one result per kanji in the text, in text order
     * @throws IOException if the image cannot be read
     * @throws IllegalArgumentException as for {@link #check(BufferedImage, String, CheckerConfig)}
     */
    public List<CellResult> check(Path sheet, String text, CheckerConfig config) throws IOException {
        BufferedImage img = ImageIO.read(sheet.toFile());
        if (img == null) {
            throw new IOException("Not a readable image: " + sheet);
        }
        return check(img, text, config);
    }

    /**
     * Checks a sheet.
     *
     * @param sheet the filled-in sheet
     * @param text the characters that were meant to be written, one per cell
     * @param config checker settings
     * @return one result per kanji in the text, in text order
     * @throws IllegalArgumentException if no grid is found, the text has more characters than the
     *     sheet has cells, or a kanji has no KanjiVG data (checked before any cell is checked)
     */
    public List<CellResult> check(BufferedImage sheet, String text, CheckerConfig config) {
        return check(sheet, text, config, (done, total) -> { });
    }

    /** Receives progress while a sheet is checked. */
    @FunctionalInterface
    public interface Progress {
        /**
         * Called before the first kanji is checked and after each one.
         *
         * @param done kanji checked so far
         * @param total kanji to check
         */
        void update(int done, int total);
    }

    /**
     * Checks a sheet, reporting progress.
     *
     * @param sheet the filled-in sheet
     * @param text the characters that were meant to be written, one per cell
     * @param config checker settings
     * @param progress told how many kanji are done, from the calling thread
     * @return one result per kanji in the text, in text order
     * @throws IllegalArgumentException as for {@link #check(BufferedImage, String, CheckerConfig)}
     */
    public List<CellResult> check(BufferedImage sheet, String text, CheckerConfig config, Progress progress) {
        List<Placement> placements = layout(text, KanjiGrid.cells(sheet));
        List<String> missing = new ArrayList<>();
        for (Placement p : placements) {
            String ch = Character.toString(p.codePoint());
            if (isKanji(p.codePoint()) && repository.get(ch).isEmpty() && !missing.contains(ch)) {
                missing.add(ch);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("No KanjiVG data for " + String.join(", ", missing));
        }

        List<Placement> kanji = placements.stream().filter(p -> isKanji(p.codePoint())).toList();
        int total = kanji.size();
        progress.update(0, total);
        if (total == 0) {
            return List.of();
        }
        // Cells are independent: check them on all cores, reporting each as it finishes.
        int threads = Math.min(total, Math.max(1, Runtime.getRuntime().availableProcessors()));
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "grid-checker");
            t.setDaemon(true);
            return t;
        });
        try {
            CompletionService<CellResult> done = new ExecutorCompletionService<>(pool);
            for (Placement p : kanji) {
                String ch = Character.toString(p.codePoint());
                BufferedImage image = KanjiGrid.image(sheet, p.cell());
                done.submit(() -> new CellResult(p.position(), ch, p.cell(), checker.check(image, ch, config)));
            }
            CellResult[] results = new CellResult[placements.size()];
            for (int n = 1; n <= total; n++) {
                CellResult r = done.take().get();
                results[r.position()] = r;
                progress.update(n, total);
            }
            List<CellResult> ordered = new ArrayList<>();
            for (CellResult r : results) {
                if (r != null) {
                    ordered.add(r);
                }
            }
            return List.copyOf(ordered);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while checking the sheet", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Where one character of the text is written.
     *
     * @param position 0-based index among the text's written characters (line breaks not counted)
     * @param codePoint the character
     * @param cell its cell
     */
    public record Placement(int position, int codePoint, KanjiGrid.Cell cell) {}

    /**
     * Places the text on the sheet's cells, left to right and top to bottom, as on 原稿用紙: each
     * character takes one cell, and a line break ends the paragraph, so the next character starts a
     * new row. A paragraph that fills its last row exactly is not followed by an extra empty row;
     * a blank line leaves one. (An indent is a full-width space, which takes a cell like any other
     * character.) Both CRLF and LF line breaks are accepted.
     *
     * @param text the text, possibly with line breaks
     * @param cells the sheet's cells, in reading order
     * @return one placement per written character, in text order
     * @throws IllegalArgumentException if the text needs more cells than the sheet has
     */
    public static List<Placement> layout(String text, List<KanjiGrid.Cell> cells) {
        return layout(text, cells, false);
    }

    /**
     * Places the text on the sheet's cells as {@link #layout(String, List)} does.
     *
     * @param text the text, possibly with line breaks
     * @param cells the sheet's cells, in reading order
     * @param allowOverflow if true, characters that do not fit are left out instead of failing
     * @return one placement per written character that fits, in text order
     * @throws IllegalArgumentException if the text needs more cells than the sheet has and
     *     {@code allowOverflow} is false
     */
    public static List<Placement> layout(String text, List<KanjiGrid.Cell> cells, boolean allowOverflow) {
        List<Placement> out = new ArrayList<>();
        int[] chars = text.replace("\r\n", "\n").replace('\r', '\n').codePoints().toArray();
        int next = 0; // index of the next free cell
        boolean rowJustFilled = false; // the last character filled the end of its row
        for (int cp : chars) {
            if (cp == '\n') {
                if (rowJustFilled) {
                    rowJustFilled = false; // the paragraph ended with its row: already on a new row
                    continue;
                }
                // Part way along a row, skip the rest of it; at the start of a row (a blank line,
                // or a break at the very start), leave that whole row empty.
                boolean midRow = next > 0 && next < cells.size() && cells.get(next).row() == cells.get(next - 1).row();
                int row = midRow ? cells.get(next - 1).row() : next < cells.size() ? cells.get(next).row() : -1;
                while (next < cells.size() && cells.get(next).row() == row) {
                    next++;
                }
                continue;
            }
            if (next >= cells.size()) {
                if (allowOverflow) {
                    break;
                }
                throw new IllegalArgumentException("The text does not fit on the sheet (" + cells.size() + " cells)");
            }
            KanjiGrid.Cell cell = cells.get(next++);
            out.add(new Placement(out.size(), cp, cell));
            rowJustFilled = next >= cells.size() || cells.get(next).row() != cell.row();
        }
        return out;
    }

    /**
     * The handwriting of a sheet without its grid: the inside of each cell the text occupies,
     * copied onto white paper at the same place, and cropped to the written area with a margin.
     * Cell interiors stop just inside the grid lines, so the lines are left behind.
     *
     * @param sheet the filled-in sheet
     * @param text the text written on it, laid out as by {@link #layout(String, List)}; characters
     *     that do not fit are left out
     * @return the handwriting on white
     * @throws IllegalArgumentException if no grid is found, or the text has no written characters
     */
    public static BufferedImage withoutGrid(BufferedImage sheet, String text) {
        return withoutGrid(sheet, text, List.of());
    }

    /**
     * The handwriting of a sheet without its grid, as {@link #withoutGrid(BufferedImage, String)},
     * with the characters' size and tilt evened out using a check's results.
     *
     * <p>Each checked kanji is redrawn through the alignment the checker found between it and its
     * KanjiVG model, so it comes out upright, at the model's size and centred in its cell. Every
     * other character (kana, punctuation), and any kanji that failed (its alignment may be off),
     * gets the median size and tilt correction of the kanji, about the middle of its own ink: it
     * is straightened like its neighbours, but 。 stays in its corner. A character may grow a
     * little past its cell; where neighbours overlap, the darker ink wins.
     *
     * @param sheet the filled-in sheet
     * @param text the text written on it
     * @param checked results of checking this sheet with this text; empty to leave the
     *     characters as written
     * @return the handwriting on white
     * @throws IllegalArgumentException if no grid is found, or the text has no written characters
     */
    public static BufferedImage withoutGrid(BufferedImage sheet, String text, List<CellResult> checked) {
        List<Placement> placed = layout(text, KanjiGrid.cells(sheet), true);
        if (placed.isEmpty()) {
            throw new IllegalArgumentException("The text has no characters to place on the sheet");
        }
        java.awt.Rectangle area = null;
        for (Placement p : placed) {
            area = area == null ? new java.awt.Rectangle(p.cell().bounds()) : area.union(p.cell().bounds());
        }
        int margin = placed.get(0).cell().bounds().width / 2;
        area.grow(margin, margin);
        area = area.intersection(new java.awt.Rectangle(0, 0, sheet.getWidth(), sheet.getHeight()));
        BufferedImage out = new BufferedImage(area.width, area.height, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = out.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, area.width, area.height);
        java.util.Map<Integer, SimilarityTransform> fits = new java.util.HashMap<>();
        for (CellResult r : checked) {
            if (r.result().verdict() != kanji.handwriting.check.checker.Verdict.FAIL) {
                fits.put(r.position(), r.result().alignment().wanted());
            }
        }
        SimilarityTransform typical = typicalCorrection(fits.values());
        for (Placement p : placed) {
            java.awt.Rectangle b = p.cell().bounds().intersection(new java.awt.Rectangle(0, 0, sheet.getWidth(), sheet.getHeight()));
            if (checked.isEmpty()) {
                g.drawImage(sheet.getSubimage(b.x, b.y, b.width, b.height), b.x - area.x, b.y - area.y, null);
            } else {
                SimilarityTransform fit = fits.get(p.position());
                redraw(sheet, p.cell(), fit != null ? fit : aboutInk(typical, sheet, p.cell()), out, area);
            }
        }
        g.dispose();
        return out;
    }

    /** How far, as a fraction of the cell, an evened-out character may reach past its cell. */
    private static final double SPILL = 0.15;

    /** Side of KanjiVG's square, in reference units. */
    private static final double REFERENCE = 109;

    /** The median size and tilt of the fits, about the reference square's centre, without moving. */
    private static SimilarityTransform typicalCorrection(java.util.Collection<SimilarityTransform> fits) {
        double c = REFERENCE / 2;
        if (fits.isEmpty()) {
            return SimilarityTransform.identity(c, c);
        }
        return new SimilarityTransform(median(fits.stream().mapToDouble(SimilarityTransform::scale)),
                median(fits.stream().mapToDouble(SimilarityTransform::rotation)), 0, 0, c, c);
    }

    /** {@code t}'s size and tilt correction, about the middle of the cell's ink instead. */
    private static SimilarityTransform aboutInk(SimilarityTransform t, BufferedImage sheet, KanjiGrid.Cell cell) {
        java.awt.Rectangle b = cell.bounds();
        int side = Math.max(b.width, b.height);
        double ox = b.x - (side - b.width) / 2.0, oy = b.y - (side - b.height) / 2.0, perUnit = side / REFERENCE;
        double sx = 0, sy = 0;
        int n = 0;
        for (int y = b.y; y < b.y + b.height; y++) {
            for (int x = b.x; x < b.x + b.width; x++) {
                if (((sheet.getRGB(x, y) >> 8) & 0xff) < 128) {
                    sx += x + 0.5;
                    sy += y + 0.5;
                    n++;
                }
            }
        }
        if (n == 0) {
            return t;
        }
        return new SimilarityTransform(t.scale(), t.rotation(), 0, 0, (sx / n - ox) / perUnit, (sy / n - oy) / perUnit);
    }

    private static double median(java.util.stream.DoubleStream values) {
        double[] v = values.sorted().toArray();
        return v.length % 2 == 1 ? v[v.length / 2] : (v[v.length / 2 - 1] + v[v.length / 2]) / 2;
    }

    /**
     * Draws a cell's handwriting into {@code out} (whose top-left is at {@code area}'s) through
     * {@code fit}, which maps the cell's drawing into the 109-unit reference square as the checker
     * sees it: the cell is centred in a square, and that square is the drawing's 109 units.
     */
    private static void redraw(BufferedImage sheet, KanjiGrid.Cell cell, SimilarityTransform fit, BufferedImage out,
                               java.awt.Rectangle area) {
        java.awt.Rectangle b = cell.bounds();
        int side = Math.max(b.width, b.height);
        double ox = b.x - (side - b.width) / 2.0, oy = b.y - (side - b.height) / 2.0, perUnit = side / REFERENCE;
        double cos = Math.cos(-fit.rotation()), sin = Math.sin(-fit.rotation());
        int spill = (int) Math.round(SPILL * side);
        for (int y = b.y - spill; y < b.y + b.height + spill; y++) {
            for (int x = b.x - spill; x < b.x + b.width + spill; x++) {
                if (x - area.x < 0 || y - area.y < 0 || x - area.x >= out.getWidth() || y - area.y >= out.getHeight()) {
                    continue;
                }
                // Where this pixel of the evened-out cell lies in the reference square, and so in
                // the drawing: the inverse of the fit.
                double rx = (x + 0.5 - ox) / perUnit - fit.cx() - fit.tx(), ry = (y + 0.5 - oy) / perUnit - fit.cy() - fit.ty();
                double dx = fit.cx() + (cos * rx - sin * ry) / fit.scale(), dy = fit.cy() + (sin * rx + cos * ry) / fit.scale();
                int ink = sample(sheet, b, ox + dx * perUnit - 0.5, oy + dy * perUnit - 0.5);
                out.setRGB(x - area.x, y - area.y, darker(out.getRGB(x - area.x, y - area.y), ink));
            }
        }
    }

    /** Each channel's darker value: overlapping neighbours keep each other's ink. */
    private static int darker(int a, int b) {
        int r = Math.min((a >> 16) & 0xff, (b >> 16) & 0xff), g = Math.min((a >> 8) & 0xff, (b >> 8) & 0xff);
        return r << 16 | g << 8 | Math.min(a & 0xff, b & 0xff);
    }

    /** The sheet's colour at a point (bilinear), or white outside the cell. */
    private static int sample(BufferedImage sheet, java.awt.Rectangle cell, double x, double y) {
        int x0 = (int) Math.floor(x), y0 = (int) Math.floor(y);
        double fx = x - x0, fy = y - y0;
        double[] sum = new double[3];
        for (int j = 0; j <= 1; j++) {
            for (int i = 0; i <= 1; i++) {
                double w = (i == 0 ? 1 - fx : fx) * (j == 0 ? 1 - fy : fy);
                int px = x0 + i, py = y0 + j;
                int rgb = cell.contains(px, py) ? sheet.getRGB(px, py) : 0xffffff;
                sum[0] += w * ((rgb >> 16) & 0xff);
                sum[1] += w * ((rgb >> 8) & 0xff);
                sum[2] += w * (rgb & 0xff);
            }
        }
        return (int) Math.round(sum[0]) << 16 | (int) Math.round(sum[1]) << 8 | (int) Math.round(sum[2]);
    }

    /**
     * The average score of a sheet's kanji, weighted so that kanji that did not pass count for
     * more: a PASS counts once, an UNSURE twice and a FAIL three times. A sheet with a few poor
     * kanji among many good ones therefore averages clearly lower than a plain mean would show.
     *
     * @param results the sheet's results
     * @return the weighted average, from 0 to 1; 0 if there are no results
     */
    public static double weightedAverage(List<CellResult> results) {
        double sum = 0, weights = 0;
        for (CellResult r : results) {
            double w = switch (r.result().verdict()) {
                case PASS -> 1;
                case UNSURE -> 2;
                case FAIL -> 3;
            };
            sum += w * r.result().score();
            weights += w;
        }
        return weights == 0 ? 0 : sum / weights;
    }

    /**
     * The number of written characters in a text: every character except line breaks.
     *
     * @param text the text
     * @return its written characters
     */
    public static int writtenCharacters(String text) {
        return (int) text.codePoints().filter(cp -> cp != '\n' && cp != '\r').count();
    }

    /**
     * Whether a character is a kanji: a Han-script ideograph (CJK Unified Ideographs, their
     * extensions in the supplementary planes, and compatibility ideographs). The iteration mark
     * 々, the abbreviation 〆 and the zero 〇 are skipped like kana (KanjiVG has no 〇).
     *
     * @param codePoint a Unicode code point
     * @return true for kanji
     */
    public static boolean isKanji(int codePoint) {
        return codePoint != '〇' && Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN
                && Character.isIdeographic(codePoint);
    }
}
