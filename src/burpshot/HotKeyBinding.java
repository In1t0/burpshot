package burpshot;

import burp.api.montoya.core.Registration;
import burp.api.montoya.ui.UserInterface;
import burp.api.montoya.ui.hotkey.HotKey;
import burp.api.montoya.ui.hotkey.HotKeyHandler;

/** Keeps at most one Burp hot key registered and allows changing it at runtime. */
final class HotKeyBinding {

    private static final String NAME = "BurpShot 截图";

    private final UserInterface ui;
    private final HotKeyHandler handler;
    private Registration registration;
    private String active = "";

    HotKeyBinding(UserInterface ui, HotKeyHandler handler) {
        this.ui = ui;
        this.handler = handler;
    }

    /**
     * Replaces the current hot key. An empty spec unregisters it.
     *
     * @return {@code null} on success, otherwise an error message; the previous hot key stays active on failure.
     */
    synchronized String bind(String spec) {
        String next = spec == null ? "" : spec.trim();
        if (next.equals(active) && (next.isEmpty() || isRegistered())) {
            return null;
        }
        String previous = active;
        unbind();
        if (next.isEmpty()) {
            return null;
        }
        String error = register(next);
        if (error != null && !previous.isEmpty()) {
            register(previous);
        }
        return error;
    }

    synchronized String active() {
        return active;
    }

    synchronized void unbind() {
        if (registration != null) {
            registration.deregister();
            registration = null;
        }
        active = "";
    }

    private String register(String spec) {
        try {
            Registration r = ui.registerHotKeyHandler(HotKey.hotKey(NAME, spec), handler);
            if (r == null || !r.isRegistered()) {
                return "Burp 未接受该热键";
            }
            registration = r;
            active = spec;
            return null;
        } catch (LinkageError e) {
            return "这个 Burp 版本不支持扩展热键，请升级 Burp 或使用右键菜单";
        } catch (RuntimeException e) {
            // Burp's API factory is missing in very old versions; HotKey.hotKey() then fails with an NPE.
            if (e instanceof NullPointerException) {
                return "这个 Burp 版本不支持扩展热键，请升级 Burp 或使用右键菜单";
            }
            return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }
    }

    private boolean isRegistered() {
        return registration != null && registration.isRegistered();
    }
}
