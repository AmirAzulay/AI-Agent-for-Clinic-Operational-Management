package com.clinicagent.clinic.agent;

import com.clinicagent.clinic.PostgresIntegrationTest;
import com.clinicagent.clinic.ed.EdConfig;
import com.clinicagent.clinic.ed.EdInputs;
import com.clinicagent.clinic.ed.EdRecords;
import com.clinicagent.clinic.ed.EdRuleService;
import com.clinicagent.clinic.ed.EdService;
import com.clinicagent.clinic.ed.EdSimulator;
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

/** The AI agent's two roles: advisor during the day (suggestions only) and rule designer after it. Fake model, no cost. */
class EdAgentRolesTest extends PostgresIntegrationTest {

    @Autowired
    TestRestTemplate rest;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    EdAgentLoop loop;
    @Autowired
    EdService ed;
    @Autowired
    EdRuleService rules;

    @AfterEach
    void cleanUp() {
        loop.useForTests(null);
        loop.setActorForTests(false);
        if (ed.status().running()) ed.stop();
        jdbc.update("delete from ed_rule_proposals");
        jdbc.update("delete from ed_agent_calls");
        jdbc.update("delete from ed_runs");
        jdbc.update("delete from ai_actions");
    }

    /** Answers every first message with the given tool calls, then with a closing sentence. */
    static final class Scripted implements EdAgentBrain {
        final List<List<String>> offered = new ArrayList<>();
        final List<String> systems = new ArrayList<>();
        final List<String> userTexts = new ArrayList<>();
        final List<List<ToolOutcome>> results = new ArrayList<>();
        final List<List<ToolCall>> script;
        int opened;

        Scripted(List<List<ToolCall>> script) {
            this.script = script;
        }

        @Override
        public Session open(String system, List<ToolSpec> tools) {
            systems.add(system);
            offered.add(tools.stream().map(ToolSpec::name).toList());
            int[] turn = {0};
            opened++;
            return new Session() {
                @Override
                public Turn send(String userText) {
                    userTexts.add(userText);
                    return next();
                }

                @Override
                public Turn sendResults(List<ToolOutcome> r) {
                    results.add(r);
                    return next();
                }

                private Turn next() {
                    int t = turn[0]++;
                    return t < script.size() ? new Turn("", script.get(t), 1_000, 100) : new Turn("Done.", List.of(), 1_000, 20);
                }
            };
        }
    }

    @Test
    void theAdvisorOnlySuggestsAndNeverChangesTheDay() {
        String manager = login("manager@clinic.local", "manager123");
        JsonNode started = call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", 7, "traffic", 1.8, "diagnostics", "SEQUENTIAL",
                "advisor", "OFF", "autoTick", false, "mirrorDiagnostics", "SMART", "mirrorAdvisor", "AUTO"), JsonNode.class);
        long b = started.path("mirrorRunId").asLong();
        // The model tries to act as well: the advisor is not offered that tool, and the server refuses it anyway.
        Scripted brain = new Scripted(List.of(List.of(
                new EdAgentBrain.ToolCall("s1", "suggest_ed_action", Map.of("suggestion", "Discharges are piling up: 6 wait, the longest 70 min. Consider moving RN-3 there.")),
                new EdAgentBrain.ToolCall("s2", "page_on_call_doctor", Map.of("reason", "doctor queue is long right now")))));
        loop.useForTests(brain);
        JsonNode on = call(manager, HttpMethod.PUT, "/api/ed/agent", Map.of("on", true, "confirmCost", true), JsonNode.class);
        assertThat(on.path("mode").asText()).isEqualTo("ADVISOR");
        assertThat(on.path("actingRunId").asLong()).as("no copy of the day: it advises on the AI-improved day").isEqualTo(b);
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=600", null, JsonNode.class);
        JsonNode status = call(manager, HttpMethod.GET, "/api/ed/status", null, JsonNode.class);
        assertThat(status.path("agentRunId").isNull() || status.path("agentRunId").isMissingNode()).isTrue();

        assertThat(brain.opened).isPositive();
        assertThat(brain.offered).allSatisfy(tools -> assertThat(tools).containsExactly("suggest_ed_action"));
        assertThat(brain.systems.getFirst()).contains("You never act");
        assertThat(brain.results.getFirst()).extracting(EdAgentBrain.ToolOutcome::isError).containsExactly(false, true);
        assertThat(brain.results.getFirst().get(1).content()).contains("the advisor only records suggestions");

        JsonNode events = call(manager, HttpMethod.GET, "/api/ed/runs/" + b + "/events?limit=5000", null, JsonNode.class);
        List<String> agentTypes = new ArrayList<>();
        for (JsonNode e : events) if ("AGENT".equals(e.path("actor").asText())) agentTypes.add(e.path("type").asText());
        // Only suggestions and the notes of its wakes: no action of any kind.
        assertThat(agentTypes).contains("SUGGESTION").isSubsetOf("SUGGESTION", "AGENT_WAKE");

        // The day itself is exactly the rules' day: same as playing it again with no agent at all.
        EdConfig config = ed.config();
        EdSimulator alone = new EdSimulator(config, EdInputs.generate(config, 7, 1.8),
                new EdRecords.Policy(EdRecords.Diagnostics.SMART, EdRecords.AdvisorMode.AUTO));
        alone.advanceTo(600);
        assertThat(ed.view(b).orElseThrow().records().patients()).isEqualTo(alone.records().patients());
    }

    @Test
    void theRuleDesignerProposesOneTestedChangeThatAppliesOnlyOnceApproved() {
        String manager = login("manager@clinic.local", "manager123");
        JsonNode started = call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", 3, "traffic", 1.8, "diagnostics", "SEQUENTIAL",
                "advisor", "OFF", "autoTick", false, "mirrorDiagnostics", "SMART", "mirrorAdvisor", "AUTO"), JsonNode.class);
        long b = started.path("mirrorRunId").asLong();
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=900", null, JsonNode.class);

        // First a value out of range (refused, it may retry once), then a good one.
        Scripted brain = new Scripted(List.of(
                List.of(new EdAgentBrain.ToolCall("p1", "propose_rule_change", Map.of("setting", "pageQueueTrigger", "value", 40,
                        "reason", "doctor queue reached 6 before the first page"))),
                List.of(new EdAgentBrain.ToolCall("p2", "propose_rule_change", Map.of("setting", "pageQueueTrigger", "value", 3,
                        "reason", "doctor queue reached 6 before the first page")))));
        loop.useForTests(brain);
        JsonNode design = call(manager, HttpMethod.POST, "/api/ed/rules/design", Map.of("runId", b), JsonNode.class);
        assertThat(brain.userTexts.getFirst()).contains("Waits by stage").contains("pageQueueTrigger = 4");
        assertThat(brain.results.getFirst().getFirst().content()).contains("between 2 and 8");
        JsonNode proposal = design.path("proposal");
        assertThat(proposal.path("status").asText()).isEqualTo("TESTED");
        assertThat(proposal.path("oldValue").asDouble()).isEqualTo(4);
        assertThat(proposal.path("newValue").asDouble()).isEqualTo(3);
        assertThat(proposal.path("basedOnRun").asLong()).isEqualTo(b);
        assertThat(proposal.path("verdict").asText()).isIn("BETTER", "WORSE", "MIXED", "SAME");
        assertThat(proposal.path("result").path("levels")).hasSize(3);
        assertThat(proposal.path("result").path("summary").asText()).contains("walk-outs");
        // Its model call counts toward the agent's daily cap.
        assertThat(jdbc.queryForObject("select count(*) from ed_agent_calls where trigger like 'rule designer%'", Long.class)).isOne();

        // Not in force until approved; staff cannot approve.
        assertThat(rules.current().pageQueueTrigger()).isEqualTo(4);
        long id = proposal.path("id").asLong();
        String staff = login("staff@clinic.local", "staff123");
        assertThat(exchange(staff, HttpMethod.POST, "/api/ed/rules/proposals/" + id + "/approve", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        call(manager, HttpMethod.POST, "/api/ed/rules/proposals/" + id + "/approve", null, JsonNode.class);
        assertThat(rules.current().pageQueueTrigger()).isEqualTo(3);
        JsonNode view = call(manager, HttpMethod.GET, "/api/ed/rules", null, JsonNode.class);
        for (JsonNode r : view.path("rules")) {
            if (r.path("key").asText().equals("pageQueueTrigger")) {
                assertThat(r.path("value").asDouble()).isEqualTo(3);
                assertThat(r.path("defaultValue").asDouble()).isEqualTo(4);
            }
        }
        // A day started now plays with the approved rules, and stores them so it replays the same.
        ed.stop();
        JsonNode next = call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", 3, "traffic", 1.8, "diagnostics", "SMART",
                "advisor", "AUTO", "autoTick", false), JsonNode.class);
        assertThat(jdbc.queryForObject("select rules->>'pageQueueTrigger' from ed_runs where id = ?", String.class,
                next.path("runId").asLong())).isEqualTo("3.0");
        // Approving twice, or undoing: undo brings the default back.
        assertThat(exchange(manager, HttpMethod.POST, "/api/ed/rules/proposals/" + id + "/approve", null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        call(manager, HttpMethod.POST, "/api/ed/rules/proposals/" + id + "/undo", null, JsonNode.class);
        assertThat(rules.current().pageQueueTrigger()).isEqualTo(4);
    }

    @Test
    void aManagerCanProposeByHandAndBadValuesAreRefused() {
        String manager = login("manager@clinic.local", "manager123");
        assertThat(exchange(manager, HttpMethod.POST, "/api/ed/rules/proposals",
                Map.of("setting", "xrayQueueTrigger", "value", 9, "why", "try a much later X-ray room")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(manager, HttpMethod.POST, "/api/ed/rules/proposals",
                Map.of("setting", "xrayQueueTrigger", "value", 3, "why", "the same value as now")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(exchange(manager, HttpMethod.POST, "/api/ed/rules/proposals",
                Map.of("setting", "noSuchRule", "value", 3, "why", "a rule that does not exist")).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        JsonNode p = call(manager, HttpMethod.POST, "/api/ed/rules/proposals",
                Map.of("setting", "dischargeFirst", "value", 1, "why", "discharges were the longest nursing queue"), JsonNode.class);
        assertThat(p.path("proposedBy").asText()).isEqualTo("manager@clinic.local");
        assertThat(p.path("result").path("days").asInt()).isEqualTo(EdRuleService.DAYS);
        call(manager, HttpMethod.POST, "/api/ed/rules/proposals/" + p.path("id").asLong() + "/reject", null, JsonNode.class);
        assertThat(rules.current().dischargeFirst()).isFalse();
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
        assertThat(r.getStatusCode().is2xxSuccessful()).as(url + " → " + r.getStatusCode() + " " + r.getBody()).isTrue();
        return r.getBody();
    }
}
