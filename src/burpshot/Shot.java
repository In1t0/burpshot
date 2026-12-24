package burpshot;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.time.LocalDateTime;

/**
 * A saved screenshot. {@code time} is the file's last modification, so a file edited by another program
 * counts as a different shot. {@code thumbnail} is stored at {@link Renderer#THUMB_SCALE}x.
 */
record Shot(Path file, int width, int height, LocalDateTime time, BufferedImage thumbnail) {

    /** Same file and same version on disk. */
    boolean sameAs(Shot other) {
        return other != null && file.equals(other.file) && time.equals(other.time);
    }
}
