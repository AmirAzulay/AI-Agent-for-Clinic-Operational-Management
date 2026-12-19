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

    @org.junit.jupiter.api.BeforeEach
    void actsOnItsOwnDay() {
        loop.setActorForTests(true);
    }

    @AfterEach
    void cleanUp() {
        loop.useForTests(null);
        loop.setActorForTests(false);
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
            // Only the tools that can work now are offered: keeping staff and suggesting always are, the rest depend on the moment.
            assertThat(tools).extracting(ToolSpec::name).contains("keep_staff_on_stage", "suggest_ed_action")
                    .isSubsetOf("open_ed_station", "route_ed_patient", "keep_staff_on_stage", "page_on_call_doctor", "suggest_ed_action");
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
    void theAgentActsOnlyOnItsOwnDayWhenTurnedOnWithTheCostConfirmed() {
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
        // Turning it on makes run C, the agent's own day: the same patients and rules as run B, caught up to now.
        long c = call(manager, HttpMethod.GET, "/api/ed/status", null, JsonNode.class).path("agentRunId").asLong();
        assertThat(c).isPositive().isNotIn(a, b);
        assertThat(on.path("actingRunId").asLong()).isEqualTo(c);
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=600", null, JsonNode.class);

        assertThat(brain.wakes).isBetween(2, EdService.AGENT_MAX_WAKES);
        assertThat(brain.userTexts.getFirst()).startsWith("Woken because").contains("Stages (waiting").contains("XR-2");
        assertThat(brain.results.getFirst()).hasSize(2);
        assertThat(agentEvents(manager, a, null)).isZero();
        // Run B stays the AI-improved day without the agent, so B vs C is what the agent adds.
        assertThat(agentEvents(manager, b, null)).isZero();
        assertThat(agentEvents(manager, c, null)).isPositive();
        assertThat(jdbc.queryForObject("select count(*) from ai_actions where tool = 'ED_SUGGEST'", Integer.class)).isEqualTo(1);

        JsonNode status = call(manager, HttpMethod.GET, "/api/ed/agent", null, JsonNode.class);
        // 2,000 input tokens per turn at $0.10/M plus output at $0.50/M: well under a cent per wake.
        assertThat(status.path("costUsd").asDouble()).isPositive().isLessThan(EdService.AGENT_RUN_CAP_USD);
        assertThat(jdbc.queryForObject("select count(*) from ed_agent_calls where run_id = ?", Integer.class, c)).isEqualTo(brain.wakes);
        // Simulated minutes between wakes: never less than the minimum gap.
        List<Integer> minutes = jdbc.queryForList("select sim_minute from ed_agent_calls where run_id = ? order by sim_minute", Integer.class, c);
        for (int i = 1; i < minutes.size(); i++) assertThat(minutes.get(i) - minutes.get(i - 1)).isGreaterThanOrEqualTo(EdService.AGENT_MIN_GAP_MINUTES);

        // Restart: the agent is off again.
        JsonNode restarted = call(manager, HttpMethod.POST, "/api/ed/runs/restart", null, JsonNode.class);
        assertThat(restarted.path("mirrorRunId").asLong()).isPositive();
        assertThat(call(manager, HttpMethod.GET, "/api/ed/agent", null, JsonNode.class).path("on").asBoolean()).isFalse();
    }

    /** Keeps a nurse on discharges and pages the on-call doctor on its first wake. */
    static final class LeverBrain implements EdAgentBrain {
        int wakes;
        final List<ToolOutcome> outcomes = new ArrayList<>();

        @Override
        public Session open(String system, List<ToolSpec> tools) {
            wakes++;
            boolean first = wakes == 1;
            return new Session() {
                @Override
                public Turn send(String userText) {
                    return first ? new Turn("", List.of(
                            new ToolCall("k", "keep_staff_on_stage", Map.of("staffId", "RN-3", "stage", "DISCHARGE", "minutes", 60,
                                    "reason", "discharges are queueing while beds wait")),
                            new ToolCall("p", "page_on_call_doctor", Map.of("reason", "the doctor queue keeps growing")),
                            new ToolCall("x", "keep_staff_on_stage", Map.of("staffId", "RN-3", "stage", "IMAGING", "minutes", 60,
                                    "reason", "trying an X-ray the nurse cannot do"))),
                            1_000, 100) : new Turn("Nothing more to do.", List.of(), 1_000, 20);
                }

                @Override
                public Turn sendResults(List<ToolOutcome> r) {
                    outcomes.addAll(r);
                    return new Turn("Kept RN-3 on discharges and paged the on-call doctor.", List.of(), 1_000, 30);
                }
            };
        }
    }

    @Test
    void inAFreeRunTheAgentStartsByItselfAndItsActionsAreCheckedAndLogged() {
        String manager = login("manager@clinic.local", "manager123");
        LeverBrain brain = new LeverBrain();
        loop.useForTests(brain);
        ed.setAgentAutoStart(true);
        try {
            JsonNode started = call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", 1000, "traffic", 1.8, "diagnostics", "SEQUENTIAL",
                    "advisor", "OFF", "autoTick", false, "mirrorDiagnostics", "SMART", "mirrorAdvisor", "AUTO"), JsonNode.class);
            long b = started.path("mirrorRunId").asLong(), c = started.path("agentRunId").asLong();
            assertThat(c).as("the agent's day starts with the day, no manager needed").isPositive().isNotEqualTo(b);
            assertThat(call(manager, HttpMethod.GET, "/api/ed/agent", null, JsonNode.class).path("on").asBoolean()).isTrue();
            call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=600", null, JsonNode.class);

            assertThat(brain.wakes).isGreaterThanOrEqualTo(1);
            assertThat(brain.outcomes).hasSize(3);
            assertThat(brain.outcomes.get(0).isError()).as(brain.outcomes.get(0).content()).isFalse();
            assertThat(brain.outcomes.get(2).isError()).as("an X-ray by a nurse is refused").isTrue();
            assertThat(brain.outcomes.get(2).content()).contains("not qualified");
            assertThat(jdbc.queryForList("select tool || ':' || executed from ai_actions where tool in ('ED_FOCUS_STAFF', 'ED_PAGE_ON_CALL') order by id",
                    String.class)).hasSize(3).contains("ED_FOCUS_STAFF:true", "ED_FOCUS_STAFF:false");
            assertThat(agentEvents(manager, c, "Kept ")).as(agentDetails(manager, c)).isEqualTo(1);
            assertThat(agentEvents(manager, b, null)).isZero();
        } finally {
            ed.setAgentAutoStart(false);
        }
    }

    @Test
    void anExpensiveAgentIsStoppedByTheRunCap() {
        String manager = login("manager@clinic.local", "manager123");
        // Heavy traffic, so queues form often enough for the agent to keep waking until the cap stops it.
        call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", 1, "traffic", 1.8, "diagnostics", "SEQUENTIAL",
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

    private String agentDetails(String token, long runId) {
        StringBuilder b = new StringBuilder();
        for (JsonNode e : call(token, HttpMethod.GET, "/api/ed/runs/" + runId + "/events?limit=5000", null, JsonNode.class)) {
            if ("AGENT".equals(e.path("actor").asText())) b.append(e.path("type").asText()).append(": ").append(e.path("detail").asText()).append('\n');
        }
        return b.toString();
    }

    /** AGENT events of a run, read live through the API (stored in the database only when the day ends). */
    private int agentEvents(String token, long runId, String detailStart) {
        JsonNode events = call(token, HttpMethod.GET, "/api/ed/runs/" + runId + "/events?limit=5000", null, JsonNode.class);
        int n = 0;
        for (JsonNode e : events) {
            if ("AGENT".equals(e.path("actor").asText()) && (detailStart == null || e.path("detail").asText().startsWith(detailStart))) n++;
        }
        return n;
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
