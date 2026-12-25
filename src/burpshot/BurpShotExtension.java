package burpshot;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;
import burp.api.montoya.ui.UserInterface;
import burp.api.montoya.ui.contextmenu.ContextMenuEvent;
import burp.api.montoya.ui.contextmenu.ContextMenuItemsProvider;

import javax.swing.*;
import java.awt.*;
import java.util.List;

/**
 * BurpShot: screenshots of Burp's own UI, rendered in-process with Swing's printing pipeline.
 * <p>
 * Entry points: a context-menu submenu that picks the region to capture, a configurable hot key,
 * an item in Burp's top menu bar, the BurpShot tab (screenshot browser and settings), and an MCP
 * server for LLM clients.
 */
public class BurpShotExtension implements BurpExtension {

    static final String NAME = "BurpShot";
    static final String VERSION = "2.2";

    @Override
    public void initialize(MontoyaApi api) {
        Startup startup = new Startup(api);
        startup.step("set name", () -> api.extension().setName(NAME));
        UserInterface ui = api.userInterface();

        Settings settings = new Settings(api.persistence().preferences());
        ShotStore store = new ShotStore(settings);
        ImageOpener opener = new ImageOpener(settings);
        CaptureService capture = new CaptureService(api, settings, store, opener);
        MessageSource messages = new MessageSource(api);
        McpTools tools = new McpTools(api, settings, store, messages, capture);
        McpControl mcp = new McpControl(settings, tools, VERSION, api.logging()::logToOutput,
                t -> api.logging().logToError("MCP: " + t, t));
        HotKeyBinding hotKey = new HotKeyBinding(ui,
                event -> capture.capture(CaptureService.requestFrom(event), settings.hotKeyTarget()));

        // Each registration is independent: if this Burp version lacks one API, the rest still works.
        startup.step("Repeater recording", () -> api.http().registerHttpHandler(messages));
        startup.step("hot key", () -> {
            String error = hotKey.bind(settings.hotKey());
            if (error != null) {
                api.logging().logToError("hot key " + settings.hotKey() + " not registered: " + error);
            }
        });
        startup.step("MCP server", () -> {
            String error = mcp.apply();
            if (error != null) {
                api.logging().logToError(error);
            }
        });

        MainTab[] tab = new MainTab[1];
        startup.step("BurpShot tab", () -> {
            GalleryPanel gallery = new GalleryPanel(settings, store, opener, () -> tab[0].reveal(MainTab.Page.SETTINGS));
            SettingsPanel settingsPanel = new SettingsPanel(settings, capture, store, opener, hotKey, mcp, gallery::reload);
            tab[0] = new MainTab(gallery, settingsPanel);
            startup.step("theme", () -> ui.applyThemeToComponent(tab[0]));
            ui.registerSuiteTab(NAME, tab[0]);
        });
        startup.step("context menu", () -> ui.registerContextMenuItemsProvider(new ContextMenuItemsProvider() {
            @Override
            public List<Component> provideMenuItems(ContextMenuEvent event) {
                return List.of(contextMenu(event, capture, tab[0]));
            }
        }));
        startup.step("menu bar", () -> ui.menuBar().registerMenu(topMenu(capture, settings, tab[0])));

        startup.step("unload handler", () -> api.extension().registerUnloadingHandler(() -> {
            mcp.stop();
            hotKey.unbind();
            capture.shutdown();
            if (tab[0] != null) {
                SwingUtilities.invokeLater(tab[0]::dispose);
            }
        }));

        api.logging().logToOutput(NAME + " " + VERSION + " loaded on " + System.getProperty("os.name")
                + ", Java " + Runtime.version() + ". Output: " + settings.outputDir()
                + (hotKey.active().isEmpty() ? "" : ", hot key: " + hotKey.active())
                + startup.summary());
    }

    /** Runs startup steps so that one failing step is logged and skipped instead of aborting the load. */
    private static final class Startup {
        private final MontoyaApi api;
        private final List<String> failed = new java.util.ArrayList<>();

        Startup(MontoyaApi api) {
            this.api = api;
        }

        void step(String name, Runnable r) {
            try {
                r.run();
            } catch (RuntimeException | LinkageError e) {
                // LinkageError: NoSuchMethodError and friends when this Burp predates an API we call.
                failed.add(name);
                try {
                    api.logging().logToError(NAME + ": " + name + " unavailable: " + e, e);
                } catch (RuntimeException | LinkageError ignored) {
                    // logging itself failed; nothing more we can do
                }
            }
        }

        String summary() {
            return failed.isEmpty() ? "" : ". Unavailable in this Burp version: " + String.join(", ", failed);
        }
    }

    private static JMenu contextMenu(ContextMenuEvent event, CaptureService capture, MainTab tab) {
        CaptureService.Request request = CaptureService.requestFrom(event);
        JMenu menu = new JMenu(NAME);
        for (Settings.Target target : Settings.Target.values()) {
            menu.add(Ui.item("截图: " + target.label, () -> capture.capture(request, target)));
        }
        menu.addSeparator();
        menu.add(Ui.item("延时截图…", () -> capture.captureDelayed(request, Settings.Target.WINDOW)));
        menu.add(Ui.item("查看截图", () -> tab.reveal(MainTab.Page.GALLERY)));
        menu.add(Ui.item("BurpShot 设置", () -> tab.reveal(MainTab.Page.SETTINGS)));
        return menu;
    }

    private static JMenu topMenu(CaptureService capture, Settings settings, MainTab tab) {
        JMenu menu = new JMenu(NAME);
        menu.add(Ui.item("截图: 请求 + 响应", () -> capture.capture(CaptureService.focused(), Settings.Target.MESSAGE_PAIR)));
        menu.add(Ui.item("截图: 当前标签页", () -> capture.capture(CaptureService.focused(), Settings.Target.TAB)));
        menu.add(Ui.item("截图: 整个窗口", () -> capture.capture(CaptureService.focused(), Settings.Target.WINDOW)));
        menu.add(Ui.item("延时截图…", () -> capture.captureDelayed(CaptureService.focused(), Settings.Target.WINDOW)));
        menu.addSeparator();
        menu.add(Ui.item("查看截图", () -> tab.reveal(MainTab.Page.GALLERY)));
        menu.add(Ui.item("打开截图目录", () -> {
            if (!Desktops.open(settings.outputDir())) {
                Ui.warn(tab, "无法打开: " + settings.outputDir());
            }
        }));
        menu.add(Ui.item("设置…", () -> tab.reveal(MainTab.Page.SETTINGS)));
        return menu;
    }
}
