package burpshot;

import java.awt.*;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Frames an image with a title above and numbered notes below, and draws the numbered badges. */
final class Decor {

    record Note(int number, Color color, String text) {
    }

    static final Color RED = new Color(0xE5484D);

    private static final Map<String, Color> NAMED = Map.of(
            "red", RED,
            "orange", new Color(0xF76B15),
            "yellow", new Color(0xD6A100),
            "green", new Color(0x30A46C),
            "blue", new Color(0x0090FF),
            "purple", new Color(0x8E4EC6),
            "pink", new Color(0xD6409F),
            "gray", new Color(0x8B8D98));

    private Decor() {
    }

    static Color color(String name, Color fallback) throws ToolException {
        if (name == null || name.isBlank()) {
            return fallback;
        }
        String n = name.trim().toLowerCase(Locale.ROOT);
        Color c = NAMED.get(n);
        if (c != null) {
            return c;
        }
        if (n.matches("#[0-9a-f]{6}")) {
            return new Color(Integer.parseInt(n.substring(1), 16));
        }
        throw new ToolException("unknown color \"" + name + "\", use " + NAMED.keySet() + " or #RRGGBB");
    }

    /**
     * Adds a title band and a legend of notes. With no title, no notes and {@code margin == false}
     * the image is returned unchanged.
     */
    static BufferedImage frame(BufferedImage body, String title, List<Note> notes, double unit, boolean dark, boolean margin) {
        boolean hasTitle = title != null && !title.isBlank();
        List<Note> shown = notes.stream().filter(n -> n.text() != null && !n.text().isBlank()).toList();
        if (!hasTitle && shown.isEmpty() && !margin) {
            return body;
        }
        Color bg = dark ? new Color(0x1E1F22) : Color.WHITE;
        Color fg = dark ? new Color(0xDFE1E5) : new Color(0x1F2328);
        int pad = (int) Math.round(16 * unit);
        int gap = (int) Math.round(10 * unit);
        Font titleFont = new Font(Font.SANS_SERIF, Font.BOLD, (int) Math.round(17 * unit));
        Font noteFont = new Font(Font.SANS_SERIF, Font.PLAIN, (int) Math.round(14 * unit));

        Graphics2D sg = scratch();
        FontMetrics tfm = sg.getFontMetrics(titleFont);
        FontMetrics nfm = sg.getFontMetrics(noteFont);
        sg.dispose();

        int contentW = Math.max(body.getWidth(), (int) Math.round(320 * unit));
        List<String> titleLines = hasTitle ? wrap(title, tfm, contentW) : List.of();
        int badgeD = (int) Math.round(nfm.getHeight() * 0.92);
        int textX = badgeD + (int) Math.round(8 * unit);
        List<List<String>> noteLines = new ArrayList<>();
        int notesH = 0;
        for (Note n : shown) {
            List<String> lines = wrap(n.text(), nfm, contentW - textX);
            noteLines.add(lines);
            notesH += lines.size() * nfm.getHeight() + (int) Math.round(6 * unit);
        }

        int titleH = hasTitle ? titleLines.size() * tfm.getHeight() + gap : 0;
        int legendH = shown.isEmpty() ? 0 : gap + (int) Math.round(4 * unit) + notesH;
        int width = contentW + 2 * pad;
        int height = pad + titleH + body.getHeight() + legendH + pad;

        BufferedImage out = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            hints(g);
            g.setColor(bg);
            g.fillRect(0, 0, width, height);
            int y = pad;
            g.setFont(titleFont);
            g.setColor(fg);
            for (String line : titleLines) {
                g.drawString(line, pad, y + tfm.getAscent());
                y += tfm.getHeight();
            }
            if (hasTitle) {
                y += gap;
            }
            g.drawImage(body, pad, y, null);
            y += body.getHeight();
            if (!shown.isEmpty()) {
                y += gap + (int) Math.round(4 * unit);
                g.setFont(noteFont);
                for (int i = 0; i < shown.size(); i++) {
                    Note n = shown.get(i);
                    if (n.number() > 0) {
                        badge(g, pad + badgeD / 2.0, y + nfm.getHeight() / 2.0, badgeD, n.number(), n.color(), unit);
                    }
                    g.setFont(noteFont);
                    g.setColor(fg);
                    int ly = y;
                    for (String line : noteLines.get(i)) {
                        g.drawString(line, pad + textX, ly + nfm.getAscent());
                        ly += nfm.getHeight();
                    }
                    y = ly + (int) Math.round(6 * unit);
                }
            }
        } finally {
            g.dispose();
        }
        return out;
    }

    /** A filled circle with a white number, outlined in white so it stays visible on any background. */
    static void badge(Graphics2D g, double cx, double cy, double d, int number, Color color, double unit) {
        Ellipse2D circle = new Ellipse2D.Double(cx - d / 2, cy - d / 2, d, d);
        g.setColor(color);
        g.fill(circle);
        g.setColor(Color.WHITE);
        g.setStroke(new BasicStroke((float) Math.max(1, 1.5 * unit)));
        g.draw(circle);
        String label = String.valueOf(number);
        Font f = new Font(Font.SANS_SERIF, Font.BOLD, (int) Math.round(d * (label.length() > 1 ? 0.5 : 0.6)));
        g.setFont(f);
        FontMetrics fm = g.getFontMetrics();
        g.drawString(label, (float) (cx - fm.stringWidth(label) / 2.0),
                (float) (cy + (fm.getAscent() - fm.getDescent()) / 2.0));
    }

    static void hints(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
    }

    static Graphics2D scratch() {
        Graphics2D g = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics();
        hints(g);
        return g;
    }

    /** Greedy wrap by measured width; breaks at a space when one is near the end of the line. */
    static List<String> wrap(String text, FontMetrics fm, int maxWidth) {
        List<String> out = new ArrayList<>();
        for (String para : text.split("\n", -1)) {
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < para.length(); ) {
                int cp = para.codePointAt(i);
                String ch = new String(Character.toChars(cp));
                if (line.length() > 0 && fm.stringWidth(line + ch) > maxWidth) {
                    int space = line.lastIndexOf(" ");
                    if (space > line.length() / 2) {
                        out.add(line.substring(0, space));
                        line.delete(0, space + 1);
                    } else {
                        out.add(line.toString());
                        line.setLength(0);
                    }
                }
                line.append(ch);
                i += Character.charCount(cp);
            }
            out.add(line.toString());
        }
        return out;
    }
}
