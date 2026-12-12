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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.emailclaw.emailclaw.model.AgentConfiguration;
import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.plugin.PluginRegistry;
import ai.emailclaw.emailclaw.plugin.PluginStatus;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link InvokeOpencodeCliTool} and {@link InvokeOpencodeCliPlugin}.
 */
class InvokeOpencodeCliToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName(
            "Tool invocation should pass prompt, model flags, and working directory, returning"
                    + " ToolResultBlock")
    void testToolExecutionSuccess() throws Exception {
        AtomicReference<String> capturedCliPath = new AtomicReference<>();
        AtomicReference<String> capturedPrompt = new AtomicReference<>();
        AtomicReference<Path> capturedWorkingDir = new AtomicReference<>();
        AtomicReference<String> capturedModel = new AtomicReference<>();
        AtomicReference<Boolean> capturedContinue = new AtomicReference<>();

        OpencodeProcessRunner mockRunner =
                request -> {
                    capturedCliPath.set(request.cliPath());
                    capturedPrompt.set(request.prompt());
                    capturedWorkingDir.set(request.workingDirectory());
                    capturedModel.set(request.model());
                    capturedContinue.set(request.continueLastSession());
                    return new OpencodeExecutionResult(
                            0,
                            "```json\n"
                                    + "{\"file\":\"main.py\",\"summary\":\"Entry point for the"
                                    + " application\"}\n"
                                    + "```",
                            "",
                            false,
                            true,
                            null);
                };

        InvokeOpencodeCliTool tool = new InvokeOpencodeCliTool(null, mockRunner, "opencode", 120);

        ToolResultBlock resultBlock =
                tool.invokeOpencodeCli(
                        "解释一下 main.py 这个文件的作用", null, "openai/gpt-4o", 60, null, true);

        assertNotNull(resultBlock);
        assertEquals(ToolResultState.SUCCESS, resultBlock.getState());
        assertEquals("opencode", capturedCliPath.get());
        assertEquals("解释一下 main.py 这个文件的作用", capturedPrompt.get());
        assertNotNull(capturedWorkingDir.get());
        assertEquals("openai/gpt-4o", capturedModel.get());
        assertEquals(true, capturedContinue.get());
        assertEquals(0, resultBlock.getMetadata().get("exitCode"));
        assertEquals(false, resultBlock.getMetadata().get("timedOut"));

        // Verify JSON parseability and stripped markdown
        assertFalse(resultBlock.getOutput().isEmpty());
        String outputText = ((TextBlock) resultBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertEquals("main.py", node.get("file").asString());
        assertEquals("Entry point for the application", node.get("summary").asString());
    }

    @Test
    @DisplayName("Tool invocation should handle timeout gracefully with error ToolResultBlock")
    void testToolTimeoutHandling() throws Exception {
        OpencodeProcessRunner timeoutRunner =
                request ->
                        new OpencodeExecutionResult(
                                -1,
                                "",
                                "Process killed due to timeout",
                                true,
                                false,
                                "OpenCode CLI execution exceeded hard timeout of "
                                        + request.hardTimeoutSeconds()
                                        + " seconds.",
                                OpencodeTimeoutReason.HARD_TIMEOUT,
                                "ses_timeout_123",
                                "Tool [bash] running (mvn compile)",
                                null);

        InvokeOpencodeCliTool tool = new InvokeOpencodeCliTool(null, timeoutRunner, "opencode", 10);
        ToolResultBlock errorBlock =
                tool.invokeOpencodeCli("Long running coding task", null, null, 10, null, null);

        assertNotNull(errorBlock);
        assertEquals(ToolResultState.ERROR, errorBlock.getState());
        assertEquals(true, errorBlock.getMetadata().get("timedOut"));
        assertEquals("HARD_TIMEOUT", errorBlock.getMetadata().get("timeoutReason"));
        assertEquals("ses_timeout_123", errorBlock.getMetadata().get("conversationId"));
        assertEquals(-1, errorBlock.getMetadata().get("exitCode"));

        String outputText = ((TextBlock) errorBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertFalse(node.get("success").asBoolean());
        assertTrue(node.get("timedOut").asBoolean());
        assertTrue(node.get("resumable").asBoolean());
        assertEquals("ses_timeout_123", node.get("conversation_id").asString());
        assertEquals(
                "Tool [bash] running (mvn compile)", node.get("last_stage_summary").asString());
        assertTrue(node.get("error").asString().contains("timed out"));
        assertEquals(-1, node.get("exitCode").asInt());
    }

    @Test
    @DisplayName("Tool should reject empty prompts immediately with error ToolResultBlock")
    void testEmptyPromptHandling() throws Exception {
        InvokeOpencodeCliTool tool = new InvokeOpencodeCliTool(null);
        ToolResultBlock errorBlock = tool.invokeOpencodeCli("   ", null, null, null, null, null);

        assertNotNull(errorBlock);
        assertEquals(ToolResultState.ERROR, errorBlock.getState());
        assertEquals(-1, errorBlock.getMetadata().get("exitCode"));

        String outputText = ((TextBlock) errorBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertFalse(node.get("success").asBoolean());
        assertTrue(node.get("error").asString().contains("empty"));
    }

    @Test
    @DisplayName("Plugin registration and lifecycle test")
    void testPluginRegistration() {
        InvokeOpencodeCliPlugin plugin = new InvokeOpencodeCliPlugin();
        PluginRegistry registry = new PluginRegistry();

        assertEquals("emailclaw-plugin-tool-invokeOpencodeCli", plugin.id());
        assertEquals("Invoke OpenCode CLI", plugin.displayName());
        assertEquals("invokeOpencodeCli", plugin.getToolName());

        plugin.register(registry);
        assertTrue(
                registry.getTools().containsKey("invokeOpencodeCli"),
                "Registry must contain invokeOpencodeCli tool");

        plugin.initialize(null);
        assertEquals(PluginStatus.Phase.INITIALIZED, plugin.status().phase());

        plugin.start();
        assertEquals(PluginStatus.Phase.ERROR, plugin.status().phase()); // Context is null in test

        plugin.stop();
        assertEquals(PluginStatus.Phase.STOPPED, plugin.status().phase());
    }

    @Test
    @DisplayName("Clean JSON extraction should handle pure JSON, markdown, NDJSON, and raw text")
    void testExtractCleanJson() throws Exception {
        // Plain JSON object
        String plain = "{\"status\":\"ok\"}";
        assertEquals(plain, OpencodeJsonUtils.extractCleanJson(plain));

        // Markdown JSON
        String md = "```json\n{\"answer\": 42}\n```";
        assertEquals("{\"answer\": 42}", OpencodeJsonUtils.extractCleanJson(md));

        // Markdown without json tag
        String mdRaw = "```\n{\"foo\": \"bar\"}\n```";
        assertEquals("{\"foo\": \"bar\"}", OpencodeJsonUtils.extractCleanJson(mdRaw));

        // NDJSON (JSON Lines)
        String ndjson = "{\"type\":\"step_start\",\"id\":1}\n{\"type\":\"step_finish\",\"id\":1}";
        String ndjsonResult = OpencodeJsonUtils.extractCleanJson(ndjson);
        JsonNode ndjsonNode = MAPPER.readTree(ndjsonResult);
        assertTrue(ndjsonNode.isArray());
        assertEquals(2, ndjsonNode.size());
        assertEquals("step_start", ndjsonNode.get(0).get("type").asString());

        // Mixed text surrounding JSON object
        String surrounded = "Here is the result:\n{\"key\":\"value\"}\nDone!";
        assertEquals("{\"key\":\"value\"}", OpencodeJsonUtils.extractCleanJson(surrounded));

        // Mixed text surrounding JSON array
        String surroundedArray = "Prefix:\n[{\"id\":1},{\"id\":2}]\nSuffix";
        assertEquals(
                "[{\"id\":1},{\"id\":2}]", OpencodeJsonUtils.extractCleanJson(surroundedArray));

        // Plain raw text fallback
        String raw = "Plain text output from command";
        String rawJson = OpencodeJsonUtils.extractCleanJson(raw);
        JsonNode rawNode = MAPPER.readTree(rawJson);
        assertTrue(rawNode.get("success").asBoolean());
        assertEquals("Plain text output from command", rawNode.get("rawOutput").asString());
    }

    @Test
    @DisplayName(
            "DefaultOpencodeProcessRunner buildCommand should enforce session isolation and"
                    + " --format json by default")
    void testDefaultOpencodeProcessRunnerBuildCommand() {
        DefaultOpencodeProcessRunner runner = new DefaultOpencodeProcessRunner(path -> path);

        // 1. Default isolated invocation without continueLastSession or conversation
        var cmdDefault =
                runner.buildCommand("opencode", "say hello", null, null, null, false, null);
        assertEquals(
                List.of("opencode", "run", "--format", "json", "--auto", "say hello"), cmdDefault);

        // 2. Explicit continueLastSession=true appends --continue
        var cmdContinue =
                runner.buildCommand("opencode", "say hello", null, null, null, true, null);
        assertEquals(
                List.of("opencode", "run", "--continue", "--format", "json", "--auto", "say hello"),
                cmdContinue);

        // 3. Model, effort (--variant), and explicit sessionID (--session) strip conflicting -c
        var cmdSession =
                runner.buildCommand(
                        "opencode",
                        "explain code",
                        "openai/gpt-4o",
                        "high",
                        "-c --auto --verbose",
                        true,
                        "ses_abc123");
        assertEquals(
                List.of(
                        "opencode",
                        "run",
                        "--session",
                        "ses_abc123",
                        "-m",
                        "openai/gpt-4o",
                        "--variant",
                        "high",
                        "--format",
                        "json",
                        "--auto",
                        "--verbose",
                        "explain code"),
                cmdSession);
    }

    @Test
    @DisplayName(
            "Session isolation: fresh sessions omit --continue, auto-resume cached sessionID per"
                    + " Emailclaw scope, and honor new_session=true")
    void testSessionIsolationAndAutoResume() {
        List<OpencodeExecutionRequest> requests = new ArrayList<>();
        OpencodeProcessRunner recordingRunner =
                request -> {
                    requests.add(request);
                    String emittedId =
                            request.conversation() != null
                                    ? request.conversation()
                                    : ("ses_project_" + requests.size());
                    if (request.onConversationIdDiscovered() != null) {
                        request.onConversationIdDiscovered().accept(emittedId);
                    }
                    return new OpencodeExecutionResult(
                            0,
                            "{\"type\":\"text\",\"sessionID\":\""
                                    + emittedId
                                    + "\",\"part\":{\"text\":\"ok\"}}",
                            "",
                            false,
                            true,
                            null,
                            OpencodeTimeoutReason.NONE,
                            emittedId,
                            "Step #0 finished (reason=stop)",
                            null);
                };

        InvokeOpencodeCliTool tool =
                new InvokeOpencodeCliTool(
                        null, recordingRunner, "opencode", 1800, 180, new OpencodeSessionCache());

        ProjectInfo projectA = new ProjectInfo();
        projectA.setId("proj-A");
        ProjectInfo projectB = new ProjectInfo();
        projectB.setId("proj-B");

        RuntimeContext ctxA =
                RuntimeContext.builder()
                        .sessionId("email-sess-1")
                        .put(ProjectInfo.class, projectA)
                        .build();
        RuntimeContext ctxB =
                RuntimeContext.builder()
                        .sessionId("email-sess-1")
                        .put(ProjectInfo.class, projectB)
                        .build();

        // Turn 1 in Project A: fresh isolated session
        tool.invokeOpencodeCli(
                ctxA, "first prompt", null, null, null, null, null, null, null, null, null);
        assertFalse(requests.get(0).continueLastSession());
        assertEquals(null, requests.get(0).conversation());

        // Turn 2 in Project A: auto-resumes cached ses_project_1
        tool.invokeOpencodeCli(
                ctxA, "second prompt", null, null, null, null, null, null, null, null, null);
        assertFalse(requests.get(1).continueLastSession());
        assertEquals("ses_project_1", requests.get(1).conversation());

        // Turn 1 in Project B with identical Emailclaw sessionId: strictly isolated!
        tool.invokeOpencodeCli(
                ctxB, "project B prompt", null, null, null, null, null, null, null, null, null);
        assertFalse(requests.get(2).continueLastSession());
        assertEquals(null, requests.get(2).conversation());

        // Explicit new_session=true clears cached session for Project A
        tool.invokeOpencodeCli(
                ctxA, "reset prompt", null, null, null, null, null, null, null, null, true);
        assertFalse(requests.get(3).continueLastSession());
        assertEquals(null, requests.get(3).conversation());
    }

    @Test
    @DisplayName(
            "Timeout ceiling should dynamically inherit"
                    + " AgentConfiguration.effectiveTaskExecutionTimeoutSeconds")
    void testDynamicTimeoutInheritanceFromAgentConfiguration() {
        AtomicReference<OpencodeExecutionRequest> captured = new AtomicReference<>();
        OpencodeProcessRunner runner =
                request -> {
                    captured.set(request);
                    return new OpencodeExecutionResult(0, "{}", "", false, true, null);
                };

        InvokeOpencodeCliTool tool =
                new InvokeOpencodeCliTool(
                        null, runner, "opencode", 1800, 180, new OpencodeSessionCache());

        AgentConfiguration config = new AgentConfiguration();
        config.setTaskExecutionTimeoutSeconds(1234);
        RuntimeContext runtimeContext =
                RuntimeContext.builder()
                        .sessionId("sess-timeout")
                        .put(AgentConfiguration.class, config)
                        .build();

        tool.invokeOpencodeCli(
                runtimeContext,
                "check timeout",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);

        assertEquals(1234, captured.get().hardTimeoutSeconds());
        assertEquals(180, captured.get().idleTimeoutSeconds());
    }

    @Test
    @DisplayName(
            "OpencodeStreamEventParser and OpencodeJsonUtils should capture sessionID immediately"
                    + " from OpenCode NDJSON events")
    void testStreamEventParserAndConversationExtraction() {
        List<String> discovered = new ArrayList<>();
        OpencodeStreamEventParser parser = new OpencodeStreamEventParser(discovered::add);

        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"step_start\",\"timestamp\":1767000000,\"sessionID\":\"ses_stream_99\","
                            + "\"part\":{\"type\":\"step-start\"}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"tool_use\",\"sessionID\":\"ses_stream_99\",\"part\":{\"tool\":\"read\","
                            + "\"callID\":\"call_1\",\"state\":{\"status\":\"completed\",\"title\":\"README.md\"}}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"text\",\"sessionID\":\"ses_stream_99\",\"part\":{\"text\":\"Done\"}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"type\":\"step_finish\",\"sessionID\":\"ses_stream_99\",\"part\":{\"reason\":\"stop\"}}"));

        assertEquals(List.of("ses_stream_99"), discovered);
        OpencodeStreamSummary summary = parser.snapshot();
        assertEquals("ses_stream_99", summary.conversationId());
        assertEquals("SUCCESS", summary.terminalStatus());
        assertEquals("Done", summary.finalResponse());
        assertEquals(1, summary.toolCallCount());
        assertEquals("read", summary.lastToolName());
        assertEquals(4, summary.totalEvents());

        assertEquals(
                "ses_fallback_77",
                OpencodeJsonUtils.extractConversationId(
                        "{\"type\":\"step_start\",\"part\":{\"sessionID\":\"ses_fallback_77\"}}"));
    }

    @Test
    @DisplayName(
            "DefaultOpencodeProcessRunner should enforce idle timeout with immediate sessionID"
                    + " capture and SIGTERM")
    void testRealProcessIdleTimeoutAndGracefulSigterm(@TempDir Path tempDir) throws Exception {
        Path script = tempDir.resolve("opencode-idle-test.sh");
        Files.writeString(
                script,
                """
                #!/bin/sh
                trap 'exit 0' TERM
                echo '{"type":"step_start","sessionID":"ses_idle_42","part":{"type":"step-start"}}'
                while true; do
                  sleep 0.2
                done
                """);
        script.toFile().setExecutable(true);

        DefaultOpencodeProcessRunner runner = new DefaultOpencodeProcessRunner(path -> path, 2);
        List<String> callbackIds = new ArrayList<>();

        OpencodeExecutionResult result =
                runner.execute(
                        new OpencodeExecutionRequest(
                                script.toAbsolutePath().toString(),
                                "run idle test",
                                tempDir,
                                null,
                                null,
                                10,
                                1,
                                null,
                                false,
                                null,
                                callbackIds::add));

        assertTrue(result.timedOut());
        assertEquals(OpencodeTimeoutReason.IDLE_TIMEOUT, result.timeoutReason());
        assertEquals("ses_idle_42", result.conversationId());
        assertEquals(List.of("ses_idle_42"), callbackIds);
    }

    @Test
    @DisplayName(
            "DefaultOpencodeProcessRunner should reset idle watchdog on NDJSON heartbeats and"
                    + " enforce hard timeout with SIGKILL fallback")
    void testRealProcessHeartbeatResetsIdleAndHardTimeoutSigkill(@TempDir Path tempDir)
            throws Exception {
        Path script = tempDir.resolve("opencode-hard-test.sh");
        Files.writeString(
                script,
                """
                #!/bin/sh
                trap '' TERM
                echo '{"type":"step_start","sessionID":"ses_hard_88","part":{"type":"step-start"}}'
                sleep 1
                echo '{"type":"tool_use","sessionID":"ses_hard_88","part":{"tool":"bash","callID":"c1","state":{"status":"running"}}}'
                sleep 1
                echo '{"type":"text","sessionID":"ses_hard_88","part":{"text":"still working"}}'
                while true; do
                  sleep 0.2
                done
                """);
        script.toFile().setExecutable(true);

        DefaultOpencodeProcessRunner runner = new DefaultOpencodeProcessRunner(path -> path, 1);
        OpencodeExecutionResult result =
                runner.execute(
                        new OpencodeExecutionRequest(
                                script.toAbsolutePath().toString(),
                                "run hard timeout test",
                                tempDir,
                                null,
                                null,
                                3,
                                2,
                                null,
                                false,
                                null,
                                null));

        assertTrue(result.timedOut());
        assertEquals(OpencodeTimeoutReason.HARD_TIMEOUT, result.timeoutReason());
        assertEquals("ses_hard_88", result.conversationId());
        assertNotNull(result.streamSummary());
        assertTrue(result.streamSummary().totalEvents() >= 2);
    }
}
