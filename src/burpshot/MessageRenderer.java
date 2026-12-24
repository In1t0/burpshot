package burpshot;

import java.awt.*;
import java.awt.font.FontRenderContext;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Draws HTTP messages as an image in the style of Burp's message editor: line numbers, monospace text,
 * header names coloured. Redacted characters are never drawn; a solid block takes their place.
 * Works off the EDT.
 */
final class MessageRenderer {

    /** Ranges with the same {@code group} share one badge, drawn on the first visible range. */
    record Mark(Matchers.Range range, int group, int number, Color color) {
    }

    /** {@code lines} selects 0-based logical lines to show; {@code null} shows all, up to {@code maxLines}. */
    record Pane(String title, String subtitle, String text, List<Matchers.Range> redact, List<Mark> marks,
                BitSet lines, int maxLines) {
    }

    record Style(Font font, boolean dark, int wrapColumns, double scale) {
    }

    /** {@code hiddenGroups} holds mark groups with no range inside the rendered lines. */
    record Result(BufferedImage image, Set<Integer> hiddenGroups) {
    }

    private static final int MAX_ROWS_PER_LINE = 8;
    private static final int PAD = 10;
    private static final int GAP = 14;
    private static final int HEADER_H = 30;

    private enum RowKind { TEXT, OMITTED }

    /** One visual row. For TEXT rows, {@code [start, end)} indexes the pane text; {@code lineNo} is 1-based or 0 for a continuation. */
    private record Row(RowKind kind, int lineNo, int start, int end, int omitted, boolean clipped) {
    }

    private record Laid(Pane pane, List<Row> rows, int width, int height, int gutter) {
    }

    private final Style style;
    private final Palette palette;
    private final Font font;
    private final Font fallback;
    private final Font bold;
    private final Font small;
    private final FontMetrics fm;
    private final FontRenderContext frc;
    private final Map<Integer, Float> advances = new HashMap<>();
    private final int lineH;
    private final float spaceW;

    MessageRenderer(Style style) {
        this.style = style;
        this.palette = style.dark() ? Palette.DARK : Palette.LIGHT;
        this.font = style.font();
        this.fallback = new Font(Font.MONOSPACED, Font.PLAIN, font.getSize());
        this.bold = new Font(Font.SANS_SERIF, Font.BOLD, font.getSize() + 1);
        this.small = new Font(Font.SANS_SERIF, Font.PLAIN, Math.max(10, font.getSize() - 1));
        Graphics2D g = Decor.scratch();
        this.fm = g.getFontMetrics(font);
        this.frc = g.getFontRenderContext();
        int fallbackH = g.getFontMetrics(fallback).getHeight();
        g.dispose();
        this.lineH = Math.max(fm.getHeight(), fallbackH) + 2;
        this.spaceW = Math.max(1f, measure(' '));
    }

    /** Panes are placed left to right when {@code sideBySide}, otherwise top to bottom. */
    Result render(List<Pane> panes, boolean sideBySide) {
        List<Laid> laid = new ArrayList<>();
        for (Pane p : panes) {
            laid.add(layout(p));
        }
        int w;
        int h;
        if (sideBySide) {
            w = GAP * (laid.size() + 1) + laid.stream().mapToInt(Laid::width).sum();
            h = 2 * GAP + laid.stream().mapToInt(Laid::height).max().orElse(0);
        } else {
            int maxW = laid.stream().mapToInt(Laid::width).max().orElse(0);
            laid.replaceAll(l -> new Laid(l.pane(), l.rows(), maxW, l.height(), l.gutter()));
            w = 2 * GAP + maxW;
            h = GAP * (laid.size() + 1) + laid.stream().mapToInt(Laid::height).sum();
        }
        double scale = style.scale();
        BufferedImage img = new BufferedImage((int) Math.ceil(w * scale), (int) Math.ceil(h * scale), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        Set<Integer> hidden = new LinkedHashSet<>();
        try {
            Decor.hints(g);
            g.scale(scale, scale);
            g.setColor(palette.canvas);
            g.fillRect(0, 0, w, h);
            int x = GAP;
            int y = GAP;
            int tallest = laid.stream().mapToInt(Laid::height).max().orElse(0);
            Set<Integer> visible = new LinkedHashSet<>();
            for (Laid l : laid) {
                int ph = sideBySide ? tallest : l.height();
                paintPane(g, l, x, y, l.width(), ph, hidden, visible);
                if (sideBySide) {
                    x += l.width() + GAP;
                } else {
                    y += l.height() + GAP;
                }
            }
            hidden.removeAll(visible);
        } finally {
            g.dispose();
        }
        return new Result(img, hidden);
    }

    // ---- layout -------------------------------------------------------------------------------

    private Laid layout(Pane pane) {
        String text = pane.text();
        List<int[]> lines = Matchers.lineSpans(text);
        // A trailing newline produces an empty last line that Burp does not number.
        if (lines.size() > 1 && lines.get(lines.size() - 1)[0] == text.length()) {
            lines = lines.subList(0, lines.size() - 1);
        }
        BitSet show = pane.lines() != null ? pane.lines() : allLines(lines.size());
        float wrapPx = Math.max(20, style.wrapColumns()) * spaceW;

        List<Row> rows = new ArrayList<>();
        int shown = 0;
        int lastShown = -1;
        float maxRowW = 0;
        for (int i = show.nextSetBit(0); i >= 0 && i < lines.size(); i = show.nextSetBit(i + 1)) {
            if (shown >= pane.maxLines()) {
                int remaining = show.get(i, lines.size()).cardinality();
                rows.add(new Row(RowKind.OMITTED, 0, 0, 0, remaining, false));
                lastShown = lines.size();
                break;
            }
            if (i > lastShown + 1) {
                rows.add(new Row(RowKind.OMITTED, 0, 0, 0, i - lastShown - 1, false));
            }
            int[] span = lines.get(i);
            int start = span[0];
            int count = 0;
            do {
                int end = breakAt(text, start, span[1], wrapPx);
                boolean last = count == MAX_ROWS_PER_LINE - 1 && end < span[1];
                rows.add(new Row(RowKind.TEXT, count == 0 ? i + 1 : 0, start, end, 0, last));
                maxRowW = Math.max(maxRowW, advance(text, start, end) + (last ? fm.stringWidth(" …") : 0));
                start = end;
                count++;
            } while (start < span[1] && count < MAX_ROWS_PER_LINE);
            shown++;
            lastShown = i;
        }
        if (lastShown >= 0 && lastShown < lines.size() - 1) {
            rows.add(new Row(RowKind.OMITTED, 0, 0, 0, lines.size() - 1 - lastShown, false));
        }

        int digits = String.valueOf(Math.max(1, lines.size())).length();
        int gutter = PAD + digits * fm.charWidth('0') + PAD;
        Graphics2D g = Decor.scratch();
        int headerW = g.getFontMetrics(bold).stringWidth(pane.title())
                + (pane.subtitle() == null ? 0 : 12 + g.getFontMetrics(small).stringWidth(pane.subtitle())) + 2 * PAD;
        int omittedW = g.getFontMetrics(small).stringWidth("… 省略 000000 行");
        g.dispose();
        int width = Math.max(headerW, gutter + (int) Math.ceil(Math.max(maxRowW, omittedW)) + 2 * PAD);
        width = Math.max(width, 260);
        int height = HEADER_H + PAD + rows.size() * lineH + PAD;
        return new Laid(pane, rows, width, height, gutter);
    }

    private int breakAt(String text, int start, int end, float maxPx) {
        float w = 0;
        int i = start;
        while (i < end) {
            float cw = charAdvance(text, i);
            if (w + cw > maxPx && i > start) {
                break;
            }
            w += cw;
            i += Character.isHighSurrogate(text.charAt(i)) && i + 1 < end ? 2 : 1;
        }
        // Prefer breaking after a delimiter in the last third of the row.
        if (i < end) {
            for (int j = i; j > start + (i - start) * 2 / 3; j--) {
                char c = text.charAt(j - 1);
                if (c == ' ' || c == '&' || c == ',' || c == ';' || c == '/' || c == '=') {
                    return j;
                }
            }
        }
        return i;
    }

    private static BitSet allLines(int n) {
        BitSet b = new BitSet(n);
        b.set(0, n);
        return b;
    }

    // ---- painting -----------------------------------------------------------------------------

    private void paintPane(Graphics2D g, Laid l, int x, int y, int w, int h, Set<Integer> hidden, Set<Integer> visible) {
        Pane pane = l.pane();
        String text = pane.text();
        Shape outline = new RoundRectangle2D.Double(x + 0.5, y + 0.5, w - 1, h - 1, 8, 8);
        g.setColor(palette.pane);
        g.fill(outline);

        // header bar
        Shape clip = g.getClip();
        g.clip(outline);
        g.setColor(palette.header);
        g.fillRect(x, y, w, HEADER_H);
        g.setClip(clip);
        g.setColor(palette.border);
        g.drawLine(x, y + HEADER_H, x + w - 1, y + HEADER_H);
        g.setFont(bold);
        g.setColor(palette.text);
        FontMetrics bfm = g.getFontMetrics();
        int ty = y + (HEADER_H + bfm.getAscent() - bfm.getDescent()) / 2;
        g.drawString(pane.title(), x + PAD, ty);
        if (pane.subtitle() != null) {
            g.setFont(small);
            g.setColor(palette.muted);
            g.drawString(pane.subtitle(), x + PAD + bfm.stringWidth(pane.title()) + 12, ty);
        }

        // gutter
        int top = y + HEADER_H + PAD;
        int textX = x + l.gutter() + PAD;
        g.setColor(palette.gutter);
        g.fillRect(x + 1, y + HEADER_H + 1, l.gutter() - 1, h - HEADER_H - 2);

        Map<Mark, Rectangle> markRects = new IdentityHashMap<>();
        List<Rectangle> redactRects = new ArrayList<>();

        int ry = top;
        int bodyStart = bodyOffset(text);
        for (Row row : l.rows()) {
            if (row.kind() == RowKind.OMITTED) {
                g.setFont(small);
                g.setColor(palette.muted);
                g.drawString("⋯", x + PAD, ry + fm.getAscent());
                g.drawString("… 省略 " + row.omitted() + " 行", textX, ry + fm.getAscent());
                ry += lineH;
                continue;
            }
            if (row.lineNo() > 0) {
                g.setFont(font);
                g.setColor(palette.lineNo);
                String n = String.valueOf(row.lineNo());
                g.drawString(n, x + l.gutter() - PAD - fm.stringWidth(n), ry + fm.getAscent());
            }
            // mark backgrounds under the text
            for (Mark m : pane.marks()) {
                Rectangle r = segment(text, row, m.range(), textX, ry);
                if (r != null) {
                    g.setColor(withAlpha(m.color(), palette == Palette.DARK ? 70 : 45));
                    g.fillRect(r.x, r.y, r.width, r.height);
                    markRects.merge(m, r, Rectangle::union);
                }
            }
            paintText(g, text, row, textX, ry, pane.redact(), bodyStart);
            for (Matchers.Range red : pane.redact()) {
                Rectangle r = segment(text, row, red, textX, ry);
                if (r != null) {
                    redactRects.add(r);
                }
            }
            if (row.clipped()) {
                g.setFont(font);
                g.setColor(palette.muted);
                g.drawString(" …", textX + advance(text, row.start(), row.end()), ry + fm.getAscent());
            }
            ry += lineH;
        }

        g.setColor(palette.redact);
        for (Rectangle r : redactRects) {
            g.fillRect(r.x, r.y + 1, r.width, r.height - 2);
        }
        g.setStroke(new BasicStroke(2f));
        Map<Integer, Rectangle> badgeAt = new LinkedHashMap<>();
        for (Mark m : pane.marks()) {
            Rectangle r = markRects.get(m);
            if (r == null) {
                hidden.add(m.group());
                continue;
            }
            visible.add(m.group());
            g.setColor(m.color());
            g.draw(new RoundRectangle2D.Double(r.x - 3, r.y - 1, r.width + 6, r.height + 2, 6, 6));
            if (m.number() > 0) {
                badgeAt.putIfAbsent(m.group(), r);
            }
        }
        for (Mark m : pane.marks()) {
            Rectangle r = badgeAt.remove(m.group());
            if (r != null) {
                double d = 18;
                double cx = Math.max(x + d / 2 + 2, r.x - 3);
                double cy = Math.max(y + HEADER_H + d / 2 + 2, r.y - 1);
                Decor.badge(g, cx, cy, d, m.number(), m.color(), 1.0);
            }
        }

        g.setStroke(new BasicStroke(1f));
        g.setColor(palette.border);
        g.draw(outline);
    }

    /**
     * Draws a row glyph by glyph at the same positions used for highlight and redaction boxes, so they
     * line up exactly. Redacted characters are skipped.
     */
    private void paintText(Graphics2D g, String text, Row row, int x, int y, List<Matchers.Range> redact, int bodyStart) {
        int baseline = y + fm.getAscent();
        int lineStart = lineStartOf(text, row.start());
        int lineEnd = text.indexOf('\n', lineStart);
        int colon = row.start() < bodyStart ? text.indexOf(':', lineStart) : -1;
        if (colon >= 0 && lineEnd >= 0 && colon > lineEnd) {
            colon = -1;
        }
        boolean requestLine = lineStart == 0 && row.start() < bodyStart;
        float px = x;
        for (int i = row.start(); i < row.end(); ) {
            int cp = text.codePointAt(i);
            float adv = charAdvance(text, i);
            if (!contains(redact, i) && cp != ' ' && cp != '\t') {
                String glyph = display(cp);
                g.setFont(canDisplay(glyph.codePointAt(0)) ? font : fallback);
                g.setColor(colorFor(i, lineStart, colon, requestLine, bodyStart));
                g.drawString(glyph, px, baseline);
            }
            px += adv;
            i += Character.charCount(cp);
        }
    }

    private Color colorFor(int i, int lineStart, int colon, boolean requestLine, int bodyStart) {
        if (i >= bodyStart) {
            return palette.text;
        }
        if (requestLine) {
            return palette.requestLine;
        }
        if (colon > lineStart && i <= colon) {
            return palette.headerName;
        }
        return palette.text;
    }

    /** Pixel rectangle of the part of {@code range} on {@code row}, or {@code null}. */
    private Rectangle segment(String text, Row row, Matchers.Range range, int x, int y) {
        int s = Math.max(range.start(), row.start());
        int e = Math.min(range.end(), row.end());
        if (e <= s) {
            return null;
        }
        int x1 = (int) Math.floor(x + advance(text, row.start(), s));
        int x2 = (int) Math.ceil(x + advance(text, row.start(), e));
        return new Rectangle(x1, y, Math.max(2, x2 - x1), lineH);
    }

    private float advance(String text, int from, int to) {
        float w = 0;
        for (int i = from; i < to; ) {
            w += charAdvance(text, i);
            i += Character.charCount(text.codePointAt(i));
        }
        return w;
    }

    private float charAdvance(String text, int i) {
        int cp = text.codePointAt(i);
        if (cp == '\t') {
            return 4 * spaceW;
        }
        return measure(display(cp).codePointAt(0));
    }

    private float measure(int cp) {
        return advances.computeIfAbsent(cp, c -> {
            Font f = canDisplay(c) ? font : fallback;
            return (float) f.getStringBounds(new String(Character.toChars(c)), frc).getWidth();
        });
    }

    private boolean canDisplay(int cp) {
        return font.canDisplay(cp);
    }

    /** Control characters as a middle dot, tabs as spaces. */
    private static String display(int cp) {
        if (cp == '\t') {
            return "    ";
        }
        if (cp < 0x20 || cp == 0x7F || (cp >= 0x80 && cp < 0xA0)) {
            return "·";
        }
        return new String(Character.toChars(cp));
    }

    private static int lineStartOf(String text, int i) {
        int nl = text.lastIndexOf('\n', i - 1);
        return nl < 0 ? 0 : nl + 1;
    }

    /** Offset of the first body character, or the text length if there is no blank line. */
    static int bodyOffset(String text) {
        int crlf = text.indexOf("\r\n\r\n");
        int lf = text.indexOf("\n\n");
        if (crlf < 0 && lf < 0) {
            return text.length();
        }
        if (crlf >= 0 && (lf < 0 || crlf < lf)) {
            return crlf + 4;
        }
        return lf + 2;
    }

    private static boolean contains(List<Matchers.Range> ranges, int i) {
        for (Matchers.Range r : ranges) {
            if (i >= r.start() && i < r.end()) {
                return true;
            }
        }
        return false;
    }

    private static Color withAlpha(Color c, int alpha) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), alpha);
    }

    private enum Palette {
        LIGHT(new Color(0xF3F4F6), Color.WHITE, new Color(0xF6F8FA), new Color(0xF6F8FA), new Color(0xD0D7DE),
                new Color(0x1F2328), new Color(0x6E7781), new Color(0x8C959F), new Color(0x0550AE),
                new Color(0x8250DF), new Color(0x24292F)),
        DARK(new Color(0x1E1F22), new Color(0x2B2D30), new Color(0x313438), new Color(0x2B2D30), new Color(0x43454A),
                new Color(0xDFE1E5), new Color(0x9DA0A8), new Color(0x6F737A), new Color(0x6CB6FF),
                new Color(0xC6A0F6), new Color(0xB4B8BF));

        final Color canvas;
        final Color pane;
        final Color header;
        final Color gutter;
        final Color border;
        final Color text;
        final Color muted;
        final Color lineNo;
        final Color headerName;
        final Color requestLine;
        final Color redact;

        Palette(Color canvas, Color pane, Color header, Color gutter, Color border, Color text, Color muted,
                Color lineNo, Color headerName, Color requestLine, Color redact) {
            this.canvas = canvas;
            this.pane = pane;
            this.header = header;
            this.gutter = gutter;
            this.border = border;
            this.text = text;
            this.muted = muted;
            this.lineNo = lineNo;
            this.headerName = headerName;
            this.requestLine = requestLine;
            this.redact = redact;
        }
    }
}
