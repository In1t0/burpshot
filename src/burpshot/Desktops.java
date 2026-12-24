package burpshot;

import java.awt.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Opens files and folders with the OS. {@link Desktop} covers macOS and Windows; on Linux it depends on
 * the desktop environment, so {@code xdg-open} is tried when it fails. Errors are reported as {@code false}.
 */
final class Desktops {

    private Desktops() {
    }

    static boolean open(Path path) {
        try {
            if (Files.isDirectory(path)) {
                Files.createDirectories(path);
            }
        } catch (IOException e) {
            return false;
        }
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(path.toFile());
                return true;
            }
        } catch (IOException | RuntimeException e) {
            // fall through to the platform command
        }
        return Ui.LINUX && start(List.of("xdg-open", path.toString()));
    }

    /** Shows the file selected in Finder / Explorer when possible, otherwise opens its folder. */
    static boolean reveal(Path file) {
        if (Ui.WINDOWS) {
            // Java has no BROWSE_FILE_DIR on Windows. Explorer always exits with 1, so the exit code is ignored.
            // "/select," and the path are separate arguments, so paths with spaces get quoted correctly.
            if (start(List.of("explorer.exe", "/select,", file.toAbsolutePath().toString()))) {
                return true;
            }
        } else {
            try {
                Desktop d = Desktop.getDesktop();
                if (d.isSupported(Desktop.Action.BROWSE_FILE_DIR)) {
                    d.browseFileDirectory(file.toFile());
                    return true;
                }
            } catch (RuntimeException ignored) {
                // fall through to opening the folder
            }
        }
        return open(file.getParent());
    }

    /** Starts a process without waiting for it; {@code false} if it could not be started at all. */
    private static boolean start(List<String> command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }
}
