package burpshot;

import javax.swing.*;
import java.awt.*;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Opens screenshots with the application chosen in the settings: the system default, a specific
 * application, or a command template. Commands are run directly, without a shell.
 */
final class ImageOpener {

    /** A launcher that exits non-zero within this time is reported as a failure. */
    private static final int FAILURE_WAIT_SECONDS = 4;

    /** Encoding of child process output: GBK on Chinese Windows, UTF-8 on macOS and Linux. */
    private static final java.nio.charset.Charset CONSOLE = consoleCharset();

    private final Settings settings;

    ImageOpener(Settings settings) {
        this.settings = settings;
    }

    /** Opens with the configured application. Problems are reported in a dialog over {@code parent}. EDT. */
    void open(Path file, Component parent) {
        if (!Files.isRegularFile(file)) {
            Ui.warn(parent, "文件不存在: " + file);
            return;
        }
        List<String> command;
        try {
            command = command(settings, file);
        } catch (IllegalArgumentException e) {
            Ui.warn(parent, e.getMessage() + "\n可以在 BurpShot → 设置 → 打开方式 里修改。");
            return;
        }
        if (command == null) {
            openWithSystem(file, parent);
        } else {
            launch(command, parent);
        }
    }

    void openWithSystem(Path file, Component parent) {
        if (!Desktops.open(file)) {
            Ui.warn(parent, "无法用系统默认应用打开: " + file);
        }
    }

    boolean usesSystemDefault() {
        return settings.openWith() == Settings.OpenWith.SYSTEM;
    }

    /** Short description for tooltips. */
    String describe() {
        return switch (settings.openWith()) {
            case SYSTEM -> "用系统默认应用打开";
            case APP -> settings.openApp().isBlank() ? "还没有选择应用" : "用 " + Path.of(settings.openApp()).getFileName() + " 打开";
            case COMMAND -> "运行: " + settings.openCommand();
        };
    }

    /** The command line to run, or {@code null} for the system default application. */
    static List<String> command(Settings settings, Path file) {
        return switch (settings.openWith()) {
            case SYSTEM -> null;
            case APP -> {
                String app = settings.openApp();
                if (app.isBlank()) {
                    throw new IllegalArgumentException("还没有选择打开截图用的应用。");
                }
                boolean bundle = app.endsWith(".app") || Files.isDirectory(Path.of(app));
                if (Ui.MAC && bundle) {
                    yield List.of("open", "-a", app, file.toString());
                }
                yield List.of(Ui.WINDOWS ? resolveShortcut(app) : app, file.toString());
            }
            case COMMAND -> fromTemplate(settings.openCommand(), file);
        };
    }

    /**
     * The target of a Windows {@code .lnk} shortcut, so Start-menu entries can be picked. Other paths are
     * returned unchanged.
     */
    static String resolveShortcut(String app) {
        if (!app.toLowerCase(java.util.Locale.ROOT).endsWith(".lnk")) {
            return app;
        }
        try {
            java.io.File target = javax.swing.filechooser.FileSystemView.getFileSystemView().getLinkLocation(new java.io.File(app));
            if (target != null && target.isFile()) {
                return target.getAbsolutePath();
            }
        } catch (java.io.FileNotFoundException | RuntimeException ignored) {
            // fall through to the error below
        }
        throw new IllegalArgumentException("无法解析快捷方式 " + app + "。请直接选择程序的 .exe 文件，"
                + "或改用「系统默认应用」。（应用商店里的应用没有 .exe，只能用系统默认应用打开）");
    }

    /** Splits the template like a shell would and puts the path where {@code {file}} is, or at the end. */
    static List<String> fromTemplate(String template, Path file) {
        List<String> tokens = tokenize(template == null ? "" : template);
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException("自定义命令是空的。");
        }
        List<String> out = new ArrayList<>();
        boolean placed = false;
        for (String t : tokens) {
            if (t.contains("{file}")) {
                placed = true;
                out.add(t.replace("{file}", file.toString()));
            } else {
                out.add(t);
            }
        }
        if (!placed) {
            out.add(file.toString());
        }
        return out;
    }

    /**
     * Whitespace-separated words; single quotes are literal, inside double quotes only {@code \"} is an
     * escape. All other backslashes are kept, so Windows and UNC paths can be pasted as they are.
     */
    static List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inToken = false;
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else if (quote == '"' && c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '"') {
                    cur.append(s.charAt(++i));
                } else {
                    cur.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
                inToken = true;
            } else if (Character.isWhitespace(c)) {
                if (inToken) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    inToken = false;
                }
            } else {
                cur.append(c);
                inToken = true;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("自定义命令里的引号没有闭合。");
        }
        if (inToken) {
            out.add(cur.toString());
        }
        return out;
    }

    /** Starts the process in the background and reports a quick non-zero exit, e.g. "application not found". */
    private static void launch(List<String> command, Component parent) {
        Thread t = new Thread(() -> {
            String error = null;
            try {
                Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
                p.getOutputStream().close();
                StringBuilder output = new StringBuilder();
                Thread drain = new Thread(() -> drain(p.getInputStream(), output), "BurpShot-open-output");
                drain.setDaemon(true);
                drain.start();
                if (p.waitFor(FAILURE_WAIT_SECONDS, TimeUnit.SECONDS) && p.exitValue() != 0) {
                    drain.join(500);
                    String out;
                    synchronized (output) {
                        out = output.toString().trim();
                    }
                    error = "打开失败（退出码 " + p.exitValue() + "）" + (out.isEmpty() ? "" : ":\n" + out);
                }
            } catch (IOException e) {
                error = "无法启动: " + e.getMessage();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (error != null) {
                String message = error + "\n\n命令: " + String.join(" ", command);
                SwingUtilities.invokeLater(() -> Ui.warn(parent, message));
            }
        }, "BurpShot-open");
        t.setDaemon(true);
        t.start();
    }

    private static java.nio.charset.Charset consoleCharset() {
        try {
            String name = System.getProperty("native.encoding");
            if (name != null) {
                return java.nio.charset.Charset.forName(name);
            }
        } catch (RuntimeException ignored) {
            // unknown charset name
        }
        return StandardCharsets.UTF_8;
    }

    private static void drain(InputStream in, StringBuilder out) {
        try (in) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                synchronized (out) {
                    if (out.length() < 4000) {
                        out.append(new String(buf, 0, n, CONSOLE));
                    }
                }
            }
        } catch (IOException ignored) {
            // the process closed its output
        }
    }
}
