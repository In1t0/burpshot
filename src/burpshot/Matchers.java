package burpshot;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Selects character ranges in HTTP message text, for redaction and highlighting.
 * A rule is one of {@code text}, {@code regex}, {@code header}, {@code param} or {@code lines}.
 */
final class Matchers {

    record Range(int start, int end) {
    }

    private static final long REGEX_BUDGET_NANOS = 2_000_000_000L;
    private static final int MAX_MATCHES = 10_000;

    private static final Pattern REQUEST_LINE = Pattern.compile("^[A-Z]+ \\S+ HTTP/\\d(\\.\\d)?$");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*");
    private static final Pattern COOKIE_PAIR = Pattern.compile("([^=;\\s]+)=([^;]*)");
    private static final Pattern AUTH_SCHEME = Pattern.compile("(?i)^(Basic|Bearer|Digest|NTLM|Negotiate|Token|AWS4-HMAC-SHA256)\\s+");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern CN_ID = Pattern.compile("(?<!\\d)\\d{17}[\\dXx](?!\\d)");

    private static final List<String> SECRET_HEADERS = List.of("x-api-key", "api-key", "apikey", "x-auth-token",
            "x-access-token", "x-csrf-token", "x-xsrf-token", "x-amz-security-token", "token");
    private static final List<String> SECRET_PARAMS = List.of("token", "access_token", "refresh_token", "id_token",
            "password", "passwd", "pwd", "pass", "secret", "client_secret", "api_key", "apikey", "session",
            "sessionid", "session_id", "jsessionid", "phpsessid", "csrf_token", "_csrf", "ticket");

    static final List<String> PRESETS = List.of("credentials", "pii", "host");

    private Matchers() {
    }

    // ---- rules --------------------------------------------------------------------------------

    static List<Range> find(String text, Args rule) throws ToolException {
        List<Range> all;
        if (rule.has("text") || rule.has("regex")) {
            all = regex(text, compile(rule));
        } else if (rule.has("header")) {
            all = header(text, rule.str("header"));
        } else if (rule.has("param")) {
            all = param(text, rule.str("param"), rule.bool("ignore_case", false));
        } else if (rule.has("lines")) {
            all = lines(text, rule.str("lines"));
        } else {
            throw new ToolException("rule needs one of text / regex / header / param / lines: " + rule);
        }
        Integer occurrence = rule.integerOrNull("occurrence");
        if (occurrence != null) {
            return occurrence >= 1 && occurrence <= all.size() ? List.of(all.get(occurrence - 1)) : List.of();
        }
        return all;
    }

    /** Pattern for a {@code text} or {@code regex} rule, or {@code null} if the rule has neither. */
    static Pattern compile(Args rule) throws ToolException {
        int flags = rule.bool("ignore_case", false) ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0;
        if (rule.has("text")) {
            String t = rule.str("text");
            if (t.isEmpty()) {
                throw new ToolException("text must not be empty");
            }
            return Pattern.compile(Pattern.quote(t), flags);
        }
        if (rule.has("regex")) {
            try {
                return Pattern.compile(rule.str("regex"), flags | Pattern.MULTILINE);
            } catch (PatternSyntaxException e) {
                throw new ToolException("bad regex: " + e.getDescription());
            }
        }
        return null;
    }

    /** All matches; if the pattern has a capturing group that participated, group 1 is used. */
    static List<Range> regex(CharSequence text, Pattern p) throws ToolException {
        List<Range> out = new ArrayList<>();
        Matcher m = p.matcher(new Deadline(text, System.nanoTime() + REGEX_BUDGET_NANOS));
        try {
            while (m.find() && out.size() < MAX_MATCHES) {
                int s = m.start();
                int e = m.end();
                if (m.groupCount() >= 1 && m.start(1) >= 0) {
                    s = m.start(1);
                    e = m.end(1);
                }
                if (e > s) {
                    out.add(new Range(s, e));
                }
            }
        } catch (Deadline.Expired ex) {
            throw new ToolException("regex took too long: " + p.pattern());
        }
        return out;
    }

    /** Values of a header, in the header block only. */
    static List<Range> header(String text, String name) {
        List<Range> out = new ArrayList<>();
        List<int[]> lines = lineSpans(text);
        for (int i = 1; i < lines.size(); i++) {
            int[] l = lines.get(i);
            if (l[0] == l[1]) {
                break;
            }
            int colon = text.indexOf(':', l[0]);
            if (colon < 0 || colon >= l[1] || !text.substring(l[0], colon).trim().equalsIgnoreCase(name)) {
                continue;
            }
            int s = colon + 1;
            while (s < l[1] && text.charAt(s) == ' ') {
                s++;
            }
            if (s < l[1]) {
                out.add(new Range(s, l[1]));
            }
        }
        return out;
    }

    static String headerValue(String text, String name) {
        List<Range> r = header(text, name);
        return r.isEmpty() ? null : text.substring(r.get(0).start(), r.get(0).end()).trim();
    }

    /** Values of a parameter in query strings, form bodies, cookies, JSON and XML. */
    static List<Range> param(String text, String name, boolean ignoreCase) throws ToolException {
        String q = Pattern.quote(name);
        int flags = Pattern.MULTILINE | (ignoreCase ? Pattern.CASE_INSENSITIVE : 0);
        List<Range> out = new ArrayList<>();
        out.addAll(regex(text, Pattern.compile("(?:^|[?&;\\s])" + q + "=([^&\\s;#\"]*)", flags)));
        Pattern json = Pattern.compile("\"" + q + "\"\\s*:\\s*(?:\"((?:[^\"\\\\\\n]|\\\\.)*)\"|(-?\\d[\\d.eE+-]*|true|false))", flags);
        Matcher m = json.matcher(new Deadline(text, System.nanoTime() + REGEX_BUDGET_NANOS));
        try {
            while (m.find()) {
                int g = m.start(1) >= 0 ? 1 : 2;
                if (m.end(g) > m.start(g)) {
                    out.add(new Range(m.start(g), m.end(g)));
                }
            }
        } catch (Deadline.Expired ex) {
            throw new ToolException("parameter search took too long");
        }
        out.addAll(regex(text, Pattern.compile("<" + q + "(?:\\s[^>]*)?>([^<]+)</" + q + ">", flags)));
        return merge(out);
    }

    static List<Range> lines(String text, String spec) throws ToolException {
        List<int[]> spans = lineSpans(text);
        BitSet set = parseLineSpec(spec, spans.size());
        List<Range> out = new ArrayList<>();
        for (int i = set.nextSetBit(0); i >= 0; ) {
            int j = set.nextClearBit(i);
            out.add(new Range(spans.get(i)[0], spans.get(j - 1)[1]));
            i = set.nextSetBit(j);
        }
        return out;
    }

    // ---- presets ------------------------------------------------------------------------------

    /**
     * Built-in redaction sets. {@code host} is the target host taken from the request, so it can also be
     * hidden in the response.
     */
    static List<Range> preset(String text, String name, String host) throws ToolException {
        List<Range> out = new ArrayList<>();
        switch (name.toLowerCase(Locale.ROOT)) {
            case "credentials" -> {
                for (String h : List.of("authorization", "proxy-authorization")) {
                    for (Range r : header(text, h)) {
                        Matcher m = AUTH_SCHEME.matcher(text.substring(r.start(), r.end()));
                        out.add(m.find() ? new Range(r.start() + m.end(), r.end()) : r);
                    }
                }
                for (String h : SECRET_HEADERS) {
                    out.addAll(header(text, h));
                }
                for (Range r : header(text, "cookie")) {
                    Matcher m = COOKIE_PAIR.matcher(text).region(r.start(), r.end());
                    while (m.find()) {
                        if (m.end(2) > m.start(2)) {
                            out.add(new Range(m.start(2), m.end(2)));
                        }
                    }
                }
                for (Range r : header(text, "set-cookie")) {
                    Matcher m = COOKIE_PAIR.matcher(text).region(r.start(), r.end());
                    if (m.find() && m.end(2) > m.start(2)) {
                        out.add(new Range(m.start(2), m.end(2)));
                    }
                }
                out.addAll(regex(text, JWT));
                for (String p : SECRET_PARAMS) {
                    out.addAll(param(text, p, true));
                }
            }
            case "pii" -> {
                out.addAll(regex(text, PHONE));
                out.addAll(regex(text, EMAIL));
                out.addAll(regex(text, CN_ID));
            }
            case "host" -> {
                if (host != null && !host.isBlank()) {
                    out.addAll(regex(text, Pattern.compile(Pattern.quote(host), Pattern.CASE_INSENSITIVE)));
                }
            }
            default -> throw new ToolException("unknown redact_preset \"" + name + "\", available: " + PRESETS);
        }
        return merge(out);
    }

    /** Host from the Host header (or HTTP/2 :authority), without the port. */
    static String hostOf(String request) {
        if (request == null) {
            return null;
        }
        String h = headerValue(request, "host");
        if (h == null) {
            h = headerValue(request, ":authority");
        }
        if (h == null) {
            return null;
        }
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            return end > 0 ? h.substring(0, end + 1) : h;
        }
        int colon = h.indexOf(':');
        return colon > 0 ? h.substring(0, colon) : h;
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** Shrinks a range to leave {@code keepStart}/{@code keepEnd} characters visible; too-short ranges stay whole. */
    static Range keep(Range r, int keepStart, int keepEnd) {
        int s = r.start() + Math.max(0, keepStart);
        int e = r.end() - Math.max(0, keepEnd);
        return e > s ? new Range(s, e) : r;
    }

    static List<Range> merge(List<Range> ranges) {
        List<Range> sorted = new ArrayList<>(ranges);
        sorted.sort(Comparator.comparingInt(Range::start));
        List<Range> out = new ArrayList<>();
        for (Range r : sorted) {
            if (!out.isEmpty() && r.start() <= out.get(out.size() - 1).end()) {
                Range last = out.remove(out.size() - 1);
                out.add(new Range(last.start(), Math.max(last.end(), r.end())));
            } else {
                out.add(r);
            }
        }
        return out;
    }

    /** Line spans {@code [start, end)}, excluding the line terminator. */
    static List<int[]> lineSpans(CharSequence text) {
        List<int[]> out = new ArrayList<>();
        int start = 0;
        int n = text.length();
        for (int i = 0; i < n; i++) {
            if (text.charAt(i) == '\n') {
                int end = i > start && text.charAt(i - 1) == '\r' ? i - 1 : i;
                out.add(new int[]{start, end});
                start = i + 1;
            }
        }
        int end = n > start && text.charAt(n - 1) == '\r' ? n - 1 : n;
        out.add(new int[]{start, end});
        return out;
    }

    /** Parses {@code "1-20,35,40-"} (1-based, inclusive) into 0-based line indexes. */
    static BitSet parseLineSpec(String spec, int lineCount) throws ToolException {
        BitSet set = new BitSet();
        for (String part : spec.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            try {
                int dash = p.indexOf('-');
                int a = Integer.parseInt((dash < 0 ? p : p.substring(0, dash)).trim());
                int b = dash < 0 ? a : p.substring(dash + 1).isBlank() ? lineCount : Integer.parseInt(p.substring(dash + 1).trim());
                a = Math.max(1, a);
                b = Math.min(lineCount, b);
                if (a <= b) {
                    set.set(a - 1, b);
                }
            } catch (NumberFormatException e) {
                throw new ToolException("bad line range \"" + p + "\", expected e.g. \"1-20,35\"");
            }
        }
        return set;
    }

    static boolean looksLikeRequestLine(String line) {
        return REQUEST_LINE.matcher(line).matches();
    }

    /** Stops runaway regexes: every few thousand reads, checks the time budget. */
    private record Deadline(CharSequence inner, long deadline, int[] reads) implements CharSequence {

        static final class Expired extends RuntimeException {
            Expired() {
                super(null, null, false, false);
            }
        }

        Deadline(CharSequence inner, long deadline) {
            this(inner, deadline, new int[1]);
        }

        @Override
        public char charAt(int index) {
            if ((++reads[0] & 0xFFF) == 0 && System.nanoTime() > deadline) {
                throw new Expired();
            }
            return inner.charAt(index);
        }

        @Override
        public int length() {
            return inner.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Deadline(inner.subSequence(start, end), deadline, reads);
        }

        @Override
        public String toString() {
            return inner.toString();
        }
    }
}
