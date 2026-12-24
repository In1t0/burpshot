package burpshot;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

final class FileNames {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");

    private FileNames() {
    }

    /** Expands {tool} {host} {date} {time} and strips characters that are unsafe in file names. */
    static String format(String pattern, String tool, String host, LocalDateTime time) {
        String p = pattern == null || pattern.isBlank() ? Settings.DEFAULT_FILE_PATTERN : pattern;
        String name = p.replace("{tool}", nullToEmpty(tool))
                .replace("{host}", nullToEmpty(host))
                .replace("{date}", DATE.format(time))
                .replace("{time}", TIME.format(time))
                .replaceAll("[^\\p{L}\\p{N}._-]+", "_")
                .replaceAll("_{2,}", "_")
                // Windows silently drops trailing dots, which would make two names collide.
                .replaceAll("^[_.]+|[_.]+$", "");
        if (name.length() > 150) {
            name = name.substring(0, 150).replaceAll("[_.]+$", "");
        }
        if (name.isEmpty()) {
            return "burp_shot_" + TIME.format(time);
        }
        // Windows refuses CON, NUL, COM1 ... as file names, with or without an extension.
        String stem = name.contains(".") ? name.substring(0, name.indexOf('.')) : name;
        if (WINDOWS_RESERVED.matcher(stem).matches()) {
            name = "_" + name;
        }
        return name;
    }

    private static final java.util.regex.Pattern WINDOWS_RESERVED =
            java.util.regex.Pattern.compile("(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])");

    /**
     * Encodes to a temp file in {@code dir}, then moves it to {@code baseName.png}, adding a numeric suffix
     * instead of overwriting an existing file. Readers never see a half-written PNG.
     */
    static Path writePng(BufferedImage image, Path dir, String baseName) throws IOException {
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, ".burpshot-", ".tmp");
        try {
            if (!ImageIO.write(image, "png", tmp.toFile())) {
                throw new IOException("no PNG writer available");
            }
            for (int i = 0; ; i++) {
                Path target = dir.resolve(i == 0 ? baseName + ".png" : baseName + "_" + i + ".png");
                try {
                    return moveRetrying(tmp, target);
                } catch (FileAlreadyExistsException e) {
                    // try the next suffix
                }
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * On Windows, antivirus scanners and the search indexer open new files for a moment, and a rename during
     * that time fails with AccessDeniedException. A few short retries cover it.
     */
    private static Path moveRetrying(Path from, Path to) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                return Files.move(from, to);
            } catch (java.nio.file.AccessDeniedException e) {
                if (attempt >= 5) {
                    throw e;
                }
                try {
                    Thread.sleep(40L * (attempt + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
