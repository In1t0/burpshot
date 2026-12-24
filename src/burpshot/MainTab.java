package burpshot;

import javax.swing.*;
import java.awt.*;

/** The BurpShot suite tab: the screenshot browser and the settings page. */
final class MainTab extends JPanel {

    enum Page { GALLERY, SETTINGS }

    private final JTabbedPane pages = new JTabbedPane();
    private final GalleryPanel gallery;

    MainTab(GalleryPanel gallery, SettingsPanel settings) {
        super(new BorderLayout());
        this.gallery = gallery;
        pages.addTab("截图", gallery);
        pages.addTab("设置", settings);
        add(pages, BorderLayout.CENTER);
    }

    /** Selects {@code page} and brings this tab to the front if it is hosted in Burp's main tab bar. */
    void reveal(Page page) {
        pages.setSelectedIndex(page == Page.GALLERY ? 0 : 1);
        if (getParent() instanceof JTabbedPane tabs) {
            tabs.setSelectedComponent(this);
        }
        Window w = SwingUtilities.getWindowAncestor(this);
        if (w != null) {
            w.toFront();
        }
    }

    void dispose() {
        gallery.dispose();
    }
}
