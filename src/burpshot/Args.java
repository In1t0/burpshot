package burpshot;

import java.awt.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Typed, lenient access to a JSON object received over MCP. Type errors surface as {@link ToolException}. */
final class Args {

    private final Map<?, ?> map;

    private Args(Map<?, ?> map) {
        this.map = map;
    }

    static Args of(Object value) throws ToolException {
        if (value == null) {
            return new Args(Map.of());
        }
        if (value instanceof Map<?, ?> m) {
            return new Args(m);
        }
        throw new ToolException("expected an object, got " + Json.write(value));
    }

    boolean has(String key) {
        return map.get(key) != null;
    }

    String str(String key) throws ToolException {
        String v = str(key, null);
        if (v == null) {
            throw new ToolException("missing parameter: " + key);
        }
        return v;
    }

    String str(String key, String fallback) {
        Object v = map.get(key);
        return v == null ? fallback : v instanceof String s ? s : Json.write(v);
    }

    int integer(String key, int fallback) throws ToolException {
        Integer v = integerOrNull(key);
        return v == null ? fallback : v;
    }

    Integer integerOrNull(String key) throws ToolException {
        Object v = map.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                // reported below
            }
        }
        throw new ToolException(key + " must be an integer");
    }

    boolean bool(String key, boolean fallback) throws ToolException {
        Object v = map.get(key);
        if (v == null) {
            return fallback;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s && (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false"))) {
            return Boolean.parseBoolean(s);
        }
        throw new ToolException(key + " must be true or false");
    }

    Args object(String key) throws ToolException {
        Object v = map.get(key);
        return v == null ? null : of(v);
    }

    /** A list of objects; a single object is accepted as a one-element list. */
    List<Args> objects(String key) throws ToolException {
        Object v = map.get(key);
        List<Args> out = new ArrayList<>();
        if (v == null) {
            return out;
        }
        if (v instanceof List<?> list) {
            for (Object o : list) {
                out.add(of(o));
            }
        } else {
            out.add(of(v));
        }
        return out;
    }

    /** A list of strings; a single string is accepted as a one-element list. */
    List<String> strings(String key) {
        Object v = map.get(key);
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) {
                    out.add(o instanceof String s ? s : Json.write(o));
                }
            }
        } else if (v != null) {
            out.add(v instanceof String s ? s : Json.write(v));
        }
        return out;
    }

    /** Reads {@code {x, y, width, height}}. */
    Rectangle rect() throws ToolException {
        int x = integer("x", 0);
        int y = integer("y", 0);
        Integer w = integerOrNull("width");
        Integer h = integerOrNull("height");
        if (w == null || h == null || w <= 0 || h <= 0) {
            throw new ToolException("rectangle needs positive width and height: " + this);
        }
        return new Rectangle(x, y, w, h);
    }

    Rectangle rect(String key) throws ToolException {
        Args a = object(key);
        return a == null ? null : a.rect();
    }

    @Override
    public String toString() {
        return Json.write(map);
    }
}
