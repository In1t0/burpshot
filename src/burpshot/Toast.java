package burpshot;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;

/**
 * A transient notice drawn on the popup layer of the Burp window itself, instead of a separate
 * always-on-top window. EDT only.
 */
final class Toast {

    private static final int MARGIN = 20;
    private static final int VISIBLE_MS = 2600;

    private static JComponent current;
    private static Timer timer;

    private Toast() {
    }

    static void show(Component anchor, String message, boolean error, Runnable onClick) {
        dismiss();
        JRootPane root = anchor == null ? null : SwingUtilities.getRootPane(anchor);
        if (root == null) {
            return;
        }
        JLayeredPane layer = root.getLayeredPane();
        Color fill = error ? new Color(176, 42, 42, 235) : new Color(32, 32, 32, 230);

        JLabel label = new JLabel(message) {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setColor(fill);
                    g2.fillRoundRect(0, 0, getWidth(), getHeight(), 12, 12);
                } finally {
                    g2.dispose();
                }
                super.paintComponent(g);
            }
        };
        label.setOpaque(false);
        label.setForeground(Color.WHITE);
        label.setBorder(BorderFactory.createEmptyBorder(9, 16, 9, 16));
        if (onClick != null) {
            label.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            label.setToolTipText("点击打开");
            label.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    dismiss();
                    onClick.run();
                }
            });
        }

        Dimension size = label.getPreferredSize();
        label.setBounds(Math.max(0, layer.getWidth() - size.width - MARGIN),
                Math.max(0, layer.getHeight() - size.height - MARGIN),
                size.width, size.height);
        layer.add(label, JLayeredPane.POPUP_LAYER);
        label.repaint();

        current = label;
        timer = new Timer(VISIBLE_MS, e -> dismiss());
        timer.setRepeats(false);
        timer.start();
    }

    static void dismiss() {
        if (timer != null) {
            timer.stop();
            timer = null;
        }
        if (current != null) {
            Container parent = current.getParent();
            if (parent != null) {
                Rectangle bounds = current.getBounds();
                parent.remove(current);
                parent.repaint(bounds.x, bounds.y, bounds.width, bounds.height);
            }
            current = null;
        }
    }
}
