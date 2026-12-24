package burpshot;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;
import burp.api.montoya.ui.contextmenu.ContextMenuEvent;
import burp.api.montoya.ui.contextmenu.ContextMenuItemsProvider;
import burp.api.montoya.ui.hotkey.HotKey;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.image.BufferedImage;
import java.io.File;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * BurpShot - render the current Burp Swing window to a PNG from inside the Burp JVM.
 * No OS screen-recording or accessibility permission needed: components are painted
 * into a BufferedImage with printAll().
 */
public class BurpShotExt implements BurpExtension {
    private MontoyaApi api;
    private File outDir;
    private JLabel statusLabel;
    private volatile String lastSaved = "";

    @Override
    public void initialize(MontoyaApi api) {
        this.api = api;
        try {
            api.extension().setName("BurpShot");
        } catch (Throwable ignored) {
        }

        File home = new File(System.getProperty("user.home"));
        File desktop = new File(home, "Desktop");
        File base = desktop.isDirectory() ? desktop : home;
        outDir = new File(base, "burp_shot");
        if (!outDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
        }

        // 1) right-click menu (Repeater / Proxy / message viewers ...)
        try {
            api.userInterface().registerContextMenuItemsProvider(new ContextMenuItemsProvider() {
                @Override
                public List<Component> provideMenuItems(ContextMenuEvent event) {
                    List<Component> items = new ArrayList<>();
                    JMenuItem mi = new JMenuItem("BurpShot - 截图当前窗口 (PNG)");
                    mi.addActionListener(e -> doCapture(windowFromEvent(event), null));
                    items.add(mi);
                    return items;
                }
            });
        } catch (Throwable t) {
            safeLogError("context menu register failed: " + t);
        }

        // 2) suite tab with buttons
        try {
            api.userInterface().registerSuiteTab("BurpShot", buildPanel());
        } catch (Throwable t) {
            safeLogError("suite tab register failed: " + t);
        }

        // 3) global hotkey Ctrl+Alt+S
        try {
            api.userInterface().registerHotKeyHandler(
                    HotKey.hotKey("BurpShot Screenshot", "Ctrl+Alt+S"),
                    e -> SwingUtilities.invokeLater(() -> doCapture(null, null)));
        } catch (Throwable t) {
            safeLogError("hotkey register failed: " + t);
        }

        safeLog("BurpShot loaded. Output dir: " + outDir.getAbsolutePath());
    }

    private JPanel buildPanel() {
        JPanel root = new JPanel(new BorderLayout(10, 10));
        root.setBorder(BorderFactory.createEmptyBorder(18, 18, 18, 18));

        JLabel title = new JLabel("BurpShot - 在 Burp 内部截图");
        title.setFont(title.getFont().deriveFont(Font.BOLD, 16f));
        root.add(title, BorderLayout.NORTH);

        JPanel center = new JPanel(new BorderLayout(8, 8));

        JTextArea help = new JTextArea(
                "把 Burp 当前窗口（Repeater 等）直接渲染为 PNG，不依赖系统录屏/辅助功能权限。\n\n"
                        + "使用方式：\n"
                        + "  1) 点击下方按钮「截图当前窗口」\n"
                        + "  2) 在 Repeater 请求/响应区右键 →「BurpShot - 截图当前窗口 (PNG)」\n"
                        + "  3) 热键 Ctrl+Alt+S（需窗口在前台）\n\n"
                        + "图片自动保存到输出目录，路径会复制到剪贴板。");
        help.setEditable(false);
        help.setOpaque(false);
        help.setLineWrap(true);
        help.setWrapStyleWord(true);
        center.add(help, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        JButton shot = new JButton("截图当前窗口");
        shot.addActionListener(e -> doCapture(null, null));
        buttons.add(shot);

        JButton open = new JButton("打开输出目录");
        open.addActionListener(e -> {
            try {
                Desktop.getDesktop().open(outDir);
            } catch (Throwable t) {
                JOptionPane.showMessageDialog(root, outDir.getAbsolutePath(), "输出目录", JOptionPane.INFORMATION_MESSAGE);
            }
        });
        buttons.add(open);
        center.add(buttons, BorderLayout.SOUTH);
        root.add(center, BorderLayout.CENTER);

        statusLabel = new JLabel("输出目录: " + outDir.getAbsolutePath());
        root.add(statusLabel, BorderLayout.SOUTH);
        try {
            api.userInterface().applyThemeToComponent(root);
        } catch (Throwable ignored) {
        }
        return root;
    }

    private Window windowFromEvent(ContextMenuEvent event) {
        try {
            if (event != null && event.inputEvent() != null) {
                Object src = event.inputEvent().getSource();
                if (src instanceof Component) {
                    Window w = SwingUtilities.getWindowAncestor((Component) src);
                    if (w != null && !(w instanceof JWindow)) {
                        return w;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void doCapture(Window preferred, String name) {
        Runnable task = () -> {
            try {
                Window w = preferred;
                if (w instanceof JWindow) {
                    w = null;
                }
                if (w == null) {
                    w = KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
                }
                if (w instanceof JWindow) {
                    w = null;
                }
                if (w == null) {
                    Frame suite = api.userInterface().swingUtils().suiteFrame();
                    w = suite;
                }
                if (w == null || w.getWidth() <= 0 || w.getHeight() <= 0) {
                    safeLogError("no capturable window");
                    toast("BurpShot: 没找到可截图的 Burp 窗口");
                    return;
                }
                BufferedImage img = renderWindow(w);
                if (img == null) {
                    toast("BurpShot: 渲染失败");
                    return;
                }
                String fn = (name != null && !name.isBlank())
                        ? name
                        : "burp_shot_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"));
                if (!fn.toLowerCase().endsWith(".png")) {
                    fn = fn + ".png";
                }
                File out = new File(outDir, fn);
                if (out.exists() && name != null) {
                    out = new File(outDir, fn.replaceFirst("\\.png$", "_" + System.currentTimeMillis() + ".png"));
                }
                ImageIO.write(img, "png", out);
                lastSaved = out.getAbsolutePath();
                try {
                    Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(lastSaved), null);
                } catch (Throwable ignored) {
                }
                if (statusLabel != null) {
                    statusLabel.setText("最后保存: " + lastSaved + "   (" + img.getWidth() + "x" + img.getHeight() + ")");
                }
                toast("BurpShot 已保存: " + out.getName() + "（路径已复制）");
                safeLog("saved: " + lastSaved + " (" + img.getWidth() + "x" + img.getHeight() + ")");
            } catch (Throwable t) {
                safeLogError("capture failed: " + t);
                toast("BurpShot 失败: " + t.getMessage());
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            task.run();
        } else {
            SwingUtilities.invokeLater(task);
        }
    }

    private BufferedImage renderWindow(Window w) {
        int wd = w.getWidth();
        int ht = w.getHeight();
        if (wd <= 0 || ht <= 0) {
            return null;
        }
        double scale = 2.0;
        int iw = (int) Math.ceil(wd * scale);
        int ih = (int) Math.ceil(ht * scale);
        BufferedImage img = new BufferedImage(iw, ih, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(245, 245, 245));
            g.fillRect(0, 0, iw, ih);
            g.scale(scale, scale);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            if (w instanceof RootPaneContainer) {
                JRootPane rp = ((RootPaneContainer) w).getRootPane();
                if (rp != null) {
                    rp.printAll(g);
                    return img;
                }
            }
            w.printAll(g);
        } finally {
            g.dispose();
        }
        return img;
    }

    private void toast(String msg) {
        try {
            JWindow win = new JWindow();
            JLabel label = new JLabel(" " + msg + " ");
            label.setOpaque(true);
            label.setBackground(new Color(30, 30, 30));
            label.setForeground(Color.WHITE);
            label.setBorder(BorderFactory.createEmptyBorder(10, 16, 10, 16));
            win.getContentPane().add(label);
            win.pack();
            win.setFocusableWindowState(false);
            win.setAlwaysOnTop(true);
            Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
            win.setLocation(Math.max(0, screen.width - win.getWidth() - 24), Math.max(0, screen.height - win.getHeight() - 90));
            win.setVisible(true);
            new Timer(2600, e -> win.dispose()).start();
        } catch (Throwable ignored) {
        }
    }

    private void safeLog(String s) {
        try {
            api.logging().logToOutput("[BurpShot] " + s);
        } catch (Throwable ignored) {
        }
    }

    private void safeLogError(String s) {
        try {
            api.logging().logToError("[BurpShot] " + s);
        } catch (Throwable ignored) {
        }
    }
}
