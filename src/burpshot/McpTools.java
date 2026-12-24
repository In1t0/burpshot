package burpshot;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ByteArray;
import burp.api.montoya.ui.Theme;
import burp.api.montoya.ui.editor.EditorOptions;
import burp.api.montoya.ui.editor.HttpRequestEditor;
import burp.api.montoya.ui.editor.HttpResponseEditor;

import javax.swing.*;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The MCP tools. Everything an LLM needs to put Burp evidence into a report: find a request, render it
 * as an image with exact text-based redaction and numbered highlights, capture Burp's UI, annotate,
 * crop and combine images. All output goes to the BurpShot output directory; nothing is overwritten.
 */
final class McpTools {

    static final String INSTRUCTIONS = """
            This MCP server is the BurpShot extension running INSIDE Burp Suite. Use capture_burp_ui whenever the \
            user asks for the current Burp screen. For a specific Proxy/Repeater history packet that must be \
            captured without changing the visible Burp UI, use list_requests then capture_http_exchange with the \
            returned source and id; this uses Burp-native editors offscreen. For a response screenshot using \
            PortSwigger MCP, wait for send_http1_request or send_http2_request to return a non-null HTTP response, \
            then call list_requests with source=extension and the target host, and pass the matching id to \
            capture_http_exchange with show=both and redact_preset=[credentials]. Inspect the preview. If the send \
            tool returns httpResponse=null, there is no completed response to capture; do not claim otherwise. \
            capture_burp_ui with tab_name can select an existing Repeater tab for a full-window capture, then restore
            the prior top-level Burp tab. It does not send the Repeater request. PortSwigger create_repeater_tab and
            create_repeater_tab_http2 only create tabs; send_http1_request/send_http2_request send through Burp's
            extension API and do not populate a Repeater tab. A native Repeater response/elapsed-time status screenshot
            is available only after the Repeater request has actually been sent and its response is visible there.
            If no available tool can send that Repeater tab, ask the user to send it first. Do not claim a response-time
            status screenshot from capture_http_exchange: its offscreen editors do not include Repeater's bottom-right
            status bar.\
            Use capture_burp_ui whenever the user asks for the current Burp screen or a screenshot of a Burp page. \
            capture_burp_ui captures the live Burp interface; use target=window to preserve the whole Burp window, \
            including its tool tabs and layout. Do not replace that screenshot with a generated or reconstructed \
            HTTP image. Inspect the returned preview. annotate_image keeps the captured Burp pixels and adds only requested marks; it rejects \
            crops of Burp UI screenshots so the Burp window remains visible. Do not combine or redraw a Burp UI \
            screenshot. If sensitive text must be hidden, redact it in \
            capture_burp_ui and inspect the preview; text redaction only covers readable Swing text. Use annotate_image \
            for visible tables or labels that text redaction cannot reach. Return the original full-window capture \
            or its marked-up copy as the screenshot evidence.""";

    private static final int PREVIEW_EDGE = 1568;
    private static final int EDT_TIMEOUT_SECONDS = 20;
    private static final List<String> TARGETS = List.of("message", "message_pair", "tab", "window");

    private interface Tool {
        Map<String, Object> call(Args args) throws ToolException;
    }

    private record Def(String name, String title, String description, Map<String, Object> schema, boolean readOnly, Tool impl) {
    }

    private final MontoyaApi api;
    private final Settings settings;
    private final ShotStore store;
    private final MessageSource messages;
    private final CaptureService capture;
    private final Map<String, Def> defs = new LinkedHashMap<>();

    McpTools(MontoyaApi api, Settings settings, ShotStore store, MessageSource messages, CaptureService capture) {
        this.api = api;
        this.settings = settings;
        this.store = store;
        this.messages = messages;
        this.capture = capture;
        register();
    }

    boolean has(String name) {
        return defs.containsKey(name);
    }

    List<Map<String, Object>> definitions() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Def d : defs.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", d.name());
            m.put("title", d.title());
            m.put("description", d.description());
            m.put("inputSchema", d.schema());
            m.put("annotations", Map.of("readOnlyHint", d.readOnly(), "destructiveHint", false,
                    "idempotentHint", d.readOnly(), "openWorldHint", false));
            out.add(m);
        }
        return out;
    }

    Map<String, Object> call(String name, Args args) throws ToolException {
        return defs.get(name).impl().call(args == null ? Args.of(null) : args);
    }

    static Map<String, Object> error(String message) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("content", List.of(text(message)));
        r.put("isError", true);
        return r;
    }

    // ---- tool definitions ---------------------------------------------------------------------

    private void register() {
        add(new Def("list_requests", "List HTTP requests",
                "Lists HTTP exchanges from Burp Proxy history (source=proxy), Repeater (source=repeater), or other "
                        + "Burp extensions' HTTP API calls (source=extension, only exchanges completed since BurpShot "
                        + "loaded), newest first. After a PortSwigger send_http1_request/send_http2_request returns "
                        + "a response, query source=extension and the target host to find that exchange. Use the "
                        + "returned source and id with get_request "
                        + "and capture_http_exchange for a specific packet, or capture_burp_ui for the visible window.",
                schema(Map.of(
                        "source", enumProp("Where to look.", List.of("proxy", "repeater", "extension"), "proxy"),
                        "query", prop("string", "Case-insensitive text that must appear in the request or response."),
                        "host", prop("string", "Substring of the target host."),
                        "method", prop("string", "HTTP method, e.g. POST."),
                        "status", prop("integer", "Response status code."),
                        "offset", prop("integer", "Skip this many matches (paging). Default 0."),
                        "limit", prop("integer", "Maximum results, default 30, max 200.")), List.of()),
                true, this::listRequests));

        add(new Def("get_request", "Read an HTTP exchange",
                "Returns the request and/or response text (compressed bodies decoded), with line numbers for review.",
                schema(Map.of(
                        "source", enumProp("Where the id comes from.", List.of("proxy", "repeater", "extension"), "proxy"),
                        "id", prop("integer", "Id from list_requests."),
                        "part", enumProp("Which side to return.", List.of("request", "response", "both"), "both"),
                        "decode_body", prop("boolean", "Decompress gzip/deflate bodies. Default true."),
                        "max_chars", prop("integer", "Truncate each side to this many characters. Default 20000.")),
                        List.of("id")),
                true, this::getRequest));

        add(new Def("capture_burp_ui", "Screenshot Burp's UI",
                "Captures the actual live Burp Suite interface from inside the BurpShot extension. This is the required tool when a screenshot must visibly be from Burp. Always capture target=window with no crop so the whole Burp window and its UI remain visible. Optional tab_name selects an existing Repeater tab only for the capture and then restores the prior top-level tab; it does not send the request. For a Repeater response or Burp's bottom-right byte/elapsed-time status, the request must already have been sent in Repeater and its Response editor populated. create_repeater_tab only creates a tab, while send_http1_request/send_http2_request do not populate Repeater. If no tool can send the Repeater tab, ask the user to send it before capturing. Redaction and highlights are overlays on the source Burp pixels. Inspect the returned preview. For table cells, tab labels, or other text that Swing text redaction cannot reach, use annotate_image on this captured image.",
                schema(captureProps(), List.of()), false, this::captureUi));

        add(new Def("capture_http_exchange", "Capture a Burp HTTP exchange",
                "Captures one Proxy history or recorded Repeater exchange in Burp's own read-only request and "
                        + "response editor components. This is rendered offscreen and does not change the visible "
                        + "Burp tab, focus, or send the request. It shows the selected packet in Burp's native message "
                        + "editors, not the Logger history table or the full Burp window. Use source and id from "
                        + "list_requests. For an extension-originated request, call this only after its send tool "
                        + "returns a non-null response and list_requests shows the completed exchange. This offscreen capture contains response content but not Repeater's native bottom-right byte/elapsed-time status bar. capture_burp_ui with tab_name can show it only after a response is visible in Repeater. The returned "
                        + "preview should be checked before use.",
                schema(exchangeCaptureProps(), List.of("id")), false, this::captureExchange));

        add(new Def("annotate_image", "Annotate an image",
                "Adds pixel-based redaction blocks, numbered boxes, a title, notes and/or a crop to an existing "
                        + "screenshot from the output directory and saves the result as a new file. For a live Burp "
                        + "UI screenshot created by capture_burp_ui, cropping is rejected so the Burp window remains "
                        + "visible; redaction blocks and boxes are allowed. Coordinates are "
                        + "pixels of the full-size image (see the width/height reported by other tools, not the "
                        + "preview size).",
                schema(annotateProps(), List.of("file")), false, this::annotate));

        add(new Def("combine_images", "Combine images",
                "Joins several screenshots from the output directory into one image, top to bottom or side by "
                        + "side, with optional captions, title and notes. Do not use this on live Burp UI screenshots "
                        + "when their Burp context must remain evident; annotate a single original screenshot instead.",
                schema(Map.of(
                        "files", arrayProp("File names (or paths inside the output directory), in order.", prop("string", null)),
                        "direction", enumProp("Layout.", List.of("vertical", "horizontal"), "vertical"),
                        "captions", arrayProp("Optional caption per image, same order as files.", prop("string", null)),
                        "title", prop("string", "Heading drawn above the combined image."),
                        "notes", arrayProp("Footnotes drawn below.", prop("string", null)),
                        "file_name", prop("string", "Output name without extension.")), List.of("files")),
                false, this::combine));

        add(new Def("list_screenshots", "List saved screenshots",
                "Lists the newest PNG files in the BurpShot output directory.",
                schema(Map.of("limit", prop("integer", "Maximum results, default 20.")), List.of()),
                true, this::listShots));

        add(new Def("get_screenshot", "View a screenshot",
                "Returns a saved screenshot as an image so you can inspect it.",
                schema(Map.of(
                        "file", prop("string", "File name or path inside the output directory."),
                        "max_edge", prop("integer", "Downscale so the longer side is at most this many pixels. Default 1568.")),
                        List.of("file")),
                true, this::getShot));
    }

    private void add(Def d) {
        defs.put(d.name(), d);
    }

    private static Map<String, Object> renderProps() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("source", enumProp("Where the id comes from.", List.of("proxy", "repeater"), "proxy"));
        p.put("id", prop("integer", "Id from list_requests."));
        p.put("request", prop("string", "Raw request text, instead of source+id."));
        p.put("response", prop("string", "Raw response text, instead of source+id."));
        p.put("show", enumProp("Which sides to draw.", List.of("request", "response", "both"), "both"));
        p.put("layout", enumProp("How to place request and response.", List.of("stacked", "side_by_side"), "stacked"));
        p.put("request_lines", prop("string", "Lines of the request to show, e.g. \"1-12,20\" (from get_request). "
                + "\"auto\" keeps the headers and lines near highlights. Default: all."));
        p.put("response_lines", prop("string", "Same as request_lines, for the response."));
        p.put("max_lines", prop("integer", "Upper limit of lines per side, default 80."));
        p.put("redact", arrayProp("Text to black out. Each rule has one of text, regex, header (value of that "
                + "header), param (value in query/form/cookie/JSON/XML) or lines (\"5-7\"); optional part "
                + "(request/response/both), ignore_case, occurrence (only the n-th match), keep_start / keep_end "
                + "(characters left visible).", ruleSchema(false)));
        p.put("redact_preset", arrayProp("Built-in redaction sets: credentials (Authorization, cookies, tokens, "
                + "JWTs, passwords), pii (CN mobile numbers, e-mail, CN ID numbers), host (the target host name).",
                enumProp(null, Matchers.PRESETS, null)));
        p.put("highlight", arrayProp("Text to box and number. Same matching fields as redact, plus number "
                + "(default: 1, 2, 3 … in order; 0 for no badge), color (red, orange, yellow, green, blue, purple, "
                + "pink, gray or #RRGGBB), note (text for the legend under the image).", ruleSchema(true)));
        p.put("title", prop("string", "Heading drawn above the image."));
        p.put("notes", arrayProp("Extra unnumbered footnotes.", prop("string", null)));
        p.put("theme", enumProp("Colours.", List.of("light", "dark", "burp"), "light"));
        p.put("scale", prop("number", "Pixel density, default 2."));
        p.put("wrap_columns", prop("integer", "Wrap long lines at this many columns, default 110."));
        p.put("decode_body", prop("boolean", "Decompress gzip/deflate bodies. Default true."));
        p.put("file_name", prop("string", "Output name without extension. Placeholders {tool} {host} {date} {time}."));
        p.put("return_image", prop("boolean", "Include a preview image in the result. Default true."));
        return p;
    }

    private static Map<String, Object> captureProps() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("target", enumProp("Capture the entire actual Burp window, including tool tabs and Burp chrome, so the screenshot remains identifiable as Burp evidence.", List.of("window"), "window"));
        p.put("tab_name", prop("string", "Optional existing Repeater tab name. Temporarily selects that Repeater tab, captures the full Burp window, then restores the previously active top-level Burp tab."));
        p.put("redact", arrayProp("Text rules (text, regex, header, param), applied to "
                + "visible text components.", ruleSchema(false)));
        p.put("redact_preset", arrayProp("Built-in redaction sets.", enumProp(null, Matchers.PRESETS, null)));
        p.put("highlight", arrayProp("Text rules to box and number.", ruleSchema(true)));
        p.put("title", prop("string", "Heading drawn above the image."));
        p.put("notes", arrayProp("Extra unnumbered footnotes.", prop("string", null)));
        p.put("allow_no_redaction", prop("boolean", "Save even if redaction rules matched nothing. Default false."));
        p.put("file_name", prop("string", "Output name without extension."));
        p.put("return_image", prop("boolean", "Include a preview image in the result. Default true."));
        return p;
    }

    private static Map<String, Object> exchangeCaptureProps() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("source", enumProp("Source from list_requests.", List.of("proxy", "repeater"), "proxy"));
        p.put("id", prop("integer", "Exchange id from list_requests."));
        p.put("show", enumProp("Which message editors to include.", List.of("request", "response", "both"), "both"));
        p.put("redact", arrayProp("Text rules applied to the native editor text; same match fields as capture_burp_ui.", ruleSchema(false)));
        p.put("redact_preset", arrayProp("Built-in redaction sets.", enumProp(null, Matchers.PRESETS, null)));
        p.put("highlight", arrayProp("Text rules to box and number.", ruleSchema(true)));
        p.put("title", prop("string", "Optional heading above the native editors."));
        p.put("notes", arrayProp("Extra unnumbered footnotes.", prop("string", null)));
        p.put("allow_no_redaction", prop("boolean", "Save even if text redaction matched nothing. Default false."));
        p.put("file_name", prop("string", "Output name without extension."));
        p.put("return_image", prop("boolean", "Include a preview image in the result. Default true."));
        return p;
    }

    private static Map<String, Object> annotateProps() {
        Map<String, Object> box = rectSchema(null);
        @SuppressWarnings("unchecked")
        Map<String, Object> boxProps = new LinkedHashMap<>((Map<String, Object>) box.get("properties"));
        boxProps.put("number", prop("integer", "Badge number; default 1, 2, 3 … in order; 0 for none."));
        boxProps.put("color", prop("string", "red, orange, yellow, green, blue, purple, pink, gray or #RRGGBB."));
        boxProps.put("note", prop("string", "Legend text for this box."));
        Map<String, Object> boxSchema = new LinkedHashMap<>(box);
        boxSchema.put("properties", boxProps);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("file", prop("string", "Source screenshot (file name or path inside the output directory)."));
        p.put("redact", arrayProp("Rectangles to black out.", rectSchema(null)));
        p.put("boxes", arrayProp("Rectangles to outline and number.", boxSchema));
        p.put("crop", rectSchema("Crop to this rectangle (applied after drawing)."));
        p.put("title", prop("string", "Heading drawn above the image."));
        p.put("notes", arrayProp("Extra unnumbered footnotes.", prop("string", null)));
        p.put("file_name", prop("string", "Output name without extension. Default: source name + _annotated."));
        p.put("return_image", prop("boolean", "Include a preview image in the result. Default true."));
        return p;
    }

    private static Map<String, Object> ruleSchema(boolean highlight) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("text", prop("string", "Literal text to match."));
        p.put("regex", prop("string", "Java regex; if it has a capturing group, only group 1 is used."));
        p.put("header", prop("string", "Header name; matches its value."));
        p.put("param", prop("string", "Parameter name; matches its value."));
        p.put("ignore_case", prop("boolean", "Case-insensitive match."));
        p.put("occurrence", prop("integer", "Only the n-th match (1-based)."));
        if (highlight) {
            p.put("number", prop("integer", "Badge number, 0 for none."));
            p.put("color", prop("string", "Box colour."));
            p.put("note", prop("string", "Legend text."));
        } else {
            p.put("keep_start", prop("integer", "Leave this many leading characters visible."));
            p.put("keep_end", prop("integer", "Leave this many trailing characters visible."));
        }
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", p);
        return s;
    }

    private static Map<String, Object> rectSchema(String description) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        if (description != null) {
            s.put("description", description);
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("x", prop("integer", null));
        p.put("y", prop("integer", null));
        p.put("width", prop("integer", null));
        p.put("height", prop("integer", null));
        s.put("properties", p);
        s.put("required", List.of("x", "y", "width", "height"));
        return s;
    }

    private static Map<String, Object> schema(Map<String, Object> props, List<String> required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", props);
        if (!required.isEmpty()) {
            s.put("required", required);
        }
        return s;
    }

    private static Map<String, Object> prop(String type, String description) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        if (description != null) {
            m.put("description", description);
        }
        return m;
    }

    private static Map<String, Object> enumProp(String description, List<String> values, String fallback) {
        Map<String, Object> m = prop("string", description);
        m.put("enum", values);
        if (fallback != null) {
            m.put("default", fallback);
        }
        return m;
    }

    private static Map<String, Object> arrayProp(String description, Map<String, Object> items) {
        Map<String, Object> m = prop("array", description);
        m.put("items", items);
        return m;
    }

    // ---- list / get ---------------------------------------------------------------------------

    private Map<String, Object> listRequests(Args a) throws ToolException {
        int limit = Math.max(1, Math.min(200, a.integer("limit", 30)));
        int offset = Math.max(0, a.integer("offset", 0));
        String source = a.str("source", "proxy");
        List<MessageSource.Message> list = messages.list(source, a.str("query", null),
                a.str("host", null), a.str("method", null), a.integerOrNull("status"), offset, limit);
        if (list.isEmpty()) {
            return result("No matching requests in " + source + (offset > 0 ? " after offset " + offset : "") + ".");
        }
        StringBuilder sb = new StringBuilder();
        for (MessageSource.Message m : list) {
            sb.append(MessageSource.describe(m)).append('\n');
        }
        if (list.size() == limit) {
            sb.append("(more may exist: use offset=").append(offset + limit).append(")\n");
        }
        return result(sb.toString());
    }

    private Map<String, Object> getRequest(Args a) throws ToolException {
        MessageSource.Message m = lookup(a);
        boolean decode = a.bool("decode_body", true);
        int max = Math.max(500, a.integer("max_chars", 20_000));
        String part = a.str("part", "both");
        StringBuilder sb = new StringBuilder(MessageSource.describe(m)).append("\n\n");
        if (!part.equals("response")) {
            sb.append("=== REQUEST ===\n").append(numbered(Texts.truncate(HttpText.display(m.request(), decode), max))).append('\n');
        }
        if (!part.equals("request")) {
            if (m.response() == null) {
                sb.append("=== RESPONSE ===\n(no response)\n");
            } else {
                HttpText.Decoded resp = HttpText.decoded(m.response(), decode);
                sb.append("=== RESPONSE ===").append(resp.note() == null ? "" : "  (" + resp.note() + ")").append('\n');
                sb.append(numbered(Texts.truncate(resp.text(), max)));
            }
        }
        return result(sb.toString());
    }

    private MessageSource.Message lookup(Args a) throws ToolException {
        Integer id = a.integerOrNull("id");
        if (id == null) {
            throw new ToolException("missing parameter: id");
        }
        String source = a.str("source", "proxy");
        return messages.get(source, id);
    }

    private static String numbered(String text) {
        List<int[]> lines = Matchers.lineSpans(text);
        int width = String.valueOf(lines.size()).length();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            int[] l = lines.get(i);
            if (i == lines.size() - 1 && l[0] == l[1] && i > 0) {
                break;
            }
            sb.append(String.format("%" + width + "d| ", i + 1)).append(text, l[0], l[1]).append('\n');
        }
        return sb.toString();
    }

    // ---- render_request -----------------------------------------------------------------------

    private Map<String, Object> renderRequest(Args a) throws ToolException {
        boolean decode = a.bool("decode_body", true);
        String requestText;
        String responseText;
        String ref = null;
        String host;
        String tool = null;
        if (a.has("request") || a.has("response")) {
            requestText = a.str("request", null);
            responseText = a.str("response", null);
            host = Matchers.hostOf(requestText);
        } else {
            MessageSource.Message m = lookup(a);
            requestText = HttpText.display(m.request(), decode);
            responseText = m.response() == null ? null : HttpText.display(m.response(), decode);
            ref = m.ref();
            host = m.host();
            tool = m.source();
        }

        String show = a.str("show", "both");
        boolean wantRequest = !show.equals("response") && requestText != null;
        boolean wantResponse = !show.equals("request") && responseText != null;
        if (!wantRequest && !wantResponse) {
            throw new ToolException(show.equals("response") ? "this exchange has no response" : "nothing to render");
        }

        List<Args> redactRules = a.objects("redact");
        List<String> presets = a.strings("redact_preset");
        List<Args> highlightRules = a.objects("highlight");
        int[] redactHits = new int[redactRules.size()];
        int[] highlightHits = new int[highlightRules.size()];
        List<String> warnings = new ArrayList<>();
        List<Decor.Note> legend = new ArrayList<>();
        List<Integer> numbers = new ArrayList<>();
        List<Color> colors = new ArrayList<>();
        int auto = 1;
        for (Args h : highlightRules) {
            int n = h.integerOrNull("number") != null ? h.integer("number", 0) : auto;
            auto = Math.max(auto, n) + 1;
            numbers.add(n);
            colors.add(Decor.color(h.str("color", null), Decor.RED));
            legend.add(new Decor.Note(n, colors.get(colors.size() - 1), h.str("note", null)));
        }

        int maxLines = Math.max(5, Math.min(2000, a.integer("max_lines", 80)));
        List<MessageRenderer.Pane> panes = new ArrayList<>();
        if (wantRequest) {
            panes.add(pane("Request", ref, requestText, "request", a.str("request_lines", null), maxLines,
                    redactRules, redactHits, presets, highlightRules, highlightHits, numbers, colors, host));
        }
        if (wantResponse) {
            String sub = responseSummary(responseText);
            panes.add(pane("Response", sub, responseText, "response", a.str("response_lines", null), maxLines,
                    redactRules, redactHits, presets, highlightRules, highlightHits, numbers, colors, host));
        }
        noteMisses("redact", redactRules, redactHits, warnings);
        noteMisses("highlight", highlightRules, highlightHits, warnings);

        boolean dark = theme(a.str("theme", "light"));
        double scale = Math.max(1.0, Math.min(4.0, a.has("scale") ? Double.parseDouble(a.str("scale")) : 2.0));
        Font font = editorFont();
        MessageRenderer renderer = new MessageRenderer(new MessageRenderer.Style(font, dark,
                Math.max(40, Math.min(400, a.integer("wrap_columns", 110))), scale));
        MessageRenderer.Result rendered = renderer.render(panes, "side_by_side".equals(a.str("layout", "stacked")));
        for (int i = 0; i < highlightRules.size(); i++) {
            if (highlightHits[i] > 0 && rendered.hiddenGroups().contains(i)) {
                warnings.add("highlight #" + numbers.get(i) + " matched only text outside the shown lines; "
                        + "widen request_lines/response_lines or use \"auto\"");
            }
        }

        BufferedImage out = Decor.frame(rendered.image(), a.str("title", null), notes(legend, a), scale, dark, false);
        boolean hideHost = presets.stream().anyMatch(p -> p.equalsIgnoreCase("host"));
        return saved(out, tool, hideHost ? null : host, a.str("file_name", null), warnings,
                a.bool("return_image", true), null);
    }

    private MessageRenderer.Pane pane(String title, String subtitle, String text, String side, String lineSpec, int maxLines,
                                      List<Args> redactRules, int[] redactHits, List<String> presets,
                                      List<Args> highlightRules, int[] highlightHits, List<Integer> numbers,
                                      List<Color> colors, String host) throws ToolException {
        List<Matchers.Range> redact = new ArrayList<>();
        for (int i = 0; i < redactRules.size(); i++) {
            Args r = redactRules.get(i);
            if (!appliesTo(r, side)) {
                continue;
            }
            List<Matchers.Range> found = Matchers.find(text, r);
            redactHits[i] += found.size();
            for (Matchers.Range m : found) {
                redact.add(Matchers.keep(m, r.integer("keep_start", 0), r.integer("keep_end", 0)));
            }
        }
        for (String p : presets) {
            redact.addAll(Matchers.preset(text, p, host));
        }
        List<MessageRenderer.Mark> marks = new ArrayList<>();
        for (int i = 0; i < highlightRules.size(); i++) {
            Args h = highlightRules.get(i);
            if (!appliesTo(h, side)) {
                continue;
            }
            List<Matchers.Range> found = Matchers.find(text, h);
            highlightHits[i] += found.size();
            for (Matchers.Range m : found) {
                marks.add(new MessageRenderer.Mark(m, i, numbers.get(i), colors.get(i)));
            }
        }
        BitSet lines = null;
        if (lineSpec != null && !lineSpec.isBlank()) {
            lines = "auto".equalsIgnoreCase(lineSpec.trim()) ? autoLines(text, marks) : Matchers.parseLineSpec(lineSpec, Matchers.lineSpans(text).size());
        }
        return new MessageRenderer.Pane(title, subtitle, text, Matchers.merge(redact), marks, lines, maxLines);
    }

    /** Status line and headers, plus three lines of context around each highlight. */
    private static BitSet autoLines(String text, List<MessageRenderer.Mark> marks) {
        List<int[]> spans = Matchers.lineSpans(text);
        BitSet set = new BitSet();
        int bodyStart = MessageRenderer.bodyOffset(text);
        for (int i = 0; i < spans.size(); i++) {
            if (spans.get(i)[0] < bodyStart) {
                set.set(i);
            }
        }
        for (MessageRenderer.Mark m : marks) {
            for (int i = 0; i < spans.size(); i++) {
                int[] l = spans.get(i);
                if (m.range().start() <= l[1] && m.range().end() >= l[0]) {
                    set.set(Math.max(0, i - 3), Math.min(spans.size(), i + 4));
                }
            }
        }
        if (marks.isEmpty()) {
            set.set(0, Math.min(spans.size(), set.length() + 15));
        }
        return set;
    }

    private static boolean appliesTo(Args rule, String side) {
        String part = rule.str("part", "both").toLowerCase(Locale.ROOT);
        return part.equals("both") || part.equals(side);
    }

    private static String responseSummary(String response) {
        int nl = response.indexOf('\n');
        String status = (nl < 0 ? response : response.substring(0, nl)).trim();
        return status.length() > 60 ? status.substring(0, 60) + "…" : status;
    }

    private static void noteMisses(String kind, List<Args> rules, int[] hits, List<String> warnings) {
        for (int i = 0; i < rules.size(); i++) {
            if (hits[i] == 0) {
                warnings.add(kind + " rule matched nothing: " + rules.get(i));
            }
        }
    }

    private static List<Decor.Note> notes(List<Decor.Note> legend, Args a) {
        List<Decor.Note> out = new ArrayList<>(legend);
        for (String n : a.strings("notes")) {
            out.add(new Decor.Note(0, Decor.RED, n));
        }
        return out;
    }

    private boolean theme(String name) throws ToolException {
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "light" -> false;
            case "dark" -> true;
            case "burp" -> {
                try {
                    yield api.userInterface().currentTheme() == Theme.DARK;
                } catch (RuntimeException | LinkageError e) {
                    yield false;
                }
            }
            default -> throw new ToolException("theme must be light, dark or burp");
        };
    }

    private Font editorFont() {
        try {
            Font f = api.userInterface().currentEditorFont();
            if (f != null) {
                return f.deriveFont(Font.PLAIN);
            }
        } catch (RuntimeException | LinkageError ignored) {
            // older Burp without currentEditorFont; fall back below
        }
        return new Font(Font.MONOSPACED, Font.PLAIN, 13);
    }

    // ---- capture_burp_ui ----------------------------------------------------------------------

    private record UiCapture(BufferedImage image, double scale, List<Rectangle> redact, List<Annotator.Box> boxes,
                             int textComponents, int[] redactHits, int[] highlightHits, String tool) {
    }

    private Map<String, Object> captureUi(Args a) throws ToolException {
        String targetName = a.str("target", "window").toLowerCase(Locale.ROOT);
        if (!TARGETS.contains(targetName)) {
            throw new ToolException("target must be one of " + TARGETS);
        }
        if (!targetName.equals("window") || a.rect("crop") != null) {
            throw new ToolException("live Burp evidence screenshots must include the full Burp window. Use "
                    + "target=window and omit crop; use redact or highlight to edit the screenshot while keeping "
                    + "its Burp context visible.");
        }
        Settings.Target target = Settings.Target.valueOf(targetName.toUpperCase(Locale.ROOT));
        List<Args> redactRules = a.objects("redact");
        List<String> presets = a.strings("redact_preset");
        List<Args> highlightRules = a.objects("highlight");
        for (Args r : redactRules) {
            if (r.has("lines")) {
                throw new ToolException("lines rules are not supported for capture_burp_ui");
            }
        }
        List<Integer> numbers = new ArrayList<>();
        List<Color> colors = new ArrayList<>();
        List<Decor.Note> legend = new ArrayList<>();
        int auto = 1;
        for (Args h : highlightRules) {
            int n = h.integerOrNull("number") != null ? h.integer("number", 0) : auto;
            auto = Math.max(auto, n) + 1;
            numbers.add(n);
            colors.add(Decor.color(h.str("color", null), Decor.RED));
            legend.add(new Decor.Note(n, colors.get(colors.size() - 1), h.str("note", null)));
        }

        String repeaterTabName = a.str("tab_name", null);
        UiCapture cap = onEdt(() -> {
            RepeaterTabSelection selection = repeaterTabName == null || repeaterTabName.isBlank()
                    ? null : selectRepeaterTab(repeaterTabName);
            try {
            Toast.dismiss();
            Component source = selection == null ? capture.lastFocused() : api.userInterface().swingUtils().suiteFrame();
            Component region = TargetResolver.resolve(source, target);
            if (region == null) {
                throw new ToolException("no visible Burp panel to capture");
            }
            int configured = settings.scale();
            double scale = configured > 0 ? configured : Renderer.displayScale(region);
            BufferedImage img = Renderer.render(region, scale);
            List<JTextComponent> texts = UiText.visibleTextComponents(region);
            int[] redactHits = new int[redactRules.size()];
            int[] highlightHits = new int[highlightRules.size()];
            List<Rectangle> redact = new ArrayList<>();
            List<Annotator.Box> boxes = new ArrayList<>();
            boolean[] badged = new boolean[highlightRules.size()];
            for (JTextComponent t : texts) {
                String text = t.getText();
                if (text == null || text.isEmpty()) {
                    continue;
                }
                String host = Matchers.hostOf(text);
                for (int i = 0; i < redactRules.size(); i++) {
                    Args r = redactRules.get(i);
                    for (Matchers.Range m : Matchers.find(text, r)) {
                        redactHits[i]++;
                        redact.addAll(UiText.rects(t, Matchers.keep(m, r.integer("keep_start", 0), r.integer("keep_end", 0)), region, scale));
                    }
                }
                for (String p : presets) {
                    for (Matchers.Range m : Matchers.preset(text, p, host)) {
                        redact.addAll(UiText.rects(t, m, region, scale));
                    }
                }
                for (int i = 0; i < highlightRules.size(); i++) {
                    for (Matchers.Range m : Matchers.find(text, highlightRules.get(i))) {
                        highlightHits[i]++;
                        for (Rectangle r : UiText.rects(t, m, region, scale)) {
                            boxes.add(new Annotator.Box(r, badged[i] ? 0 : numbers.get(i), colors.get(i)));
                            badged[i] = true;
                        }
                    }
                }
            }
            return new UiCapture(img, scale, redact, boxes, texts.size(), redactHits, highlightHits, toolName(region));
            } finally {
                if (selection != null) {
                    selection.restore();
                }
            }
        });

        boolean wantsTextRedaction = !redactRules.isEmpty() || !presets.isEmpty();
        if (wantsTextRedaction && cap.textComponents() == 0) {
            throw new ToolException("redaction was requested but the captured panel exposes no readable text, so "
                    + "nothing was saved. Capture without redact and cover the "
                    + "sensitive areas with annotate_image.");
        }
        // Burp may draw some editors without a Swing text component; then nothing matches and the
        // sensitive text would be saved unredacted. Fail closed unless the caller confirms.
        if (wantsTextRedaction && cap.redact().isEmpty() && !a.bool("allow_no_redaction", false)) {
            throw new ToolException("redaction was requested but nothing in the visible text matched, so nothing "
                    + "was saved. Either the panel really has nothing to redact (call again with "
                    + "allow_no_redaction=true after checking), or Burp draws it in a way BurpShot cannot read: "
                    + "then use annotate_image with pixel rectangles.");
        }
        List<String> warnings = new ArrayList<>();
        noteMisses("redact", redactRules, cap.redactHits(), warnings);
        noteMisses("highlight", highlightRules, cap.highlightHits(), warnings);
        if (wantsTextRedaction) {
            warnings.add("text redaction only covers text components; check the preview for sensitive data in "
                    + "tables, tab titles or other labels and cover it with annotate_image");
        }

        double unit = cap.scale();
        BufferedImage body = Annotator.apply(cap.image(), cap.redact(), cap.boxes(), a.rect("crop"), unit);
        BufferedImage out = Decor.frame(body, a.str("title", null), notes(legend, a), unit, false, false);
        String info = "captured " + cap.image().getWidth() + "x" + cap.image().getHeight() + " px at " + unit + "x"
                + (repeaterTabName == null || repeaterTabName.isBlank() ? "" : "; Repeater tab " + repeaterTabName
                + " selected for capture, previous Burp tab restored");
        String requestedName = a.str("file_name", null);
        String fileName = "burp_ui_" + (requestedName == null || requestedName.isBlank()
                ? "{time}" : requestedName.replaceFirst("(?i)^burp_ui_", ""));
        return saved(out, cap.tool(), null, fileName, warnings, a.bool("return_image", true), info);
    }

    private Map<String, Object> captureExchange(Args a) throws ToolException {
        MessageSource.Message message = lookup(a);
        String show = a.str("show", "both").toLowerCase(Locale.ROOT);
        if (!List.of("request", "response", "both").contains(show)) {
            throw new ToolException("show must be request, response, or both");
        }
        if (show.equals("response") && message.response() == null) {
            throw new ToolException("this exchange has no response");
        }
        List<Args> redactRules = a.objects("redact");
        List<String> presets = a.strings("redact_preset");
        List<Args> highlightRules = a.objects("highlight");
        for (Args rule : redactRules) {
            if (rule.has("lines")) {
                throw new ToolException("lines rules are not supported for native editor capture");
            }
        }
        List<Decor.Note> legend = new ArrayList<>();
        List<Integer> numbers = new ArrayList<>();
        List<Color> colors = new ArrayList<>();
        int auto = 1;
        for (Args h : highlightRules) {
            int n = h.integerOrNull("number") != null ? h.integer("number", 0) : auto;
            auto = Math.max(auto, n) + 1;
            Color color = Decor.color(h.str("color", null), Decor.RED);
            numbers.add(n);
            colors.add(color);
            legend.add(new Decor.Note(n, color, h.str("note", null)));
        }

        ExchangeCapture captured = onEdt(() -> {
            HttpRequestEditor requestEditor = null;
            HttpResponseEditor responseEditor = null;
            if (!show.equals("response")) {
                requestEditor = api.userInterface().createHttpRequestEditor(EditorOptions.READ_ONLY, EditorOptions.WRAP_LINES);
                requestEditor.setRequest(burp.api.montoya.http.message.requests.HttpRequest.httpRequest(ByteArray.byteArray(message.request())));
            }
            if (!show.equals("request") && message.response() != null) {
                responseEditor = api.userInterface().createHttpResponseEditor(EditorOptions.READ_ONLY, EditorOptions.WRAP_LINES);
                responseEditor.setResponse(burp.api.montoya.http.message.responses.HttpResponse.httpResponse(ByteArray.byteArray(message.response())));
            }
            JPanel pair = new JPanel(new GridLayout(1, responseEditor == null || requestEditor == null ? 1 : 2, 8, 0));
            pair.setOpaque(true);
            pair.setBackground(UIManager.getColor("Panel.background"));
            if (requestEditor != null) {
                pair.add(editorPane("Request", requestEditor.uiComponent()));
            }
            if (responseEditor != null) {
                pair.add(editorPane("Response", responseEditor.uiComponent()));
            }
            BufferedImage image = renderOffscreen(pair, 1600, 900);
            List<JTextComponent> texts = UiText.textComponents(pair);
            int[] redactHits = new int[redactRules.size()];
            int[] highlightHits = new int[highlightRules.size()];
            List<Rectangle> redactions = new ArrayList<>();
            List<Annotator.Box> boxes = new ArrayList<>();
            boolean[] badged = new boolean[highlightRules.size()];
            for (JTextComponent textComponent : texts) {
                String text = textComponent.getText();
                if (text == null || text.isEmpty()) continue;
                String host = Matchers.hostOf(text);
                for (int i = 0; i < redactRules.size(); i++) {
                    for (Matchers.Range range : Matchers.find(text, redactRules.get(i))) {
                        redactHits[i]++;
                        redactions.addAll(UiText.rects(textComponent,
                                Matchers.keep(range, redactRules.get(i).integer("keep_start", 0), redactRules.get(i).integer("keep_end", 0)),
                                pair, 1.0));
                    }
                }
                for (String preset : presets) {
                    for (Matchers.Range range : Matchers.preset(text, preset, host)) {
                        redactions.addAll(UiText.rects(textComponent, range, pair, 1.0));
                    }
                }
                for (int i = 0; i < highlightRules.size(); i++) {
                    for (Matchers.Range range : Matchers.find(text, highlightRules.get(i))) {
                        highlightHits[i]++;
                        for (Rectangle rect : UiText.rects(textComponent, range, pair, 1.0)) {
                            boxes.add(new Annotator.Box(rect, badged[i] ? 0 : numbers.get(i), colors.get(i)));
                            badged[i] = true;
                        }
                    }
                }
            }
            return new ExchangeCapture(image, redactions, boxes, texts.size(), redactHits, highlightHits);
        });

        boolean wantsRedaction = !redactRules.isEmpty() || !presets.isEmpty();
        if (wantsRedaction && captured.textComponents() == 0) {
            throw new ToolException("Burp's native editor exposes no readable text for redaction; nothing was saved");
        }
        if (wantsRedaction && captured.redact().isEmpty() && !a.bool("allow_no_redaction", false)) {
            throw new ToolException("redaction matched nothing in the native editor; nothing was saved. Check the "
                    + "packet or use allow_no_redaction=true after inspecting it.");
        }
        List<String> warnings = new ArrayList<>();
        noteMisses("redact", redactRules, captured.redactHits(), warnings);
        noteMisses("highlight", highlightRules, captured.highlightHits(), warnings);
        BufferedImage body = Annotator.apply(captured.image(), captured.redact(), captured.boxes(), null, 1.0);
        BufferedImage out = Decor.frame(body, a.str("title", message.ref() + "  " + message.method() + " " + message.url()),
                notes(legend, a), 1.0, false, false);
        String base = "burp_packet_" + message.source() + "_" + message.id() + "_{time}";
        String requestedName = a.str("file_name", base);
        if (!requestedName.toLowerCase(Locale.ROOT).startsWith("burp_packet_")) {
            requestedName = "burp_packet_" + requestedName;
        }
        return saved(out, null, message.host(), requestedName, warnings, a.bool("return_image", true),
                "offscreen Burp native editor; active Burp UI unchanged");
    }

    /**
     * Burp's native message editors paint their body only after they have a displayable Swing peer.
     * A non-focusable owner window outside the visible desktop provides that peer without changing
     * the user's active Burp tab or stealing focus.
     */
    private BufferedImage renderOffscreen(JComponent component, int width, int height) {
        Frame owner = api.userInterface().swingUtils().suiteFrame();
        JWindow window = owner == null ? new JWindow() : new JWindow(owner);
        try {
            window.setFocusableWindowState(false);
            window.setAutoRequestFocus(false);
            window.setType(Window.Type.UTILITY);
            window.setContentPane(component);
            window.setBounds(-20000, -20000, width, height);
            window.setVisible(true);
            window.validate();
            component.doLayout();
            layoutTree(component);
            component.doLayout();
            for (Component child : component.getComponents()) {
                if (child instanceof Container container) {
                    container.doLayout();
                }
            }
            component.paintImmediately(0, 0, width, height);
            Toolkit.getDefaultToolkit().sync();
            return Renderer.render(component, 1.0);
        } finally {
            window.setVisible(false);
            window.dispose();
        }
    }

    private record ExchangeCapture(BufferedImage image, List<Rectangle> redact, List<Annotator.Box> boxes,
                                   int textComponents, int[] redactHits, int[] highlightHits) {
    }

    private static JComponent editorPane(String title, Component editor) {
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(BorderFactory.createTitledBorder(title));
        panel.add(editor, BorderLayout.CENTER);
        return panel;
    }

    private static void layoutTree(Container root) {
        for (Component component : root.getComponents()) {
            if (component instanceof Container child) {
                if (child.getWidth() <= 0 || child.getHeight() <= 0) {
                    child.setSize(Math.max(1, root.getWidth()), Math.max(1, root.getHeight()));
                }
                layoutTree(child);
                child.doLayout();
            }
        }
    }

    private String toolName(Component region) {
        for (Component cur = region; cur != null; cur = cur.getParent()) {
            if (cur.getParent() instanceof JTabbedPane tabs) {
                int i = tabs.indexOfComponent(cur);
                if (i >= 0 && tabs.getParent() != null && SwingUtilities.getAncestorOfClass(JTabbedPane.class, tabs) == null) {
                    return tabs.getTitleAt(i).toLowerCase(Locale.ROOT);
                }
            }
        }
        return null;
    }

    private record RepeaterTabSelection(JTabbedPane mainTabs, int previousMainIndex,
                                        JTabbedPane repeaterTabs, int previousRepeaterIndex) {
        void restore() {
            repeaterTabs.setSelectedIndex(previousRepeaterIndex);
            mainTabs.setSelectedIndex(previousMainIndex);
        }
    }

    /** Selects a Repeater request tab inside Burp, returning enough state to restore the old view. EDT only. */
    private RepeaterTabSelection selectRepeaterTab(String tabName) throws ToolException {
        Frame suite = api.userInterface().swingUtils().suiteFrame();
        if (suite == null) {
            throw new ToolException("Burp's main window is not available");
        }
        for (JTabbedPane main : tabPanes(suite)) {
            int repeaterIndex = tabIndex(main, "Repeater");
            if (repeaterIndex < 0) {
                continue;
            }
            Component repeaterContent = main.getComponentAt(repeaterIndex);
            for (JTabbedPane repeaterTabs : tabPanes(repeaterContent)) {
                int targetIndex = tabIndex(repeaterTabs, tabName);
                if (targetIndex >= 0) {
                    int oldMain = main.getSelectedIndex();
                    int oldRepeater = repeaterTabs.getSelectedIndex();
                    repeaterTabs.setSelectedIndex(targetIndex);
                    main.setSelectedIndex(repeaterIndex);
                    main.revalidate();
                    main.repaint();
                    return new RepeaterTabSelection(main, oldMain, repeaterTabs, oldRepeater);
                }
            }
        }
        throw new ToolException("Repeater tab not found: " + tabName
                + ". Create it first with PortSwigger MCP create_repeater_tab or create_repeater_tab_http2.");
    }

    private static int tabIndex(JTabbedPane tabs, String title) {
        for (int i = 0; i < tabs.getTabCount(); i++) {
            if (tabs.getTitleAt(i) != null && tabs.getTitleAt(i).trim().equalsIgnoreCase(title.trim())) {
                return i;
            }
        }
        return -1;
    }

    private static List<JTabbedPane> tabPanes(Component root) {
        List<JTabbedPane> out = new ArrayList<>();
        java.util.ArrayDeque<Component> queue = new java.util.ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            Component c = queue.removeFirst();
            if (c instanceof JTabbedPane tabs) {
                out.add(tabs);
            }
            if (c instanceof Container container) {
                for (Component child : container.getComponents()) {
                    queue.addLast(child);
                }
            }
        }
        return out;
    }

    // ---- annotate / combine -------------------------------------------------------------------

    private Map<String, Object> annotate(Args a) throws ToolException {
        Path file = resolve(a.str("file"));
        BufferedImage src = readImage(file);
        boolean burpUiScreenshot = isBurpUiScreenshot(file);
        Rectangle crop = a.rect("crop");
        if (burpUiScreenshot && crop != null) {
            throw new ToolException("crop is disabled for live Burp UI screenshots because it can remove the Burp "
                    + "window and lose screenshot context. Use redact or boxes to edit it while keeping the full "
                    + "Burp interface visible.");
        }
        List<Rectangle> redact = new ArrayList<>();
        for (Args r : a.objects("redact")) {
            redact.add(r.rect());
        }
        List<Annotator.Box> boxes = new ArrayList<>();
        List<Decor.Note> legend = new ArrayList<>();
        int auto = 1;
        for (Args b : a.objects("boxes")) {
            int n = b.integerOrNull("number") != null ? b.integer("number", 0) : auto;
            auto = Math.max(auto, n) + 1;
            Color c = Decor.color(b.str("color", null), Decor.RED);
            boxes.add(new Annotator.Box(b.rect(), n, c));
            legend.add(new Decor.Note(n, c, b.str("note", null)));
        }
        double unit = Annotator.unitFor(src);
        BufferedImage body = Annotator.apply(src, redact, boxes, crop, unit);
        BufferedImage out = Decor.frame(body, a.str("title", null), notes(legend, a), unit, false, false);
        String base = file.getFileName().toString().replaceFirst("(?i)\\.png$", "") + "_annotated";
        String requestedName = a.str("file_name", base);
        String outputName = burpUiScreenshot ? "burp_ui_" + requestedName.replaceFirst("(?i)^burp_ui_", "")
                : requestedName;
        return saved(out, null, null, outputName, List.of(), a.bool("return_image", true),
                "source " + src.getWidth() + "x" + src.getHeight() + " px");
    }

    private static boolean isBurpUiScreenshot(Path file) {
        return file.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("burp_ui_");
    }

    private Map<String, Object> combine(Args a) throws ToolException {
        List<String> files = a.strings("files");
        if (files.size() < 2) {
            throw new ToolException("files needs at least two images");
        }
        if (files.size() > 12) {
            throw new ToolException("at most 12 images can be combined");
        }
        List<String> captions = a.strings("captions");
        List<BufferedImage> images = new ArrayList<>();
        for (String f : files) {
            Path file = resolve(f);
            if (isBurpUiScreenshot(file)) {
                throw new ToolException("cannot combine a live Burp UI screenshot: the combined image can hide "
                        + "its Burp context. Keep the original full-window screenshot and use annotate_image for "
                        + "redactions or boxes.");
            }
            images.add(readImage(file));
        }
        boolean vertical = !"horizontal".equals(a.str("direction", "vertical"));
        double unit = images.stream().mapToDouble(Annotator::unitFor).max().orElse(1.0);
        int gap = (int) Math.round(18 * unit);
        Font captionFont = new Font(Font.SANS_SERIF, Font.BOLD, (int) Math.round(14 * unit));
        Graphics2D sg = Decor.scratch();
        FontMetrics fm = sg.getFontMetrics(captionFont);
        sg.dispose();
        int captionH = captions.isEmpty() ? 0 : fm.getHeight() + (int) Math.round(6 * unit);

        int w = 0;
        int h = 0;
        for (BufferedImage img : images) {
            if (vertical) {
                w = Math.max(w, img.getWidth());
                h += captionH + img.getHeight();
            } else {
                w += img.getWidth();
                h = Math.max(h, captionH + img.getHeight());
            }
        }
        if (vertical) {
            h += gap * (images.size() - 1);
        } else {
            w += gap * (images.size() - 1);
        }
        if ((long) w * h > 80_000_000L) {
            throw new ToolException("combined image would be " + w + "x" + h + " px, too large; crop the inputs first");
        }
        BufferedImage body = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = body.createGraphics();
        try {
            Decor.hints(g);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            int x = 0;
            int y = 0;
            for (int i = 0; i < images.size(); i++) {
                BufferedImage img = images.get(i);
                if (!captions.isEmpty()) {
                    String c = i < captions.size() ? captions.get(i) : "";
                    g.setFont(captionFont);
                    g.setColor(new Color(0x1F2328));
                    g.drawString(c, x, y + fm.getAscent());
                }
                g.drawImage(img, x, y + captionH, null);
                g.setColor(new Color(0xD0D7DE));
                g.drawRect(x, y + captionH, img.getWidth() - 1, img.getHeight() - 1);
                if (vertical) {
                    y += captionH + img.getHeight() + gap;
                } else {
                    x += img.getWidth() + gap;
                }
            }
        } finally {
            g.dispose();
        }
        BufferedImage out = Decor.frame(body, a.str("title", null), notes(List.of(), a), unit, false, true);
        return saved(out, null, null, a.str("file_name", "combined_{time}"), List.of(), a.bool("return_image", true), null);
    }

    // ---- screenshots --------------------------------------------------------------------------

    private Map<String, Object> listShots(Args a) throws ToolException {
        int limit = Math.max(1, Math.min(200, a.integer("limit", 20)));
        List<Path> files = store.recentFiles(limit);
        if (files.isEmpty()) {
            return result("No screenshots in " + settings.outputDir());
        }
        StringBuilder sb = new StringBuilder("Output directory: ").append(settings.outputDir()).append('\n');
        for (Path p : files) {
            long size;
            try {
                size = Files.size(p);
            } catch (IOException e) {
                size = -1;
            }
            sb.append(p.getFileName()).append("  ").append(size / 1024).append(" KB\n");
        }
        return result(sb.toString());
    }

    private Map<String, Object> getShot(Args a) throws ToolException {
        Path file = resolve(a.str("file"));
        BufferedImage img = readImage(file);
        int edge = Math.max(200, Math.min(4096, a.integer("max_edge", PREVIEW_EDGE)));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("content", List.of(
                text(file + "\n" + img.getWidth() + "x" + img.getHeight() + " px"
                        + previewNote(img, edge)),
                image(Texts.previewBase64(img, edge))));
        return r;
    }

    // ---- shared -------------------------------------------------------------------------------

    private Map<String, Object> saved(BufferedImage out, String tool, String host, String fileName, List<String> warnings,
                                      boolean withImage, String info) throws ToolException {
        Shot shot;
        try {
            shot = store.save(out, tool, host, fileName);
        } catch (IOException e) {
            throw new ToolException("could not save: " + e.getMessage());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("saved: ").append(shot.file()).append('\n');
        sb.append("size: ").append(shot.width()).append('x').append(shot.height()).append(" px");
        if (info != null) {
            sb.append("  (").append(info).append(')');
        }
        if (withImage) {
            sb.append(previewNote(out, PREVIEW_EDGE));
        }
        for (String w : warnings) {
            sb.append("\nwarning: ").append(w);
        }
        List<Map<String, Object>> content = new ArrayList<>();
        content.add(text(sb.toString()));
        if (withImage) {
            content.add(image(Texts.previewBase64(out, PREVIEW_EDGE)));
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("content", content);
        return r;
    }

    private static String previewNote(BufferedImage img, int edge) {
        double s = Texts.previewScale(img, edge);
        return s >= 1.0 ? "" : String.format(Locale.ROOT,
                "\npreview is scaled to %.0f%%; pixel coordinates for annotate_image refer to the full-size image", s * 100);
    }

    private Path resolve(String name) throws ToolException {
        try {
            return store.resolve(name);
        } catch (IOException e) {
            throw new ToolException(e.getMessage());
        }
    }

    private static BufferedImage readImage(Path file) throws ToolException {
        try {
            return ShotStore.read(file);
        } catch (IOException e) {
            throw new ToolException(e.getMessage());
        }
    }

    private static Map<String, Object> result(String message) {
        return Map.of("content", List.of(text(message)));
    }

    private static Map<String, Object> text(String s) {
        return Map.of("type", "text", "text", s);
    }

    private static Map<String, Object> image(String base64) {
        return Map.of("type", "image", "data", base64, "mimeType", "image/png");
    }

    @FunctionalInterface
    private interface EdtTask<T> {
        T run() throws ToolException;
    }

    /** Runs on the EDT and waits, with a timeout so a busy UI cannot hang the MCP client forever. */
    private static <T> T onEdt(EdtTask<T> task) throws ToolException {
        if (SwingUtilities.isEventDispatchThread()) {
            return task.run();
        }
        CompletableFuture<T> f = new CompletableFuture<>();
        SwingUtilities.invokeLater(() -> {
            try {
                f.complete(task.run());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
        });
        try {
            return f.get(EDT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new ToolException("Burp's UI did not respond within " + EDT_TIMEOUT_SECONDS + " s");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ToolException("interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ToolException te) {
                throw te;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(cause);
        }
    }
}
