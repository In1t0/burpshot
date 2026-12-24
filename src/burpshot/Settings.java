package burpshot;

import burp.api.montoya.persistence.Preferences;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * Extension settings, stored in Burp's user-level preferences so they apply to every project.
 * Every getter reads through to the store, so there is no cached copy to drift out of sync.
 */
final class Settings {

    enum Target {
        MESSAGE("当前请求/响应面板"),
        MESSAGE_PAIR("请求 + 响应"),
        TAB("当前标签页"),
        WINDOW("整个窗口");

        final String label;

        Target(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    enum ClipboardMode {
        IMAGE("复制图片"),
        PATH("复制文件路径"),
        NONE("不复制");

        final String label;

        ClipboardMode(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    enum OpenWith {
        SYSTEM("系统默认应用"),
        APP("指定应用"),
        COMMAND("自定义命令");

        final String label;

        OpenWith(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    static final String DEFAULT_FILE_PATTERN = "burp_{tool}_{host}_{time}";
    static final String DEFAULT_HOT_KEY = "Ctrl+Alt+S";
    static final int DEFAULT_MCP_PORT = 9877;

    private static final String OUTPUT_DIR = "burpshot.outputDir";
    private static final String FILE_PATTERN = "burpshot.filePattern";
    private static final String HOT_KEY = "burpshot.hotKey";
    private static final String HOT_KEY_TARGET = "burpshot.hotKeyTarget";
    private static final String CLIPBOARD = "burpshot.clipboard";
    private static final String SCALE = "burpshot.scale";
    private static final String DELAY_SECONDS = "burpshot.delaySeconds";
    private static final String SHOW_TOAST = "burpshot.showToast";
    private static final String OPEN_WITH = "burpshot.openWith";
    private static final String OPEN_APP = "burpshot.openApp";
    private static final String OPEN_COMMAND = "burpshot.openCommand";
    private static final String MCP_ENABLED = "burpshot.mcp.enabled";
    private static final String MCP_PORT = "burpshot.mcp.port";
    private static final String MCP_TOKEN = "burpshot.mcp.token";

    private final Preferences prefs;

    Settings(Preferences prefs) {
        this.prefs = prefs;
    }

    Path outputDir() {
        String v = prefs.getString(OUTPUT_DIR);
        return v == null || v.isBlank() ? defaultOutputDir() : Path.of(v);
    }

    /** {@code null} restores the default directory. */
    void setOutputDir(Path dir) {
        if (dir == null) {
            prefs.deleteString(OUTPUT_DIR);
        } else {
            prefs.setString(OUTPUT_DIR, dir.toString());
        }
    }

    String filePattern() {
        String v = prefs.getString(FILE_PATTERN);
        return v == null || v.isBlank() ? DEFAULT_FILE_PATTERN : v;
    }

    void setFilePattern(String pattern) {
        prefs.setString(FILE_PATTERN, pattern == null ? "" : pattern.trim());
    }

    /** Empty string means no hot key is registered. */
    String hotKey() {
        String v = prefs.getString(HOT_KEY);
        return v == null ? DEFAULT_HOT_KEY : v;
    }

    void setHotKey(String hotKey) {
        prefs.setString(HOT_KEY, hotKey == null ? "" : hotKey.trim());
    }

    Target hotKeyTarget() {
        return enumValue(Target.class, prefs.getString(HOT_KEY_TARGET), Target.MESSAGE_PAIR);
    }

    void setHotKeyTarget(Target target) {
        prefs.setString(HOT_KEY_TARGET, target.name());
    }

    ClipboardMode clipboardMode() {
        return enumValue(ClipboardMode.class, prefs.getString(CLIPBOARD), ClipboardMode.IMAGE);
    }

    void setClipboardMode(ClipboardMode mode) {
        prefs.setString(CLIPBOARD, mode.name());
    }

    /** 0 follows the display's own scale factor. */
    int scale() {
        Integer v = prefs.getInteger(SCALE);
        return v == null ? 0 : v;
    }

    void setScale(int scale) {
        prefs.setInteger(SCALE, scale);
    }

    int delaySeconds() {
        Integer v = prefs.getInteger(DELAY_SECONDS);
        return v == null ? 3 : v;
    }

    void setDelaySeconds(int seconds) {
        prefs.setInteger(DELAY_SECONDS, seconds);
    }

    boolean showToast() {
        Boolean v = prefs.getBoolean(SHOW_TOAST);
        return v == null || v;
    }

    void setShowToast(boolean show) {
        prefs.setBoolean(SHOW_TOAST, show);
    }

    OpenWith openWith() {
        return enumValue(OpenWith.class, prefs.getString(OPEN_WITH), OpenWith.SYSTEM);
    }

    void setOpenWith(OpenWith mode) {
        prefs.setString(OPEN_WITH, mode.name());
    }

    /** Path of the application (a .app bundle on macOS, an executable elsewhere); empty when unset. */
    String openApp() {
        String v = prefs.getString(OPEN_APP);
        return v == null ? "" : v;
    }

    void setOpenApp(String path) {
        prefs.setString(OPEN_APP, path == null ? "" : path.trim());
    }

    /** Command template; {@code {file}} is replaced with the screenshot path. */
    String openCommand() {
        String v = prefs.getString(OPEN_COMMAND);
        return v == null ? "" : v;
    }

    void setOpenCommand(String command) {
        prefs.setString(OPEN_COMMAND, command == null ? "" : command.trim());
    }

    boolean mcpEnabled() {
        Boolean v = prefs.getBoolean(MCP_ENABLED);
        return v != null && v;
    }

    void setMcpEnabled(boolean enabled) {
        prefs.setBoolean(MCP_ENABLED, enabled);
    }

    int mcpPort() {
        Integer v = prefs.getInteger(MCP_PORT);
        return v == null || v < 1 || v > 65535 ? DEFAULT_MCP_PORT : v;
    }

    void setMcpPort(int port) {
        prefs.setInteger(MCP_PORT, port);
    }

    /** Created on first use and kept, so MCP client configuration survives restarts. */
    String mcpToken() {
        String v = prefs.getString(MCP_TOKEN);
        if (v == null || v.length() < 32) {
            v = newToken();
            prefs.setString(MCP_TOKEN, v);
        }
        return v;
    }

    String regenerateMcpToken() {
        String v = newToken();
        prefs.setString(MCP_TOKEN, v);
        return v;
    }

    /** Resets capture settings. MCP enablement, port and token are kept so connected clients keep working. */
    void resetToDefaults() {
        for (String key : List.of(OUTPUT_DIR, FILE_PATTERN, HOT_KEY, HOT_KEY_TARGET, CLIPBOARD, OPEN_WITH, OPEN_APP, OPEN_COMMAND)) {
            prefs.deleteString(key);
        }
        prefs.deleteInteger(SCALE);
        prefs.deleteInteger(DELAY_SECONDS);
        prefs.deleteBoolean(SHOW_TOAST);
    }

    private static String newToken() {
        byte[] b = new byte[24];
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** {@code burp_shot} on the desktop, or in the home directory when there is no desktop folder. */
    static Path defaultOutputDir() {
        return desktopDir().orElse(Path.of(System.getProperty("user.home"))).resolve("burp_shot");
    }

    /**
     * The real desktop folder. On Windows it is often moved into OneDrive, so {@code ~/Desktop} does not
     * exist; Swing's file system view asks the shell where it is.
     */
    private static java.util.Optional<Path> desktopDir() {
        Path home = Path.of(System.getProperty("user.home"));
        Path plain = home.resolve("Desktop");
        if (Files.isDirectory(plain)) {
            return java.util.Optional.of(plain);
        }
        if (Ui.WINDOWS) {
            for (String sub : java.util.List.of("OneDrive" + java.io.File.separator + "Desktop", "OneDrive" + java.io.File.separator + "桌面")) {
                Path p = home.resolve(sub);
                if (Files.isDirectory(p)) {
                    return java.util.Optional.of(p);
                }
            }
            try {
                java.io.File shell = javax.swing.filechooser.FileSystemView.getFileSystemView().getHomeDirectory();
                // On Windows the file system view's "home" is the desktop.
                if (shell != null && shell.isDirectory() && !shell.toPath().equals(home)) {
                    return java.util.Optional.of(shell.toPath());
                }
            } catch (RuntimeException ignored) {
                // headless or shell folder unavailable
            }
        }
        return java.util.Optional.empty();
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String name, E fallback) {
        if (name != null) {
            try {
                return Enum.valueOf(type, name);
            } catch (IllegalArgumentException ignored) {
                // value written by an older version
            }
        }
        return fallback;
    }
}
