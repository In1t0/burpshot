package burpshot;

/** An error caused by tool input or state, reported back to the MCP client as-is. */
final class ToolException extends Exception {

    ToolException(String message) {
        super(message);
    }
}
