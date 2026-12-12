package com.clinicagent.clinic.agent;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The ED agent's model on the Claude API (official Java SDK), with a manual tool loop: the backend
 * runs every tool call itself, through the same checks as a manager's action. Low effort and a small
 * output limit keep each wake to a fraction of a cent.
 */
final class AnthropicEdAgentBrain implements EdAgentBrain {

    static final long MAX_OUTPUT_TOKENS = 1024;

    private final AnthropicClient client;
    private final String model;

    AnthropicEdAgentBrain(String model) {
        this.client = AnthropicOkHttpClient.fromEnv();
        this.model = model;
    }

    @Override
    public Session open(String system, List<ToolSpec> tools) {
        List<Tool> apiTools = tools.stream().map(t -> {
            Tool.InputSchema.Properties.Builder props = Tool.InputSchema.Properties.builder();
            t.properties().forEach((name, schema) -> props.putAdditionalProperty(name, JsonValue.from(schema)));
            return Tool.builder().name(t.name()).description(t.description())
                    .inputSchema(Tool.InputSchema.builder().properties(props.build()).required(t.required()).build())
                    .build();
        }).toList();
        List<MessageParam> history = new ArrayList<>();
        return new Session() {
            @Override
            public Turn send(String userText) {
                history.add(MessageParam.ofUser(userText));
                return call();
            }

            @Override
            public Turn sendResults(List<ToolOutcome> results) {
                history.add(MessageParam.ofUserOfContentBlockParams(results.stream()
                        .map(r -> ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
                                .toolUseId(r.id()).content(r.content()).isError(r.isError()).build()))
                        .toList()));
                return call();
            }

            private Turn call() {
                MessageCreateParams.Builder params = MessageCreateParams.builder()
                        .model(model)
                        .maxTokens(MAX_OUTPUT_TOKENS)
                        .system(system)
                        .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
                        .messages(history);
                apiTools.forEach(params::addTool);
                Message response = client.messages().create(params.build());
                // Thinking blocks and tool calls go back unchanged on the next request.
                history.add(response.toParam());
                StringBuilder text = new StringBuilder();
                List<ToolCall> calls = new ArrayList<>();
                for (ContentBlock block : response.content()) {
                    block.text().ifPresent(t -> text.append(t.text()));
                    block.toolUse().ifPresent(u -> {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> input = u._input().convert(Map.class);
                        calls.add(new ToolCall(u.id(), u.name(), input == null ? Map.of() : input));
                    });
                }
                return new Turn(text.toString().strip(), calls, response.usage().inputTokens(), response.usage().outputTokens());
            }
        };
    }
}
