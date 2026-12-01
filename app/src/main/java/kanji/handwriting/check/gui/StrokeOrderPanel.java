package kanji.handwriting.check.gui;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.Timer;
import kanji.handwriting.check.checker.geometry.Polylines;
import kanji.handwriting.check.model.Point;
import kanji.handwriting.check.model.ReferenceKanji;
import kanji.handwriting.check.model.ReferenceStroke;

/**
 * Draws a kanji stroke by stroke, in the correct order and direction, over and over. The whole
 * kanji is shown faintly behind, finished strokes in black, and the stroke being written in red.
 * The animation runs only while the panel is on screen.
 */
final class StrokeOrderPanel extends JComponent {
    /** Where the animation is: strokes already finished, and how much of the next is written. */
    record Frame(int finished, double fraction) {}

    /** Side of KanjiVG's square. */
    private static final double SPACE = 109;
    private static final int SIZE = 480;
    private static final int TICK_MS = 16;
    /** Writing speed in KanjiVG units per millisecond, and the shortest time a stroke may take. */
    private static final double SPEED = 0.11;
    private static final double MIN_STROKE_MS = 250;
    /** Pauses: before the first stroke, between strokes, and on the finished kanji. */
    private static final double LEAD_MS = 300, GAP_MS = 250, HOLD_MS = 1500;
    private static final Color GHOST = new Color(0xdddddd), CURRENT = new Color(0xc62828);

    private final List<ReferenceStroke> strokes;
    private final Timer timer = new Timer(TICK_MS, e -> tick());
    private final Runnable onFrame;
    private double elapsed;
    private long lastTick;
    private boolean paused;

    /**
     * Creates the animation, starting from the first stroke.
     *
     * @param kanji the kanji to write
     * @param onFrame called whenever the frame changes (to update a stroke counter)
     */
    StrokeOrderPanel(ReferenceKanji kanji, Runnable onFrame) {
        this.strokes = kanji.strokes();
        this.onFrame = onFrame;
        setPreferredSize(new Dimension(SIZE, SIZE));
        setMinimumSize(new Dimension(160, 160));
    }

    /** Starts again from the first stroke. */
    void replay() {
        elapsed = 0;
        setPaused(false);
        repaint();
    }

    void setPaused(boolean paused) {
        this.paused = paused;
        lastTick = System.nanoTime();
        onFrame.run();
    }

    boolean isPaused() {
        return paused;
    }

    /** The 1-based number of the stroke being written (the last one once all are written). */
    int currentStroke() {
        return Math.min(strokes.size(), frameAt(strokes, elapsed).finished() + 1);
    }

    int strokeCount() {
        return strokes.size();
    }

    /** How long a stroke takes to write, in milliseconds. */
    static double strokeMillis(ReferenceStroke stroke) {
        return Math.max(MIN_STROKE_MS, Polylines.length(stroke.polyline()) / SPEED);
    }

    /** How long one run through the kanji takes, including the pause at the end. */
    static double totalMillis(List<ReferenceStroke> strokes) {
        double total = LEAD_MS + HOLD_MS;
        for (ReferenceStroke s : strokes) {
            total += strokeMillis(s);
        }
        return total + GAP_MS * Math.max(0, strokes.size() - 1);
    }

    /** What to show {@code millis} after the start of a run. */
    static Frame frameAt(List<ReferenceStroke> strokes, double millis) {
        double t = millis - LEAD_MS;
        for (int i = 0; i < strokes.size(); i++) {
            double length = strokeMillis(strokes.get(i));
            if (t < length) {
                return new Frame(i, Math.max(0, t / length)); // 0 also during the pause before it
            }
            t -= length + GAP_MS;
        }
        return new Frame(strokes.size(), 0);
    }

    private void tick() {
        long now = System.nanoTime();
        if (!paused) {
            elapsed = (elapsed + (now - lastTick) / 1e6) % totalMillis(strokes);
            onFrame.run();
            repaint();
        }
        lastTick = now;
    }

    @Override
    public void addNotify() {
        super.addNotify();
        lastTick = System.nanoTime();
        timer.start();
    }

    @Override
    public void removeNotify() {
        timer.stop();
        super.removeNotify();
    }

    @Override
    protected void paintComponent(Graphics graphics) {
        Graphics2D g = (Graphics2D) graphics.create();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        double side = Math.min(getWidth(), getHeight());
        g.translate((getWidth() - side) / 2, (getHeight() - side) / 2);
        g.scale(side / SPACE, side / SPACE);
        g.setColor(Color.WHITE);
        g.fill(new java.awt.geom.Rectangle2D.Double(0, 0, SPACE, SPACE));
        g.setColor(GHOST);
        g.setStroke(new BasicStroke(0.4f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10, new float[] {2, 2}, 0));
        g.draw(new Line2D.Double(SPACE / 2, 0, SPACE / 2, SPACE));
        g.draw(new Line2D.Double(0, SPACE / 2, SPACE, SPACE / 2));

        g.setStroke(new BasicStroke(4, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        strokes.forEach(s -> g.draw(path(s.polyline())));
        Frame frame = frameAt(strokes, elapsed);
        g.setColor(Color.BLACK);
        for (int i = 0; i < frame.finished(); i++) {
            g.draw(path(strokes.get(i).polyline()));
        }
        if (frame.finished() < strokes.size() && frame.fraction() > 0) {
            List<Point> written = written(strokes.get(frame.finished()).polyline(), frame.fraction());
            g.setColor(CURRENT);
            g.draw(path(written));
            Point tip = written.get(written.size() - 1);
            g.fill(new Ellipse2D.Double(tip.x() - 3, tip.y() - 3, 6, 6));
        }
        g.dispose();
    }

    /** The first {@code fraction} of a line, by length. */
    static List<Point> written(List<Point> line, double fraction) {
        double left = Polylines.length(line) * fraction;
        List<Point> out = new ArrayList<>(List.of(line.get(0)));
        for (int i = 1; i < line.size(); i++) {
            Point a = line.get(i - 1), b = line.get(i);
            double d = Math.hypot(b.x() - a.x(), b.y() - a.y());
            if (d >= left) {
                double f = d == 0 ? 0 : left / d;
                out.add(new Point(a.x() + (b.x() - a.x()) * f, a.y() + (b.y() - a.y()) * f));
                return out;
            }
            out.add(b);
            left -= d;
        }
        return out;
    }

    private static Path2D path(List<Point> line) {
        Path2D path = new Path2D.Double();
        path.moveTo(line.get(0).x(), line.get(0).y());
        line.stream().skip(1).forEach(p -> path.lineTo(p.x(), p.y()));
        return path;
    }
}
