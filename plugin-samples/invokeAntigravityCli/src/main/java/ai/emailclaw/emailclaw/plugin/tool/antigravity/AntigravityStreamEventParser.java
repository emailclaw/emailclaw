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
package ai.emailclaw.emailclaw.plugin.tool.antigravity;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Thread-safe streaming NDJSON parser for {@code agy --output-format stream-json}.
 *
 * <p>Processes each emitted stdout line incrementally to:
 * <ul>
 *   <li>Signal activity heartbeats to the dual-layer timeout watchdog.</li>
 *   <li>Capture and publish {@code conversation_id} immediately upon the first stream event so
 *       downstream timeout or failure handlers can resume the exact Antigravity session.</li>
 *   <li>Track stage transitions ({@code init}, {@code step_update}, {@code result}), tool calls,
 *       incremental response text, and a concise {@code lastStageSummary}.</li>
 * </ul>
 */
public class AntigravityStreamEventParser {

    private static final Logger LOGGER =
            Logger.getLogger(AntigravityStreamEventParser.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_ACCUMULATED_TEXT_CHARS = 512 * 1024;

    private final Consumer<String> onConversationIdDiscovered;
    private final StringBuilder accumulatedText = new StringBuilder();
    private final Set<Integer> seenToolStepIndices = new HashSet<>();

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
    private int totalEvents;
    private int syntheticToolCounter;
    private String lastStageSummary;
    private String lastNonJsonLine;

    /**
     * Constructs a new parser with an optional callback invoked when {@code conversation_id} is
     * first discovered or updated.
     *
     * @param onConversationIdDiscovered Callback receiving newly discovered {@code conversation_id},
     *     or {@code null}
     */
    public AntigravityStreamEventParser(Consumer<String> onConversationIdDiscovered) {
        this.onConversationIdDiscovered = onConversationIdDiscovered;
    }

    /**
     * Parses a single line from Antigravity CLI {@code stdout}.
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
            String candidateConversationId = AntigravityJsonUtils.extractConversationId(root);
            if (candidateConversationId != null
                    && !candidateConversationId.equals(this.conversationId)) {
                this.conversationId = candidateConversationId;
                discoveredConversationId = candidateConversationId;
            }

            String eventType = readString(root, "event");
            if (eventType == null) {
                eventType = readString(root, "type");
            }
            if (eventType != null) {
                lastEventType = eventType;
            }

            if ("init".equals(eventType)) {
                handleInitEvent(root);
            } else if ("step_update".equals(eventType)) {
                handleStepUpdateEvent(root);
            } else if ("result".equals(eventType)) {
                handleResultEvent(root);
            } else {
                handleGenericJsonObject(root, eventType);
            }
        }

        if (discoveredConversationId != null) {
            LOGGER.log(
                    Level.INFO,
                    "Discovered Antigravity CLI conversation_id from stream event: {0}",
                    discoveredConversationId);
            if (onConversationIdDiscovered != null) {
                try {
                    onConversationIdDiscovered.accept(discoveredConversationId);
                } catch (Exception e) {
                    LOGGER.log(
                            Level.WARNING, "Conversation ID discovery callback threw exception", e);
                }
            }
        }
        return true;
    }

    /**
     * Returns the immediately captured conversation ID, or {@code null} if not yet observed.
     *
     * @return Discovered conversation ID or {@code null}
     */
    public synchronized String getConversationId() {
        return conversationId;
    }

    /**
     * Returns an immutable snapshot of the current parsed stream state.
     *
     * @return Current {@link AntigravityStreamSummary}
     */
    public synchronized AntigravityStreamSummary snapshot() {
        String effectiveStage = lastStageSummary;
        if ((effectiveStage == null || effectiveStage.isBlank()) && lastNonJsonLine != null) {
            effectiveStage = "Output line: " + lastNonJsonLine;
        }
        return new AntigravityStreamSummary(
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
                seenToolStepIndices.size() + syntheticToolCounter,
                effectiveStage);
    }

    private void handleInitEvent(JsonNode root) {
        JsonNode initNode = root.get("init");
        JsonNode payload = (initNode != null && initNode.isObject()) ? initNode : root;
        String cwd = readString(payload, "cwd");
        String model = readString(payload, "model");
        String permissionMode = readString(payload, "permission_mode");
        StringBuilder stage = new StringBuilder("Session initialized");
        if (model != null) {
            stage.append(" [model=").append(model).append("]");
        }
        if (permissionMode != null) {
            stage.append(" [permission_mode=").append(permissionMode).append("]");
        }
        if (cwd != null) {
            stage.append(" in ").append(cwd);
        }
        lastStageSummary = stage.toString();
    }

    private void handleStepUpdateEvent(JsonNode root) {
        JsonNode stepNode = root.get("step_update");
        JsonNode payload = (stepNode != null && stepNode.isObject()) ? stepNode : root;

        Integer stepIndex = readInt(payload, "step_index");
        if (stepIndex != null) {
            lastStepIndex = stepIndex;
        }
        String stepType = readString(payload, "step_type");
        if (stepType != null) {
            lastStepType = stepType;
        }
        String state = readString(payload, "state");
        if (state != null) {
            lastStepState = state;
        }
        String toolName = readString(payload, "tool_name");
        if (toolName == null) {
            JsonNode toolInfo = payload.get("tool_info");
            if (toolInfo != null && toolInfo.isObject()) {
                toolName = readString(toolInfo, "name");
            }
        }
        if (toolName != null) {
            lastToolName = toolName;
        }

        if ("tool".equalsIgnoreCase(stepType) || toolName != null) {
            if (stepIndex != null) {
                seenToolStepIndices.add(stepIndex);
            } else {
                syntheticToolCounter++;
            }
        }

        String textDelta = readString(payload, "text_delta");
        if (textDelta != null && !textDelta.isEmpty()) {
            appendBounded(accumulatedText, textDelta, MAX_ACCUMULATED_TEXT_CHARS);
        }

        String toolError = extractToolErrorSummary(payload.get("tool_info"));
        StringBuilder stage = new StringBuilder();
        stage.append("Step");
        if (lastStepIndex >= 0) {
            stage.append(" #").append(lastStepIndex);
        }
        if (lastStepType != null) {
            stage.append(" [").append(lastStepType);
            if ("tool".equalsIgnoreCase(lastStepType) && toolName != null) {
                stage.append(":").append(toolName);
            }
            stage.append("]");
        }
        if (lastStepState != null) {
            stage.append(" ").append(lastStepState);
        }
        if (toolError != null) {
            stage.append(" (tool error: ").append(truncate(toolError, 160)).append(")");
        } else if ("agent_response".equalsIgnoreCase(lastStepType)
                && accumulatedText.length() > 0) {
            stage.append(" (responseChars=").append(accumulatedText.length()).append(")");
        } else if (payload.get("subagent_info") != null
                && payload.get("subagent_info").isObject()) {
            stage.append(" (subagent)");
        }
        lastStageSummary = stage.toString();
    }

    private void handleResultEvent(JsonNode root) {
        JsonNode resultNode = root.get("result");
        JsonNode payload = (resultNode != null && resultNode.isObject()) ? resultNode : root;
        try {
            finalResultJson = MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Failed to serialize terminal result node", e);
        }
        String status = readString(payload, "status");
        if (status != null) {
            terminalStatus = status;
        }
        String response = readString(payload, "response");
        if (response != null) {
            finalResponse = response;
        }
        String error = readString(payload, "error");
        if (error != null) {
            terminalError = error;
        }

        StringBuilder stage = new StringBuilder("Completed");
        if (terminalStatus != null) {
            stage.append(" with status=").append(terminalStatus);
        }
        if (terminalError != null) {
            stage.append(" (error: ").append(truncate(terminalError, 200)).append(")");
        }
        lastStageSummary = stage.toString();
    }

    private void handleGenericJsonObject(JsonNode root, String eventType) {
        String status = readString(root, "status");
        if (status != null) {
            terminalStatus = status;
        }
        String response = readString(root, "response");
        if (response != null) {
            finalResponse = response;
        }
        String error = readString(root, "error");
        if (error != null) {
            terminalError = error;
        }
        if (status != null || response != null || error != null) {
            try {
                finalResultJson = MAPPER.writeValueAsString(root);
            } catch (Exception e) {
                LOGGER.log(Level.FINE, "Failed to serialize generic JSON response node", e);
            }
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

    private static String extractToolErrorSummary(JsonNode toolInfo) {
        if (toolInfo == null || !toolInfo.isObject()) {
            return null;
        }
        JsonNode errorNode = toolInfo.get("error");
        if (errorNode == null || errorNode.isNull()) {
            return null;
        }
        if (errorNode.isString()) {
            String msg = errorNode.asString();
            return (msg != null && !msg.isBlank()) ? msg.trim() : null;
        }
        if (errorNode.isObject()) {
            String message = readString(errorNode, "message");
            if (message != null) {
                return message;
            }
            String type = readString(errorNode, "type");
            if (type != null) {
                return type;
            }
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

    private static Integer readInt(JsonNode node, String fieldName) {
        if (node == null || fieldName == null) {
            return null;
        }
        JsonNode value = node.get(fieldName);
        if (value != null && value.isNumber()) {
            return value.asInt();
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
