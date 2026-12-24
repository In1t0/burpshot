package burpshot;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.Map;

/** Paints Swing components into offscreen images. Must be called on the EDT. */
final class Renderer {

    /** Thumbnail tile size in logical pixels. */
    static final int THUMB_WIDTH = 180;
    static final int THUMB_HEIGHT = 112;
    /** Thumbnails are stored at this density so they stay sharp on Retina displays. */
    static final int THUMB_SCALE = 2;

    /** Upper bound for one capture (~160 MB as INT_RGB); larger requests are scaled down. */
    private static final long MAX_PIXELS = 40_000_000L;

    private Renderer() {
    }

    /** Device scale of the screen the component is on, e.g. 2.0 on Retina displays. */
    static double displayScale(Component c) {
        GraphicsConfiguration gc = c.getGraphicsConfiguration();
        if (gc == null) {
            gc = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration();
        }
        return Math.max(1.0, gc.getDefaultTransform().getScaleX());
    }

    static BufferedImage render(Component c, double scale) {
        int w = c.getWidth();
        int h = c.getHeight();
        scale = Math.min(scale, Math.sqrt(MAX_PIXELS / ((double) w * h)));
        int iw = Math.max(1, (int) Math.ceil(w * scale));
        int ih = Math.max(1, (int) Math.ceil(h * scale));

        BufferedImage img = new BufferedImage(iw, ih, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(opaqueBackground(c));
            g.fillRect(0, 0, iw, ih);
            g.scale(scale, scale);
            Object desktopHints = Toolkit.getDefaultToolkit().getDesktopProperty("awt.font.desktophints");
            if (desktopHints instanceof Map<?, ?> hints) {
                g.addRenderingHints(hints);
            }
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            c.printAll(g);
        } finally {
            g.dispose();
        }
        return img;
    }

    /**
     * A thumbnail at {@link #THUMB_SCALE}x. Very tall or very wide images are cut to their top-left part
     * first, so the tile shows a readable start of the image instead of a thin strip.
     */
    static BufferedImage thumbnail(BufferedImage src) {
        double tile = (double) THUMB_WIDTH / THUMB_HEIGHT;
        int w = src.getWidth();
        int h = src.getHeight();
        if ((double) w / h > tile * 2) {
            w = (int) Math.round(h * tile * 2);
        } else if ((double) w / h < tile / 2) {
            h = (int) Math.round(w / (tile / 2));
        }
        BufferedImage region = w == src.getWidth() && h == src.getHeight() ? src : src.getSubimage(0, 0, w, h);
        BufferedImage fitted = fit(region, THUMB_WIDTH * THUMB_SCALE, THUMB_HEIGHT * THUMB_SCALE);
        // 3 bytes per pixel instead of 4: a list of a hundred thumbnails stays around 25 MB.
        BufferedImage out = new BufferedImage(fitted.getWidth(), fitted.getHeight(), BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = out.createGraphics();
        g.drawImage(fitted, 0, 0, null);
        g.dispose();
        return out;
    }

    /** Whether a thumbnail shows the whole image (it was not cut by {@link #thumbnail}). */
    static boolean isWhole(BufferedImage thumb, int width, int height) {
        double a = (double) thumb.getWidth() / thumb.getHeight();
        double b = (double) width / height;
        return Math.abs(a - b) / b < 0.03;
    }

    /**
     * Scales down to fit {@code maxW x maxH}, keeping the aspect ratio; smaller images are returned as-is.
     * Downscales by repeated halving, which keeps text legible where a single bilinear step would alias.
     */
    static BufferedImage fit(BufferedImage src, int maxW, int maxH) {
        double s = Math.min(1.0, Math.min((double) maxW / src.getWidth(), (double) maxH / src.getHeight()));
        if (s >= 1.0) {
            return src;
        }
        int tw = Math.max(1, (int) Math.round(src.getWidth() * s));
        int th = Math.max(1, (int) Math.round(src.getHeight() * s));
        BufferedImage cur = src;
        int cw = src.getWidth();
        int ch = src.getHeight();
        while (cw / 2 >= tw && ch / 2 >= th) {
            cw /= 2;
            ch /= 2;
            cur = resize(cur, cw, ch);
        }
        return cw == tw && ch == th ? cur : resize(cur, tw, th);
    }

    private static BufferedImage resize(BufferedImage src, int w, int h) {
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(src, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return dst;
    }

    private static Color opaqueBackground(Component c) {
        for (Component cur = c; cur != null; cur = cur.getParent()) {
            if (cur.isOpaque() && cur.getBackground() != null) {
                return cur.getBackground();
            }
        }
        return c.getBackground() != null ? c.getBackground() : Color.WHITE;
    }
}
