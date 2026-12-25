package burpshot;

import javax.swing.*;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * Finds Burp's pages by tab title and shows a chosen page just long enough to paint it.
 * <p>
 * Selecting the tabs, laying them out, painting and restoring all happen inside one EDT task. Swing only
 * paints the screen between EDT tasks, so the user never sees the switch, and Burp does not need to be
 * in front. All methods must be called on the EDT.
 */
final class BurpTabs {

    private static final int MAX_TABS_LISTED = 60;

    /**
     * Tab titles of Burp's message editors and their side panels. A tab bar made mostly of these is an
     * editor view switcher, not a page, so the outline leaves it out (it still shows in screenshots).
     */
    private static final java.util.Set<String> EDITOR_VIEW_TITLES = java.util.Set.of(
            "pretty", "raw", "hex", "render", "inspector", "notes", "custom actions", "advisory",
            "request", "response", "original request", "edited request", "original response", "edited response");

    /** Tab {@code index} of {@code pane}. */
    record Step(JTabbedPane pane, int index) {
        String title() {
            return BurpTabs.title(pane, index);
        }

        Component content() {
            return pane.getComponentAt(index);
        }
    }

    /** A page: the window that holds it and the tabs to select, outermost first. */
    record Page(Window window, List<Step> steps) {
        String describe() {
            List<String> titles = new ArrayList<>();
            for (Step s : steps) {
                titles.add(s.title());
            }
            String path = String.join(" > ", titles);
            return window instanceof Frame f && f.getTitle() != null && !isMain(window)
                    ? "window \"" + f.getTitle() + "\"" + (path.isEmpty() ? "" : " > " + path)
                    : path;
        }

        private static boolean isMain(Window w) {
            return w.getOwner() == null && w instanceof JFrame;
        }
    }

    /** Undoes {@link #show}: tab selections and focusability go back to what they were. */
    static final class Shown {
        private final Page page;
        private final int[] previous;
        private final List<JTabbedPane> unfocusable;

        private Shown(Page page, int[] previous, List<JTabbedPane> unfocusable) {
            this.page = page;
            this.previous = previous;
            this.unfocusable = unfocusable;
        }

        void restore() {
            try {
                List<Step> steps = page.steps();
                for (int i = steps.size() - 1; i >= 0; i--) {
                    JTabbedPane pane = steps.get(i).pane();
                    if (previous[i] >= 0 && previous[i] < pane.getTabCount() && pane.getSelectedIndex() != previous[i]) {
                        pane.setSelectedIndex(previous[i]);
                    }
                }
                layoutNow(page.window());
            } finally {
                for (JTabbedPane pane : unfocusable) {
                    pane.setFocusable(true);
                }
            }
        }
    }

    private BurpTabs() {
    }

    // ---- finding pages ------------------------------------------------------------------------

    /**
     * Resolves a page. {@code windowTitle} picks a separate Burp window (e.g. an Intruder attack) by title;
     * without it the main window is searched first, then the other windows. Each path element is a tab
     * title (case-insensitive, unique substrings accepted) or {@code #n} for the n-th tab.
     */
    static Page find(Frame main, String windowTitle, List<String> path) throws ToolException {
        List<Window> windows = windows(main);
        if (windowTitle != null && !windowTitle.isBlank()) {
            Window w = pickWindow(windows, windowTitle);
            return new Page(w, resolve(w, path));
        }
        ToolException first = null;
        for (Window w : windows) {
            try {
                return new Page(w, resolve(w, path));
            } catch (ToolException e) {
                if (first == null) {
                    first = e; // report the main window's error, it is the likely intent
                }
            }
        }
        throw first != null ? first : new ToolException("no Burp window is open");
    }

    private static List<Step> resolve(Window w, List<String> path) throws ToolException {
        List<Step> steps = new ArrayList<>();
        Component scope = w;
        List<String> walked = new ArrayList<>();
        for (String wanted : path) {
            List<JTabbedPane> panes = childPanes(scope);
            Step step = match(panes, wanted);
            if (step == null) {
                String where = walked.isEmpty() ? "the top level" : String.join(" > ", walked);
                throw new ToolException("no tab \"" + wanted + "\" under " + where + ". Tabs there: "
                        + available(panes) + ". Call list_burp_tabs to see every page.");
            }
            steps.add(step);
            walked.add(step.title());
            scope = step.content();
        }
        return steps;
    }

    private static Step match(List<JTabbedPane> panes, String wanted) throws ToolException {
        String w = wanted.trim();
        if (w.matches("#\\d+")) {
            int n = Integer.parseInt(w.substring(1)) - 1;
            for (JTabbedPane p : panes) {
                if (n >= 0 && n < p.getTabCount()) {
                    return new Step(p, n);
                }
            }
            return null;
        }
        String lw = w.toLowerCase(Locale.ROOT);
        for (JTabbedPane p : panes) {
            for (int i = 0; i < p.getTabCount(); i++) {
                if (title(p, i).equalsIgnoreCase(w)) {
                    return new Step(p, i);
                }
            }
        }
        List<Step> partial = new ArrayList<>();
        for (JTabbedPane p : panes) {
            for (int i = 0; i < p.getTabCount(); i++) {
                if (title(p, i).toLowerCase(Locale.ROOT).contains(lw)) {
                    partial.add(new Step(p, i));
                }
            }
        }
        if (partial.size() > 1) {
            List<String> names = partial.stream().map(Step::title).limit(10).toList();
            throw new ToolException("\"" + wanted + "\" matches several tabs: " + names + ". Use the full title or #n.");
        }
        return partial.isEmpty() ? null : partial.get(0);
    }

    private static Window pickWindow(List<Window> windows, String title) throws ToolException {
        String t = title.trim().toLowerCase(Locale.ROOT);
        List<Window> partial = new ArrayList<>();
        for (Window w : windows) {
            String wt = windowTitle(w).toLowerCase(Locale.ROOT);
            if (wt.equals(t)) {
                return w;
            }
            if (wt.contains(t)) {
                partial.add(w);
            }
        }
        if (partial.size() == 1) {
            return partial.get(0);
        }
        List<String> names = windows.stream().map(BurpTabs::windowTitle).toList();
        throw new ToolException((partial.isEmpty() ? "no Burp window titled \"" : "several windows match \"")
                + title + "\". Open windows: " + names);
    }

    /** The main window first, then other open Burp frames and dialogs (attack windows, popped-out tabs). */
    static List<Window> windows(Frame main) {
        List<Window> out = new ArrayList<>();
        if (main != null && main.isDisplayable()) {
            out.add(main);
        }
        for (Window w : Window.getWindows()) {
            if (w != main && w.isDisplayable() && w.isVisible() && w.getWidth() > 0 && w.getHeight() > 0
                    && (w instanceof JFrame || w instanceof JDialog)) {
                out.add(w);
            }
        }
        return out;
    }

    /**
     * The nearest tab panes in {@code scope}: {@code scope} itself when it is a tab pane (a tab whose
     * content is another tab bar, as in Repeater), otherwise the tab panes below it that are not nested in
     * another one. Hidden tabs are included. A window is never returned as its own pane.
     */
    static List<JTabbedPane> childPanes(Component scope) {
        if (scope instanceof JTabbedPane self) {
            return List.of(self);
        }
        List<JTabbedPane> out = new ArrayList<>();
        Deque<Component> queue = new ArrayDeque<>();
        if (scope instanceof Container c) {
            for (Component child : c.getComponents()) {
                queue.add(child);
            }
        }
        while (!queue.isEmpty()) {
            Component c = queue.removeFirst();
            if (c instanceof JTabbedPane tabs) {
                out.add(tabs);
                continue;
            }
            if (c instanceof Container k && !(c instanceof Window)) {
                for (Component child : k.getComponents()) {
                    queue.addLast(child);
                }
            }
        }
        return out;
    }

    // ---- showing a page -----------------------------------------------------------------------

    /**
     * Selects the page's tabs and lays them out synchronously, so the page has its real size and contents
     * when painted right after. Call {@link Shown#restore} in the same EDT task.
     */
    static Shown show(Page page) {
        List<Step> steps = page.steps();
        // When the tab being hidden contains the focus owner, JTabbedPane takes the focus itself (and may
        // even call requestFocus(), which can raise the window). Focus events would then reach Burp's
        // components, e.g. ending an edit in progress. A non-focusable tab pane cannot take focus, so the
        // panes are made non-focusable for the switch. A pane that has the focus is left alone: it keeps
        // it, and selecting its tabs does not move it.
        List<JTabbedPane> unfocusable = new ArrayList<>();
        for (Step s : steps) {
            JTabbedPane pane = s.pane();
            if (pane.isFocusable() && !pane.isFocusOwner() && !unfocusable.contains(pane)) {
                pane.setFocusable(false);
                unfocusable.add(pane);
            }
        }
        int[] previous = new int[steps.size()];
        try {
            for (int i = 0; i < steps.size(); i++) {
                Step s = steps.get(i);
                previous[i] = s.pane().getSelectedIndex();
                if (previous[i] != s.index()) {
                    s.pane().setSelectedIndex(s.index());
                }
            }
            layoutNow(page.window());
        } catch (RuntimeException e) {
            new Shown(page, previous, unfocusable).restore();
            throw e;
        }
        return new Shown(page, previous, unfocusable);
    }

    /**
     * Runs the layout that Swing would otherwise do on a later EDT cycle. revalidate() only queues the
     * work, and a JRootPane stops invalidation from reaching the window, so validating the window alone
     * would do nothing.
     */
    static void layoutNow(Window w) {
        RepaintManager.currentManager(w).validateInvalidComponents();
        JRootPane root = SwingUtilities.getRootPane(w);
        if (root != null) {
            root.validate();
        }
        w.validate();
    }

    // ---- listing ------------------------------------------------------------------------------

    /** An indented outline of every window and its tabs, down to {@code maxDepth} tab levels. */
    static String outline(Frame main, int maxDepth) {
        StringBuilder sb = new StringBuilder();
        for (Window w : windows(main)) {
            sb.append(w == main ? "Main window" : "Window \"" + windowTitle(w) + "\"");
            if (w == main && !windowTitle(w).isEmpty()) {
                sb.append(" (").append(windowTitle(w)).append(')');
            }
            sb.append('\n');
            int before = sb.length();
            outline(sb, w, 1, maxDepth);
            if (sb.length() == before) {
                sb.append("  (no tabs)\n");
            }
        }
        return sb.toString();
    }

    private static void outline(StringBuilder sb, Component scope, int depth, int maxDepth) {
        // Burp sometimes has two tab bars side by side with the same title (Dashboard shows "Summary" in
        // both). A path resolves to the first one, so later duplicates are not listed.
        java.util.Set<String> listed = new java.util.HashSet<>();
        for (JTabbedPane pane : childPanes(scope)) {
            if (isEditorViews(pane)) {
                continue;
            }
            int n = pane.getTabCount();
            for (int i = 0; i < Math.min(n, MAX_TABS_LISTED); i++) {
                if (!listed.add(title(pane, i).toLowerCase(Locale.ROOT))) {
                    continue;
                }
                sb.append("  ".repeat(depth)).append("- ").append(title(pane, i));
                if (pane.getSelectedIndex() == i) {
                    sb.append("   [visible]");
                }
                sb.append('\n');
                if (depth < maxDepth) {
                    outline(sb, pane.getComponentAt(i), depth + 1, maxDepth);
                }
            }
            if (n > MAX_TABS_LISTED) {
                sb.append("  ".repeat(depth)).append("- … ").append(n - MAX_TABS_LISTED)
                        .append(" more (address them as #").append(MAX_TABS_LISTED + 1).append(" …)\n");
            }
        }
    }

    /**
     * Whether most of the bar's tabs are editor views. A single match is not enough: Burp's bottom bar
     * mixes "Advisory" with real pages such as "Event log". Extension view tabs (e.g. an extension's own
     * tab next to Pretty / Raw / Hex) are in the minority and are skipped with their bar.
     */
    private static boolean isEditorViews(JTabbedPane pane) {
        int n = pane.getTabCount();
        int views = 0;
        for (int i = 0; i < n; i++) {
            if (EDITOR_VIEW_TITLES.contains(title(pane, i).toLowerCase(Locale.ROOT))) {
                views++;
            }
        }
        return n > 0 && views * 2 > n;
    }

    // ---- titles -------------------------------------------------------------------------------

    /**
     * A tab's visible title. Burp draws some tab headers with its own components (Repeater's editable
     * titles), so the label or text field inside the tab component is used when the title is empty.
     */
    static String title(JTabbedPane pane, int i) {
        String t = clean(pane.getTitleAt(i));
        if (!t.isEmpty()) {
            return t;
        }
        Component header = pane.getTabComponentAt(i);
        if (header != null) {
            String fromHeader = firstText(header);
            if (!fromHeader.isEmpty()) {
                return fromHeader;
            }
        }
        String tip = clean(pane.getToolTipTextAt(i));
        return tip.isEmpty() ? "#" + (i + 1) : tip;
    }

    private static String firstText(Component c) {
        Deque<Component> queue = new ArrayDeque<>();
        queue.add(c);
        while (!queue.isEmpty()) {
            Component cur = queue.removeFirst();
            String text = cur instanceof JLabel l ? l.getText()
                    : cur instanceof JTextComponent t ? t.getText()
                    : cur instanceof AbstractButton b ? null // close buttons and the like
                    : null;
            String cleaned = clean(text);
            if (!cleaned.isEmpty()) {
                return cleaned;
            }
            if (cur instanceof Container k) {
                for (Component child : k.getComponents()) {
                    queue.addLast(child);
                }
            }
        }
        return "";
    }

    private static String clean(String s) {
        return s == null ? "" : s.replaceAll("<[^>]*>", "").replace("&nbsp;", " ").trim();
    }

    static String windowTitle(Window w) {
        String t = w instanceof Frame f ? f.getTitle() : w instanceof Dialog d ? d.getTitle() : null;
        return t == null ? "" : t.trim();
    }

    private static String available(List<JTabbedPane> panes) {
        List<String> names = new ArrayList<>();
        for (JTabbedPane p : panes) {
            for (int i = 0; i < p.getTabCount() && names.size() < 40; i++) {
                names.add(title(p, i));
            }
        }
        return names.isEmpty() ? "(none)" : String.join(", ", names);
    }
}
