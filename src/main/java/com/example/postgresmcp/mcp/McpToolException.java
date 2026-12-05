package com.example.postgresmcp.mcp;

/**
 * A tool failure whose message is safe and useful to show to the MCP client.
 * Spring AI turns a thrown exception into a {@code CallToolResult} with {@code isError: true} and this message.
 */
public class McpToolException extends RuntimeException {

    public McpToolException(String message) {
        super(message);
    }

    public McpToolException(String message, Throwable cause) {
        super(message, cause);
    }
}
