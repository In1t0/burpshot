package burpshot;

import javax.swing.*;
import javax.swing.border.TitledBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.io.File;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;

/**
 * The settings page. Every control writes to {@link Settings} as soon as it changes, except the hot key
 * and the MCP port, which need to be accepted first.
 */
final class SettingsPanel extends JPanel {

    private final Settings settings;
    private final CaptureService capture;
    private final ShotStore store;
    private final ImageOpener opener;
    private final HotKeyBinding hotKey;
    private final McpControl mcp;
    private final Runnable outputDirChanged;

    private final JTextField outputDir = new JTextField();
    private final JTextField filePattern = new JTextField();
    private final JLabel filePreview = Ui.hint("");
    private final JComboBox<Settings.ClipboardMode> clipboard = new JComboBox<>(Settings.ClipboardMode.values());
    private final JComboBox<Settings.OpenWith> openWith = new JComboBox<>(Settings.OpenWith.values());
    private final JTextField openApp = new JTextField();
    private final JButton chooseApp = new JButton("选择…");
    private final JTextField openCommand = new JTextField();
    private final JLabel openHint = Ui.hint(" ");
    private final JComboBox<String> scale = new JComboBox<>(new String[]{"跟随屏幕", "1x", "2x", "3x"});
    private final JSpinner delay = new JSpinner(new SpinnerNumberModel(3, 1, 30, 1));
    private final JCheckBox showToast = new JCheckBox("截图后在 Burp 窗口右下角显示提示");
    private final JComboBox<Settings.Target> hotKeyTarget = new JComboBox<>(Settings.Target.values());
    private final JTextField hotKeyField = new JTextField(14);
    private final JLabel hotKeyStatus = Ui.hint("");
    private final JCheckBox mcpEnabled = new JCheckBox("启用 MCP 服务（仅监听 127.0.0.1）");
    private final JSpinner mcpPort = new JSpinner(new SpinnerNumberModel(Settings.DEFAULT_MCP_PORT, 1024, 65535, 1));
    private final JLabel mcpStatus = Ui.hint("");
    private final JTextArea mcpCommand = new JTextArea(3, 40);

    private JComponent appRow;
    private JComponent commandRow;
    private JLabel appLabel;
    private JLabel commandLabel;

    SettingsPanel(Settings settings, CaptureService capture, ShotStore store, ImageOpener opener,
                  HotKeyBinding hotKey, McpControl mcp, Runnable outputDirChanged) {
        super(new BorderLayout());
        this.settings = settings;
        this.capture = capture;
        this.store = store;
        this.opener = opener;
        this.hotKey = hotKey;
        this.mcp = mcp;
        this.outputDirChanged = outputDirChanged;

        JPanel form = new JPanel() {
            @Override
            public Dimension getMaximumSize() {
                return new Dimension(820, super.getMaximumSize().height);
            }
        };
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));
        form.setBorder(BorderFactory.createEmptyBorder(16, 18, 16, 18));
        form.add(header());
        form.add(Box.createVerticalStrut(12));
        form.add(outputSection());
        form.add(Box.createVerticalStrut(10));
        form.add(openSection());
        form.add(Box.createVerticalStrut(10));
        form.add(captureSection());
        form.add(Box.createVerticalStrut(10));
        form.add(hotKeySection());
        form.add(Box.createVerticalStrut(10));
        form.add(mcpSection());
        form.add(Box.createVerticalStrut(10));
        form.add(actionsRow());

        // Keep the form at a readable width on wide screens.
        JPanel holder = new JPanel();
        holder.setLayout(new BoxLayout(holder, BoxLayout.X_AXIS));
        form.setAlignmentY(Component.TOP_ALIGNMENT);
        holder.add(form);
        holder.add(Box.createHorizontalGlue());

        JScrollPane scroll = new JScrollPane(holder, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        add(scroll, BorderLayout.CENTER);

        loadFromSettings();
        wireListeners();
    }

    // ---- sections -----------------------------------------------------------------------------

    private JComponent header() {
        JLabel title = new JLabel("BurpShot");
        title.setFont(title.getFont().deriveFont(Font.BOLD, title.getFont().getSize2D() + 6f));
        JPanel sub = new JPanel(new GridLayout(2, 1));
        sub.add(Ui.hint("在 Burp 进程内把界面直接绘制为 PNG，无需系统录屏权限。"));
        sub.add(Ui.hint("在请求/响应区右键 → BurpShot 选择截图范围，或使用热键；LLM 可通过下方的 MCP 服务调用。"));
        JPanel p = new JPanel(new BorderLayout(0, 4));
        p.add(title, BorderLayout.NORTH);
        p.add(sub, BorderLayout.CENTER);
        return Ui.left(p);
    }

    private JComponent outputSection() {
        JButton browse = new JButton("选择…");
        browse.addActionListener(e -> chooseDirectory());
        JButton reset = new JButton("默认");
        reset.setToolTipText(Settings.defaultOutputDir().toString());
        reset.addActionListener(e -> {
            settings.setOutputDir(null);
            outputDir.setText(settings.outputDir().toString());
            outputDirChanged.run();
        });
        JButton open = new JButton("打开");
        open.addActionListener(e -> {
            if (!Desktops.open(settings.outputDir())) {
                Ui.warn(this, "无法打开: " + settings.outputDir());
            }
        });
        outputDir.setEditable(false);
        outputDir.setFocusable(false);

        JPanel dirRow = new JPanel(new BorderLayout(6, 0));
        dirRow.add(outputDir, BorderLayout.CENTER);
        dirRow.add(Ui.row(browse, reset, open), BorderLayout.EAST);

        Form f = new Form("输出");
        f.add("保存目录", dirRow);
        f.add("文件名格式", filePattern);
        f.add("", filePreview);
        f.add("", Ui.hint("占位符: {tool} 工具名, {host} 目标主机, {date} 日期, {time} 时间"));
        f.add("剪贴板", Ui.left(clipboard));
        return f.panel;
    }

    private JComponent openSection() {
        chooseApp.addActionListener(e -> chooseApplication());
        openApp.setEditable(false);
        openApp.setFocusable(false);
        JPanel app = new JPanel(new BorderLayout(6, 0));
        app.add(openApp, BorderLayout.CENTER);
        app.add(chooseApp, BorderLayout.EAST);
        appRow = app;
        commandRow = openCommand;

        JButton test = new JButton("用最新截图试一下");
        test.addActionListener(e -> testOpen(test));

        Form f = new Form("打开方式");
        f.add("打开截图用", Ui.left(Ui.row(openWith, test)));
        appLabel = f.add("应用", appRow);
        commandLabel = f.add("命令", commandRow);
        f.add("", openHint);
        f.add("", Ui.hint("在截图页双击、回车、点「打开」或点截图提示时使用。"));
        f.add("", Ui.hint("可以选标注工具直接编辑，例如 " + (Ui.MAC ? "Skitch、Snagit、CleanShot。"
                : Ui.WINDOWS ? "ShareX、Snagit、Greenshot、画图。" : "Flameshot、Ksnip、GIMP。")));
        return f.panel;
    }

    private JComponent captureSection() {
        Form f = new Form("截图");
        f.add("清晰度", Ui.left(scale));
        f.add("", Ui.hint("跟随屏幕: Retina 屏为 2x。倍数越高图片越清晰，文件也越大。"));
        f.add("延时截图", Ui.left(Ui.row(delay, new JLabel("秒"))));
        f.add("", Ui.hint("倒计时结束时截取当时的焦点窗口，方便先打开菜单或切换标签页。"));
        f.add("提示", showToast);
        return f.panel;
    }

    private JComponent hotKeySection() {
        JButton apply = new JButton("应用");
        apply.addActionListener(e -> applyHotKey());
        JButton clear = new JButton("禁用");
        clear.addActionListener(e -> {
            hotKeyField.setText("");
            applyHotKey();
        });
        hotKeyField.addActionListener(e -> applyHotKey());

        Form f = new Form("热键");
        f.add("组合键", Ui.left(Ui.row(hotKeyField, apply, clear)));
        f.add("", hotKeyStatus);
        f.add("", Ui.hint("格式与 Burp 设置里的热键相同，例如 Ctrl+Alt+S、Ctrl+Shift+P。"));
        f.add("", Ui.hint("在消息编辑器、Proxy 历史等 Burp 支持热键的位置生效。"));
        f.add("热键截图范围", Ui.left(hotKeyTarget));
        return f.panel;
    }

    private JComponent mcpSection() {
        JButton restart = new JButton("应用端口");
        restart.addActionListener(e -> {
            settings.setMcpPort((Integer) mcpPort.getValue());
            applyMcp();
        });
        JButton copyClaude = new JButton("复制 Claude Code 命令");
        copyClaude.addActionListener(e -> Clipboards.copyText(mcp.claudeCommand()));
        JButton copyJson = new JButton("复制 JSON 配置");
        copyJson.addActionListener(e -> Clipboards.copyText(mcp.jsonConfig()));
        JButton regenerate = new JButton("重新生成令牌");
        regenerate.addActionListener(e -> {
            int answer = JOptionPane.showConfirmDialog(this, "旧令牌会立即失效，已配置的 MCP 客户端需要更新。继续？",
                    "BurpShot", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
            if (answer == JOptionPane.OK_OPTION) {
                settings.regenerateMcpToken();
                applyMcp();
            }
        });
        mcpPort.setEditor(new JSpinner.NumberEditor(mcpPort, "#"));
        mcpCommand.setEditable(false);
        mcpCommand.setLineWrap(true);
        mcpCommand.setFont(new Font(Font.MONOSPACED, Font.PLAIN, mcpCommand.getFont().getSize()));
        mcpCommand.setBorder(BorderFactory.createEmptyBorder(4, 6, 4, 6));
        mcpEnabled.addActionListener(e -> {
            settings.setMcpEnabled(mcpEnabled.isSelected());
            applyMcp();
        });

        Form f = new Form("LLM / MCP");
        f.add("服务", mcpEnabled);
        f.add("端口", Ui.left(Ui.row(mcpPort, restart)));
        f.add("", mcpStatus);
        f.add("接入命令", mcpCommand);
        f.add("", Ui.left(Ui.row(copyClaude, copyJson, regenerate)));
        f.add("", Ui.hint("令牌相当于密码：拿到它的程序可以读取 Proxy 历史。"));
        f.add("", Ui.hint("工具: list_requests, get_request, capture_burp_ui, capture_http_exchange,"));
        f.add("", Ui.hint("annotate_image, combine_images, list_screenshots, get_screenshot"));
        return f.panel;
    }

    private JComponent actionsRow() {
        JButton shoot = new JButton("截取 Burp 主窗口");
        shoot.addActionListener(e -> capture.capture(new CaptureService.Request(this, "suite", null), Settings.Target.WINDOW));
        JButton delayed = new JButton("延时截图");
        delayed.addActionListener(e -> capture.captureDelayed(CaptureService.focused(), Settings.Target.WINDOW));
        JButton reset = new JButton("恢复默认设置");
        reset.addActionListener(e -> resetToDefaults());

        JPanel p = new JPanel(new BorderLayout());
        p.add(Ui.row(shoot, delayed), BorderLayout.WEST);
        p.add(Ui.row(reset), BorderLayout.EAST);
        return Ui.left(p);
    }

    // ---- behaviour ----------------------------------------------------------------------------

    private void loadFromSettings() {
        outputDir.setText(settings.outputDir().toString());
        filePattern.setText(settings.filePattern());
        clipboard.setSelectedItem(settings.clipboardMode());
        openWith.setSelectedItem(settings.openWith());
        openApp.setText(settings.openApp());
        openCommand.setText(settings.openCommand());
        hotKeyTarget.setSelectedItem(settings.hotKeyTarget());
        scale.setSelectedIndex(Math.max(0, Math.min(3, settings.scale())));
        delay.setValue(Math.max(1, Math.min(30, settings.delaySeconds())));
        showToast.setSelected(settings.showToast());
        hotKeyField.setText(settings.hotKey());
        mcpEnabled.setSelected(settings.mcpEnabled());
        mcpPort.setValue(settings.mcpPort());
        updateFilePreview();
        updateOpenRows();
        updateHotKeyStatus(null);
        updateMcpStatus(mcp.lastError());
    }

    private void wireListeners() {
        onChange(filePattern, text -> {
            settings.setFilePattern(text);
            updateFilePreview();
        });
        onChange(openCommand, text -> {
            settings.setOpenCommand(text);
            updateOpenHint();
        });
        clipboard.addActionListener(e -> settings.setClipboardMode((Settings.ClipboardMode) clipboard.getSelectedItem()));
        openWith.addActionListener(e -> {
            settings.setOpenWith((Settings.OpenWith) openWith.getSelectedItem());
            updateOpenRows();
        });
        hotKeyTarget.addActionListener(e -> settings.setHotKeyTarget((Settings.Target) hotKeyTarget.getSelectedItem()));
        scale.addActionListener(e -> settings.setScale(scale.getSelectedIndex()));
        delay.addChangeListener(e -> settings.setDelaySeconds((Integer) delay.getValue()));
        showToast.addActionListener(e -> settings.setShowToast(showToast.isSelected()));
    }

    private static void onChange(JTextField field, Consumer<String> action) {
        field.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                action.accept(field.getText());
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                action.accept(field.getText());
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                action.accept(field.getText());
            }
        });
    }

    private void updateFilePreview() {
        String name = FileNames.format(filePattern.getText(), "repeater", "example.com", LocalDateTime.now());
        filePreview.setText("示例: " + name + ".png");
    }

    private void updateOpenRows() {
        Settings.OpenWith mode = (Settings.OpenWith) openWith.getSelectedItem();
        boolean app = mode == Settings.OpenWith.APP;
        boolean cmd = mode == Settings.OpenWith.COMMAND;
        appRow.setVisible(app);
        appLabel.setVisible(app);
        commandRow.setVisible(cmd);
        commandLabel.setVisible(cmd);
        updateOpenHint();
        revalidate();
        repaint();
    }

    private void updateOpenHint() {
        Settings.OpenWith mode = (Settings.OpenWith) openWith.getSelectedItem();
        String text;
        if (mode == Settings.OpenWith.APP) {
            text = openApp.getText().isBlank() ? "选择一个应用，截图会用它打开。" : "会运行: " + preview();
        } else if (mode == Settings.OpenWith.COMMAND) {
            text = openCommand.getText().isBlank()
                    ? "例如: " + exampleCommand() + "。{file} 是截图路径，省略时加在末尾；不经过 shell。"
                    : "会运行: " + preview();
        } else {
            text = "用系统为 PNG 设置的默认应用打开。";
        }
        openHint.setText(text);
    }

    private static String exampleCommand() {
        if (Ui.MAC) {
            return "open -a Skitch {file}";
        }
        if (Ui.WINDOWS) {
            return "mspaint {file}  或  \"C:\\Program Files\\ShareX\\ShareX.exe\" -imageeditor {file}";
        }
        return "gimp {file}  或  xdg-open {file}";
    }

    private String preview() {
        try {
            List<String> cmd = ImageOpener.command(settings, Path.of(settings.outputDir().toString(), "example.png"));
            return cmd == null ? "" : String.join(" ", cmd.stream().map(SettingsPanel::quoteForDisplay).toList());
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    private static String quoteForDisplay(String arg) {
        return arg.isEmpty() || arg.chars().anyMatch(Character::isWhitespace) ? "\"" + arg + "\"" : arg;
    }

    private void chooseApplication() {
        JFileChooser chooser = new JFileChooser();
        File start = Ui.MAC ? new File("/Applications")
                : Ui.WINDOWS ? new File(System.getenv().getOrDefault("ProgramFiles", "C:\\Program Files"))
                : new File("/usr/bin");
        if (!start.isDirectory()) {
            start = new File(System.getProperty("user.home"));
        }
        if (!openApp.getText().isBlank()) {
            File cur = new File(openApp.getText());
            start = cur.getParentFile() != null ? cur.getParentFile() : start;
        }
        chooser.setCurrentDirectory(start);
        // On macOS applications are folders ending in .app; allow picking them.
        chooser.setFileSelectionMode(Ui.MAC ? JFileChooser.FILES_AND_DIRECTORIES : JFileChooser.FILES_ONLY);
        chooser.setDialogTitle(Ui.MAC ? "选择应用（选中 .app 后点「打开」）"
                : Ui.WINDOWS ? "选择程序（.exe，或开始菜单里的快捷方式 .lnk）" : "选择程序");
        if (Ui.WINDOWS) {
            chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter("程序 (*.exe, *.lnk)", "exe", "lnk"));
        }
        chooser.setApproveButtonText("选择");
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION || chooser.getSelectedFile() == null) {
            return;
        }
        File f = chooser.getSelectedFile();
        if (Ui.MAC && f.isDirectory() && !f.getName().endsWith(".app")) {
            Ui.warn(this, "请选择一个应用（以 .app 结尾），而不是普通文件夹。");
            return;
        }
        String path = f.getAbsolutePath();
        if (Ui.WINDOWS) {
            try {
                path = ImageOpener.resolveShortcut(path);
            } catch (IllegalArgumentException e) {
                Ui.warn(this, e.getMessage());
                return;
            }
        }
        settings.setOpenApp(path);
        openApp.setText(path);
        updateOpenHint();
    }

    private void testOpen(JButton button) {
        button.setEnabled(false);
        new SwingWorker<List<Path>, Void>() {
            @Override
            protected List<Path> doInBackground() {
                return store.recentFiles(1);
            }

            @Override
            protected void done() {
                button.setEnabled(true);
                try {
                    List<Path> latest = get();
                    if (latest.isEmpty()) {
                        Ui.warn(SettingsPanel.this, "截图目录里还没有截图，先截一张再试。");
                    } else {
                        opener.open(latest.get(0), SettingsPanel.this);
                    }
                } catch (Exception e) {
                    Ui.warn(SettingsPanel.this, "读取截图目录失败: " + e.getMessage());
                }
            }
        }.execute();
    }

    private void applyHotKey() {
        String spec = hotKeyField.getText().trim();
        String error = hotKey.bind(spec);
        if (error == null) {
            settings.setHotKey(spec);
        }
        updateHotKeyStatus(error);
    }

    private void updateHotKeyStatus(String error) {
        String active = hotKey.active();
        if (error != null) {
            hotKeyStatus.setForeground(new Color(0xC6, 0x28, 0x28));
            hotKeyStatus.setText("注册失败: " + error + (active.isEmpty() ? "" : "，仍使用 " + active));
        } else {
            hotKeyStatus.setForeground(UIManager.getColor("Label.disabledForeground"));
            hotKeyStatus.setText(active.isEmpty() ? "热键未启用" : "当前生效: " + active);
        }
    }

    private void applyMcp() {
        updateMcpStatus(mcp.apply());
    }

    private void updateMcpStatus(String error) {
        mcpCommand.setText(mcp.claudeCommand());
        if (error != null) {
            mcpStatus.setForeground(new Color(0xC6, 0x28, 0x28));
            mcpStatus.setText("启动失败: " + error);
        } else {
            mcpStatus.setForeground(UIManager.getColor("Label.disabledForeground"));
            mcpStatus.setText(mcp.running() ? "运行中: " + mcp.url() : "未启用");
        }
    }

    private void chooseDirectory() {
        JFileChooser chooser = new JFileChooser(settings.outputDir().toFile());
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle("选择截图保存目录");
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION && chooser.getSelectedFile() != null) {
            Path dir = chooser.getSelectedFile().toPath();
            settings.setOutputDir(dir);
            outputDir.setText(dir.toString());
            outputDirChanged.run();
        }
    }

    private void resetToDefaults() {
        int answer = JOptionPane.showConfirmDialog(this, "把 BurpShot 的截图设置恢复为默认值？\nMCP 服务的开关、端口和令牌会保留。",
                "BurpShot", JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (answer != JOptionPane.OK_OPTION) {
            return;
        }
        settings.resetToDefaults();
        String error = hotKey.bind(settings.hotKey());
        loadFromSettings();
        updateHotKeyStatus(error);
        outputDirChanged.run();
    }

    /** A titled two-column form section. */
    private static final class Form {
        private static final int LABEL_WIDTH = 96;
        final JPanel panel = new JPanel(new GridBagLayout()) {
            @Override
            public Dimension getMaximumSize() {
                return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
            }
        };
        private int rowIndex;

        Form(String title) {
            panel.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createTitledBorder(BorderFactory.createMatteBorder(1, 0, 0, 0,
                            UIManager.getColor("Separator.foreground")), title,
                            TitledBorder.LEADING, TitledBorder.TOP),
                    BorderFactory.createEmptyBorder(6, 4, 4, 4)));
            panel.setAlignmentX(Component.LEFT_ALIGNMENT);
        }

        /** Returns the label so callers can hide the row together with its field. */
        JLabel add(String label, Component field) {
            GridBagConstraints c = new GridBagConstraints();
            c.gridy = rowIndex++;
            c.insets = new Insets(3, 0, 3, 12);
            c.anchor = GridBagConstraints.LINE_START;
            c.gridx = 0;
            JLabel l = new JLabel(label);
            l.setPreferredSize(new Dimension(Math.max(LABEL_WIDTH, l.getPreferredSize().width), l.getPreferredSize().height));
            panel.add(l, c);
            c.gridx = 1;
            c.weightx = 1;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.insets = new Insets(3, 0, 3, 0);
            panel.add(field, c);
            return l;
        }
    }
}
