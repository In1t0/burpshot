package burpshot;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ToolType;
import burp.api.montoya.http.handler.HttpHandler;
import burp.api.montoya.http.handler.HttpRequestToBeSent;
import burp.api.montoya.http.handler.HttpResponseReceived;
import burp.api.montoya.http.handler.RequestToBeSentAction;
import burp.api.montoya.http.handler.ResponseReceivedAction;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;
import burp.api.montoya.proxy.ProxyHttpRequestResponse;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Where HTTP messages for capture come from: Burp's Proxy history, and ring buffers of recent
 * Repeater and extension-originated exchanges (the Montoya API has no way to read Repeater tabs, so
 * they are recorded as they are sent).
 */
final class MessageSource implements HttpHandler {

    /** A request/response pair ready for display. {@code response} is {@code null} when there is none. */
    record Message(String source, int id, String method, String url, String host, Integer status,
                   byte[] request, byte[] response, ZonedDateTime time, String notes) {

        String ref() {
            return source + " #" + id;
        }
    }

    private static final int REPEATER_KEEP = 200;
    private static final int EXTENSION_KEEP = 200;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private record Recorded(int id, HttpRequestResponse rr, ZonedDateTime time) {
    }

    private final MontoyaApi api;
    private final Deque<Recorded> repeater = new ArrayDeque<>();
    private final Deque<Recorded> extension = new ArrayDeque<>();
    private int nextRepeaterId = 1;
    private int nextExtensionId = 1;

    MessageSource(MontoyaApi api) {
        this.api = api;
    }

    // ---- recording ----------------------------------------------------------------------------

    @Override
    public RequestToBeSentAction handleHttpRequestToBeSent(HttpRequestToBeSent request) {
        return RequestToBeSentAction.continueWith(request);
    }

    @Override
    public ResponseReceivedAction handleHttpResponseReceived(HttpResponseReceived response) {
        boolean fromRepeater = response.toolSource().isFromTool(ToolType.REPEATER);
        boolean fromExtension = response.toolSource().isFromTool(ToolType.SUITE)
                || response.toolSource().isFromTool(ToolType.EXTENSIONS);
        if (fromRepeater || fromExtension) {
            try {
                HttpRequestResponse rr = HttpRequestResponse.httpRequestResponse(response.initiatingRequest(), response)
                        .copyToTempFile();
                Deque<Recorded> destination = fromRepeater ? repeater : extension;
                synchronized (destination) {
                    int id = fromRepeater ? nextRepeaterId++ : nextExtensionId++;
                    destination.addFirst(new Recorded(id, rr, ZonedDateTime.now()));
                    int keep = fromRepeater ? REPEATER_KEEP : EXTENSION_KEEP;
                    while (destination.size() > keep) {
                        destination.removeLast();
                    }
                }
            } catch (RuntimeException | LinkageError e) {
                api.logging().logToError("recording " + response.toolSource().toolType().toolName() + " HTTP response failed", e);
            }
        }
        return ResponseReceivedAction.continueWith(response);
    }

    // ---- lookup -------------------------------------------------------------------------------

    Message get(String source, int id) throws ToolException {
        return switch (normalise(source)) {
            case "proxy" -> {
                List<ProxyHttpRequestResponse> found = api.proxy().history(r -> r.id() == id);
                if (found.isEmpty()) {
                    throw new ToolException("no Proxy history item with id " + id);
                }
                yield fromProxy(found.get(0));
            }
            case "repeater" -> {
                yield getRecorded(repeater, id, "Repeater");
            }
            case "extension" -> {
                yield getRecorded(extension, id, "extension HTTP");
            }
            default -> throw new ToolException("source must be \"proxy\", \"repeater\", or \"extension\"");
        };
    }

    private Message getRecorded(Deque<Recorded> records, int id, String label) throws ToolException {
        synchronized (records) {
            for (Recorded r : records) {
                if (r.id() == id) {
                    return fromRecorded(r, label.equals("Repeater") ? "repeater" : "extension");
                }
            }
        }
        if (label.equals("Repeater")) {
                throw new ToolException("no recorded Repeater exchange with id " + id
                        + " (only exchanges sent after BurpShot was loaded are recorded)");
        };
        throw new ToolException("no extension HTTP exchange with id " + id
                + " (only extension-originated requests completed after BurpShot was loaded are recorded)");
    }

    /** Newest first. {@code query} is a case-insensitive substring of request or response. */
    List<Message> list(String source, String query, String host, String method, Integer status, int offset, int limit)
            throws ToolException {
        Predicate<Message> keep = m -> (host == null || (m.host() != null && m.host().toLowerCase(Locale.ROOT).contains(host.toLowerCase(Locale.ROOT))))
                && (method == null || method.equalsIgnoreCase(m.method()))
                && (status == null || status.equals(m.status()));
        List<Message> out = new ArrayList<>();
        int skipped = 0;
        switch (normalise(source)) {
            case "proxy" -> {
                List<ProxyHttpRequestResponse> history = api.proxy().history();
                for (int i = history.size() - 1; i >= 0 && out.size() < limit; i--) {
                    ProxyHttpRequestResponse item = history.get(i);
                    if (query != null && !query.isEmpty() && !item.contains(query, false)) {
                        continue;
                    }
                    Message m = fromProxy(item);
                    if (keep.test(m) && skipped++ >= offset) {
                        out.add(m);
                    }
                }
            }
            case "repeater" -> {
                List<Recorded> snapshot;
                synchronized (repeater) {
                    snapshot = new ArrayList<>(repeater);
                }
                for (Recorded r : snapshot) {
                    if (out.size() >= limit) {
                        break;
                    }
                    if (query != null && !query.isEmpty() && !r.rr().contains(query, false)) {
                        continue;
                    }
                    Message m = fromRecorded(r, "repeater");
                    if (keep.test(m) && skipped++ >= offset) {
                        out.add(m);
                    }
                }
            }
            case "extension" -> {
                List<Recorded> snapshot;
                synchronized (extension) {
                    snapshot = new ArrayList<>(extension);
                }
                for (Recorded r : snapshot) {
                    if (out.size() >= limit) break;
                    if (query != null && !query.isEmpty() && !r.rr().contains(query, false)) continue;
                    Message m = fromRecorded(r, "extension");
                    if (keep.test(m) && skipped++ >= offset) out.add(m);
                }
            }
            default -> throw new ToolException("source must be \"proxy\", \"repeater\", or \"extension\"");
        }
        return out;
    }

    static String describe(Message m) {
        return m.ref() + "  " + m.method() + " " + m.url()
                + (m.status() == null ? "  (no response)" : "  -> " + m.status())
                + (m.response() == null ? "" : "  " + m.response().length + " bytes")
                + (m.time() == null ? "" : "  " + TIME.format(m.time()))
                + (m.notes() == null || m.notes().isBlank() ? "" : "  note: " + m.notes());
    }

    private static String normalise(String source) {
        return source == null ? "proxy" : source.trim().toLowerCase(Locale.ROOT);
    }

    private static Message fromProxy(ProxyHttpRequestResponse item) {
        HttpRequest req;
        try {
            req = item.finalRequest();
        } catch (LinkageError e) {
            req = item.request(); // Burp versions before finalRequest() existed
        }
        HttpResponse resp = item.hasResponse() ? item.response() : null;
        String notes = item.annotations() != null && item.annotations().hasNotes() ? item.annotations().notes() : null;
        return new Message("proxy", item.id(), req.method(), safeUrl(req), item.httpService().host(),
                resp == null ? null : (int) resp.statusCode(), req.toByteArray().getBytes(),
                resp == null ? null : resp.toByteArray().getBytes(), item.time(), notes);
    }

    private static Message fromRecorded(Recorded r, String source) {
        HttpRequest req = r.rr().request();
        HttpResponse resp = r.rr().hasResponse() ? r.rr().response() : null;
        return new Message(source, r.id(), req.method(), safeUrl(req), r.rr().httpService().host(),
                resp == null ? null : (int) resp.statusCode(), req.toByteArray().getBytes(),
                resp == null ? null : resp.toByteArray().getBytes(), r.time(), null);
    }

    private static String safeUrl(HttpRequest req) {
        try {
            return req.url();
        } catch (RuntimeException e) {
            return req.path();
        }
    }
}
