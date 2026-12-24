package burpshot;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * MCP server over the Streamable HTTP transport, JSON responses only (no SSE stream).
 * <p>
 * Burp's bundled runtime has no {@code jdk.httpserver} module, so this speaks just enough HTTP/1.1
 * itself: one endpoint, Content-Length bodies, keep-alive. It listens on the loopback interface only,
 * requires a bearer token, and rejects foreign {@code Host}/{@code Origin} headers to stop browser-based
 * DNS-rebinding and CSRF attempts.
 */
final class McpServer {

    static final String PATH = "/mcp";
    private static final List<String> PROTOCOL_VERSIONS = List.of("2025-06-18", "2025-03-26", "2024-11-05");
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_BODY_BYTES = 32 * 1024 * 1024;
    private static final int IDLE_TIMEOUT_MS = 60_000;
    private static final int WORKERS = 4;

    private final McpTools tools;
    private final String token;
    private final String version;
    private final Consumer<String> log;
    private final Consumer<Throwable> logError;
    private final AtomicInteger connections = new AtomicInteger();

    private ServerSocket socket;
    private ExecutorService workers;
    private Thread acceptor;

    McpServer(McpTools tools, String token, String version, Consumer<String> log, Consumer<Throwable> logError) {
        this.tools = tools;
        this.token = token;
        this.version = version;
        this.log = log;
        this.logError = logError;
    }

    synchronized void start(int port) throws IOException {
        if (socket != null) {
            throw new IllegalStateException("already running");
        }
        ServerSocket s = new ServerSocket();
        // On Windows SO_REUSEADDR would let another local process bind the same port and receive
        // requests, bearer token included; leaving it off keeps Java's exclusive bind there.
        s.setReuseAddress(!Ui.WINDOWS);
        s.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 16);
        socket = s;
        AtomicInteger n = new AtomicInteger();
        workers = Executors.newFixedThreadPool(WORKERS, r -> {
            Thread t = new Thread(r, "BurpShot-mcp-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        acceptor = new Thread(this::acceptLoop, "BurpShot-mcp-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    synchronized void stop() {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing anyway
        }
        workers.shutdownNow();
        socket = null;
        workers = null;
        acceptor = null;
    }

    synchronized boolean running() {
        return socket != null && !socket.isClosed();
    }

    private void acceptLoop() {
        ServerSocket s;
        ExecutorService pool;
        synchronized (this) {
            s = socket;
            pool = workers;
        }
        while (!s.isClosed()) {
            try {
                Socket client = s.accept();
                try {
                    pool.execute(() -> serve(client));
                } catch (RejectedExecutionException e) {
                    client.close();
                }
            } catch (SocketException e) {
                return;
            } catch (IOException e) {
                logError.accept(e);
            }
        }
    }

    // ---- HTTP ---------------------------------------------------------------------------------

    private record HttpRequest(String method, String target, Map<String, String> headers, byte[] body) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private void serve(Socket client) {
        connections.incrementAndGet();
        try (client) {
            client.setSoTimeout(IDLE_TIMEOUT_MS);
            client.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            while (true) {
                HttpRequest req;
                try {
                    req = read(in);
                } catch (BadRequest e) {
                    respond(out, e.status, "text/plain", e.getMessage().getBytes(StandardCharsets.UTF_8), Map.of(), false);
                    return;
                }
                if (req == null) {
                    return;
                }
                boolean keepAlive = !"close".equalsIgnoreCase(req.header("connection"));
                handle(req, out, keepAlive);
                if (!keepAlive) {
                    return;
                }
            }
        } catch (SocketTimeoutException | SocketException e) {
            // client went away or idled out
        } catch (IOException e) {
            logError.accept(e);
        } finally {
            connections.decrementAndGet();
        }
    }

    private void handle(HttpRequest req, OutputStream out, boolean keepAlive) throws IOException {
        String path = req.target().split("\\?", 2)[0];
        if (!hostAllowed(req.header("host")) || !originAllowed(req.header("origin"))) {
            text(out, 403, "forbidden origin", keepAlive);
            return;
        }
        if (!PATH.equals(path)) {
            text(out, 404, "not found, the MCP endpoint is " + PATH, keepAlive);
            return;
        }
        if (!authorized(req.header("authorization"))) {
            respond(out, 401, "text/plain", "missing or wrong bearer token".getBytes(StandardCharsets.UTF_8),
                    Map.of("WWW-Authenticate", "Bearer"), keepAlive);
            return;
        }
        switch (req.method()) {
            case "POST" -> handlePost(req, out, keepAlive);
            case "DELETE" -> respond(out, 200, "text/plain", new byte[0], Map.of(), keepAlive);
            case "GET" -> respond(out, 405, "text/plain", "this server does not offer an SSE stream".getBytes(StandardCharsets.UTF_8),
                    Map.of("Allow", "POST, DELETE"), keepAlive);
            default -> respond(out, 405, "text/plain", new byte[0], Map.of("Allow", "POST, DELETE"), keepAlive);
        }
    }

    private void handlePost(HttpRequest req, OutputStream out, boolean keepAlive) throws IOException {
        String type = req.header("content-type");
        if (type == null || !type.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            text(out, 415, "Content-Type must be application/json", keepAlive);
            return;
        }
        Object message;
        try {
            message = Json.parse(new String(req.body(), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            json(out, rpcError(null, -32700, "parse error: " + e.getMessage()), Map.of(), keepAlive);
            return;
        }

        Map<String, String> extra = new LinkedHashMap<>();
        Object reply;
        if (message instanceof List<?> batch) {
            List<Object> replies = new ArrayList<>();
            for (Object m : batch) {
                Object r = dispatch(m, extra);
                if (r != null) {
                    replies.add(r);
                }
            }
            reply = replies.isEmpty() ? null : replies;
        } else {
            reply = dispatch(message, extra);
        }
        if (reply == null) {
            respond(out, 202, "text/plain", new byte[0], extra, keepAlive);
        } else {
            json(out, reply, extra, keepAlive);
        }
    }

    // ---- JSON-RPC -----------------------------------------------------------------------------

    /** Returns the response object, or {@code null} for notifications and responses. */
    private Object dispatch(Object message, Map<String, String> extraHeaders) {
        if (!(message instanceof Map<?, ?> m)) {
            return rpcError(null, -32600, "invalid request");
        }
        Object id = m.get("id");
        Object method = m.get("method");
        if (!(method instanceof String name)) {
            return null; // a response or garbage; nothing to answer
        }
        boolean notification = !m.containsKey("id");
        try {
            Object result = switch (name) {
                case "initialize" -> {
                    extraHeaders.put("Mcp-Session-Id", UUID.randomUUID().toString());
                    yield initialize(Args.of(m.get("params")));
                }
                case "ping" -> Map.of();
                case "tools/list" -> Map.of("tools", tools.definitions());
                case "tools/call" -> callTool(Args.of(m.get("params")));
                case "resources/list" -> Map.of("resources", List.of());
                case "prompts/list" -> Map.of("prompts", List.of());
                default -> {
                    if (name.startsWith("notifications/")) {
                        yield null;
                    }
                    throw new RpcException(-32601, "method not found: " + name);
                }
            };
            return notification || result == null ? null : rpcResult(id, result);
        } catch (RpcException e) {
            return notification ? null : rpcError(id, e.code, e.getMessage());
        } catch (ToolException e) {
            return notification ? null : rpcError(id, -32602, e.getMessage());
        } catch (RuntimeException e) {
            logError.accept(e);
            return notification ? null : rpcError(id, -32603, "internal error: " + e);
        }
    }

    private Map<String, Object> initialize(Args params) {
        String requested = params.str("protocolVersion", PROTOCOL_VERSIONS.get(0));
        String chosen = PROTOCOL_VERSIONS.contains(requested) ? requested : PROTOCOL_VERSIONS.get(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", chosen);
        result.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        result.put("serverInfo", Map.of("name", "burpshot", "title", "BurpShot", "version", version));
        result.put("instructions", McpTools.INSTRUCTIONS);
        return result;
    }

    private Object callTool(Args params) throws ToolException, RpcException {
        String name = params.str("name");
        if (!tools.has(name)) {
            throw new RpcException(-32602, "unknown tool: " + name);
        }
        log.accept("MCP tool call: " + name);
        try {
            return tools.call(name, params.object("arguments"));
        } catch (ToolException e) {
            return McpTools.error(e.getMessage());
        } catch (RuntimeException | LinkageError e) {
            // LinkageError: this Burp version lacks an API the tool uses
            logError.accept(e);
            return McpTools.error("BurpShot internal error: " + e);
        }
    }

    private static Map<String, Object> rpcResult(Object id, Object result) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("jsonrpc", "2.0");
        r.put("id", id);
        r.put("result", result);
        return r;
    }

    private static Map<String, Object> rpcError(Object id, int code, String message) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("jsonrpc", "2.0");
        r.put("id", id);
        r.put("error", Map.of("code", code, "message", message));
        return r;
    }

    private static final class RpcException extends Exception {
        final int code;

        RpcException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    // ---- security checks ----------------------------------------------------------------------

    private boolean authorized(String header) {
        if (token == null || token.isEmpty()) {
            return true;
        }
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        byte[] given = header.substring(7).trim().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(given, token.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hostAllowed(String host) {
        if (host == null) {
            return true; // HTTP/1.0 clients; still loopback-only and token-protected
        }
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            h = end > 0 ? h.substring(0, end + 1) : h;
        } else if (h.indexOf(':') > 0) {
            h = h.substring(0, h.indexOf(':'));
        }
        return isLoopbackName(h);
    }

    private static boolean originAllowed(String origin) {
        if (origin == null || origin.isBlank()) {
            return true;
        }
        try {
            String host = URI.create(origin.trim()).getHost();
            return host != null && isLoopbackName(host.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isLoopbackName(String h) {
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("[::1]") || h.equals("::1");
    }

    // ---- wire format --------------------------------------------------------------------------

    private static final class BadRequest extends IOException {
        final int status;

        BadRequest(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** Reads one request; {@code null} when the client closed the connection cleanly. */
    private static HttpRequest read(InputStream in) throws IOException {
        String requestLine = readLine(in, MAX_HEADER_BYTES);
        if (requestLine == null) {
            return null;
        }
        while (requestLine.isEmpty()) {
            requestLine = readLine(in, MAX_HEADER_BYTES);
            if (requestLine == null) {
                return null;
            }
        }
        String[] parts = requestLine.split(" ");
        if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) {
            throw new BadRequest(400, "bad request line");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        int total = requestLine.length();
        while (true) {
            String line = readLine(in, MAX_HEADER_BYTES);
            if (line == null) {
                throw new BadRequest(400, "unexpected end of headers");
            }
            if (line.isEmpty()) {
                break;
            }
            total += line.length();
            if (total > MAX_HEADER_BYTES) {
                throw new BadRequest(431, "headers too large");
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new BadRequest(400, "bad header line");
            }
            headers.merge(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim(),
                    (a, b) -> a + ", " + b);
        }
        if (headers.containsKey("transfer-encoding")) {
            throw new BadRequest(411, "chunked request bodies are not supported, send Content-Length");
        }
        int length = 0;
        String cl = headers.get("content-length");
        if (cl != null) {
            try {
                length = Integer.parseInt(cl.trim());
            } catch (NumberFormatException e) {
                throw new BadRequest(400, "bad Content-Length");
            }
            if (length < 0 || length > MAX_BODY_BYTES) {
                throw new BadRequest(413, "body too large");
            }
        }
        byte[] body = in.readNBytes(length);
        if (body.length != length) {
            throw new BadRequest(400, "body shorter than Content-Length");
        }
        return new HttpRequest(parts[0].toUpperCase(Locale.ROOT), parts[1], headers, body);
    }

    private static String readLine(InputStream in, int max) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                byte[] bytes = buf.toByteArray();
                int n = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, n, StandardCharsets.ISO_8859_1);
            }
            buf.write(b);
            if (buf.size() > max) {
                throw new BadRequest(431, "line too long");
            }
        }
        if (buf.size() == 0) {
            return null;
        }
        throw new BadRequest(400, "unexpected end of stream");
    }

    private static void json(OutputStream out, Object body, Map<String, String> extra, boolean keepAlive) throws IOException {
        respond(out, 200, "application/json", Json.write(body).getBytes(StandardCharsets.UTF_8), extra, keepAlive);
    }

    private static void text(OutputStream out, int status, String body, boolean keepAlive) throws IOException {
        respond(out, status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8), Map.of(), keepAlive);
    }

    private static void respond(OutputStream out, int status, String type, byte[] body, Map<String, String> extra,
                                boolean keepAlive) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        head.append("Content-Type: ").append(type).append("\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Cache-Control: no-store\r\n");
        head.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n");
        for (Map.Entry<String, String> e : extra.entrySet()) {
            head.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static String reason(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 202 -> "Accepted";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 411 -> "Length Required";
            case 413 -> "Payload Too Large";
            case 415 -> "Unsupported Media Type";
            case 431 -> "Request Header Fields Too Large";
            default -> "Status";
        };
    }
}
