package burpshot;

import javax.swing.*;
import java.awt.*;

/**
 * Maps the component the user interacted with to the region to capture, by walking up the Swing hierarchy.
 * Burp's own classes are obfuscated, so this relies only on standard containers: the request/response pair
 * sits in a {@link JSplitPane}, and tool / Repeater tabs are children of a {@link JTabbedPane}.
 * Each target falls back to the next larger one when its container is not found.
 */
final class TargetResolver {

    private TargetResolver() {
    }

    static Component resolve(Component source, Settings.Target target) {
        if (source == null) {
            return null;
        }
        JRootPane root = SwingUtilities.getRootPane(source);
        JSplitPane split = (JSplitPane) SwingUtilities.getAncestorOfClass(JSplitPane.class, source);
        // Start the tab search above the split so tabs inside an editor (Pretty / Raw / Hex) are skipped.
        Component tab = tabContent(split != null ? split : source);
        return switch (target) {
            case WINDOW -> root;
            case TAB -> firstNonNull(tab, root);
            case MESSAGE_PAIR -> firstNonNull(split, tab, root);
            case MESSAGE -> firstNonNull(childOf(split, source), tab, root);
        };
    }

    /** The direct child of {@code container} that contains {@code c}. */
    private static Component childOf(Container container, Component c) {
        if (container == null) {
            return null;
        }
        for (Component cur = c; cur != null; cur = cur.getParent()) {
            if (cur.getParent() == container) {
                return cur;
            }
        }
        return null;
    }

    /** The content component of the nearest enclosing tab. */
    private static Component tabContent(Component c) {
        for (Component cur = c; cur != null; cur = cur.getParent()) {
            if (cur.getParent() instanceof JTabbedPane) {
                return cur;
            }
        }
        return null;
    }

    private static Component firstNonNull(Component... candidates) {
        for (Component c : candidates) {
            if (c != null && c.getWidth() > 0 && c.getHeight() > 0) {
                return c;
            }
        }
        return null;
    }
}
