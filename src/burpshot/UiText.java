package burpshot;

import javax.swing.*;
import javax.swing.text.BadLocationException;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.awt.geom.Rectangle2D;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Locates text inside a captured Swing region, so redaction and highlights on window screenshots can be
 * given as text instead of pixel coordinates. EDT only.
 */
final class UiText {

    private static final int MAX_CHARS_PER_RANGE = 20_000;

    private UiText() {
    }

    /** Text components inside {@code region} that are currently on screen (hidden tabs are skipped). */
    static List<JTextComponent> visibleTextComponents(Component region) {
        return textComponents(region, true);
    }

    /** Text components in an offscreen component tree, including components that are not showing. */
    static List<JTextComponent> textComponents(Component region) {
        return textComponents(region, false);
    }

    private static List<JTextComponent> textComponents(Component region, boolean requireShowing) {
        List<JTextComponent> out = new ArrayList<>();
        Deque<Component> queue = new ArrayDeque<>();
        queue.add(region);
        while (!queue.isEmpty()) {
            Component c = queue.poll();
            if (requireShowing && !c.isShowing()) {
                continue;
            }
            if (c instanceof JTextComponent t) {
                if (t.getWidth() > 0 && t.getHeight() > 0) {
                    out.add(t);
                }
            } else if (c instanceof Container k) {
                for (Component child : k.getComponents()) {
                    queue.add(child);
                }
            }
        }
        return out;
    }

    /**
     * Pixel rectangles of {@code range} in the image of {@code region} rendered at {@code scale}, one per
     * visual row and clipped to what is scrolled into view.
     */
    static List<Rectangle> rects(JTextComponent c, Matchers.Range range, Component region, double scale) {
        List<Rectangle> out = new ArrayList<>();
        String text = c.getText();
        int end = Math.min(range.end(), Math.min(text.length(), range.start() + MAX_CHARS_PER_RANGE));
        Rectangle visible = c.getVisibleRect();
        FontMetrics fm = c.getFontMetrics(c.getFont());
        Rectangle2D row = null;
        try {
            for (int i = range.start(); i < end; i++) {
                char ch = text.charAt(i);
                if (ch == '\n' || ch == '\r') {
                    row = flush(out, row, c, visible, region, scale);
                    continue;
                }
                Rectangle2D a = c.modelToView2D(i);
                if (a == null) {
                    continue;
                }
                Rectangle2D b = c.modelToView2D(i + 1);
                double x2 = b != null && b.getY() == a.getY() && b.getX() > a.getX() ? b.getX() : a.getX() + fm.charWidth(ch);
                Rectangle2D cell = new Rectangle2D.Double(a.getX(), a.getY(), x2 - a.getX(), a.getHeight());
                if (row != null && row.getY() == cell.getY()) {
                    row.add(cell);
                } else {
                    row = flush(out, row, c, visible, region, scale);
                    row = cell;
                }
            }
        } catch (BadLocationException e) {
            // the document changed while we were reading it; keep what we have
        }
        flush(out, row, c, visible, region, scale);
        return out;
    }

    private static Rectangle2D flush(List<Rectangle> out, Rectangle2D row, JTextComponent c, Rectangle visible,
                                     Component region, double scale) {
        if (row == null) {
            return null;
        }
        Rectangle r = row.getBounds().intersection(visible);
        if (!r.isEmpty()) {
            Rectangle inRegion = SwingUtilities.convertRectangle(c, r, region);
            int x = (int) Math.floor(inRegion.x * scale);
            int y = (int) Math.floor(inRegion.y * scale);
            int w = (int) Math.ceil((inRegion.x + inRegion.width) * scale) - x;
            int h = (int) Math.ceil((inRegion.y + inRegion.height) * scale) - y;
            out.add(new Rectangle(x, y, w, h));
        }
        return null;
    }
}
