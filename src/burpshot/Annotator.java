package burpshot;

import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.List;

/** Pixel-level annotation of an existing image: solid redaction, numbered boxes, crop. */
final class Annotator {

    /** {@code number <= 0} draws the box without a badge. */
    record Box(Rectangle rect, int number, Color color) {
    }

    static final Color REDACT = new Color(0x24292F);

    private Annotator() {
    }

    /**
     * Redactions are drawn first and slightly enlarged so anti-aliased glyph edges are covered too.
     * Coordinates are in pixels of {@code src}; {@code crop} is applied last.
     */
    static BufferedImage apply(BufferedImage src, List<Rectangle> redact, List<Box> boxes, Rectangle crop, double unit)
            throws ToolException {
        BufferedImage img = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            Decor.hints(g);
            g.drawImage(src, 0, 0, null);
            int grow = (int) Math.ceil(unit);
            g.setColor(REDACT);
            for (Rectangle r : redact) {
                g.fillRect(r.x - grow, r.y - grow, r.width + 2 * grow, r.height + 2 * grow);
            }
            double m = 3 * unit;
            double arc = 6 * unit;
            g.setStroke(new BasicStroke((float) (2 * unit)));
            for (Box b : boxes) {
                g.setColor(b.color());
                g.draw(new RoundRectangle2D.Double(b.rect().x - m, b.rect().y - m,
                        b.rect().width + 2 * m, b.rect().height + 2 * m, arc, arc));
            }
            double d = 20 * unit;
            for (Box b : boxes) {
                if (b.number() > 0) {
                    double cx = clamp(b.rect().x - m, d / 2 + 1, img.getWidth() - d / 2 - 1);
                    double cy = clamp(b.rect().y - m, d / 2 + 1, img.getHeight() - d / 2 - 1);
                    Decor.badge(g, cx, cy, d, b.number(), b.color(), unit);
                }
            }
        } finally {
            g.dispose();
        }
        if (crop == null) {
            return img;
        }
        Rectangle c = crop.intersection(new Rectangle(0, 0, img.getWidth(), img.getHeight()));
        if (c.isEmpty()) {
            throw new ToolException("crop " + crop + " is outside the " + img.getWidth() + "x" + img.getHeight() + " image");
        }
        BufferedImage out = new BufferedImage(c.width, c.height, BufferedImage.TYPE_INT_RGB);
        Graphics2D cg = out.createGraphics();
        cg.drawImage(img, -c.x, -c.y, null);
        cg.dispose();
        return out;
    }

    /** Annotation size for an image of unknown origin: Retina-sized captures get 2x strokes. */
    static double unitFor(BufferedImage img) {
        return img.getWidth() >= 1600 ? 2.0 : 1.0;
    }

    private static double clamp(double v, double lo, double hi) {
        return hi < lo ? lo : Math.max(lo, Math.min(hi, v));
    }
}
