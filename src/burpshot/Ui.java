package burpshot;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.util.Locale;

/** Small Swing helpers shared by the BurpShot panels. */
final class Ui {

    private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    static final boolean MAC = OS.contains("mac");
    static final boolean WINDOWS = OS.startsWith("windows");
    static final boolean LINUX = !MAC && !WINDOWS;

    private Ui() {
    }

    static JLabel hint(String text) {
        JLabel l = new JLabel(text);
        l.setForeground(UIManager.getColor("Label.disabledForeground"));
        l.setFont(l.getFont().deriveFont(l.getFont().getSize2D() - 1f));
        return l;
    }

    static JPanel row(Component... components) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        for (Component c : components) {
            p.add(c);
        }
        return p;
    }

    /** Wraps a component so BoxLayout and GridBagLayout leave it at its preferred width, left-aligned. */
    static JComponent left(Component c) {
        JPanel p = new JPanel(new BorderLayout());
        p.add(c, BorderLayout.WEST);
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        return p;
    }

    static JMenuItem item(String text, Runnable action) {
        JMenuItem mi = new JMenuItem(text);
        mi.addActionListener(e -> action.run());
        return mi;
    }

    static Action action(Runnable r) {
        return new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                r.run();
            }
        };
    }

    /** "废纸篓" on macOS, "回收站" on Windows and Linux. */
    static String trashName() {
        return MAC ? "废纸篓" : "回收站";
    }

    /** Finder / 资源管理器 / 文件管理器, for button labels. */
    static String fileManagerName() {
        return MAC ? "访达" : WINDOWS ? "资源管理器" : "文件管理器";
    }

    /** Ctrl on Windows and Linux, Cmd on macOS, for shortcut hints. */
    static String shortcutKey() {
        return MAC ? "Cmd" : "Ctrl";
    }

    static void warn(Component parent, String message) {
        JOptionPane.showMessageDialog(parent, message, "BurpShot", JOptionPane.WARNING_MESSAGE);
    }
}
