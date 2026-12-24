package burpshot;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.HierarchyEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The screenshot browser: a vertical grid of image thumbnails on the left, a large preview on the right.
 * <p>
 * Navigation: arrow keys move through the grid, the mouse wheel scrolls it, Enter opens, Delete removes.
 * While the tab is visible the output directory is polled every few seconds, so files added, edited or
 * removed by other programs show up without a manual refresh.
 */
final class GalleryPanel extends JPanel {

    private static final int RECENT_LIMIT = 200;
    private static final int POLL_MS = 3000;
    private static final int CELL_PAD = 8;
    private static final int CAPTION_H = 34;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    private final Settings settings;
    private final ShotStore store;
    private final ImageOpener opener;
    private final Runnable showSettings;

    private final DefaultListModel<Shot> model = new DefaultListModel<>();
    private final ThumbRenderer thumbRenderer = new ThumbRenderer();
    /**
     * Burp's applyThemeToComponent and look-and-feel switches call updateUI, which installs the default
     * renderer again and turns every cell into Shot.toString(). The renderer is pinned here instead.
     */
    private final JList<Shot> grid = new JList<>(model) {
        @Override
        public void setCellRenderer(ListCellRenderer<? super Shot> renderer) {
            super.setCellRenderer(thumbRenderer != null ? thumbRenderer : renderer);
        }

        @Override
        public ListCellRenderer<? super Shot> getCellRenderer() {
            return thumbRenderer != null ? thumbRenderer : super.getCellRenderer();
        }
    };
    private final JScrollPane gridScroll;
    private final PreviewPane preview;
    private final JLabel previewInfo = Ui.hint(" ");
    private final JLabel countLabel = Ui.hint(" ");
    private final JCheckBox followLatest = new JCheckBox("自动显示最新截图", true);
    private final JButton openButton = new JButton("打开");
    private final JButton deleteButton = new JButton("删除");
    private final JButton clearButton = new JButton("清空…");

    /** Background thread for directory listings, so slow disks never block the UI. */
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BurpShot-gallery");
        t.setDaemon(true);
        return t;
    });
    private final Timer poll = new Timer(POLL_MS, e -> pollDirectory());
    private final AtomicLong generation = new AtomicLong();
    private volatile long lastSignature;
    private boolean pollRunning;

    GalleryPanel(Settings settings, ShotStore store, ImageOpener opener, Runnable showSettings) {
        super(new BorderLayout());
        this.settings = settings;
        this.store = store;
        this.opener = opener;
        this.showSettings = showSettings;
        this.preview = new PreviewPane(this::reload, () -> openSelected());

        grid.setLayoutOrientation(JList.HORIZONTAL_WRAP);
        grid.setVisibleRowCount(-1);
        grid.setFixedCellWidth(Renderer.THUMB_WIDTH + 2 * CELL_PAD);
        grid.setFixedCellHeight(Renderer.THUMB_HEIGHT + CAPTION_H + 2 * CELL_PAD);
        grid.setCellRenderer(thumbRenderer);
        grid.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        grid.setDragEnabled(false);
        grid.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                selectionChanged();
            }
        });
        grid.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e) && indexAt(e.getPoint()) >= 0) {
                    openSelected();
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                popup(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                popup(e);
            }
        });
        bindKeys();

        gridScroll = new JScrollPane(grid, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        gridScroll.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, UIManager.getColor("Separator.foreground")));
        // One wheel notch moves one row of thumbnails.
        gridScroll.getVerticalScrollBar().setUnitIncrement(grid.getFixedCellHeight() / 3);
        gridScroll.getVerticalScrollBar().setBlockIncrement(grid.getFixedCellHeight() * 2);
        gridScroll.addMouseWheelListener(this::wheel);
        gridScroll.setWheelScrollingEnabled(false);
        gridScroll.setPreferredSize(new Dimension(columnsWidth(2), 0));
        gridScroll.setMinimumSize(new Dimension(columnsWidth(1), 0));
        gridScroll.getViewport().addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                grid.ensureIndexIsVisible(grid.getLeadSelectionIndex());
            }
        });

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, gridScroll, previewPanel());
        split.setBorder(null);
        split.setResizeWeight(0);
        split.setContinuousLayout(true);

        add(toolbar(), BorderLayout.NORTH);
        add(split, BorderLayout.CENTER);

        store.addListener(this::added);
        addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) {
                updatePolling();
            }
        });
        updateButtons();
        reload();
    }

    /** Stops polling and the background thread; called when the extension unloads. */
    void dispose() {
        poll.stop();
        io.shutdownNow();
    }

    /** Reloads from disk, keeping the current selection where the files still exist. */
    void reload() {
        long gen = generation.incrementAndGet();
        io.execute(() -> {
            ShotStore.Listing listing = store.recent(RECENT_LIMIT);
            long signature = store.signature();
            SwingUtilities.invokeLater(() -> {
                if (gen == generation.get()) {
                    lastSignature = signature;
                    apply(listing);
                }
            });
        });
    }

    // ---- layout -------------------------------------------------------------------------------

    private JComponent toolbar() {
        JButton refresh = new JButton("刷新");
        refresh.setToolTipText("重新读取截图目录（目录也会每 3 秒自动检查一次）");
        refresh.addActionListener(e -> reload());
        JButton folder = new JButton("打开目录");
        folder.addActionListener(e -> {
            if (!Desktops.open(settings.outputDir())) {
                Ui.warn(this, "无法打开: " + settings.outputDir());
            }
        });
        clearButton.setToolTipText("把截图目录里的所有 PNG 移到" + Ui.trashName());
        clearButton.addActionListener(e -> clearAll());
        followLatest.setToolTipText("有新截图时（包括 LLM 通过 MCP 生成的）自动选中它");

        JLabel title = new JLabel("截图");
        title.setFont(title.getFont().deriveFont(Font.BOLD));

        JPanel bar = new JPanel(new BorderLayout());
        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, UIManager.getColor("Separator.foreground")),
                BorderFactory.createEmptyBorder(6, 12, 6, 12)));
        bar.add(Ui.row(title, countLabel), BorderLayout.WEST);
        bar.add(Ui.row(followLatest, refresh, folder, clearButton), BorderLayout.EAST);
        return bar;
    }

    private JComponent previewPanel() {
        openButton.addActionListener(e -> openSelected());
        JButton menuButton = new JButton("▾");
        menuButton.setToolTipText("其他打开方式");
        menuButton.addActionListener(e -> {
            JPopupMenu m = new JPopupMenu();
            m.add(Ui.item("用系统默认应用打开", () -> withFirst(s -> opener.openWithSystem(s.file(), this))));
            m.add(Ui.item("设置打开方式…", showSettings));
            m.show(menuButton, 0, menuButton.getHeight());
        });
        JButton reveal = new JButton("在" + Ui.fileManagerName() + "中显示");
        reveal.addActionListener(e -> withFirst(s -> {
            if (!Desktops.reveal(s.file())) {
                Ui.warn(this, "无法打开: " + s.file().getParent());
            }
        }));
        JButton copy = new JButton("复制图片");
        copy.addActionListener(e -> withFirst(s -> copyImage(s.file())));
        deleteButton.addActionListener(e -> deleteSelected());

        JPanel actions = new JPanel(new BorderLayout());
        actions.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, UIManager.getColor("Separator.foreground")),
                BorderFactory.createEmptyBorder(6, 12, 6, 8)));
        actions.add(previewInfo, BorderLayout.CENTER);
        JPanel buttons = Ui.row(openButton, menuButton, reveal, copy, deleteButton);
        actions.add(buttons, BorderLayout.EAST);

        JPanel p = new JPanel(new BorderLayout());
        p.add(preview, BorderLayout.CENTER);
        p.add(actions, BorderLayout.SOUTH);
        p.setMinimumSize(new Dimension(320, 0));
        return p;
    }

    private void bindKeys() {
        InputMap in = grid.getInputMap(JComponent.WHEN_FOCUSED);
        ActionMap am = grid.getActionMap();
        in.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "burpshot.open");
        in.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "burpshot.open");
        in.put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "burpshot.delete");
        in.put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0), "burpshot.delete");
        in.put(KeyStroke.getKeyStroke(KeyEvent.VK_HOME, 0), "burpshot.first");
        in.put(KeyStroke.getKeyStroke(KeyEvent.VK_END, 0), "burpshot.last");
        in.put(KeyStroke.getKeyStroke(KeyEvent.VK_C, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()), "burpshot.copy");
        in.put(KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), "burpshot.reload");
        am.put("burpshot.open", Ui.action(this::openSelected));
        am.put("burpshot.delete", Ui.action(this::deleteSelected));
        am.put("burpshot.first", Ui.action(() -> select(0)));
        am.put("burpshot.last", Ui.action(() -> select(model.size() - 1)));
        am.put("burpshot.copy", Ui.action(() -> withFirst(s -> copyImage(s.file()))));
        am.put("burpshot.reload", Ui.action(this::reload));
        grid.setToolTipText(null);
    }

    private static int columnsWidth(int columns) {
        return columns * (Renderer.THUMB_WIDTH + 2 * CELL_PAD) + 18;
    }

    // ---- data ---------------------------------------------------------------------------------

    private void apply(ShotStore.Listing listing) {
        List<Path> selected = selectedFiles();
        Shot lead = grid.getSelectedValue();
        List<Shot> shots = listing.shots();

        boolean same = shots.size() == model.size();
        for (int i = 0; same && i < shots.size(); i++) {
            same = shots.get(i).sameAs(model.get(i));
        }
        if (!same) {
            model.clear();
            model.addAll(shots);
            List<Integer> keep = new ArrayList<>();
            for (int i = 0; i < shots.size(); i++) {
                if (selected.contains(shots.get(i).file())) {
                    keep.add(i);
                }
            }
            if (keep.isEmpty()) {
                select(shots.isEmpty() ? -1 : 0);
            } else {
                grid.setSelectedIndices(keep.stream().mapToInt(Integer::intValue).toArray());
                if (lead != null) {
                    for (int i : keep) {
                        if (shots.get(i).file().equals(lead.file())) {
                            grid.addSelectionInterval(i, i);
                            grid.ensureIndexIsVisible(i);
                        }
                    }
                }
            }
        }
        int total = listing.total();
        countLabel.setText(total == 0 ? "目录里没有截图"
                : total > shots.size() ? total + " 张（显示最近 " + shots.size() + " 张）" : total + " 张");
        countLabel.setToolTipText(settings.outputDir().toString());
        selectionChanged();
    }

    private void added(Shot shot) {
        // Saved by this extension: show it immediately, the next poll will see the directory unchanged.
        for (int i = 0; i < model.size(); i++) {
            if (model.get(i).file().equals(shot.file())) {
                model.remove(i);
                break;
            }
        }
        model.add(0, shot);
        while (model.size() > RECENT_LIMIT) {
            model.remove(model.size() - 1);
        }
        if (followLatest.isSelected() || grid.isSelectionEmpty()) {
            select(0);
        }
        reloadCountOnly();
    }

    private void reloadCountOnly() {
        io.execute(() -> {
            int total = store.allFiles().size();
            long signature = store.signature();
            SwingUtilities.invokeLater(() -> {
                lastSignature = signature;
                countLabel.setText(total == 0 ? "目录里没有截图"
                        : total > model.size() ? total + " 张（显示最近 " + model.size() + " 张）" : total + " 张");
            });
        });
    }

    private void pollDirectory() {
        io.execute(() -> {
            long signature = store.signature();
            if (signature != lastSignature) {
                SwingUtilities.invokeLater(this::reload);
            }
        });
    }

    private void updatePolling() {
        boolean want = isShowing();
        if (want && !pollRunning) {
            poll.start();
            pollRunning = true;
            pollDirectory();
        } else if (!want && pollRunning) {
            poll.stop();
            pollRunning = false;
        }
    }

    // ---- selection ----------------------------------------------------------------------------

    private void select(int index) {
        if (index >= 0 && index < model.size()) {
            grid.setSelectedIndex(index);
            grid.ensureIndexIsVisible(index);
        } else {
            grid.clearSelection();
        }
        selectionChanged();
    }

    private void selectionChanged() {
        List<Shot> sel = grid.getSelectedValuesList();
        Shot lead = grid.getLeadSelectionIndex() >= 0 && grid.getLeadSelectionIndex() < model.size()
                && grid.isSelectedIndex(grid.getLeadSelectionIndex()) ? model.get(grid.getLeadSelectionIndex())
                : sel.isEmpty() ? null : sel.get(0);
        preview.show(lead);
        if (lead == null) {
            previewInfo.setText(model.isEmpty() ? "截图后会显示在这里" : " ");
            previewInfo.setToolTipText(null);
        } else {
            String extra = sel.size() > 1 ? "    已选 " + sel.size() + " 张" : "";
            previewInfo.setText(lead.file().getFileName() + "    " + lead.width() + "×" + lead.height()
                    + "    " + lead.time().format(DATE_TIME) + extra);
            previewInfo.setToolTipText(lead.file().toString());
        }
        updateButtons();
    }

    private void updateButtons() {
        boolean any = !grid.isSelectionEmpty();
        openButton.setEnabled(any);
        deleteButton.setEnabled(any);
        clearButton.setEnabled(!model.isEmpty());
        openButton.setToolTipText(opener.describe() + "（回车）");
        int n = grid.getSelectedIndices().length;
        deleteButton.setText(n > 1 ? "删除 " + n + " 张" : "删除");
        deleteButton.setToolTipText("移到" + Ui.trashName() + "（Delete 键）");
    }

    private List<Path> selectedFiles() {
        return grid.getSelectedValuesList().stream().map(Shot::file).toList();
    }

    private void withFirst(java.util.function.Consumer<Shot> action) {
        int lead = grid.getLeadSelectionIndex();
        Shot s = lead >= 0 && lead < model.size() && grid.isSelectedIndex(lead) ? model.get(lead) : grid.getSelectedValue();
        if (s != null) {
            action.accept(s);
        }
    }

    private int indexAt(Point p) {
        int i = grid.locationToIndex(p);
        return i >= 0 && grid.getCellBounds(i, i).contains(p) ? i : -1;
    }

    // ---- actions ------------------------------------------------------------------------------

    private void openSelected() {
        List<Shot> sel = grid.getSelectedValuesList();
        if (sel.size() > 5) {
            int answer = JOptionPane.showConfirmDialog(this, "要同时打开 " + sel.size() + " 张截图吗？", "BurpShot",
                    JOptionPane.OK_CANCEL_OPTION);
            if (answer != JOptionPane.OK_OPTION) {
                return;
            }
        }
        for (Shot s : sel) {
            opener.open(s.file(), this);
        }
    }

    private void deleteSelected() {
        List<Path> files = selectedFiles();
        if (files.isEmpty()) {
            return;
        }
        String what = files.size() == 1 ? files.get(0).getFileName().toString() : files.size() + " 张截图";
        if (!confirmRemoval("删除 " + what + "？", files.size())) {
            return;
        }
        int next = grid.getMinSelectionIndex();
        remove(files, next);
    }

    private void clearAll() {
        io.execute(() -> {
            List<Path> all = store.allFiles();
            SwingUtilities.invokeLater(() -> {
                if (all.isEmpty()) {
                    reload();
                    return;
                }
                if (confirmRemoval("清空截图目录里的全部 " + all.size() + " 张截图？\n" + settings.outputDir(), all.size())) {
                    remove(all, 0);
                }
            });
        });
    }

    private boolean confirmRemoval(String question, int count) {
        String detail = store.canRestoreRemoved()
                ? "文件会移到" + Ui.trashName() + "，需要时可以从那里恢复。"
                : ShotStore.trashSupported()
                ? "截图目录在网络位置上，没有" + Ui.trashName() + "，文件会被直接删除，无法恢复。"
                : "这个系统不支持" + Ui.trashName() + "，文件会被直接删除，无法恢复。";
        Object[] options = {count > 1 ? "删除 " + count + " 张" : "删除", "取消"};
        int answer = JOptionPane.showOptionDialog(this, question + "\n\n" + detail, "BurpShot",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE, null, options, options[1]);
        return answer == 0;
    }

    private void remove(List<Path> files, int selectAfter) {
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        io.execute(() -> {
            List<Path> failed = store.remove(files);
            ShotStore.Listing listing = store.recent(RECENT_LIMIT);
            long signature = store.signature();
            SwingUtilities.invokeLater(() -> {
                setCursor(null);
                generation.incrementAndGet();
                lastSignature = signature;
                grid.clearSelection();
                apply(listing);
                select(Math.min(selectAfter, model.size() - 1));
                if (!failed.isEmpty()) {
                    Ui.warn(this, failed.size() + " 个文件没能删除，例如:\n" + failed.get(0));
                }
            });
        });
    }

    private void copyImage(Path file) {
        try {
            BufferedImage img = ImageIO.read(file.toFile());
            if (img == null || !Clipboards.copyImage(img, file)) {
                Ui.warn(this, "无法复制图片");
            }
        } catch (IOException ex) {
            Ui.warn(this, "读取失败: " + ex.getMessage());
        }
    }

    private void popup(MouseEvent e) {
        if (!e.isPopupTrigger()) {
            return;
        }
        int index = indexAt(e.getPoint());
        if (index < 0) {
            return;
        }
        if (!grid.isSelectedIndex(index)) {
            grid.setSelectedIndex(index);
        }
        int n = grid.getSelectedIndices().length;
        Shot shot = model.get(index);
        JPopupMenu menu = new JPopupMenu();
        menu.add(Ui.item(n > 1 ? "打开 " + n + " 张" : "打开", this::openSelected));
        menu.add(Ui.item("用系统默认应用打开", () -> opener.openWithSystem(shot.file(), this)));
        menu.add(Ui.item("在" + Ui.fileManagerName() + "中显示", () -> {
            if (!Desktops.reveal(shot.file())) {
                Ui.warn(this, "无法打开: " + shot.file().getParent());
            }
        }));
        menu.addSeparator();
        menu.add(Ui.item("复制图片", () -> copyImage(shot.file())));
        menu.add(Ui.item("复制路径", () -> Clipboards.copyText(String.join("\n",
                selectedFiles().stream().map(Path::toString).toList()))));
        menu.addSeparator();
        menu.add(Ui.item(n > 1 ? "删除 " + n + " 张…" : "删除…", this::deleteSelected));
        menu.show(grid, e.getX(), e.getY());
    }

    /** Scrolls by whole rows so the wheel and trackpad move predictably. */
    private void wheel(MouseWheelEvent e) {
        JScrollBar bar = gridScroll.getVerticalScrollBar();
        double rows = e.getPreciseWheelRotation();
        int delta = (int) Math.round(rows * (e.getScrollType() == MouseWheelEvent.WHEEL_UNIT_SCROLL
                ? bar.getUnitIncrement() * Math.max(1, e.getScrollAmount()) : bar.getBlockIncrement()));
        if (delta == 0) {
            delta = rows > 0 ? 1 : rows < 0 ? -1 : 0;
        }
        bar.setValue(bar.getValue() + delta);
    }

    // ---- rendering ----------------------------------------------------------------------------

    /** Image thumbnail with name and time underneath; selection is a rounded outline. */
    private final class ThumbRenderer extends JComponent implements ListCellRenderer<Shot> {
        private Shot shot;
        private boolean selected;
        private boolean lead;

        @Override
        public Component getListCellRendererComponent(JList<? extends Shot> list, Shot value, int index,
                                                      boolean isSelected, boolean cellHasFocus) {
            shot = value;
            selected = isSelected;
            lead = cellHasFocus;
            setToolTipText(value.file().getFileName() + "  " + value.width() + "×" + value.height());
            return this;
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                Decor.hints(g2);
                int w = getWidth();
                int h = getHeight();
                Color bg = grid.getBackground();
                g2.setColor(bg);
                g2.fillRect(0, 0, w, h);

                int tx = CELL_PAD;
                int ty = CELL_PAD;
                int tw = Renderer.THUMB_WIDTH;
                int th = Renderer.THUMB_HEIGHT;
                Color sel = grid.getSelectionBackground();
                if (selected) {
                    g2.setColor(new Color(sel.getRed(), sel.getGreen(), sel.getBlue(), 40));
                    g2.fill(new RoundRectangle2D.Double(2, 2, w - 4, h - 4, 10, 10));
                }

                // tile background so small or white images have a visible edge
                g2.setColor(tileColor(bg));
                g2.fill(new RoundRectangle2D.Double(tx, ty, tw, th, 6, 6));

                BufferedImage img = shot.thumbnail();
                // fit the tile, but never enlarge tiny images past their own pixels
                double s = Math.min(1.0, Math.min((double) tw / img.getWidth(), (double) th / img.getHeight()));
                int iw = (int) Math.round(img.getWidth() * s);
                int ih = (int) Math.round(img.getHeight() * s);
                int ix = tx + (tw - iw) / 2;
                int iy = ty + (th - ih) / 2;
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g2.drawImage(img, ix, iy, iw, ih, null);
                g2.setColor(UIManager.getColor("Separator.foreground"));
                g2.drawRect(ix, iy, iw - 1, ih - 1);

                if (selected) {
                    g2.setColor(sel);
                    g2.setStroke(new BasicStroke(lead ? 2.5f : 1.5f));
                    g2.draw(new RoundRectangle2D.Double(tx - 3, ty - 3, tw + 6, th + 6, 8, 8));
                }

                Font f = grid.getFont();
                Font small = f.deriveFont(f.getSize2D() - 1f);
                g2.setFont(small);
                FontMetrics fm = g2.getFontMetrics();
                int y = ty + th + 4 + fm.getAscent();
                g2.setColor(grid.getForeground());
                g2.drawString(ellipsize(shot.file().getFileName().toString(), fm, tw), tx, y);
                g2.setColor(UIManager.getColor("Label.disabledForeground"));
                String when = shot.time().toLocalDate().equals(LocalDate.now())
                        ? shot.time().format(TIME) : shot.time().format(DATE_TIME);
                g2.drawString(when + "   " + shot.width() + "×" + shot.height(), tx, y + fm.getHeight());
            } finally {
                g2.dispose();
            }
        }

        private Color tileColor(Color bg) {
            boolean dark = (bg.getRed() + bg.getGreen() + bg.getBlue()) / 3 < 128;
            return dark ? bg.brighter() : new Color(0xEEF0F3);
        }

        private String ellipsize(String s, FontMetrics fm, int max) {
            if (fm.stringWidth(s) <= max) {
                return s;
            }
            // keep the end, where timestamps make names distinct
            String dots = "…";
            int keepEnd = Math.min(s.length(), 14);
            String tail = s.substring(s.length() - keepEnd);
            for (int i = s.length() - keepEnd; i > 0; i--) {
                String candidate = s.substring(0, i) + dots + tail;
                if (fm.stringWidth(candidate) <= max) {
                    return candidate;
                }
            }
            return dots + tail;
        }
    }
}
