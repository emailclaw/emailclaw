/*
 * The MIT License (MIT)
 * Copyright © 2026 the original author or authors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the “Software”), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED “AS IS”, WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package ai.emailclaw.emailclaw.plugin.tool.claude;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Thread-safe streaming NDJSON parser for {@code claude -p --output-format stream-json --verbose}.
 *
 * <p>Processes each emitted stdout line incrementally to:
 * <ul>
 *   <li>Signal activity heartbeats to the dual-layer timeout watchdog.</li>
 *   <li>Capture and publish {@code session_id} immediately upon {@code system/init} or any first
 *       event so timeout or failure handlers can resume the exact Claude Code session.</li>
 *   <li>Track assistant text/tool_use blocks, tool results, incremental stream deltas, terminal
 *       {@code result} envelope, and a concise {@code lastStageSummary}.</li>
 * </ul>
 */
public class ClaudeCodeStreamEventParser {

    private static final Logger LOGGER =
            Logger.getLogger(ClaudeCodeStreamEventParser.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_ACCUMULATED_TEXT_CHARS = 512 * 1024;

    private final Consumer<String> onConversationIdDiscovered;
    private final StringBuilder accumulatedText = new StringBuilder();
    private final Set<String> seenToolUseIds = new HashSet<>();

    private String conversationId;
    private String terminalStatus;
    private String finalResponse;
    private String terminalError;
    private String finalResultJson;
    private String lastEventType;
    private String lastStepType;
    private String lastStepState;
    private String lastToolName;
    private int lastStepIndex = -1;
    private int eventCounter;
    private int totalEvents;
    private int syntheticToolCounter;
    private String lastStageSummary;
    private String lastNonJsonLine;

    /**
     * Constructs a new parser with an optional callback invoked when {@code session_id} is first
     * discovered or updated.
     *
     * @param onConversationIdDiscovered Callback receiving newly discovered session ID, or {@code
     *     null}
     */
    public ClaudeCodeStreamEventParser(Consumer<String> onConversationIdDiscovered) {
        this.onConversationIdDiscovered = onConversationIdDiscovered;
    }

    /**
     * Parses a single line from Claude Code CLI {@code stdout}.
     *
     * @param line Raw line read from process stdout
     * @return {@code true} if the line represents valid output activity (resets the idle watchdog),
     *     or {@code false} if the line is null or blank
     */
    public boolean acceptLine(String line) {
        if (line == null || line.isBlank()) {
            return false;
        }
        String trimmed = line.trim();
        String discoveredConversationId = null;

        synchronized (this) {
            JsonNode root = tryParseJsonObject(trimmed);
            if (root == null) {
                lastNonJsonLine = truncate(trimmed, 240);
                if (lastStageSummary == null || lastStageSummary.isBlank()) {
                    lastStageSummary = "Output line: " + lastNonJsonLine;
                }
                return true;
            }

            totalEvents++;
            lastStepIndex = eventCounter++;
            String candidateId = ClaudeCodeJsonUtils.extractConversationId(root);
            if (candidateId != null && !candidateId.equals(this.conversationId)) {
                this.conversationId = candidateId;
                discoveredConversationId = candidateId;
            }

            String eventType = readString(root, "type");
            if (eventType == null) {
                eventType = readString(root, "event");
            }
            if (eventType != null) {
                lastEventType = eventType;
            }

            if ("system".equals(eventType)) {
                handleSystemEvent(root);
            } else if ("assistant".equals(eventType)) {
                handleAssistantEvent(root);
            } else if ("user".equals(eventType)) {
                handleUserEvent(root);
            } else if ("stream_event".equals(eventType)) {
                handleStreamEvent(root);
            } else if ("result".equals(eventType)) {
                handleResultEvent(root);
            } else {
                handleGenericEvent(root, eventType);
            }
        }

        if (discoveredConversationId != null) {
            LOGGER.log(
                    Level.INFO,
                    "Discovered Claude Code CLI session_id from stream event: {0}",
                    discoveredConversationId);
            if (onConversationIdDiscovered != null) {
                try {
                    onConversationIdDiscovered.accept(discoveredConversationId);
                } catch (Exception e) {
                    LOGGER.log(Level.WARNING, "Session ID discovery callback threw exception", e);
                }
            }
        }
        return true;
    }

    /**
     * Returns the immediately captured session ID, or {@code null} if not yet observed.
     *
     * @return Discovered session ID or {@code null}
     */
    public synchronized String getConversationId() {
        return conversationId;
    }

    /**
     * Returns an immutable snapshot of the current parsed stream state.
     *
     * @return Current {@link ClaudeCodeStreamSummary}
     */
    public synchronized ClaudeCodeStreamSummary snapshot() {
        String effectiveStage = lastStageSummary;
        if ((effectiveStage == null || effectiveStage.isBlank()) && lastNonJsonLine != null) {
            effectiveStage = "Output line: " + lastNonJsonLine;
        }
        return new ClaudeCodeStreamSummary(
                conversationId,
                terminalStatus,
                finalResponse,
                terminalError,
                finalResultJson,
                accumulatedText.toString(),
                lastEventType,
                lastStepType,
                lastStepState,
                lastToolName,
                lastStepIndex,
                totalEvents,
                seenToolUseIds.size() + syntheticToolCounter,
                effectiveStage);
    }

    private void handleSystemEvent(JsonNode root) {
        String subtype = readString(root, "subtype");
        lastStepType = subtype != null ? subtype : "system";
        lastStepState = "initialized";
        String model = readString(root, "model");
        String cwd = readString(root, "cwd");
        String permissionMode = readString(root, "permissionMode");
        StringBuilder stage = new StringBuilder("Claude system");
        if (subtype != null) {
            stage.append(" [").append(subtype).append("]");
        }
        if (model != null) {
            stage.append(" model=").append(model);
        }
        if (permissionMode != null) {
            stage.append(" permissionMode=").append(permissionMode);
        }
        if (cwd != null) {
            stage.append(" in ").append(cwd);
        }
        lastStageSummary = stage.toString();
    }

    private void handleAssistantEvent(JsonNode root) {
        JsonNode messageNode = root.get("message");
        JsonNode contentNode =
                (messageNode != null && messageNode.isObject()) ? messageNode.get("content") : null;
        if (contentNode == null || !contentNode.isArray()) {
            lastStepType = "assistant";
            lastStepState = "ACTIVE";
            lastStageSummary = "Assistant message";
            return;
        }

        for (JsonNode block : contentNode) {
            if (block == null || !block.isObject()) {
                continue;
            }
            String blockType = readString(block, "type");
            if ("tool_use".equals(blockType)) {
                lastStepType = "tool_use";
                lastStepState = "ACTIVE";
                String toolName = readString(block, "name");
                String toolId = readString(block, "id");
                if (toolName != null) {
                    lastToolName = toolName;
                }
                if (toolId != null) {
                    seenToolUseIds.add(toolId);
                } else {
                    syntheticToolCounter++;
                }
                lastStageSummary =
                        "Assistant tool_use"
                                + (toolName != null ? " [" + toolName + "]" : "")
                                + " ACTIVE";
            } else if ("text".equals(blockType)) {
                lastStepType = "text";
                lastStepState = "DONE";
                String text = readString(block, "text");
                if (text != null && !text.isEmpty()) {
                    appendBounded(accumulatedText, text, MAX_ACCUMULATED_TEXT_CHARS);
                }
                lastStageSummary =
                        "Assistant text (responseChars=" + accumulatedText.length() + ")";
            } else if ("thinking".equals(blockType)) {
                lastStepType = "thinking";
                lastStepState = "DONE";
                lastStageSummary = "Assistant thinking step";
            }
        }
    }

    private void handleUserEvent(JsonNode root) {
        JsonNode messageNode = root.get("message");
        JsonNode contentNode =
                (messageNode != null && messageNode.isObject()) ? messageNode.get("content") : null;
        lastStepType = "user";
        lastStepState = "DONE";
        if (contentNode != null && contentNode.isArray()) {
            for (JsonNode block : contentNode) {
                if (block != null
                        && block.isObject()
                        && "tool_result".equals(readString(block, "type"))) {
                    lastStepType = "tool_result";
                    boolean isError =
                            block.get("is_error") != null
                                    && block.get("is_error").isBoolean()
                                    && block.get("is_error").asBoolean();
                    lastStepState = isError ? "ERROR" : "DONE";
                    lastStageSummary =
                            "Tool result"
                                    + (lastToolName != null ? " [" + lastToolName + "]" : "")
                                    + " "
                                    + lastStepState;
                    return;
                }
            }
        }
        lastStageSummary = "User message processed";
    }

    private void handleStreamEvent(JsonNode root) {
        JsonNode eventNode = root.get("event");
        if (eventNode == null || !eventNode.isObject()) {
            return;
        }
        String innerType = readString(eventNode, "type");
        lastStepType = innerType != null ? innerType : "stream_event";
        lastStepState = "ACTIVE";
        JsonNode delta = eventNode.get("delta");
        if (delta != null && delta.isObject()) {
            String textDelta = readString(delta, "text");
            if (textDelta != null && !textDelta.isEmpty()) {
                appendBounded(accumulatedText, textDelta, MAX_ACCUMULATED_TEXT_CHARS);
                lastStageSummary =
                        "Streaming text (responseChars=" + accumulatedText.length() + ")";
                return;
            }
        }
        lastStageSummary = "Stream event [" + lastStepType + "]";
    }

    private void handleResultEvent(JsonNode root) {
        try {
            finalResultJson = MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Failed to serialize Claude Code terminal result node", e);
        }

        String subtype = readString(root, "subtype");
        boolean isErrorFlag =
                root.get("is_error") != null
                        && root.get("is_error").isBoolean()
                        && root.get("is_error").asBoolean();
        boolean isSuccess =
                !isErrorFlag && (subtype == null || "success".equalsIgnoreCase(subtype));
        terminalStatus = isSuccess ? "SUCCESS" : "ERROR";
        lastStepType = subtype != null ? subtype : "result";
        lastStepState = terminalStatus;

        String resultText = readString(root, "result");
        if (resultText != null) {
            if (isSuccess) {
                finalResponse = resultText;
            } else {
                terminalError = resultText;
            }
        }
        String explicitError = readString(root, "error");
        if (explicitError != null) {
            terminalError = explicitError;
        } else if (!isSuccess && terminalError == null) {
            JsonNode errors = root.get("errors");
            if (errors != null && errors.isArray() && !errors.isEmpty()) {
                JsonNode firstErr = errors.get(0);
                if (firstErr != null && firstErr.isString()) {
                    terminalError = firstErr.asString();
                }
            }
        }

        StringBuilder stage = new StringBuilder("Completed with status=").append(terminalStatus);
        if (subtype != null) {
            stage.append(" (subtype=").append(subtype).append(")");
        }
        if (terminalError != null) {
            stage.append(": ").append(truncate(terminalError, 200));
        }
        lastStageSummary = stage.toString();
    }

    private void handleGenericEvent(JsonNode root, String eventType) {
        String status = readString(root, "status");
        if (status != null) {
            terminalStatus = status;
        }
        StringBuilder stage = new StringBuilder("Received JSON event");
        if (eventType != null) {
            stage.append(" [").append(eventType).append("]");
        }
        if (status != null) {
            stage.append(" status=").append(status);
        }
        lastStageSummary = stage.toString();
    }

    private static JsonNode tryParseJsonObject(String line) {
        if (!line.startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(line);
            return (node != null && node.isObject()) ? node : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String readString(JsonNode node, String fieldName) {
        if (node == null || fieldName == null) {
            return null;
        }
        JsonNode value = node.get(fieldName);
        if (value != null && value.isString()) {
            String text = value.asString();
            if (text != null && !text.isBlank()) {
                return text.trim();
            }
        }
        return null;
    }

    private static void appendBounded(StringBuilder target, String chunk, int maxChars) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        if (chunk.length() >= maxChars) {
            target.setLength(0);
            target.append(chunk.substring(chunk.length() - maxChars));
            return;
        }
        if (target.length() + chunk.length() > maxChars) {
            int overflow = target.length() + chunk.length() - maxChars;
            target.delete(0, overflow);
        }
        target.append(chunk);
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "...";
    }
}
