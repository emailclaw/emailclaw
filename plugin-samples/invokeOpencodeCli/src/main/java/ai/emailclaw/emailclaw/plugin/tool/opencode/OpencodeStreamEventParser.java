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
package ai.emailclaw.emailclaw.plugin.tool.opencode;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Thread-safe streaming NDJSON parser for {@code opencode run --format json}.
 *
 * <p>Processes each emitted stdout line incrementally to:
 * <ul>
 *   <li>Signal activity heartbeats to the dual-layer timeout watchdog.</li>
 *   <li>Capture and publish {@code sessionID} immediately upon the first event so timeout or
 *       failure handlers can resume the exact OpenCode session via {@code --session}.</li>
 *   <li>Track {@code step_start}, {@code tool_use}, {@code text}, {@code step_finish}, and {@code
 *       error} events along with a concise {@code lastStageSummary}.</li>
 * </ul>
 */
public class OpencodeStreamEventParser {

    private static final Logger LOGGER =
            Logger.getLogger(OpencodeStreamEventParser.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_ACCUMULATED_TEXT_CHARS = 512 * 1024;

    private final Consumer<String> onConversationIdDiscovered;
    private final StringBuilder accumulatedText = new StringBuilder();
    private final Set<String> seenToolCallIds = new HashSet<>();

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
    private int stepCounter;
    private int totalEvents;
    private int syntheticToolCounter;
    private String lastStageSummary;
    private String lastNonJsonLine;

    /**
     * Constructs a new parser with an optional callback invoked when {@code sessionID} is first
     * discovered or updated.
     *
     * @param onConversationIdDiscovered Callback receiving newly discovered session ID, or {@code
     *     null}
     */
    public OpencodeStreamEventParser(Consumer<String> onConversationIdDiscovered) {
        this.onConversationIdDiscovered = onConversationIdDiscovered;
    }

    /**
     * Parses a single line from OpenCode CLI {@code stdout}.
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
            String candidateId = OpencodeJsonUtils.extractConversationId(root);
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

            if ("step_start".equals(eventType)) {
                handleStepStart(root);
            } else if ("tool_use".equals(eventType)) {
                handleToolUse(root);
            } else if ("text".equals(eventType)) {
                handleTextEvent(root);
            } else if ("step_finish".equals(eventType)) {
                handleStepFinish(root);
            } else if ("error".equals(eventType)) {
                handleErrorEvent(root);
            } else {
                handleGenericEvent(root, eventType);
            }
        }

        if (discoveredConversationId != null) {
            LOGGER.log(
                    Level.INFO,
                    "Discovered OpenCode CLI sessionID from stream event: {0}",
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
     * @return Current {@link OpencodeStreamSummary}
     */
    public synchronized OpencodeStreamSummary snapshot() {
        String effectiveStage = lastStageSummary;
        if ((effectiveStage == null || effectiveStage.isBlank()) && lastNonJsonLine != null) {
            effectiveStage = "Output line: " + lastNonJsonLine;
        }
        return new OpencodeStreamSummary(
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
                seenToolCallIds.size() + syntheticToolCounter,
                effectiveStage);
    }

    private void handleStepStart(JsonNode root) {
        lastStepIndex = stepCounter++;
        lastStepType = "step_start";
        lastStepState = "ACTIVE";
        StringBuilder stage = new StringBuilder("Step #").append(lastStepIndex).append(" started");
        if (conversationId != null) {
            stage.append(" [sessionID=").append(conversationId).append("]");
        }
        lastStageSummary = stage.toString();
    }

    private void handleToolUse(JsonNode root) {
        JsonNode partNode = root.get("part");
        JsonNode payload = (partNode != null && partNode.isObject()) ? partNode : root;
        lastStepType = "tool_use";

        String toolName = readString(payload, "tool");
        if (toolName == null) {
            toolName = readString(payload, "name");
        }
        if (toolName != null) {
            lastToolName = toolName;
        }
        String callId = readString(payload, "callID");
        if (callId == null) {
            callId = readString(payload, "id");
        }
        if (callId != null) {
            seenToolCallIds.add(callId);
        } else {
            syntheticToolCounter++;
        }

        String status = null;
        String title = null;
        String toolError = null;
        JsonNode stateNode = payload.get("state");
        if (stateNode != null && stateNode.isObject()) {
            status = readString(stateNode, "status");
            title = readString(stateNode, "title");
            toolError = readString(stateNode, "error");
        }
        lastStepState = status != null ? status : "DONE";

        StringBuilder stage = new StringBuilder("Tool");
        if (toolName != null) {
            stage.append(" [").append(toolName).append("]");
        }
        if (lastStepState != null) {
            stage.append(" ").append(lastStepState);
        }
        if (title != null) {
            stage.append(" (").append(truncate(title, 80)).append(")");
        }
        if (toolError != null) {
            stage.append(" (error: ").append(truncate(toolError, 160)).append(")");
        }
        lastStageSummary = stage.toString();
    }

    private void handleTextEvent(JsonNode root) {
        lastStepType = "text";
        lastStepState = "ACTIVE";
        String text = readString(root, "text");
        if (text == null) {
            JsonNode partNode = root.get("part");
            if (partNode != null && partNode.isObject()) {
                text = readString(partNode, "text");
            }
        }
        if (text != null && !text.isEmpty()) {
            appendBounded(accumulatedText, text, MAX_ACCUMULATED_TEXT_CHARS);
            finalResponse = accumulatedText.toString();
        }
        lastStageSummary = "Text output (responseChars=" + accumulatedText.length() + ")";
    }

    private void handleStepFinish(JsonNode root) {
        JsonNode partNode = root.get("part");
        JsonNode payload = (partNode != null && partNode.isObject()) ? partNode : root;
        String reason = readString(payload, "reason");
        lastStepType = "step_finish";
        lastStepState = reason != null ? reason : "DONE";
        if ("stop".equalsIgnoreCase(reason)) {
            terminalStatus = "SUCCESS";
            try {
                finalResultJson = MAPPER.writeValueAsString(root);
            } catch (Exception e) {
                LOGGER.log(Level.FINE, "Failed to serialize step_finish node", e);
            }
        }
        lastStageSummary =
                "Step #"
                        + Math.max(0, lastStepIndex)
                        + " finished"
                        + (reason != null ? " (reason=" + reason + ")" : "");
    }

    private void handleErrorEvent(JsonNode root) {
        terminalStatus = "ERROR";
        lastStepType = "error";
        lastStepState = "ERROR";
        try {
            finalResultJson = MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Failed to serialize OpenCode error node", e);
        }
        String errMsg = null;
        JsonNode errorNode = root.get("error");
        if (errorNode != null && errorNode.isObject()) {
            errMsg = readString(errorNode, "message");
            if (errMsg == null) {
                JsonNode dataNode = errorNode.get("data");
                if (dataNode != null && dataNode.isObject()) {
                    errMsg = readString(dataNode, "message");
                }
            }
        } else if (errorNode != null && errorNode.isString()) {
            errMsg = errorNode.asString();
        }
        if (errMsg == null) {
            errMsg = readString(root, "message");
        }
        if (errMsg != null && !errMsg.isBlank()) {
            terminalError = errMsg.trim();
        }
        lastStageSummary =
                "Failed [error]"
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
