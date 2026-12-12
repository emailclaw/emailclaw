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
package ai.emailclaw.emailclaw.plugin.tool.codex;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Thread-safe streaming JSONL parser for {@code codex exec --json}.
 *
 * <p>Processes each emitted stdout line incrementally to:
 * <ul>
 *   <li>Signal activity heartbeats to the dual-layer timeout watchdog.</li>
 *   <li>Capture and publish {@code thread_id} immediately upon {@code thread.started} so timeout
 *       or failure handlers can resume the exact Codex thread.</li>
 *   <li>Track turns, tool/command/file items, incremental {@code agent_message} text, and a
 *       concise {@code lastStageSummary}.</li>
 * </ul>
 */
public class CodexStreamEventParser {

    private static final Logger LOGGER = Logger.getLogger(CodexStreamEventParser.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_ACCUMULATED_TEXT_CHARS = 512 * 1024;
    private static final Set<String> TOOL_ITEM_TYPES =
            Set.of(
                    "command_execution",
                    "mcp_tool_call",
                    "tool_call",
                    "file_change",
                    "web_search",
                    "custom_tool_call");

    private final Consumer<String> onConversationIdDiscovered;
    private final StringBuilder accumulatedText = new StringBuilder();
    private final Set<String> seenToolItemIds = new HashSet<>();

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
    private int turnCounter;
    private int totalEvents;
    private int syntheticToolCounter;
    private String lastStageSummary;
    private String lastNonJsonLine;

    /**
     * Constructs a new parser with an optional callback invoked when {@code thread_id} is first
     * discovered or updated.
     *
     * @param onConversationIdDiscovered Callback receiving newly discovered thread/session ID, or
     *     {@code null}
     */
    public CodexStreamEventParser(Consumer<String> onConversationIdDiscovered) {
        this.onConversationIdDiscovered = onConversationIdDiscovered;
    }

    /**
     * Parses a single line from Codex CLI {@code stdout}.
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
            String candidateId = CodexJsonUtils.extractConversationId(root);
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

            if ("thread.started".equals(eventType)) {
                handleThreadStarted(root);
            } else if ("turn.started".equals(eventType)) {
                handleTurnStarted();
            } else if ("item.started".equals(eventType)
                    || "item.updated".equals(eventType)
                    || "item.completed".equals(eventType)) {
                handleItemEvent(root, eventType);
            } else if ("turn.completed".equals(eventType)) {
                handleTurnCompleted(root);
            } else if ("turn.failed".equals(eventType) || "error".equals(eventType)) {
                handleErrorEvent(root, eventType);
            } else {
                handleGenericEvent(root, eventType);
            }
        }

        if (discoveredConversationId != null) {
            LOGGER.log(
                    Level.INFO,
                    "Discovered Codex CLI thread_id from stream event: {0}",
                    discoveredConversationId);
            if (onConversationIdDiscovered != null) {
                try {
                    onConversationIdDiscovered.accept(discoveredConversationId);
                } catch (Exception e) {
                    LOGGER.log(Level.WARNING, "Thread ID discovery callback threw exception", e);
                }
            }
        }
        return true;
    }

    /**
     * Returns the immediately captured thread/session ID, or {@code null} if not yet observed.
     *
     * @return Discovered thread ID or {@code null}
     */
    public synchronized String getConversationId() {
        return conversationId;
    }

    /**
     * Returns an immutable snapshot of the current parsed stream state.
     *
     * @return Current {@link CodexStreamSummary}
     */
    public synchronized CodexStreamSummary snapshot() {
        String effectiveStage = lastStageSummary;
        if ((effectiveStage == null || effectiveStage.isBlank()) && lastNonJsonLine != null) {
            effectiveStage = "Output line: " + lastNonJsonLine;
        }
        return new CodexStreamSummary(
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
                seenToolItemIds.size() + syntheticToolCounter,
                effectiveStage);
    }

    private void handleThreadStarted(JsonNode root) {
        lastStepType = "thread";
        lastStepState = "started";
        StringBuilder stage = new StringBuilder("Codex thread started");
        if (conversationId != null) {
            stage.append(" [thread_id=").append(conversationId).append("]");
        }
        lastStageSummary = stage.toString();
    }

    private void handleTurnStarted() {
        lastStepIndex = turnCounter++;
        lastStepType = "turn";
        lastStepState = "started";
        lastStageSummary = "Turn #" + lastStepIndex + " started";
    }

    private void handleItemEvent(JsonNode root, String eventType) {
        JsonNode itemNode = root.get("item");
        JsonNode payload = (itemNode != null && itemNode.isObject()) ? itemNode : root;

        String itemType = readString(payload, "type");
        if (itemType != null) {
            lastStepType = itemType;
        }
        String status = readString(payload, "status");
        if (status == null) {
            status = eventType.substring("item.".length());
        }
        lastStepState = status;

        String itemId = readString(payload, "id");
        String toolName = resolveItemActionName(payload, itemType);
        if (toolName != null) {
            lastToolName = toolName;
        }
        if ((itemType != null && TOOL_ITEM_TYPES.contains(itemType)) || toolName != null) {
            if (itemId != null) {
                seenToolItemIds.add(itemId);
            } else {
                syntheticToolCounter++;
            }
        }

        String delta = readString(payload, "delta");
        String text = readString(payload, "text");
        if ("agent_message".equals(itemType) || "message".equals(itemType)) {
            if (delta != null && !delta.isEmpty()) {
                appendBounded(accumulatedText, delta, MAX_ACCUMULATED_TEXT_CHARS);
            } else if (text != null && !text.isEmpty() && "item.completed".equals(eventType)) {
                if (accumulatedText.length() == 0) {
                    appendBounded(accumulatedText, text, MAX_ACCUMULATED_TEXT_CHARS);
                }
                finalResponse = text;
            }
        }

        StringBuilder stage = new StringBuilder("Item");
        if (itemType != null) {
            stage.append(" [").append(itemType);
            if (toolName != null && !toolName.equals(itemType)) {
                stage.append(":").append(truncate(toolName, 80));
            }
            stage.append("]");
        }
        if (status != null) {
            stage.append(" ").append(status);
        }
        if ("agent_message".equals(itemType) && accumulatedText.length() > 0) {
            stage.append(" (responseChars=").append(accumulatedText.length()).append(")");
        }
        lastStageSummary = stage.toString();
    }

    private void handleTurnCompleted(JsonNode root) {
        terminalStatus = "SUCCESS";
        lastStepType = "turn";
        lastStepState = "completed";
        try {
            finalResultJson = MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Failed to serialize turn.completed event", e);
        }
        JsonNode usage = root.get("usage");
        if (usage != null && usage.isObject() && usage.get("output_tokens") != null) {
            lastStageSummary =
                    "Turn completed (output_tokens=" + usage.get("output_tokens").asInt() + ")";
        } else {
            lastStageSummary = "Turn completed";
        }
    }

    private void handleErrorEvent(JsonNode root, String eventType) {
        terminalStatus = "ERROR";
        lastStepType = eventType;
        lastStepState = "failed";
        try {
            finalResultJson = MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Failed to serialize Codex error event", e);
        }
        String errMsg = null;
        JsonNode errNode = root.get("error");
        if (errNode != null && errNode.isObject()) {
            errMsg = readString(errNode, "message");
        } else if (errNode != null && errNode.isString()) {
            errMsg = errNode.asString();
        }
        if (errMsg == null) {
            errMsg = readString(root, "message");
        }
        if (errMsg != null && !errMsg.isBlank()) {
            terminalError = errMsg.trim();
        }
        lastStageSummary =
                "Failed ["
                        + eventType
                        + "]"
                        + (terminalError != null ? ": " + truncate(terminalError, 200) : "");
    }

    private void handleGenericEvent(JsonNode root, String eventType) {
        String status = readString(root, "status");
        if (status != null) {
            lastStepState = status;
        }
        StringBuilder stage = new StringBuilder("Received event");
        if (eventType != null) {
            stage.append(" [").append(eventType).append("]");
        }
        if (status != null) {
            stage.append(" status=").append(status);
        }
        lastStageSummary = stage.toString();
    }

    private static String resolveItemActionName(JsonNode payload, String itemType) {
        String tool = readString(payload, "tool");
        if (tool != null) {
            return tool;
        }
        String name = readString(payload, "name");
        if (name != null) {
            return name;
        }
        String command = readString(payload, "command");
        if (command != null) {
            return command;
        }
        if ("command_execution".equals(itemType)) {
            return "command_execution";
        }
        if ("file_change".equals(itemType)) {
            return "file_change";
        }
        return null;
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
