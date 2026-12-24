package burpshot;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

final class Texts {

    private Texts() {
    }

    /** UTF-8 when the bytes are valid UTF-8, otherwise Latin-1 (one char per byte, like Burp's raw view). */
    static String decode(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }

    static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "\n… [truncated, " + (s.length() - max) + " more characters]";
    }

    /** Base64 PNG scaled to fit {@code maxEdge}, for returning to the model as image content. */
    static String previewBase64(BufferedImage image, int maxEdge) {
        BufferedImage fitted = Renderer.fit(image, maxEdge, maxEdge);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(fitted, "png", out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    static double previewScale(BufferedImage image, int maxEdge) {
        return Math.min(1.0, (double) maxEdge / Math.max(image.getWidth(), image.getHeight()));
    }
}
