package burpshot;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ToolSource;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.ui.contextmenu.ComponentEvent;
import burp.api.montoya.ui.contextmenu.ContextMenuEvent;
import burp.api.montoya.ui.hotkey.HotKeyEvent;

import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Turns a capture request into a PNG on disk.
 * <p>
 * Painting must happen on the EDT and is the only part done there. PNG encoding, the thumbnail and
 * the file write run on a single background thread, so Burp's UI is not blocked by large images.
 */
final class CaptureService {

    /** What triggered the capture: the component it came from plus naming context. */
    record Request(Component source, String tool, String host) {
    }

    private final MontoyaApi api;
    private final Settings settings;
    private final ShotStore store;
    private final ImageOpener opener;
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BurpShot-io");
        t.setDaemon(true);
        return t;
    });
    private Timer pendingDelay;

    CaptureService(MontoyaApi api, Settings settings, ShotStore store, ImageOpener opener) {
        this.api = api;
        this.settings = settings;
        this.store = store;
        this.opener = opener;
    }

    static Request requestFrom(ContextMenuEvent event) {
        Optional<HttpRequestResponse> rr = event.messageEditorRequestResponse()
                .map(m -> m.requestResponse())
                .or(() -> event.selectedRequestResponses().stream().findFirst());
        return new Request(sourceOf(event), toolName(event), rr.map(CaptureService::hostOf).orElse(null));
    }

    static Request requestFrom(HotKeyEvent event) {
        Optional<HttpRequestResponse> rr = event.messageEditorRequestResponse()
                .map(m -> m.requestResponse())
                .or(() -> event.selectedRequestResponses().stream().findFirst());
        return new Request(sourceOf(event), toolName(event), rr.map(CaptureService::hostOf).orElse(null));
    }

    /** A request with no specific source; the focused Burp window is used. */
    static Request focused() {
        return new Request(null, null, null);
    }

    /** Captures on the next EDT cycle, so the menu or key event that triggered it has finished repainting. */
    void capture(Request request, Settings.Target target) {
        SwingUtilities.invokeLater(() -> {
            Component source = request.source() == null ? lastFocused() : request.source();
            captureNow(request, target, source);
        });
    }

    /**
     * Waits for the configured delay, then captures whatever has focus at that moment. Useful for
     * screenshots that need a menu open or a tab switched first.
     */
    void captureDelayed(Request request, Settings.Target target) {
        SwingUtilities.invokeLater(() -> {
            cancelDelayed();
            int seconds = settings.delaySeconds();
            Component anchor = anchorFor(request.source());
            notify(anchor, seconds + " 秒后截图…", false, null);
            pendingDelay = new Timer(seconds * 1000, e -> {
                pendingDelay = null;
                Component now = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
                captureNow(request, target, now != null ? now : request.source());
            });
            pendingDelay.setRepeats(false);
            pendingDelay.start();
        });
    }

    void shutdown() {
        SwingUtilities.invokeLater(() -> {
            cancelDelayed();
            Toast.dismiss();
        });
        io.shutdown();
    }

    private void captureNow(Request request, Settings.Target target, Component source) {
        Toast.dismiss();
        Component anchor = anchorFor(source);
        Component region = TargetResolver.resolve(anchor, target);
        if (region == null) {
            notify(anchor, "没有找到可截图的区域", true, null);
            return;
        }

        int configured = settings.scale();
        double scale = configured > 0 ? configured : Renderer.displayScale(region);
        BufferedImage image;
        try {
            image = Renderer.render(region, scale);
        } catch (RuntimeException e) {
            api.logging().logToError("render failed", e);
            notify(anchor, "渲染失败: " + e.getMessage(), true, null);
            return;
        }

        Settings.ClipboardMode clipboard = settings.clipboardMode();
        io.execute(() -> {
            try {
                Shot shot = store.save(image, request.tool(), request.host(), null);
                SwingUtilities.invokeLater(() -> onSaved(shot, image, clipboard, anchor));
            } catch (IOException | RuntimeException e) {
                api.logging().logToError("saving screenshot failed", e);
                SwingUtilities.invokeLater(() -> notify(anchor, "保存失败: " + e.getMessage(), true, null));
            }
        });
    }

    private void onSaved(Shot shot, BufferedImage image, Settings.ClipboardMode clipboard, Component anchor) {
        boolean copied = switch (clipboard) {
            case IMAGE -> Clipboards.copyImage(image, shot.file());
            case PATH -> Clipboards.copyText(shot.file().toString());
            case NONE -> false;
        };
        api.logging().logToOutput("saved " + shot.file() + " (" + shot.width() + "x" + shot.height() + ")");
        String suffix = !copied ? "" : clipboard == Settings.ClipboardMode.IMAGE ? "，图片已复制" : "，路径已复制";
        notify(anchor, "已保存 " + shot.file().getFileName() + suffix, false, () -> opener.open(shot.file(), anchor));
    }

    private void notify(Component anchor, String message, boolean error, Runnable onClick) {
        if (settings.showToast() || error) {
            Toast.show(anchor, message, error, onClick);
        }
    }

    private void cancelDelayed() {
        if (pendingDelay != null) {
            pendingDelay.stop();
            pendingDelay = null;
        }
    }

    /**
     * What the user was last working in: the focused component, or the most recent focus owner of
     * Burp's main window when Burp is in the background (e.g. while an LLM client has focus). EDT only.
     */
    Component lastFocused() {
        Component now = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        Frame suite = api.userInterface().swingUtils().suiteFrame();
        if (now != null && now.isShowing() && suite != null
                && SwingUtilities.getWindowAncestor(now) == suite) {
            return now;
        }
        Component recent = suite == null ? null : suite.getMostRecentFocusOwner();
        return recent != null && recent.isShowing() ? recent : suite;
    }

    /** The source if it is still on screen, otherwise the focused window, otherwise Burp's main frame. */
    private Component anchorFor(Component source) {
        if (source != null && source.isShowing()) {
            return source;
        }
        Window active = KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
        if (active instanceof RootPaneContainer && active.isShowing()) {
            return active;
        }
        return api.userInterface().swingUtils().suiteFrame();
    }

    private static Component sourceOf(ComponentEvent event) {
        if (event.inputEvent() != null && event.inputEvent().getSource() instanceof Component c) {
            return c;
        }
        return KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
    }

    private static String toolName(ToolSource source) {
        return source.toolType() == null ? null : source.toolType().toolName().toLowerCase(Locale.ROOT);
    }

    private static String hostOf(HttpRequestResponse rr) {
        HttpService service = rr.httpService();
        return service == null ? null : service.host();
    }

}
