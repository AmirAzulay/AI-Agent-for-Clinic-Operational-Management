package com.clinicagent.clinic.agent;

import com.clinicagent.clinic.PostgresIntegrationTest;
import com.clinicagent.clinic.ed.EdService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The ED agent loop with a scripted fake model: no Claude API call, no cost. */
class EdAgentLoopTest extends PostgresIntegrationTest {

    @Autowired
    TestRestTemplate rest;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    EdAgentLoop loop;
    @Autowired
    EdService ed;

    @AfterEach
    void cleanUp() {
        loop.useForTests(null);
        if (ed.status().running()) ed.stop();
        jdbc.update("delete from ed_runs");
        jdbc.update("delete from ai_actions");
    }

    /** Asks for XR-2 on its first wake, then stops; every turn reports the given tokens. */
    static final class FakeBrain implements EdAgentBrain {
        final List<String> userTexts = new ArrayList<>();
        final List<List<ToolOutcome>> results = new ArrayList<>();
        final long inputTokens;
        int wakes;

        FakeBrain(long inputTokens) {
            this.inputTokens = inputTokens;
        }

        @Override
        public Session open(String system, List<ToolSpec> tools) {
            assertThat(system).contains("never assign or change clinical urgency");
            assertThat(tools).extracting(ToolSpec::name).containsExactly("open_ed_station", "route_ed_patient", "suggest_ed_action");
            wakes++;
            boolean first = wakes == 1;
            return new Session() {
                @Override
                public Turn send(String userText) {
                    userTexts.add(userText);
                    return first ? new Turn("", List.of(
                            new ToolCall("t1", "open_ed_station", Map.of("stationId", "XR-2", "reason", "X-ray queue is long and physicians have room")),
                            new ToolCall("t2", "suggest_ed_action", Map.of("suggestion", "Walkout risk: two patients waited over an hour for a physician."))),
                            inputTokens, 200)
                            : new Turn("Nothing clearly helps right now.", List.of(), inputTokens, 50);
                }

                @Override
                public Turn sendResults(List<ToolOutcome> r) {
                    results.add(r);
                    return new Turn("Asked for XR-2 and flagged the walkout risk.", List.of(), inputTokens, 40);
                }
            };
        }
    }

    @Test
    void theAgentActsOnRunBOnlyWhenTurnedOnWithTheCostConfirmedAndStopsAtTheCap() {
        String manager = login("manager@clinic.local", "manager123");
        JsonNode started = call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", 1, "traffic", 1.4, "diagnostics", "SEQUENTIAL",
                "advisor", "OFF", "autoTick", false, "mirrorDiagnostics", "SMART", "mirrorAdvisor", "OFF"), JsonNode.class);
        long a = started.path("runId").asLong(), b = started.path("mirrorRunId").asLong();

        // Server flag off (the default): it cannot be turned on at all.
        assertThat(exchange(manager, HttpMethod.PUT, "/api/ed/agent", Map.of("on", true, "confirmCost", true)).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(call(manager, HttpMethod.GET, "/api/ed/agent", null, JsonNode.class).path("unavailableReason").asText())
                .contains("ED_AGENT_LLM_ENABLED");

        FakeBrain brain = new FakeBrain(2_000);
        loop.useForTests(brain);
        // Not a manager, or the cost not confirmed: refused. Off until turned on: stepping wakes nothing.
        String staff = login("staff@clinic.local", "staff123");
        assertThat(exchange(staff, HttpMethod.PUT, "/api/ed/agent", Map.of("on", true, "confirmCost", true)).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(manager, HttpMethod.PUT, "/api/ed/agent", Map.of("on", true)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=120", null, JsonNode.class);
        assertThat(brain.wakes).isZero();

        JsonNode on = call(manager, HttpMethod.PUT, "/api/ed/agent", Map.of("on", true, "confirmCost", true), JsonNode.class);
        assertThat(on.path("on").asBoolean()).isTrue();
        assertThat(on.path("actingRunId").asLong()).isEqualTo(b);
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=600", null, JsonNode.class);

        assertThat(brain.wakes).isBetween(2, EdService.AGENT_MAX_WAKES);
        assertThat(brain.userTexts.getFirst()).startsWith("Woken because").contains("Stages (waiting").contains("XR-2");
        assertThat(brain.results.getFirst()).hasSize(2);
        assertThat(jdbc.queryForObject("select count(*) from ed_events where run_id = ? and actor = 'AGENT'", Integer.class, a)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ai_actions where tool = 'ED_SUGGEST'", Integer.class)).isEqualTo(1);

        JsonNode status = call(manager, HttpMethod.GET, "/api/ed/agent", null, JsonNode.class);
        // 2,000 input tokens per turn at $0.10/M plus output at $0.50/M: well under a cent per wake.
        assertThat(status.path("costUsd").asDouble()).isPositive().isLessThan(EdService.AGENT_RUN_CAP_USD);
        assertThat(jdbc.queryForObject("select count(*) from ed_agent_calls where run_id = ?", Integer.class, b)).isEqualTo(brain.wakes);
        // Simulated minutes between wakes: never less than the minimum gap.
        List<Integer> minutes = jdbc.queryForList("select sim_minute from ed_agent_calls where run_id = ? order by sim_minute", Integer.class, b);
        for (int i = 1; i < minutes.size(); i++) assertThat(minutes.get(i) - minutes.get(i - 1)).isGreaterThanOrEqualTo(EdService.AGENT_MIN_GAP_MINUTES);

        // Restart: the agent is off again.
        JsonNode restarted = call(manager, HttpMethod.POST, "/api/ed/runs/restart", null, JsonNode.class);
        assertThat(restarted.path("mirrorRunId").asLong()).isPositive();
        assertThat(call(manager, HttpMethod.GET, "/api/ed/agent", null, JsonNode.class).path("on").asBoolean()).isFalse();
    }

    @Test
    void anExpensiveAgentIsStoppedByTheRunCap() {
        String manager = login("manager@clinic.local", "manager123");
        call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", 1, "traffic", 1.4, "diagnostics", "SEQUENTIAL",
                "advisor", "OFF", "autoTick", false, "mirrorDiagnostics", "SMART", "mirrorAdvisor", "OFF"), JsonNode.class);
        FakeBrain brain = new FakeBrain(60_000); // about $0.006 a turn
        loop.useForTests(brain);
        call(manager, HttpMethod.PUT, "/api/ed/agent", Map.of("on", true, "confirmCost", true), JsonNode.class);
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=900", null, JsonNode.class);
        JsonNode status = call(manager, HttpMethod.GET, "/api/ed/agent", null, JsonNode.class);
        assertThat(status.path("costUsd").asDouble()).isLessThanOrEqualTo(EdService.AGENT_RUN_CAP_USD);
        assertThat(status.path("on").asBoolean()).isFalse();
        assertThat(status.path("note").asText()).contains("spending cap");
    }

    private String login(String email, String password) {
        return rest.postForObject("/api/auth/login", Map.of("email", email, "password", password), JsonNode.class).path("token").asText();
    }

    private ResponseEntity<String> exchange(String token, HttpMethod method, String url, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        return rest.exchange(url, method, new HttpEntity<>(body, h), String.class);
    }

    private <T> T call(String token, HttpMethod method, String url, Object body, Class<T> type) {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(token);
        ResponseEntity<T> r = rest.exchange(url, method, new HttpEntity<>(body, h), type);
        assertThat(r.getStatusCode().is2xxSuccessful()).as(url + " → " + r.getStatusCode()).isTrue();
        return r.getBody();
    }
}
