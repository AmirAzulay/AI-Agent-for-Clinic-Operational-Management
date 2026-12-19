package com.clinicagent.clinic.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The Gemini brain's requests and answers, with a fake transport: no call to Google, no cost. */
class GeminiEdAgentBrainTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void sendsToolsAndHistoryAndReadsCallsTextAndTokens() throws Exception {
        List<String> sent = new ArrayList<>();
        List<String> answers = new ArrayList<>(List.of("""
                {"candidates":[{"content":{"role":"model","parts":[
                  {"text":"thinking","thought":true},
                  {"functionCall":{"name":"keep_staff_on_stage","args":{"staffId":"RN-3","stage":"DISCHARGE","minutes":60,"reason":"discharges are queueing"}},
                   "thoughtSignature":"sig-1"}]}}],
                 "usageMetadata":{"promptTokenCount":1200,"candidatesTokenCount":40,"thoughtsTokenCount":10}}""", """
                {"candidates":[{"content":{"role":"model","parts":[{"text":"Kept RN-3 on discharges for an hour."}]}}],
                 "usageMetadata":{"promptTokenCount":1300,"candidatesTokenCount":12}}"""));
        GeminiEdAgentBrain brain = new GeminiEdAgentBrain("gemini-3.1-flash-lite", (model, body) -> {
            assertThat(model).isEqualTo("gemini-3.1-flash-lite");
            sent.add(body);
            return answers.remove(0);
        });

        EdAgentBrain.Session session = brain.open("system text", EdAgentLoop.toolSpecs());
        EdAgentBrain.Turn first = session.send("state of the ED");

        assertThat(first.calls()).hasSize(1);
        EdAgentBrain.ToolCall call = first.calls().get(0);
        assertThat(call.name()).isEqualTo("keep_staff_on_stage");
        assertThat(call.input()).containsEntry("staffId", "RN-3").containsEntry("minutes", 60);
        assertThat(first.text()).isEmpty();
        assertThat(first.inputTokens()).isEqualTo(1200);
        assertThat(first.outputTokens()).isEqualTo(50);

        JsonNode req1 = json.readTree(sent.get(0));
        assertThat(req1.at("/systemInstruction/parts/0/text").asText()).isEqualTo("system text");
        assertThat(req1.at("/tools/0/functionDeclarations")).hasSize(EdAgentLoop.toolSpecs().size());
        assertThat(req1.at("/tools/0/functionDeclarations/2/parameters/properties/minutes/type").asText()).isEqualTo("integer");
        assertThat(req1.at("/generationConfig/maxOutputTokens").asLong()).isEqualTo(GeminiEdAgentBrain.MAX_OUTPUT_TOKENS);

        EdAgentBrain.Turn second = session.sendResults(List.of(new EdAgentBrain.ToolOutcome(call.id(), "RN-3 works only on discharge", false)));
        assertThat(second.calls()).isEmpty();
        assertThat(second.text()).isEqualTo("Kept RN-3 on discharges for an hour.");

        JsonNode contents = json.readTree(sent.get(1)).path("contents");
        assertThat(contents).hasSize(3);
        // The model's turn goes back unchanged, thought signature included.
        assertThat(contents.at("/1/role").asText()).isEqualTo("model");
        assertThat(contents.at("/1/parts/1/thoughtSignature").asText()).isEqualTo("sig-1");
        JsonNode response = contents.at("/2/parts/0/functionResponse");
        assertThat(response.path("name").asText()).isEqualTo("keep_staff_on_stage");
        assertThat(response.at("/response/result").asText()).isEqualTo("RN-3 works only on discharge");
    }

    @Test
    void waitsAsLongAsGoogleAsksWhenOverTheRateLimit() {
        assertThat(GeminiEdAgentBrain.retryDelayMillis("{\"error\":{\"details\":[{\"retryDelay\": \"23s\"}]}}")).isEqualTo(23_500);
        assertThat(GeminiEdAgentBrain.retryDelayMillis("{\"retryDelay\":\"1.5s\"}")).isEqualTo(2_000);
        assertThat(GeminiEdAgentBrain.retryDelayMillis("no delay given")).isEqualTo(20_000);
        assertThat(GeminiEdAgentBrain.retryDelayMillis("{\"retryDelay\":\"300s\"}")).isEqualTo(GeminiEdAgentBrain.MAX_RETRY_WAIT_MILLIS);
    }

    @Test
    void aUsedUpDailyQuotaIsToldApartFromThePerMinuteLimit() {
        org.assertj.core.api.Assertions.assertThat(GeminiEdAgentBrain.dailyQuota(
                "{\"quotaId\": \"GenerateRequestsPerDayPerProjectPerModel-FreeTier\"}")).isTrue();
        org.assertj.core.api.Assertions.assertThat(GeminiEdAgentBrain.dailyQuota(
                "{\"quotaId\": \"GenerateRequestsPerMinutePerProjectPerModel-FreeTier\", \"retryDelay\": \"23s\"}")).isFalse();
    }
}
