package burpshot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/** Turns raw HTTP message bytes into the text that is shown and searched. */
final class HttpText {

    private static final int MAX_DECODED = 5 * 1024 * 1024;

    private HttpText() {
    }

    /** {@code note} says how the body was transformed, or is {@code null}. */
    record Decoded(String text, String note) {
    }

    static String display(byte[] raw, boolean decode) {
        return decoded(raw, decode).text();
    }

    /**
     * Headers and body as text. gzip/deflate bodies are decompressed when {@code decode} is set;
     * binary bodies are replaced with a one-line placeholder so the image stays readable.
     */
    static Decoded decoded(byte[] raw, boolean decode) {
        int split = headerEnd(raw);
        if (split < 0) {
            return new Decoded(Texts.decode(raw), null);
        }
        String head = Texts.decode(Arrays.copyOf(raw, split));
        byte[] body = Arrays.copyOfRange(raw, split, raw.length);
        if (body.length == 0) {
            return new Decoded(head, null);
        }
        String encoding = header(head, "content-encoding");
        String note = null;
        if (decode && encoding != null) {
            byte[] inflated = inflate(body, encoding.trim().toLowerCase(Locale.ROOT));
            if (inflated != null) {
                body = inflated;
                note = "body decoded from " + encoding.trim() + " (" + (raw.length - split) + " bytes on the wire)";
            }
        }
        if (isBinary(body)) {
            String type = header(head, "content-type");
            return new Decoded(head + "[binary body, " + body.length + " bytes" + (type == null ? "" : ", " + type.trim()) + "]", note);
        }
        return new Decoded(head + Texts.decode(body), note);
    }

    /** Offset just past the blank line ending the headers, or -1. */
    static int headerEnd(byte[] b) {
        for (int i = 0; i + 1 < b.length; i++) {
            if (b[i] == '\n') {
                if (b[i + 1] == '\n') {
                    return i + 2;
                }
                if (b[i + 1] == '\r' && i + 2 < b.length && b[i + 2] == '\n') {
                    return i + 3;
                }
            }
        }
        return -1;
    }

    private static String header(String head, String name) {
        return Matchers.headerValue(head, name);
    }

    private static byte[] inflate(byte[] body, String encoding) {
        try {
            InputStream in = switch (encoding) {
                case "gzip", "x-gzip" -> new GZIPInputStream(new java.io.ByteArrayInputStream(body));
                case "deflate" -> body.length > 1 && (body[0] & 0x0F) == 8 && ((body[0] & 0xFF) * 256 + (body[1] & 0xFF)) % 31 == 0
                        ? new InflaterInputStream(new java.io.ByteArrayInputStream(body))
                        : new InflaterInputStream(new java.io.ByteArrayInputStream(body), new Inflater(true));
                default -> null;
            };
            if (in == null) {
                return null;
            }
            try (in) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_DECODED) {
                        return null;
                    }
                }
                return out.toByteArray();
            }
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean isBinary(byte[] body) {
        int n = Math.min(body.length, 4096);
        int control = 0;
        for (int i = 0; i < n; i++) {
            int b = body[i] & 0xFF;
            if (b == 0) {
                return true;
            }
            if (b < 0x09 || (b > 0x0D && b < 0x20)) {
                control++;
            }
        }
        return n > 0 && control * 20 > n;
    }
}
