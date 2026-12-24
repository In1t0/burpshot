package burpshot;

import java.io.IOException;
import java.util.function.Consumer;

/** Starts, stops and restarts the MCP server according to {@link Settings}. */
final class McpControl {

    private final Settings settings;
    private final McpTools tools;
    private final String version;
    private final Consumer<String> log;
    private final Consumer<Throwable> logError;
    private McpServer server;
    private String lastError;

    McpControl(Settings settings, McpTools tools, String version, Consumer<String> log, Consumer<Throwable> logError) {
        this.settings = settings;
        this.tools = tools;
        this.version = version;
        this.log = log;
        this.logError = logError;
    }

    /** Applies the current settings. Returns {@code null} on success, otherwise why the server is not running. */
    synchronized String apply() {
        stop();
        lastError = null;
        if (!settings.mcpEnabled()) {
            return null;
        }
        McpServer s = new McpServer(tools, settings.mcpToken(), version, log, logError);
        try {
            s.start(settings.mcpPort());
            server = s;
            log.accept("MCP server listening on " + url());
            return null;
        } catch (IOException e) {
            lastError = "端口 " + settings.mcpPort() + " 无法监听: " + e.getMessage()
                    + (Ui.WINDOWS ? "。Windows 上这通常是端口被占用或被 Hyper-V/WSL 保留，换一个端口试试" : "。可能已被占用，换一个端口试试");
            return lastError;
        }
    }

    synchronized void stop() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    synchronized boolean running() {
        return server != null && server.running();
    }

    synchronized String lastError() {
        return lastError;
    }

    String url() {
        return "http://127.0.0.1:" + settings.mcpPort() + McpServer.PATH;
    }

    /** Ready-to-paste command for Claude Code. */
    String claudeCommand() {
        return "claude mcp add --transport http burpshot " + url()
                + " --header \"Authorization: Bearer " + settings.mcpToken() + "\"";
    }

    /** Generic JSON client configuration (Cursor, Cline, Claude Desktop via mcp-remote, ...). */
    String jsonConfig() {
        return "{\n  \"mcpServers\": {\n    \"burpshot\": {\n      \"type\": \"http\",\n      \"url\": \"" + url()
                + "\",\n      \"headers\": { \"Authorization\": \"Bearer " + settings.mcpToken() + "\" }\n    }\n  }\n}";
    }
}
