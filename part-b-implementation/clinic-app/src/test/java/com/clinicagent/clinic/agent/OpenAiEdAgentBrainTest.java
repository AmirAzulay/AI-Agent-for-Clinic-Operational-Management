package com.clinicagent.clinic.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class OpenAiEdAgentBrainTest {
    @Test
    void onlyConfirmedBillingErrorsStopTheAgent() {
        for (var field : List.of("code", "type")) {
            var error = OpenAiEdAgentBrain.limitError("""
                    {"error":{"%s":"insufficient_quota","message":"private account data"}}
                    """.formatted(field));
            assertThat(error.stop).isTrue();
            assertThat(error.getMessage()).contains("billing").doesNotContain("private");
        }
        assertThat(OpenAiEdAgentBrain.limitError("""
                {"error":{"code":"rate_limit_exceeded"}}
                """).stop).isFalse();
        assertThat(OpenAiEdAgentBrain.limitError("unreadable").stop).isFalse();
    }

    @Test
    void selectsKeysAndPrices() {
        assertThat(new EdAgentLoop(null,null,null,true,"gpt-5.4-mini","ADVISOR").keyName()).isEqualTo("OPENAI_API_KEY");
        assertThat(new EdAgentLoop(null,null,null,true,"gemini-3.1-flash-lite","ADVISOR").keyName()).isEqualTo("GEMINI_API_KEY");
        assertThat(new EdAgentLoop(null,null,null,true,"claude-haiku-5-5","ADVISOR").keyName()).isEqualTo("ANTHROPIC_API_KEY");
        assertThat(EdAgentLoop.PRICES.get("gpt-5.4-mini")).containsExactly(0.75,4.50);
    }

    @Test
    void roundTrip() throws Exception {
        var bodies = new ArrayList<String>();
        var session = new OpenAiEdAgentBrain(body -> {
            bodies.add(body);
            return bodies.size() == 1 ? """
                {"status":"completed","output":[{"type":"function_call","call_id":"call_1","name":"propose_rule_change",
                "arguments":"{\\"setting\\":\\"pageQueueTrigger\\",\\"value\\":4,\\"reason\\":\\"Queue growing\\"}"}],
                "usage":{"input_tokens":200,"output_tokens":45}}
                """ : """
                {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Done"}]}],
                "usage":{"input_tokens":255,"output_tokens":5}}
                """;
        }).open("Instructions",List.of(EdAgentLoop.PROPOSE_RULE));
        var first = session.send("Assess");
        assertThat(first.calls().getFirst().input()).containsEntry("value",4);
        assertThat(first.inputTokens()).isEqualTo(200);
        assertThat(first.outputTokens()).isEqualTo(45);
        var next = session.sendResults(List.of(new EdAgentBrain.ToolOutcome("call_1","tested",false)));
        assertThat(next.text()).isEqualTo("Done");
        var body = new ObjectMapper().readTree(bodies.getLast());
        assertThat(body.path("store").asBoolean(true)).isFalse();
        assertThat(body.at("/tools/0/strict").asBoolean()).isTrue();
        assertThat(body.at("/input/1/type").asText()).isEqualTo("function_call");
        assertThat(body.at("/input/2/call_id").asText()).isEqualTo("call_1");
        assertThat(body.at("/input/2/output").asText()).isEqualTo("tested");
    }

    @Test
    void incompleteAndUnofferedCallsNeverExecute() {
        for (String status : List.of("incomplete","completed")) {
            var turn = new OpenAiEdAgentBrain(body -> """
                {"status":"%s","usage":{"input_tokens":10,"output_tokens":8},
                "output":[{"type":"function_call","name":"open_ed_station","call_id":"id","arguments":"{}"}]}
                """.formatted(status)).open("advisor",List.of()).send("state");
            assertThat(turn.calls()).isEmpty();
            assertThat(turn.outputTokens()).isEqualTo(8);
        }
    }
}
