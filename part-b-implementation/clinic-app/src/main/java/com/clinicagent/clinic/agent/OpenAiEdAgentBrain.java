package com.clinicagent.clinic.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Stateless Responses API sessions. Only EdAgentLoop can execute a requested tool. */
final class OpenAiEdAgentBrain implements EdAgentBrain {
    static final String API_KEY_ENV = "OPENAI_API_KEY";
    static final String MODEL = "gpt-5.4-mini";
    private final ObjectMapper json = new ObjectMapper();
    private final UnaryOperator<String> transport;

    OpenAiEdAgentBrain() {
        this(httpTransport());
    }

    OpenAiEdAgentBrain(UnaryOperator<String> transport) {
        this.transport = transport;
    }

    static final class LimitError extends IllegalStateException {
        final boolean stop;
        LimitError(String message, boolean stop) {
            super(message);
            this.stop = stop;
        }
    }

    // Only expose known codes. The provider's message may contain account details.
    static LimitError limitError(String body) {
        try {
            JsonNode error = new ObjectMapper().readTree(body).path("error");
            for (String field : List.of("code", "type")) {
                switch (error.path(field).asText("")) {
                    case "insufficient_quota", "credit_balance_exhausted", "billing_hard_limit_reached",
                         "organization_spend_limit_exceeded", "project_spend_limit_exceeded" -> {
                        return new LimitError("OpenAI API credits or spending limit exhausted. Check billing before enabling AI again.", true);
                    }
                    case "rate_limit_exceeded", "rate_limit_error", "slow_down" -> {
                        return new LimitError("OpenAI request limit reached. Try again later.", false);
                    }
                }
            }
        } catch (IOException ignored) {
            // A gateway can return an empty or non-JSON response.
        }
        return new LimitError("OpenAI returned 429. Check API billing and rate limits.", false);
    }

    private static UnaryOperator<String> httpTransport() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return body -> {
            String key = System.getenv(API_KEY_ENV);
            if (key == null || key.isBlank()) throw new IllegalStateException("OPENAI_API_KEY is missing");
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/responses"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + key.strip())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            try {
                var response = client.send(request, HttpResponse.BodyHandlers.ofString());
                // Provider error bodies can contain sensitive details. Never copy them into the ED log.
                if (response.statusCode() == 429) throw limitError(response.body());
                if (response.statusCode() != 200) throw new IllegalStateException("OpenAI API answered " + response.statusCode());
                return response.body();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("OpenAI request interrupted");
            } catch (IOException e) {
                throw new IllegalStateException("OpenAI connection failed");
            }
        };
    }

    @Override
    public Session open(String system, List<ToolSpec> tools) {
        ObjectNode body = json.createObjectNode().put("model", MODEL).put("instructions", system)
                .put("store", false).put("max_output_tokens", 1024).put("parallel_tool_calls", false);
        body.putObject("reasoning").put("effort", "none");
        ArrayNode functions = body.putArray("tools");
        for (var tool : tools) {
            var spec = functions.addObject().put("type", "function").put("name", tool.name())
                    .put("description", tool.description()).put("strict", true);
            var schema = spec.putObject("parameters").put("type", "object").put("additionalProperties", false);
            schema.set("properties", json.valueToTree(tool.properties()));
            schema.set("required", json.valueToTree(tool.required()));
        }
        ArrayNode history = body.putArray("input");
        return new Session() {
            public Turn send(String text) {
                history.addObject().put("role", "user").put("content", text);
                return call();
            }

            public Turn sendResults(List<ToolOutcome> results) {
                for (var result : results) {
                    history.addObject().put("type", "function_call_output").put("call_id", result.id())
                            .put("output", (result.isError() ? "Error: " : "") + result.content());
                }
                return call();
            }

            private Turn call() {
                try {
                    JsonNode response = json.readTree(transport.apply(body.toString()));
                    var usage = response.path("usage");
                    long in = usage.path("input_tokens").asLong(-1);
                    long out = usage.path("output_tokens").asLong(-1);
                    if (in < 0 || out < 0) throw new IllegalStateException("Missing OpenAI token usage");
                    if (!"completed".equals(response.path("status").asText()))
                        return new Turn("OpenAI response incomplete; no action taken", List.of(), in, out);
                    var calls = new ArrayList<ToolCall>();
                    StringBuilder text = new StringBuilder();
                    for (JsonNode item : response.path("output")) {
                        if ("function_call".equals(item.path("type").asText())) {
                            String id = item.path("call_id").asText("");
                            String name = item.path("name").asText("");
                            String arguments = item.path("arguments").asText("");
                            if (id.isBlank() || tools.stream().noneMatch(t -> t.name().equals(name)))
                                return new Turn("Invalid OpenAI tool request", List.of(), in, out);
                            Map<String,Object> args = json.readValue(arguments, new TypeReference<>() {});
                            if (args == null) return new Turn("Missing tool arguments", List.of(), in, out);
                            calls.add(new ToolCall(id, name, args));
                            history.addObject().put("type", "function_call").put("call_id", id)
                                    .put("name", name).put("arguments", arguments);
                        } else if ("message".equals(item.path("type").asText())) {
                            for (var part : item.path("content"))
                                text.append(part.path("text").asText(part.path("refusal").asText("")));
                        }
                    }
                    if (!text.isEmpty()) history.addObject().put("role", "assistant").put("content", text.toString());
                    return new Turn(text.toString().strip(), calls, in, out);
                } catch (IOException e) {
                    throw new IllegalStateException("Unreadable OpenAI response");
                }
            }
        };
    }
}
