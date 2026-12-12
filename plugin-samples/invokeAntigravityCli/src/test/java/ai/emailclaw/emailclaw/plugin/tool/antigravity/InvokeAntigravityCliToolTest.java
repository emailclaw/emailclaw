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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link InvokeAntigravityCliTool} and {@link InvokeAntigravityCliPlugin}.
 */
class InvokeAntigravityCliToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("Prompt formatting should always append strict JSON instruction")
    void testPromptFormatting() {
        String inputPrompt = "Run test suite and generate test report";
        String formatted = AntigravityJsonUtils.appendJsonFormatInstruction(inputPrompt);

        assertTrue(
                formatted.endsWith(AntigravityJsonUtils.JSON_FORMAT_INSTRUCTION),
                "Prompt must end with the required JSON format instruction");
        assertTrue(formatted.contains(inputPrompt), "Original prompt must be preserved");

        // If already ending with instruction, it should not duplicate
        String doubleFormatted = AntigravityJsonUtils.appendJsonFormatInstruction(formatted);
        assertEquals(
                formatted,
                doubleFormatted,
                "Instruction must not be duplicated if already present");
    }

    @Test
    @DisplayName(
            "Tool invocation should pass formatted prompt with -p flag and return ToolResultBlock")
    void testToolExecutionSuccess() throws Exception {
        AtomicReference<AntigravityExecutionRequest> capturedRequest = new AtomicReference<>();

        AntigravityProcessRunner mockRunner =
                request -> {
                    capturedRequest.set(request);
                    return new AntigravityExecutionResult(
                            0,
                            "```json\n"
                                + "{\"conversation_id\":\"conv-123\",\"test_suite\":\"user-service\",\"passed\":42,\"failed\":0}\n"
                                + "```",
                            "",
                            false,
                            true,
                            null);
                };

        InvokeAntigravityCliTool tool =
                new InvokeAntigravityCliTool(null, mockRunner, "agy", 120, true);

        ToolResultBlock resultBlock =
                tool.invokeAntigravityCli(
                        "Generate report",
                        null,
                        null,
                        "gemini-2.5-pro",
                        "High",
                        60,
                        true,
                        "--verbose",
                        true,
                        null);

        assertNotNull(resultBlock);
        assertEquals(ToolResultState.SUCCESS, resultBlock.getState());
        AntigravityExecutionRequest req = capturedRequest.get();
        assertNotNull(req);
        assertEquals("agy", req.cliPath());
        assertEquals("Generate report", req.prompt());
        assertEquals("gemini-2.5-pro", req.model());
        assertEquals("high", req.effort());
        assertEquals(60, req.hardTimeoutSeconds());
        assertTrue(req.dangerouslySkipPermissions());
        assertTrue(req.continueLastSession());
        assertNull(req.conversation());
        assertEquals(0, resultBlock.getMetadata().get("exitCode"));
        assertEquals(false, resultBlock.getMetadata().get("timedOut"));
        assertEquals("conv-123", resultBlock.getMetadata().get("conversationId"));

        // Verify JSON parseability and stripped markdown
        assertFalse(resultBlock.getOutput().isEmpty());
        String outputText = ((TextBlock) resultBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertEquals("conv-123", node.get("conversation_id").asString());
        assertEquals("user-service", node.get("test_suite").asString());
        assertEquals(42, node.get("passed").asInt());
        assertEquals(0, node.get("failed").asInt());
    }

    @Test
    @DisplayName(
            "Tool invocation should handle timeout gracefully with resumable conversation_id and"
                    + " stage summary")
    void testToolTimeoutHandling() throws Exception {
        AntigravityStreamSummary summary =
                new AntigravityStreamSummary(
                        "conv-timeout-42",
                        null,
                        null,
                        null,
                        null,
                        "Partial analysis output",
                        "step_update",
                        "tool",
                        "ACTIVE",
                        "run_command",
                        4,
                        5,
                        1,
                        "Step #4 [tool:run_command] ACTIVE");
        AntigravityProcessRunner timeoutRunner =
                request -> {
                    if (request.onConversationIdDiscovered() != null) {
                        request.onConversationIdDiscovered().accept("conv-timeout-42");
                    }
                    return new AntigravityExecutionResult(
                            -1,
                            "",
                            "Process killed due to timeout",
                            true,
                            false,
                            "Antigravity CLI execution timed out after "
                                    + request.hardTimeoutSeconds()
                                    + " seconds.",
                            AntigravityTimeoutReason.HARD_TIMEOUT,
                            "conv-timeout-42",
                            "Step #4 [tool:run_command] ACTIVE",
                            summary);
                };

        InvokeAntigravityCliTool tool =
                new InvokeAntigravityCliTool(null, timeoutRunner, "agy", 10, true);
        ToolResultBlock errorBlock =
                tool.invokeAntigravityCli(
                        "Long running task", null, null, null, null, 10, true, null, null, null);

        assertNotNull(errorBlock);
        assertEquals(ToolResultState.ERROR, errorBlock.getState());
        assertEquals(true, errorBlock.getMetadata().get("timedOut"));
        assertEquals("HARD_TIMEOUT", errorBlock.getMetadata().get("timeoutReason"));
        assertEquals(true, errorBlock.getMetadata().get("resumable"));
        assertEquals("conv-timeout-42", errorBlock.getMetadata().get("conversationId"));
        assertEquals(
                "Step #4 [tool:run_command] ACTIVE",
                errorBlock.getMetadata().get("lastStageSummary"));
        assertEquals(-1, errorBlock.getMetadata().get("exitCode"));

        String outputText = ((TextBlock) errorBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertFalse(node.get("success").asBoolean());
        assertTrue(node.get("timedOut").asBoolean());
        assertTrue(node.get("resumable").asBoolean());
        assertEquals("conv-timeout-42", node.get("conversation_id").asString());
        assertEquals(
                "Step #4 [tool:run_command] ACTIVE", node.get("last_stage_summary").asString());
        assertTrue(node.get("error").asString().contains("timed out"));
        assertEquals(-1, node.get("exitCode").asInt());
    }

    @Test
    @DisplayName("Tool should reject empty prompts immediately with error ToolResultBlock")
    void testEmptyPromptHandling() throws Exception {
        InvokeAntigravityCliTool tool = new InvokeAntigravityCliTool(null);
        ToolResultBlock errorBlock =
                tool.invokeAntigravityCli(
                        "   ", null, null, null, null, null, null, null, null, null);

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
        InvokeAntigravityCliPlugin plugin = new InvokeAntigravityCliPlugin();
        PluginRegistry registry = new PluginRegistry();

        assertEquals("emailclaw-plugin-tool-invokeAntigravityCli", plugin.id());
        assertEquals("Invoke Antigravity CLI", plugin.displayName());
        assertEquals("invokeAntigravityCli", plugin.getToolName());

        plugin.register(registry);
        assertTrue(
                registry.getTools().containsKey("invokeAntigravityCli"),
                "Registry must contain invokeAntigravityCli tool");

        plugin.initialize(null);
        assertEquals(PluginStatus.Phase.INITIALIZED, plugin.status().phase());

        plugin.start();
        assertEquals(PluginStatus.Phase.ERROR, plugin.status().phase()); // Context is null in test

        plugin.stop();
        assertEquals(PluginStatus.Phase.STOPPED, plugin.status().phase());
    }

    @Test
    @DisplayName("Clean JSON extraction should handle various envelopes and raw strings")
    void testExtractCleanJson() throws Exception {
        // Plain JSON
        String plain = "{\"status\":\"ok\"}";
        assertEquals(plain, AntigravityJsonUtils.extractCleanJson(plain));

        // Markdown JSON
        String md = "```json\n{\"answer\": 42}\n```";
        assertEquals("{\"answer\": 42}", AntigravityJsonUtils.extractCleanJson(md));

        // Markdown without json tag
        String mdRaw = "```\n{\"foo\": \"bar\"}\n```";
        assertEquals("{\"foo\": \"bar\"}", AntigravityJsonUtils.extractCleanJson(mdRaw));

        // Mixed text surrounding JSON
        String surrounded = "Here is the result:\n{\"key\":\"value\"}\nHope that helps!";
        assertEquals("{\"key\":\"value\"}", AntigravityJsonUtils.extractCleanJson(surrounded));

        // Plain raw text fallback
        String raw = "Plain text output from command";
        String rawJson = AntigravityJsonUtils.extractCleanJson(raw);
        JsonNode rawNode = MAPPER.readTree(rawJson);
        assertTrue(rawNode.get("success").asBoolean());
        assertEquals("Plain text output from command", rawNode.get("rawOutput").asString());
    }

    @Test
    @DisplayName(
            "DefaultAntigravityProcessRunner buildCommand should correctly construct agy CLI"
                    + " arguments including --conversation, -c, and --output-format stream-json")
    void testDefaultAntigravityProcessRunnerBuildCommand() {
        DefaultAntigravityProcessRunner runner = new DefaultAntigravityProcessRunner(path -> path);

        // 1. New session: no -c, no --continue, no --conversation
        List<String> cmd1 = runner.buildCommand("agy", "fix bug", null, false, null, false, null);
        assertEquals(List.of("agy", "--output-format", "stream-json", "-p", "fix bug"), cmd1);

        // 2. New session with model and dangerouslySkipPermissions=true
        List<String> cmd2 =
                runner.buildCommand(
                        "agy", "add feature", "gemini-2.5-pro", true, null, false, null);
        assertEquals(
                List.of(
                        "agy",
                        "--output-format",
                        "stream-json",
                        "--dangerously-skip-permissions",
                        "--model",
                        "gemini-2.5-pro",
                        "-p",
                        "add feature"),
                cmd2);

        // 3. Extra arguments specified with -c already present, continueLastSession=true
        List<String> cmd3 =
                runner.buildCommand(
                        "/custom/agy", "review code", null, true, "-c --verbose", true, null);
        assertEquals(
                List.of(
                        "/custom/agy",
                        "--output-format",
                        "stream-json",
                        "--dangerously-skip-permissions",
                        "-c",
                        "--verbose",
                        "-p",
                        "review code"),
                cmd3);

        // 4. Explicit continueLastSession=true without conversation ID adds -c
        List<String> cmd4 =
                runner.buildCommand(
                        "agy", "continue task", "gemini-2.5-pro", true, null, true, null);
        assertEquals(
                List.of(
                        "agy",
                        "-c",
                        "--output-format",
                        "stream-json",
                        "--dangerously-skip-permissions",
                        "--model",
                        "gemini-2.5-pro",
                        "-p",
                        "continue task"),
                cmd4);

        // 5. Explicit conversation ID takes precedence over continueLastSession (-c is omitted)
        List<String> cmd5 =
                runner.buildCommand(
                        "agy", "resume task", "gemini-2.5-pro", true, null, true, "conv-abc-123");
        assertEquals(
                List.of(
                        "agy",
                        "--conversation",
                        "conv-abc-123",
                        "--output-format",
                        "stream-json",
                        "--dangerously-skip-permissions",
                        "--model",
                        "gemini-2.5-pro",
                        "-p",
                        "resume task"),
                cmd5);

        // 6. Explicit conversation ID strips conflicting -c/--continue in extra_args
        List<String> cmd6 =
                runner.buildCommand(
                        "agy",
                        "resume clean",
                        null,
                        true,
                        "-c --output-format text --verbose",
                        true,
                        "conv-xyz-789");
        assertEquals(
                List.of(
                        "agy",
                        "--conversation",
                        "conv-xyz-789",
                        "--dangerously-skip-permissions",
                        "--output-format",
                        "text",
                        "--verbose",
                        "-p",
                        "resume clean"),
                cmd6);

        // 7. --conversation supplied via extra_args suppresses -c
        List<String> cmd7 =
                runner.buildCommand(
                        "agy", "extra conv", null, false, "--conversation conv-extra", true, null);
        assertEquals(
                List.of(
                        "agy",
                        "--output-format",
                        "stream-json",
                        "--conversation",
                        "conv-extra",
                        "-p",
                        "extra conv"),
                cmd7);

        // 8. Explicit --model and --effort are both passed when provided
        List<String> cmd8 =
                runner.buildCommand(
                        "agy",
                        "deep analysis",
                        "gemini-2.5-pro",
                        "xhigh",
                        true,
                        null,
                        false,
                        "conv-99");
        assertEquals(
                List.of(
                        "agy",
                        "--conversation",
                        "conv-99",
                        "--output-format",
                        "stream-json",
                        "--dangerously-skip-permissions",
                        "--model",
                        "gemini-2.5-pro",
                        "--effort",
                        "xhigh",
                        "-p",
                        "deep analysis"),
                cmd8);

        // 9. --effort already present in extra_args is not duplicated
        List<String> cmd9 =
                runner.buildCommand(
                        "agy", "dedup effort", null, "high", false, "--effort=max", false, null);
        assertEquals(
                List.of(
                        "agy",
                        "--output-format",
                        "stream-json",
                        "--effort=max",
                        "-p",
                        "dedup effort"),
                cmd9);
    }

    @Test
    @DisplayName(
            "Tool invocation should isolate new sessions by default, auto-resume within the same"
                    + " Emailclaw session, and honor explicit -c / new_session overrides")
    void testSessionIsolationAndResumptionRules() {
        AtomicReference<AntigravityExecutionRequest> captured = new AtomicReference<>();
        AtomicInteger callSeq = new AtomicInteger(0);
        AntigravityProcessRunner mockRunner =
                request -> {
                    captured.set(request);
                    int seq = callSeq.incrementAndGet();
                    String convId = "conv-seq-" + seq;
                    if (request.onConversationIdDiscovered() != null) {
                        request.onConversationIdDiscovered().accept(convId);
                    }
                    return new AntigravityExecutionResult(
                            0,
                            "{\"conversation_id\":\"" + convId + "\"}",
                            "",
                            false,
                            true,
                            null,
                            AntigravityTimeoutReason.NONE,
                            convId,
                            "Completed",
                            null);
                };

        InvokeAntigravityCliTool tool =
                new InvokeAntigravityCliTool(
                        null, mockRunner, "agy", 1800, 180, true, new AntigravitySessionCache());

        ProjectInfo projectA = new ProjectInfo();
        projectA.setId("proj-a");
        RuntimeContext sessionA1 =
                RuntimeContext.builder()
                        .sessionId("sess-1")
                        .put(ProjectInfo.class, projectA)
                        .build();

        // 1. First call in new Emailclaw session -> strict isolation (no -c, no --conversation)
        tool.invokeAntigravityCli(
                sessionA1,
                "First prompt in proj-a/sess-1",
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                null,
                null);
        assertFalse(
                captured.get().continueLastSession(),
                "First call without history must NOT pass -c");
        assertNull(
                captured.get().conversation(),
                "First call without history must NOT pass --conversation");

        // 2. Second call in same proj-a/sess-1 -> automatically resumes cached conv-seq-1
        tool.invokeAntigravityCli(
                sessionA1,
                "Follow-up in proj-a/sess-1",
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                null,
                null);
        assertFalse(captured.get().continueLastSession());
        assertEquals("conv-seq-1", captured.get().conversation());

        // 3. Different session in same project -> isolated fresh session (must NOT inherit
        // conv-seq-1)
        RuntimeContext sessionA2 =
                RuntimeContext.builder()
                        .sessionId("sess-2")
                        .put(ProjectInfo.class, projectA)
                        .build();
        tool.invokeAntigravityCli(
                sessionA2,
                "First prompt in proj-a/sess-2",
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                null,
                null);
        assertFalse(captured.get().continueLastSession());
        assertNull(captured.get().conversation());

        // 4. Different project with same sessionId -> isolated fresh session
        ProjectInfo projectB = new ProjectInfo();
        projectB.setId("proj-b");
        RuntimeContext sessionB1 =
                RuntimeContext.builder()
                        .sessionId("sess-1")
                        .put(ProjectInfo.class, projectB)
                        .build();
        tool.invokeAntigravityCli(
                sessionB1,
                "First prompt in proj-b/sess-1",
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                null,
                null);
        assertFalse(captured.get().continueLastSession());
        assertNull(captured.get().conversation());

        // 5. Explicit new_session=true in proj-a/sess-1 -> clears cache and starts fresh
        tool.invokeAntigravityCli(
                sessionA1,
                "Reset in proj-a/sess-1",
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                null,
                true);
        assertFalse(captured.get().continueLastSession());
        assertNull(captured.get().conversation());

        // 6. Explicit continueLastSession=true -> passes -c
        tool.invokeAntigravityCli(
                sessionA2,
                "External continue",
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                true,
                null,
                null);
        assertTrue(captured.get().continueLastSession());
        assertNull(captured.get().conversation());

        // 7. Explicit conversation ID overrides continueLastSession (never passes -c)
        tool.invokeAntigravityCli(
                "Resume by ID",
                null,
                null,
                " gemini-2.5-pro ",
                " MAX ",
                10,
                true,
                null,
                true,
                "  conv-42  ");
        assertFalse(
                captured.get().continueLastSession(),
                "continueLastSession must be false when conversation ID is provided");
        assertEquals("conv-42", captured.get().conversation());
        assertEquals("gemini-2.5-pro", captured.get().model());
        assertEquals("max", captured.get().effort());
    }

    @Test
    @DisplayName(
            "Tool should dynamically inherit hard timeout from"
                    + " AgentConfiguration.effectiveTaskExecutionTimeoutSeconds")
    void testDynamicHardTimeoutInheritance() {
        AtomicReference<AntigravityExecutionRequest> captured = new AtomicReference<>();
        AntigravityProcessRunner mockRunner =
                request -> {
                    captured.set(request);
                    return new AntigravityExecutionResult(
                            0, "{\"status\":\"SUCCESS\"}", "", false, true, null);
                };

        InvokeAntigravityCliTool tool =
                new InvokeAntigravityCliTool(
                        null, mockRunner, "agy", 1800, 180, true, new AntigravitySessionCache());

        AgentConfiguration config = new AgentConfiguration();
        config.setTaskExecutionTimeoutSeconds(1200);
        RuntimeContext runtimeContext =
                RuntimeContext.builder()
                        .sessionId("sess-timeout")
                        .put(AgentConfiguration.class, config)
                        .build();

        tool.invokeAntigravityCli(
                runtimeContext,
                "Check inherited timeout",
                null,
                null,
                null,
                null,
                null,
                null,
                true,
                null,
                null,
                null,
                null);
        assertEquals(1200, captured.get().hardTimeoutSeconds());
        assertEquals(180, captured.get().idleTimeoutSeconds());
    }

    @Test
    @DisplayName("AntigravityStreamEventParser should emit immediate conversation_id and summary")
    void testStreamEventParser() {
        AtomicReference<String> immediateId = new AtomicReference<>();
        AntigravityStreamEventParser parser = new AntigravityStreamEventParser(immediateId::set);

        assertFalse(parser.acceptLine("   "));
        assertTrue(
                parser.acceptLine(
                        "{\"event\":\"init\",\"conversation_id\":\"conv-stream-99\",\"init\":{\"cwd\":\"/repo\",\"permission_mode\":\"always-proceed\"}}"));
        assertEquals("conv-stream-99", immediateId.get());

        assertTrue(
                parser.acceptLine(
                        "{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"conv-stream-99\",\"step_index\":2,\"state\":\"ACTIVE\",\"step_type\":\"tool\",\"tool_name\":\"run_command\"}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"conv-stream-99\",\"step_index\":2,\"state\":\"DONE\",\"step_type\":\"tool\",\"tool_name\":\"run_command\",\"tool_info\":{\"name\":\"run_command\",\"output\":\"ok\"}}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"conv-stream-99\",\"step_index\":3,\"state\":\"ACTIVE\",\"step_type\":\"agent_response\",\"text_delta\":\"Hello"
                            + " \"}}"));
        assertTrue(
                parser.acceptLine(
                        "{\"event\":\"result\",\"result\":{\"conversation_id\":\"conv-stream-99\",\"status\":\"SUCCESS\",\"response\":\"Hello"
                            + " world\"}}"));

        AntigravityStreamSummary summary = parser.snapshot();
        assertEquals("conv-stream-99", summary.conversationId());
        assertEquals("SUCCESS", summary.terminalStatus());
        assertEquals("Hello world", summary.finalResponse());
        assertEquals("Hello ", summary.accumulatedText());
        assertEquals(5, summary.totalEvents());
        assertEquals(1, summary.toolCallCount());
        assertEquals("run_command", summary.lastToolName());
        assertTrue(summary.lastStageSummary().contains("SUCCESS"));
    }

    @Test
    @DisplayName(
            "DefaultAntigravityProcessRunner should enforce idle timeout with SIGTERM and preserve"
                    + " conversation_id")
    void testIdleTimeoutWithGracefulSigtermAndConversationCapture(@TempDir Path tempDir)
            throws Exception {
        Path fakeAgy = tempDir.resolve("fake-agy-idle.sh");
        Files.writeString(
                fakeAgy,
                "#!/bin/sh\n"
                    + "echo '{\"event\":\"init\",\"conversation_id\":\"conv-idle-777\",\"init\":{\"cwd\":\"/tmp\"}}'\n"
                    + "echo '{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"conv-idle-777\",\"step_index\":1,\"state\":\"ACTIVE\",\"step_type\":\"tool\",\"tool_name\":\"run_command\"}}'\n"
                    + "sleep 15\n");
        fakeAgy.toFile().setExecutable(true);

        AtomicReference<String> cachedEarly = new AtomicReference<>();
        DefaultAntigravityProcessRunner runner =
                new DefaultAntigravityProcessRunner(path -> path, 2);
        AntigravityExecutionResult result =
                runner.execute(
                        new AntigravityExecutionRequest(
                                fakeAgy.toString(),
                                "test",
                                tempDir,
                                null,
                                null,
                                15,
                                1,
                                false,
                                null,
                                false,
                                null,
                                cachedEarly::set));

        assertTrue(result.timedOut());
        assertFalse(result.success());
        assertEquals(AntigravityTimeoutReason.IDLE_TIMEOUT, result.timeoutReason());
        assertEquals("conv-idle-777", cachedEarly.get());
        assertEquals("conv-idle-777", result.conversationId());
        assertTrue(result.lastStageSummary().contains("run_command"));
    }

    @Test
    @DisplayName(
            "DefaultAntigravityProcessRunner should reset idle timer on stream events and"
                    + " escalate to SIGKILL if SIGTERM is ignored")
    void testStreamHeartbeatResetsIdleAndHardTimeoutEscalatesToSigkill(@TempDir Path tempDir)
            throws Exception {
        Path fakeAgy = tempDir.resolve("fake-agy-hard.sh");
        Files.writeString(
                fakeAgy,
                "#!/bin/sh\n"
                    + "trap '' TERM\n"
                    + "echo '{\"event\":\"init\",\"conversation_id\":\"conv-hard-888\",\"init\":{\"cwd\":\"/tmp\"}}'\n"
                    + "i=0\n"
                    + "while [ $i -lt 20 ]; do\n"
                    + "  sleep 0.4\n"
                    + "  echo"
                    + " \"{\\\"event\\\":\\\"step_update\\\",\\\"step_update\\\":{\\\"conversation_id\\\":\\\"conv-hard-888\\\",\\\"step_index\\\":$i,\\\"state\\\":\\\"ACTIVE\\\",\\\"step_type\\\":\\\"agent_response\\\",\\\"text_delta\\\":\\\"chunk\\\"}}\"\n"
                    + "  i=$((i+1))\n"
                    + "done\n");
        fakeAgy.toFile().setExecutable(true);

        DefaultAntigravityProcessRunner runner =
                new DefaultAntigravityProcessRunner(path -> path, 1);
        AntigravityExecutionResult result =
                runner.execute(
                        new AntigravityExecutionRequest(
                                fakeAgy.toString(),
                                "test",
                                tempDir,
                                null,
                                null,
                                3,
                                2,
                                false,
                                null,
                                false,
                                null,
                                null));

        assertTrue(result.timedOut());
        assertFalse(result.success());
        assertEquals(AntigravityTimeoutReason.HARD_TIMEOUT, result.timeoutReason());
        assertEquals("conv-hard-888", result.conversationId());
        assertNotNull(result.streamSummary());
        assertTrue(result.streamSummary().totalEvents() >= 2);
    }

    @Test
    @DisplayName("Tool should reject unsupported effort values with error ToolResultBlock")
    void testInvalidEffortHandling() throws Exception {
        InvokeAntigravityCliTool tool = new InvokeAntigravityCliTool(null);
        ToolResultBlock errorBlock =
                tool.invokeAntigravityCli(
                        "Check effort", null, null, null, "ultra", null, null, null, null, null);

        assertNotNull(errorBlock);
        assertEquals(ToolResultState.ERROR, errorBlock.getState());
        assertEquals(-1, errorBlock.getMetadata().get("exitCode"));

        String outputText = ((TextBlock) errorBlock.getOutput().get(0)).getText();
        JsonNode node = MAPPER.readTree(outputText);
        assertFalse(node.get("success").asBoolean());
        assertTrue(node.get("error").asString().contains("Invalid effort value"));
    }

    @Test
    @DisplayName("AntigravityJsonUtils should extract conversation_id and session_id cleanly")
    void testExtractConversationId() {
        assertEquals(
                "conv-001",
                AntigravityJsonUtils.extractConversationId(
                        "{\"status\":\"ok\",\"conversation_id\":\"conv-001\",\"response\":\"hi\"}"));
        assertEquals(
                "sess-002",
                AntigravityJsonUtils.extractConversationId("{\"session_id\":\"sess-002\"}"));
        assertEquals(
                "conv-last",
                AntigravityJsonUtils.extractConversationId(
                        "[{\"event\":\"init\"},{\"event\":\"result\",\"conversation_id\":\"conv-last\"}]"));
        assertEquals(
                "conv-ndjson-1",
                AntigravityJsonUtils.extractConversationId(
                        "{\"event\":\"init\",\"conversation_id\":\"conv-ndjson-1\"}\n"
                            + "{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"conv-ndjson-1\",\"step_index\":1}}"));
        assertNull(AntigravityJsonUtils.extractConversationId("{\"status\":\"ok\"}"));
        assertNull(AntigravityJsonUtils.extractConversationId("not-json"));
    }
}
