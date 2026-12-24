package burpshot;

import javax.swing.*;
import java.awt.*;
import java.awt.event.HierarchyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.util.concurrent.ExecutionException;

/**
 * Shows one screenshot scaled to fit, at most at its native density. The full image is read off the EDT,
 * and only while the pane is on screen; until then the thumbnail stands in at the same size and position.
 * The downscaled copy is cached per size, so repaints are cheap. EDT only.
 */
final class PreviewPane extends JComponent {

    private static final int PAD = 12;

    private final Runnable onMissing;
    private Shot shot;
    private BufferedImage image;
    private BufferedImage scaled;
    private Dimension scaledFor;
    private SwingWorker<BufferedImage, Void> loader;
    private boolean pending;
    private String message = "还没有截图";
    private final Timer rescale = new Timer(120, e -> rebuildScaled());

    /** {@code onMissing} runs when the shown file has disappeared from disk; {@code onOpen} on double-click. */
    PreviewPane(Runnable onMissing, Runnable onOpen) {
        this.onMissing = onMissing;
        rescale.setRepeats(false);
        setOpaque(true);

        addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && isShowing() && pending) {
                load();
            }
        });
        addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e) && shot != null) {
                    onOpen.run();
                }
            }
        });
    }

    /** Shows {@code s}, or the empty state for {@code null}. Showing the file already on screen is a no-op. */
    void show(Shot s) {
        if (s != null && s.sameAs(shot) && (image != null || loader != null || pending)) {
            return;
        }
        if (loader != null) {
            loader.cancel(false);
            loader = null;
        }
        shot = s;
        image = null;
        scaled = null;
        scaledFor = null;
        pending = false;
        message = s == null ? "还没有截图" : null;
        if (s != null) {
            if (isShowing()) {
                load();
            } else {
                pending = true;
            }
        }
        repaint();
    }

    private void load() {
        pending = false;
        Shot target = shot;
        loader = new SwingWorker<>() {
            @Override
            protected BufferedImage doInBackground() throws Exception {
                if (!Files.exists(target.file())) {
                    throw new NoSuchFileException(target.file().toString());
                }
                return ShotStore.read(target.file());
            }

            @Override
            protected void done() {
                if (target != shot || isCancelled()) {
                    return;
                }
                loader = null;
                try {
                    image = get();
                    rebuildScaled();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof NoSuchFileException) {
                        message = "文件已不存在";
                        onMissing.run();
                    } else {
                        message = "无法读取: " + e.getCause().getMessage();
                    }
                }
                repaint();
            }
        };
        loader.execute();
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setColor(background());
            g2.fillRect(0, 0, getWidth(), getHeight());
            Rectangle r = shot == null ? null : target();
            if (r != null) {
                BufferedImage src = image;
                if (src != null && scaled != null && scaledFor != null && scaledFor.equals(deviceSize(r))) {
                    src = scaled;
                } else if (src != null) {
                    rescale.restart();
                } else if (Renderer.isWhole(shot.thumbnail(), shot.width(), shot.height())) {
                    src = shot.thumbnail();
                } else {
                    src = null; // a cut-down thumbnail would be stretched; wait for the full image
                }
                if (src != null) {
                    g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g2.drawImage(src, r.x, r.y, r.width, r.height, null);
                    g2.setColor(UIManager.getColor("Separator.foreground"));
                    g2.drawRect(r.x - 1, r.y - 1, r.width + 1, r.height + 1);
                } else if (message == null) {
                    paintMessage(g2, "加载中…");
                }
            }
            if (message != null) {
                paintMessage(g2, message);
            }
        } finally {
            g2.dispose();
        }
    }

    /** Where the image goes, in logical pixels: fitted to the pane, never larger than its native size. */
    private Rectangle target() {
        Insets in = getInsets();
        int aw = getWidth() - in.left - in.right - 2 * PAD;
        int ah = getHeight() - in.top - in.bottom - 2 * PAD;
        if (aw <= 0 || ah <= 0 || shot.width() <= 0 || shot.height() <= 0) {
            return null;
        }
        double s = Math.min(Math.min((double) aw / shot.width(), (double) ah / shot.height()), 1.0 / Renderer.displayScale(this));
        int w = Math.max(1, (int) Math.round(shot.width() * s));
        int h = Math.max(1, (int) Math.round(shot.height() * s));
        return new Rectangle(in.left + PAD + (aw - w) / 2, in.top + PAD + (ah - h) / 2, w, h);
    }

    private Dimension deviceSize(Rectangle r) {
        double ds = Renderer.displayScale(this);
        return new Dimension((int) Math.round(r.width * ds), (int) Math.round(r.height * ds));
    }

    private void rebuildScaled() {
        if (image == null || shot == null) {
            return;
        }
        Rectangle r = target();
        if (r == null) {
            return;
        }
        Dimension d = deviceSize(r);
        scaled = Renderer.fit(image, d.width, d.height);
        scaledFor = d;
        repaint();
    }

    private void paintMessage(Graphics2D g, String text) {
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(UIManager.getFont("Label.font"));
        FontMetrics fm = g.getFontMetrics();
        int w = fm.stringWidth(text);
        int x = (getWidth() - w) / 2;
        int y = (getHeight() - fm.getHeight()) / 2;
        if (shot != null) {
            g.setColor(new Color(0, 0, 0, 150));
            g.fillRoundRect(x - 12, y - 6, w + 24, fm.getHeight() + 12, 10, 10);
            g.setColor(Color.WHITE);
        } else {
            g.setColor(UIManager.getColor("Label.disabledForeground"));
        }
        g.drawString(text, x, y + fm.getAscent());
    }

    private static Color background() {
        Color c = UIManager.getColor("List.background");
        return c != null ? c : Color.WHITE;
    }
}
