package com.clinicagent.clinic.agent;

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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The ED agent's model on the Google Gemini API (REST generateContent), with the same manual tool loop
 * as the Claude brain: the backend runs every tool call itself, through the same checks as a manager's
 * action. The key is read from GEMINI_API_KEY and sent in a header, never in the URL.
 */
final class GeminiEdAgentBrain implements EdAgentBrain {

    static final long MAX_OUTPUT_TOKENS = 1024;
    static final String API_KEY_ENV = "GEMINI_API_KEY";
    private static final String BASE = "https://generativelanguage.googleapis.com/v1beta/models/";

    /** Sends one request body and returns the response body (a seam so tests never call Google). */
    interface Transport {
        String post(String model, String body);
    }

    private final String model;
    private final Transport transport;
    private final ObjectMapper json = new ObjectMapper();

    GeminiEdAgentBrain(String model) {
        this(model, httpTransport(System.getenv(API_KEY_ENV)));
    }

    GeminiEdAgentBrain(String model, Transport transport) {
        this.model = model;
        this.transport = transport;
    }

    private static Transport httpTransport(String key) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return (model, body) -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(BASE + model + ":generateContent"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", key == null ? "" : key)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            try {
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                // A per-minute limit passes, so wait and retry; a daily quota does not, so fail at once.
                for (int retry = 0; response.statusCode() == 429 && !dailyQuota(response.body()) && retry < MAX_RATE_LIMIT_RETRIES; retry++) {
                    // Over the per-minute limit (the free tier's is low): wait as long as Google asks, then try again.
                    Thread.sleep(retryDelayMillis(response.body()));
                    response = http.send(request, HttpResponse.BodyHandlers.ofString());
                }
                if (response.statusCode() == 429 && dailyQuota(response.body())) {
                    throw new IllegalStateException("Gemini API answered 429: the free tier's daily quota for " + model
                            + " is used up, it resets at midnight Pacific time");
                }
                if (response.statusCode() / 100 != 2) {
                    throw new IllegalStateException("Gemini API answered " + response.statusCode() + ": "
                            + response.body().substring(0, Math.min(300, response.body().length())));
                }
                return response.body();
            } catch (IOException e) {
                throw new IllegalStateException("Gemini API call failed: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Gemini API call interrupted", e);
            }
        };
    }

    static final int MAX_RATE_LIMIT_RETRIES = 2;
    static final long MAX_RETRY_WAIT_MILLIS = 65_000;

    /** The wait Google gives in a 429 answer ("retryDelay": "23s"), else 20 s, at most 65 s. */
    /** True when Google refused because a per-day quota is used up (waiting a minute will not help). */
    static boolean dailyQuota(String body) {
        return body != null && body.contains("PerDay");
    }

    static long retryDelayMillis(String body) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"retryDelay\"\\s*:\\s*\"(\\d+(?:\\.\\d+)?)s\"").matcher(body == null ? "" : body);
        long millis = m.find() ? (long) (Double.parseDouble(m.group(1)) * 1000) + 500 : 20_000;
        return Math.min(millis, MAX_RETRY_WAIT_MILLIS);
    }

    @Override
    public Session open(String system, List<ToolSpec> tools) {
        ObjectNode base = json.createObjectNode();
        base.putObject("systemInstruction").putArray("parts").addObject().put("text", system);
        ArrayNode declarations = base.putArray("tools").addObject().putArray("functionDeclarations");
        for (ToolSpec t : tools) {
            ObjectNode d = declarations.addObject().put("name", t.name()).put("description", t.description());
            ObjectNode params = d.putObject("parameters").put("type", "object");
            params.set("properties", json.valueToTree(t.properties()));
            params.set("required", json.valueToTree(t.required()));
        }
        base.putObject("generationConfig").put("maxOutputTokens", MAX_OUTPUT_TOKENS);
        ArrayNode history = json.createArrayNode();
        // Gemini answers a call by the function's name, the loop by the call id: remember which is which.
        Map<String, String> callNames = new HashMap<>();
        return new Session() {
            private int callNo;

            @Override
            public Turn send(String userText) {
                history.addObject().put("role", "user").putArray("parts").addObject().put("text", userText);
                return call();
            }

            @Override
            public Turn sendResults(List<ToolOutcome> results) {
                ArrayNode parts = history.addObject().put("role", "user").putArray("parts");
                for (ToolOutcome r : results) {
                    ObjectNode fr = parts.addObject().putObject("functionResponse");
                    if (!r.id().startsWith("call-")) fr.put("id", r.id());
                    fr.put("name", callNames.getOrDefault(r.id(), r.id()));
                    fr.putObject("response").put(r.isError() ? "error" : "result", r.content());
                }
                return call();
            }

            private Turn call() {
                ObjectNode body = base.deepCopy();
                body.set("contents", history.deepCopy());
                JsonNode response;
                try {
                    response = json.readTree(transport.post(model, json.writeValueAsString(body)));
                } catch (IOException e) {
                    throw new IllegalStateException("Unreadable Gemini API answer", e);
                }
                JsonNode content = response.path("candidates").path(0).path("content");
                // The model's turn goes back unchanged (thought signatures included) on the next request.
                ObjectNode modelTurn = history.addObject().put("role", "model");
                modelTurn.set("parts", content.path("parts").isArray() ? content.path("parts").deepCopy() : json.createArrayNode());
                StringBuilder text = new StringBuilder();
                List<ToolCall> calls = new ArrayList<>();
                for (JsonNode part : content.path("parts")) {
                    if (part.path("thought").asBoolean(false)) continue;
                    if (part.hasNonNull("text")) text.append(part.get("text").asText());
                    JsonNode fc = part.path("functionCall");
                    if (fc.isObject()) {
                        String id = fc.hasNonNull("id") ? fc.get("id").asText() : "call-" + (++callNo);
                        String name = fc.path("name").asText();
                        callNames.put(id, name);
                        @SuppressWarnings("unchecked")
                        Map<String, Object> args = fc.path("args").isObject() ? json.convertValue(fc.get("args"), Map.class) : Map.of();
                        calls.add(new ToolCall(id, name, args));
                    }
                }
                JsonNode usage = response.path("usageMetadata");
                long in = usage.path("promptTokenCount").asLong(0);
                // Thinking tokens are billed as output.
                long out = usage.path("candidatesTokenCount").asLong(0) + usage.path("thoughtsTokenCount").asLong(0);
                return new Turn(text.toString().strip(), calls, in, out);
            }
        };
    }
}
