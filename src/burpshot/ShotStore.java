package burpshot;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * The output directory: saves PNGs, lists them newest first, removes them, and tells the UI about new
 * files. Thumbnails are cached by path, modification time and size, so repeated listings only decode
 * files that are new or were changed by another program. Thread-safe; everything except
 * {@link #addListener} blocks on disk, so call it off the EDT.
 */
final class ShotStore {

    /** {@code total} counts all PNGs in the directory, {@code shots} only the newest ones. */
    record Listing(List<Shot> shots, int total) {
    }

    private record FileInfo(Path path, long modified, long size) {
    }

    private record Cached(long modified, long size, Shot shot) {
    }

    private final Settings settings;
    private final List<Consumer<Shot>> listeners = new CopyOnWriteArrayList<>();
    private final Map<Path, Cached> cache = new ConcurrentHashMap<>();

    ShotStore(Settings settings) {
        this.settings = settings;
    }

    /** Listeners are called on the EDT. */
    void addListener(Consumer<Shot> listener) {
        listeners.add(listener);
    }

    /**
     * Writes {@code image} as PNG. {@code fileName} overrides the configured pattern; it is sanitised
     * and never overwrites an existing file.
     */
    Shot save(BufferedImage image, String tool, String host, String fileName) throws IOException {
        LocalDateTime now = LocalDateTime.now();
        String base = fileName != null && !fileName.isBlank()
                ? FileNames.format(fileName.replaceFirst("(?i)\\.png$", ""), tool, host, now)
                : FileNames.format(settings.filePattern(), tool, host, now);
        Path file = FileNames.writePng(image, settings.outputDir(), base);
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        long modified = attrs.lastModifiedTime().toMillis();
        Shot shot = new Shot(file, image.getWidth(), image.getHeight(), localTime(modified), Renderer.thumbnail(image));
        cache.put(file, new Cached(modified, attrs.size(), shot));
        SwingUtilities.invokeLater(() -> listeners.forEach(l -> l.accept(shot)));
        return shot;
    }

    /** The newest {@code limit} screenshots with thumbnails. */
    Listing recent(int limit) {
        List<FileInfo> files = list();
        List<Shot> shots = new ArrayList<>();
        Set<Path> shown = new HashSet<>();
        for (FileInfo f : files) {
            if (shots.size() >= limit) {
                break;
            }
            Cached c = cache.get(f.path());
            if (c == null || c.modified() != f.modified() || c.size() != f.size()) {
                Shot s = readShot(f);
                if (s == null) {
                    continue; // unreadable, or still being written by another program
                }
                c = new Cached(f.modified(), f.size(), s);
                cache.put(f.path(), c);
            }
            shots.add(c.shot());
            shown.add(f.path());
        }
        cache.keySet().retainAll(shown);
        return new Listing(shots, files.size());
    }

    /** Newest first, without decoding anything. */
    List<Path> recentFiles(int limit) {
        return list().stream().limit(limit).map(FileInfo::path).toList();
    }

    List<Path> allFiles() {
        return list().stream().map(FileInfo::path).toList();
    }

    /** Changes whenever a PNG in the output directory is added, removed or rewritten. Does not decode. */
    long signature() {
        long h = settings.outputDir().hashCode();
        for (FileInfo f : list()) {
            h = 31 * h + f.path().getFileName().hashCode();
            h = 31 * h + Long.hashCode(f.modified());
            h = 31 * h + Long.hashCode(f.size());
        }
        return h;
    }

    static boolean trashSupported() {
        return Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH);
    }

    /** Whether removed screenshots can be restored. Network folders on Windows have no Recycle Bin. */
    boolean canRestoreRemoved() {
        return trashSupported() && !(Ui.WINDOWS && settings.outputDir().toString().startsWith("\\\\"));
    }

    /**
     * Moves PNGs that sit directly in the output directory to the trash, or deletes them where there is no
     * trash. Anything else is refused.
     *
     * @return the files that could not be removed
     */
    List<Path> remove(Collection<Path> files) {
        List<Path> failed = new ArrayList<>();
        Path dir;
        try {
            dir = settings.outputDir().toRealPath();
        } catch (IOException e) {
            return new ArrayList<>(files);
        }
        boolean trash = trashSupported();
        for (Path f : files) {
            try {
                Path real = f.toRealPath();
                if (!dir.equals(real.getParent()) || !isPng(real) || !Files.isRegularFile(real)) {
                    failed.add(f);
                    continue;
                }
                boolean ok;
                if (trash) {
                    ok = Desktop.getDesktop().moveToTrash(real.toFile());
                } else {
                    Files.delete(real);
                    ok = true;
                }
                if (ok) {
                    cache.remove(f);
                } else {
                    failed.add(f);
                }
            } catch (NoSuchFileException e) {
                cache.remove(f); // already gone
            } catch (IOException | RuntimeException e) {
                failed.add(f);
            }
        }
        return failed;
    }

    /**
     * Resolves a file name, or a path, to an existing PNG inside the output directory. Anything outside
     * it is rejected, so callers over MCP cannot read arbitrary files.
     */
    Path resolve(String nameOrPath) throws IOException {
        if (nameOrPath == null || nameOrPath.isBlank()) {
            throw new IOException("file name is empty");
        }
        Path dir = settings.outputDir().toRealPath();
        Path given = Path.of(nameOrPath);
        Path candidate = given.isAbsolute() ? given : dir.resolve(given);
        Path real;
        try {
            real = candidate.toRealPath();
        } catch (NoSuchFileException e) {
            throw new IOException("no such screenshot: " + nameOrPath);
        }
        if (!real.startsWith(dir) || !isPng(real)) {
            throw new IOException("only PNG files in " + dir + " can be used");
        }
        return real;
    }

    static BufferedImage read(Path file) throws IOException {
        BufferedImage img = ImageIO.read(file.toFile());
        if (img == null) {
            throw new IOException("not a readable image: " + file.getFileName());
        }
        return img;
    }

    /** PNGs directly in the output directory, newest first. Hidden files are skipped. */
    private List<FileInfo> list() {
        Path dir = settings.outputDir();
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<FileInfo> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                if (!isPng(p) || p.getFileName().toString().startsWith(".")) {
                    continue;
                }
                try {
                    BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
                    if (a.isRegularFile()) {
                        out.add(new FileInfo(p, a.lastModifiedTime().toMillis(), a.size()));
                    }
                } catch (IOException ignored) {
                    // removed while listing
                }
            }
        } catch (IOException | UncheckedIOException e) {
            return List.of();
        }
        out.sort(Comparator.comparingLong(FileInfo::modified).reversed()
                .thenComparing(f -> f.path().getFileName().toString()));
        return out;
    }

    private static boolean isPng(Path p) {
        return p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".png");
    }

    private static Shot readShot(FileInfo f) {
        try {
            BufferedImage img = read(f.path());
            return new Shot(f.path(), img.getWidth(), img.getHeight(), localTime(f.modified()), Renderer.thumbnail(img));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static LocalDateTime localTime(long epochMillis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault());
    }
}
