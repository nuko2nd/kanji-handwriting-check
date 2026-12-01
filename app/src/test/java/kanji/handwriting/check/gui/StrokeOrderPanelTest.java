package kanji.handwriting.check.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.List;
import kanji.handwriting.check.model.Point;
import kanji.handwriting.check.model.ReferenceKanji;
import kanji.handwriting.check.model.ReferenceStroke;
import kanji.handwriting.check.service.ReferenceRepository;
import org.junit.jupiter.api.Test;

class StrokeOrderPanelTest {
    private static final ReferenceKanji KANJI = new ReferenceRepository().get("語").orElseThrow();

    @Test
    void strokesAreWrittenOnceEachInOrder() {
        List<ReferenceStroke> strokes = KANJI.strokes();
        StrokeOrderPanel.Frame last = StrokeOrderPanel.frameAt(strokes, 0);
        assertEquals(new StrokeOrderPanel.Frame(0, 0), last);
        for (double t = 0; t < StrokeOrderPanel.totalMillis(strokes); t += 5) {
            StrokeOrderPanel.Frame f = StrokeOrderPanel.frameAt(strokes, t);
            int step = f.finished() - last.finished();
            assertTrue(step == 0 && f.fraction() >= last.fraction() || step == 1, last + " then " + f);
            last = f;
        }
        assertEquals(new StrokeOrderPanel.Frame(strokes.size(), 0), last);
    }

    @Test
    void writtenPartFollowsTheLineFromItsStart() {
        List<Point> line = List.of(new Point(0, 0), new Point(10, 0), new Point(10, 10));
        assertEquals(List.of(new Point(0, 0), new Point(5, 0)), StrokeOrderPanel.written(line, 0.25));
        assertEquals(List.of(new Point(0, 0), new Point(10, 0), new Point(10, 5)), StrokeOrderPanel.written(line, 0.75));
        assertEquals(line, StrokeOrderPanel.written(line, 1));
    }

    @Test
    void firstFrameShowsTheWholeKanjiFaintlyAndNothingWritten() {
        StrokeOrderPanel panel = new StrokeOrderPanel(KANJI, () -> { });
        panel.setSize(218, 218);
        BufferedImage img = new BufferedImage(218, 218, BufferedImage.TYPE_INT_RGB);
        panel.paint(img.createGraphics());
        boolean faint = false, dark = false;
        for (int rgb : img.getRGB(0, 0, 218, 218, null, 0, 218)) {
            int grey = new Color(rgb).getGreen();
            faint |= grey == 0xdd;
            dark |= grey < 0xd0;
        }
        assertTrue(faint && !dark);
        assertEquals(1, panel.currentStroke());
    }
}
