package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.PostgresIntegrationTest;
import com.clinicagent.clinic.agent.EdToolService;
import com.clinicagent.clinic.agent.ToolResult;
import com.clinicagent.clinic.auth.AuthController.LoginRequest;
import com.clinicagent.clinic.auth.AuthController.LoginResponse;
import com.clinicagent.clinic.auth.StaffAccountController.CreateStaffAccountRequest;
import com.clinicagent.clinic.auth.StaffAccountController.StaffAccountDto;
import com.clinicagent.clinic.auth.StaffAccountController.UpdateStaffAccountRequest;
import com.clinicagent.clinic.model.UserRole;
import com.clinicagent.clinic.simulation.SimulationController;
import com.clinicagent.clinic.simulation.SimulationEngine;
import com.clinicagent.clinic.simulation.SimulationEngineTest;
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
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The ED workflow over HTTP against PostgreSQL, next to the clinic demo. */
class EdApiTest extends PostgresIntegrationTest {

    @Autowired
    TestRestTemplate rest;

    @Autowired
    EdService ed;

    @Autowired
    EdToolService edTools;

    @Autowired
    SimulationEngine clinic;

    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        cleanEdData(ed, jdbc);
        SimulationEngineTest.cleanSimulationData(clinic, jdbc);
    }

    static void cleanEdData(EdService ed, JdbcTemplate jdbc) {
        try {
            ed.stop();
        } catch (ResponseStatusException notRunning) {
            // nothing live
        }
        jdbc.update("delete from ed_runs");
        jdbc.update("delete from ed_comparisons");
    }

    private String token(String email, String password) {
        return rest.postForEntity("/api/auth/login", new LoginRequest(email, password), LoginResponse.class).getBody().token();
    }

    private HttpEntity<Object> with(String token, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return new HttpEntity<>(body, headers);
    }

    private String manager() {
        return token("manager@clinic.local", "manager123");
    }

    private <T> T call(String token, HttpMethod method, String path, Object body, Class<T> type) {
        ResponseEntity<T> response = rest.exchange(path, method, with(token, body), type);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(method + " " + path + " → " + response.getStatusCode()).isTrue();
        return response.getBody();
    }

    private long startRun(String token, long seed, double traffic, String advisor) {
        JsonNode status = call(token, HttpMethod.POST, "/api/ed/runs",
                Map.of("seed", seed, "traffic", traffic, "advisor", advisor, "autoTick", false), JsonNode.class);
        assertThat(status.path("running").asBoolean()).isTrue();
        return status.path("runId").asLong();
    }

    @Test
    void aReviewerStartsAnEdRunFollowsAPatientAndTheJourneyIsStored() {
        String manager = manager();
        long runId = startRun(manager, 1, 1.4, "SUGGEST");
        JsonNode stepped = call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=300", null, JsonNode.class);
        assertThat(stepped.path("now").path("clock").asText()).isEqualTo("13:00");

        String staff = token("staff@clinic.local", "staff123");
        JsonNode flow = call(staff, HttpMethod.GET, "/api/ed/runs/" + runId + "/flow", null, JsonNode.class);
        assertThat(flow.path("stages")).isNotEmpty();
        assertThat(flow.path("resources")).anyMatch(r -> r.path("id").asText().equals("XR-2") && r.path("state").asText().equals("CLOSED"));
        assertThat(flow.path("counts").path("arrived").asInt()).isPositive();

        JsonNode patients = call(staff, HttpMethod.GET, "/api/ed/runs/" + runId + "/patients", null, JsonNode.class);
        String first = patients.get(0).path("patientId").asText();
        assertThat(first).isEqualTo("1");

        JsonNode live = call(staff, HttpMethod.GET, "/api/ed/runs/" + runId + "/patients/" + first, null, JsonNode.class);
        assertThat(live.path("stages")).isNotEmpty();
        assertThat(live.path("stages").get(0).path("stage").asText()).isEqualTo("REGISTRATION");
        assertThat(live.path("byArea")).isNotEmpty();

        call(manager, HttpMethod.POST, "/api/ed/runs/stop", null, JsonNode.class);
        int arrived = flow.path("counts").path("arrived").asInt();
        assertThat(jdbc.queryForObject("select count(*) from ed_patients where run_id = ?", Integer.class, runId)).isEqualTo(arrived);
        assertThat(jdbc.queryForObject("select count(*) from ed_stage_records where run_id = ?", Integer.class, runId)).isPositive();
        assertThat(jdbc.queryForObject("select status from ed_runs where id = ?", String.class, runId)).isEqualTo("STOPPED");

        // The stored journey reads back exactly as it was shown live.
        JsonNode stored = call(staff, HttpMethod.GET, "/api/ed/runs/" + runId + "/patients/" + first, null, JsonNode.class);
        assertThat(stored).isEqualTo(live);

        JsonNode metrics = call(staff, HttpMethod.GET, "/api/ed/runs/" + runId + "/metrics", null, JsonNode.class);
        JsonNode counts = metrics.path("all").path("counts");
        assertThat(counts.path("completed").asInt() + counts.path("walkedOut").asInt() + counts.path("inProgress").asInt())
                .as("every arrival is completed, walked out or still in progress").isEqualTo(counts.path("arrived").asInt());
        assertThat(metrics.path("all").path("lengthOfStay").path("n").asInt()).isEqualTo(counts.path("completed").asInt());
    }

    @Test
    void onlyTheManagerControlsEdRunsAndActions() {
        String staff = token("staff@clinic.local", "staff123");
        String reception = token("reception@clinic.local", "reception123");
        for (String t : List.of(staff, reception)) {
            assertThat(rest.exchange("/api/ed/runs", HttpMethod.POST, with(t, Map.of()), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(rest.exchange("/api/ed/actions/open-station", HttpMethod.POST,
                    with(t, Map.of("stationId", "XR-2", "reason", "trying without the manager role")), String.class).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(rest.exchange("/api/ed/comparisons", HttpMethod.POST, with(t, Map.of()), String.class).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(rest.exchange("/api/ed/actions/route", HttpMethod.POST,
                    with(t, Map.of("patientId", "1", "stage", "IMAGING", "reason", "trying without the manager role")),
                    String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(rest.exchange("/api/ed/runs/restart", HttpMethod.POST, with(t, null), String.class).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(rest.exchange("/api/ed/runs", HttpMethod.DELETE, with(t, null), String.class).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(rest.exchange("/api/ed/status", HttpMethod.GET, with(t, null), String.class).getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(rest.getForEntity("/api/ed/status", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void changedCredentialsNeverKeepTheRightToAct() {
        String manager = manager();
        startRun(manager, 1, 1.4, "OFF");
        String email = "ed-" + UUID.randomUUID() + "@clinic.local";
        StaffAccountDto account = call(manager, HttpMethod.POST, "/api/users",
                new CreateStaffAccountRequest(email, "ED test manager", "secret-pass-1", UserRole.CLINIC_MANAGER), StaffAccountDto.class);
        String token = token(email, "secret-pass-1");
        Map<String, Object> open = Map.of("stationId", "XR-2", "reason", "testing access after a role change");
        assertThat(rest.exchange("/api/ed/actions/open-station", HttpMethod.POST, with(token, open), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        call(manager, HttpMethod.PATCH, "/api/users/" + account.id(), new UpdateStaffAccountRequest(null, UserRole.MEDICAL_STAFF, null, null), String.class);
        assertThat(rest.exchange("/api/ed/actions/open-station", HttpMethod.POST, with(token, open), String.class).getStatusCode())
                .as("same token, role downgraded").isEqualTo(HttpStatus.FORBIDDEN);

        call(manager, HttpMethod.PATCH, "/api/users/" + account.id(), new UpdateStaffAccountRequest(null, UserRole.CLINIC_MANAGER, false, null), String.class);
        assertThat(rest.exchange("/api/ed/actions/open-station", HttpMethod.POST, with(token, open), String.class).getStatusCode())
                .as("same token, account deactivated").isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    /**
     * Seed 1 at 1.4× traffic: by 14:50 at least three patients wait for X-ray. The agent may open
     * the standby room only while a second radiographer is on shift and free to work it.
     */
    @Test
    void theAgentsActionIsCheckedAgainstAvailabilityAndEveryAttemptIsLogged() {
        String manager = manager();
        long runId = startRun(manager, 1, 1.4, "OFF");
        assertThat(edTools.openEdStation("XR-2", "testing before any queue has formed").executed()).isFalse();

        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=410", null, JsonNode.class);
        JsonNode flow = call(manager, HttpMethod.GET, "/api/ed/runs/" + runId + "/flow", null, JsonNode.class);
        JsonNode imaging = null;
        for (JsonNode s : flow.path("stages")) if (s.path("stage").asText().equals("IMAGING")) imaging = s;
        assertThat(imaging.path("waiting").asInt()).as("X-ray queue at 14:50").isGreaterThanOrEqualTo(3);

        JsonNode off = call(manager, HttpMethod.POST, "/api/ed/actions/availability",
                Map.of("resourceId", "RAD-2", "available", false, "reason", "synthetic test: radiographer called away"), JsonNode.class);
        assertThat(off.path("executed").asBoolean()).isTrue();
        ToolResult refused = edTools.openEdStation("XR-2", "X-ray queue of 3+, open the standby room");
        assertThat(refused.executed()).isFalse();
        assertThat(refused.result()).contains("adds no capacity").contains("Recorded for staff review");

        call(manager, HttpMethod.POST, "/api/ed/actions/availability",
                Map.of("resourceId", "RAD-2", "available", true, "reason", "synthetic test: radiographer is back"), JsonNode.class);
        ToolResult opened = edTools.openEdStation("XR-2", "X-ray queue of 3+ and RAD-2 free, open the standby room");
        assertThat(opened.executed()).isTrue();
        assertThat(edTools.suggestEdAction("Consider a second porter for transfers to imaging this afternoon.").executed()).isTrue();

        assertThat(jdbc.queryForList("select executed from ai_actions where tool = 'ED_OPEN_STATION' order by id", Boolean.class))
                .containsExactly(false, false, true);
        assertThat(jdbc.queryForObject("select explanation from ai_actions where tool = 'ED_OPEN_STATION' and executed", String.class))
                .contains("RAD-2 free");
        assertThat(jdbc.queryForObject("select count(*) from ai_actions where tool = 'ED_SUGGEST'", Integer.class)).isEqualTo(1);

        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=60", null, JsonNode.class);
        call(manager, HttpMethod.POST, "/api/ed/runs/stop", null, JsonNode.class);
        assertThat(jdbc.queryForList("select type from ed_events where run_id = ? and actor = 'AGENT' order by id", String.class, runId))
                .containsExactly("ACTION_REJECTED", "REVIEW_REQUESTED", "ACTION_REJECTED", "REVIEW_REQUESTED", "ACTION_EXECUTED", "SUGGESTION");
        assertThat(jdbc.queryForObject("select count(*) from ed_stage_records where run_id = ? and station_id = 'XR-2'", Integer.class, runId))
                .as("patients X-rayed in the opened room").isPositive();
    }

    @Test
    void aRunRestartsFromZeroAndEndedRunsCanBeDeleted() {
        String manager = manager();
        long stored = startRun(manager, 7, 1.0, "OFF");
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=120", null, JsonNode.class);
        call(manager, HttpMethod.POST, "/api/ed/runs/stop", null, JsonNode.class);
        long comparison = call(manager, HttpMethod.POST, "/api/ed/comparisons",
                Map.of("seedCount", 1, "trafficLevels", List.of(1.0)), JsonNode.class).path("id").asLong();

        long first = startRun(manager, 3, 1.4, "SUGGEST");
        JsonNode at = call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=180", null, JsonNode.class);
        assertThat(at.path("now").path("clock").asText()).isEqualTo("11:00");
        JsonNode restarted = call(manager, HttpMethod.POST, "/api/ed/runs/restart", null, JsonNode.class);
        long second = restarted.path("runId").asLong();
        assertThat(second).isNotEqualTo(first);
        assertThat(restarted.path("running").asBoolean()).isTrue();
        assertThat(restarted.path("now").path("clock").asText()).as("back to the start of the day").isEqualTo("08:00");
        assertThat(restarted.path("seed").asLong()).isEqualTo(3);
        assertThat(restarted.path("traffic").asDouble()).isEqualTo(1.4);
        assertThat(jdbc.queryForObject("select count(*) from ed_runs where id = ?", Integer.class, first))
                .as("the thrown-away run leaves nothing behind").isZero();
        assertThat(call(manager, HttpMethod.GET, "/api/ed/runs/" + second + "/patients", null, JsonNode.class)).isEmpty();

        JsonNode deleted = call(manager, HttpMethod.DELETE, "/api/ed/runs", null, JsonNode.class);
        assertThat(deleted.path("runs").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from ed_runs where id = ?", Integer.class, stored)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ed_patients where run_id = ?", Integer.class, stored)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ed_runs where id = ?", Integer.class, second))
                .as("the run going now is kept").isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from ed_runs where comparison_id = ?", Integer.class, comparison))
                .as("comparison runs are kept").isEqualTo(2);
        assertThat(rest.exchange("/api/ed/runs/restart", HttpMethod.POST, with(manager, null), String.class).getStatusCode()
                .is2xxSuccessful()).isTrue();
        call(manager, HttpMethod.POST, "/api/ed/runs/stop", null, JsonNode.class);
        assertThat(rest.exchange("/api/ed/runs/restart", HttpMethod.POST, with(manager, null), String.class).getStatusCode())
                .as("nothing to restart").isEqualTo(HttpStatus.CONFLICT);
    }

    private long fullDay(String manager, long seed, String diagnostics) {
        JsonNode status = call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", seed, "traffic", 1.4,
                "diagnostics", diagnostics, "advisor", "OFF", "autoTick", false), JsonNode.class);
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=1440", null, JsonNode.class);
        return status.path("runId").asLong();
    }

    @Test
    void twoStoredRunsAreComparedSideBySide() {
        String manager = manager();
        long a = fullDay(manager, 5, "SEQUENTIAL");
        long same = fullDay(manager, 5, "SEQUENTIAL");
        long parallel = fullDay(manager, 5, "PARALLEL");
        long otherSeed = fullDay(manager, 6, "SEQUENTIAL");
        String staff = token("staff@clinic.local", "staff123");

        JsonNode identical = call(staff, HttpMethod.GET, "/api/ed/run-pairs?a=" + a + "&b=" + same, null, JsonNode.class);
        assertThat(identical.path("sameInputs").asBoolean()).isTrue();
        assertThat(identical.path("differences")).isEmpty();
        assertThat(identical.path("warnings")).as("both reached 24:00").isEmpty();
        assertThat(identical.path("patients")).isNotEmpty();
        assertThat(identical.path("patients")).as("same seed, same settings, no actions: the same day")
                .allMatch(p -> !p.path("differs").asBoolean());
        assertThat(identical.path("measures")).allMatch(m -> m.path("difference").asDouble() == 0.0);

        JsonNode policy = call(staff, HttpMethod.GET, "/api/ed/run-pairs?a=" + a + "&b=" + parallel, null, JsonNode.class);
        assertThat(policy.path("sameInputs").asBoolean()).isTrue();
        assertThat(policy.path("differences").get(0).asText()).isEqualTo("diagnostics SEQUENTIAL vs PARALLEL");
        assertThat(policy.path("measures").get(0).path("difference").asDouble()).as("same arrivals").isZero();
        assertThat(policy.path("patients")).anyMatch(p -> p.path("differs").asBoolean());
        JsonNode stored = call(staff, HttpMethod.GET, "/api/ed/runs/" + parallel + "/summary", null, JsonNode.class);
        assertThat(policy.path("measures").get(7).path("b").asInt()).as("agrees with the run summary")
                .isEqualTo(stored.path("totalWaitMinutes").asInt());

        JsonNode seeds = call(staff, HttpMethod.GET, "/api/ed/run-pairs?a=" + a + "&b=" + otherSeed, null, JsonNode.class);
        assertThat(seeds.path("sameInputs").asBoolean()).isFalse();
        assertThat(seeds.path("patients")).as("different people behind the same IDs").isEmpty();
        assertThat(seeds.path("warnings")).isNotEmpty();

        assertThat(rest.exchange("/api/ed/run-pairs?a=" + a + "&b=" + a, HttpMethod.GET, with(staff, null), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.exchange("/api/ed/run-pairs?a=" + a + "&b=999999", HttpMethod.GET, with(staff, null), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    /** A patient of the run waiting, right now, for at least two stations of the diagnostics group. */
    private String waitingForLabAndImaging(String token, long runId) {
        for (JsonNode p : call(token, HttpMethod.GET, "/api/ed/runs/" + runId + "/patients", null, JsonNode.class)) {
            if (!p.path("outcome").asText().equals("IN_PROGRESS")) continue;
            JsonNode journey = call(token, HttpMethod.GET, "/api/ed/runs/" + runId + "/patients/" + p.path("patientId").asText(),
                    null, JsonNode.class);
            long ready = 0;
            for (JsonNode st : journey.path("stages")) {
                if (List.of("LAB_DRAW", "TRANSFER_TO_IMAGING", "IMAGING").contains(st.path("stage").asText())
                        && st.path("status").asText().equals("WAITING")) ready++;
            }
            if (ready >= 2) return p.path("patientId").asText();
        }
        return null;
    }

    @Test
    void aMirroredDayPlaysTheSamePatientsSideBySideAndOnlyRunBIsImproved() {
        String manager = manager();
        JsonNode started = call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", 3, "traffic", 1.4, "diagnostics", "SEQUENTIAL",
                "advisor", "OFF", "autoTick", false, "mirrorDiagnostics", "SMART", "mirrorAdvisor", "OFF"), JsonNode.class);
        long a = started.path("runId").asLong(), b = started.path("mirrorRunId").asLong();
        assertThat(b).isPositive().isNotEqualTo(a);
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=300", null, JsonNode.class);

        JsonNode statusB = call(manager, HttpMethod.GET, "/api/ed/runs/" + b, null, JsonNode.class);
        assertThat(statusB.path("mirrorOf").asLong()).isEqualTo(a);
        assertThat(statusB.path("now").path("minute").asInt()).as("B advances with A").isEqualTo(300);
        assertThat(statusB.path("policy").path("diagnostics").asText()).isEqualTo("SMART");

        // Staff availability happens to the department: both runs. Opening a station is an improvement: run B only.
        JsonNode off = call(manager, HttpMethod.POST, "/api/ed/actions/availability",
                Map.of("resourceId", "RN-3", "available", false, "reason", "synthetic test: nurse called away"), JsonNode.class);
        assertThat(off.path("runId").asLong()).isEqualTo(b);
        edTools.openEdStation("XR-2", "testing that the agent acts on run B only");
        assertThat(edTools.getEdState().runId()).isEqualTo(b);

        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=1440", null, JsonNode.class);
        assertThat(jdbc.queryForList("select status from ed_runs where id in (?, ?)", String.class, a, b)).containsOnly("COMPLETED");
        assertThat(jdbc.queryForObject("select count(*) from ed_patients where run_id = ?", Integer.class, a))
                .isEqualTo(jdbc.queryForObject("select count(*) from ed_patients where run_id = ?", Integer.class, b));
        assertThat(jdbc.queryForObject("select count(*) from ed_events where run_id = ? and resource_id = 'RN-3' and actor = 'MANAGER'",
                Integer.class, a)).isPositive();
        assertThat(jdbc.queryForObject("select count(*) from ed_events where run_id = ? and actor = 'AGENT'", Integer.class, a)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ed_events where run_id = ? and actor = 'AGENT'", Integer.class, b)).isPositive();

        JsonNode pair = call(manager, HttpMethod.GET, "/api/ed/run-pairs?a=" + a + "&b=" + b, null, JsonNode.class);
        assertThat(pair.path("sameInputs").asBoolean()).isTrue();
        assertThat(pair.path("throughput").get(0).path("label").asText()).isEqualTo("Completed by 12:00");
        List<String> resourceLabels = new java.util.ArrayList<>();
        pair.path("resources").forEach(m -> resourceLabels.add(m.path("label").asText()));
        assertThat(resourceLabels).contains("Nurses: hours on duty", "All staff: busy share of duty",
                "Staff hours on duty per completed patient", "X-ray rooms: hours open");
        JsonNode nurseDuty = pair.path("resources").get(resourceLabels.indexOf("Nurses: hours on duty"));
        // Same shifts on both days; a nurse called away finishes the patient in hand first, and that patient
        // can differ between the days, so the hours may differ by minutes.
        assertThat(nurseDuty.path("a").asDouble()).as("3 nurses for 16 h, minus the 12:00 break and RN-3 called away")
                .isLessThan(48).isCloseTo(nurseDuty.path("b").asDouble(), org.assertj.core.data.Offset.offset(0.5));
        // The current run in the header is A; deleting A deletes its mirror.
        assertThat(call(manager, HttpMethod.GET, "/api/ed/status", null, JsonNode.class).path("runId").asLong()).isEqualTo(a);
    }

    @Test
    void smartOrderRunsAreStoredAndTheAgentRoutesOnlyThroughTheCheckedTool() {
        String manager = manager();
        JsonNode started = call(manager, HttpMethod.POST, "/api/ed/runs", Map.of("seed", 1, "traffic", 1.8,
                "diagnostics", "SMART", "advisor", "OFF", "autoTick", false), JsonNode.class);
        long runId = started.path("runId").asLong();
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=120", null, JsonNode.class);

        // A patient waiting for both a lab sample and imaging can be routed; only the order changes.
        String routable = null;
        for (int step = 0; step < 120 && routable == null; step++) {
            routable = waitingForLabAndImaging(manager, runId);
            if (routable == null) call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=5", null, JsonNode.class);
        }
        assertThat(routable).as("seed 1 at heavy traffic has a patient waiting for both lab and imaging").isNotNull();
        // Refused: not on the route / not in an any-order group / unknown patient. Each attempt is logged.
        assertThat(edTools.routeEdPatient(routable, "CT_SCAN", "the X-ray queue is long, try a CT").result())
                .contains("not on " + routable + "'s route");
        assertThat(edTools.routeEdPatient(routable, "REASSESSMENT", "reassess first to free the bay").result())
                .contains("not in an any-order group");
        assertThat(edTools.routeEdPatient("9999", "IMAGING", "route an unknown patient").result()).contains("unknown patient");
        ToolResult routed = edTools.routeEdPatient(routable, "LAB_DRAW", "imaging queue is long; take the lab sample first");
        assertThat(routed.executed()).as(routed.result()).isTrue();

        assertThat(jdbc.queryForList("select executed from ai_actions where tool = 'ED_ROUTE_PATIENT' order by id", Boolean.class))
                .containsExactly(false, false, false, true);
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=1440", null, JsonNode.class);
        assertThat(jdbc.queryForObject("select diagnostics_policy from ed_runs where id = ?", String.class, runId)).isEqualTo("SMART");
        assertThat(jdbc.queryForObject("select count(*) from ed_events where run_id = ? and type = 'ROUTED' and actor = 'SMART_ORDER'",
                Integer.class, runId)).as("SMART's own choices are logged").isPositive();
        assertThat(jdbc.queryForObject("select count(*) from ed_events where run_id = ? and actor = 'AGENT' and type = 'ACTION_EXECUTED'"
                + " and patient_id = ?", Integer.class, runId, routable)).isEqualTo(1);
        // Routing changes only the order: both diagnostics branches still ran, nothing was cancelled.
        assertThat(jdbc.queryForList("select stage from ed_stage_records where run_id = ? and patient_id = ? and status = 'DONE'",
                String.class, runId, routable)).as("both branches happened").contains("LAB_DRAW", "LAB_RESULT", "IMAGING", "IMAGING_REPORT");
        assertThat(jdbc.queryForObject("select count(*) from ed_stage_records where run_id = ? and patient_id = ? and status = 'CANCELLED'",
                Integer.class, runId, routable)).as("no stage was dropped").isZero();
    }

    @Test
    void aPairedComparisonRunsBothPoliciesOnIdenticalInputsAndStoresEveryRun() {
        String manager = manager();
        JsonNode stored = call(manager, HttpMethod.POST, "/api/ed/comparisons",
                Map.of("seedCount", 3, "trafficLevels", List.of(1.0)), JsonNode.class);
        JsonNode scenario = stored.path("report").path("scenarios").get(0);
        assertThat(scenario.path("inputsIdentical").asBoolean()).isTrue();
        assertThat(scenario.path("baseline").path("counts").path("arrived").asInt())
                .isEqualTo(scenario.path("candidate").path("counts").path("arrived").asInt());
        assertThat(stored.path("report").path("baseline").path("diagnostics").asText()).isEqualTo("SEQUENTIAL");
        assertThat(stored.path("report").path("candidate").path("diagnostics").asText()).isEqualTo("PARALLEL");
        assertThat(stored.path("runIds")).hasSize(6);
        long id = stored.path("id").asLong();
        assertThat(jdbc.queryForObject("select count(*) from ed_runs where comparison_id = ? and mode = 'BATCH'", Integer.class, id)).isEqualTo(6);
        for (String table : List.of("ed_patients", "ed_stage_records", "ed_events")) {
            assertThat(jdbc.queryForObject("select count(*) from " + table + " t join ed_runs r on r.id = t.run_id where r.comparison_id = ?",
                    Integer.class, id)).as("comparison runs store only a header row, not " + table).isZero();
        }

        // Opening a comparison run replays it from its seed; the replayed runs add up to the report.
        int arrivedBaseline = 0, completedBaseline = 0;
        for (JsonNode runId : stored.path("runIds")) {
            JsonNode run = call(manager, HttpMethod.GET, "/api/ed/runs/" + runId.asLong(), null, JsonNode.class);
            if (!run.path("policy").path("diagnostics").asText().equals("SEQUENTIAL")) continue;
            JsonNode counts = call(manager, HttpMethod.GET, "/api/ed/runs/" + runId.asLong() + "/metrics", null, JsonNode.class)
                    .path("all").path("counts");
            arrivedBaseline += counts.path("arrived").asInt();
            completedBaseline += counts.path("completed").asInt();
        }
        assertThat(arrivedBaseline).isEqualTo(scenario.path("baseline").path("counts").path("arrived").asInt());
        assertThat(completedBaseline).isEqualTo(scenario.path("baseline").path("counts").path("completed").asInt());
        long firstRun = stored.path("runIds").get(0).asLong();
        JsonNode journey = call(manager, HttpMethod.GET, "/api/ed/runs/" + firstRun + "/patients/1", null, JsonNode.class);
        assertThat(journey.path("stages").get(0).path("stage").asText()).isEqualTo("REGISTRATION");
        assertThat(call(manager, HttpMethod.GET, "/api/ed/runs/" + firstRun + "/patients/1", null, JsonNode.class))
                .as("a replay is identical every time").isEqualTo(journey);

        // A run made under another config is refused rather than replayed wrongly.
        jdbc.update("update ed_runs set config_hash = 'other-config' where id = ?", firstRun);
        assertThat(rest.exchange("/api/ed/runs/" + firstRun + "/patients/1", HttpMethod.GET, with(manager, null), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        JsonNode again = call(manager, HttpMethod.POST, "/api/ed/comparisons",
                Map.of("seedCount", 3, "trafficLevels", List.of(1.0)), JsonNode.class);
        assertThat(again.path("report")).as("same seeds and config, same report").isEqualTo(stored.path("report"));
        assertThat(call(manager, HttpMethod.GET, "/api/ed/comparisons/" + id, null, JsonNode.class).path("report"))
                .isEqualTo(stored.path("report"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theAgentReadsHistoryAndWritesFindingsOnlyThroughCheckedTools() {
        String manager = manager();
        long liveRun = startRun(manager, 2, 1.0, "OFF");
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=240", null, JsonNode.class);
        call(manager, HttpMethod.POST, "/api/ed/runs/stop", null, JsonNode.class);
        JsonNode stored = call(manager, HttpMethod.POST, "/api/ed/comparisons",
                Map.of("seedCount", 2, "trafficLevels", List.of(1.0)), JsonNode.class);
        long comparisonId = stored.path("id").asLong();
        long batchRun = stored.path("runIds").get(0).asLong();
        String reportBefore = stored.path("report").toString();

        // Reading.
        ToolResult runs = edTools.listEdRuns(null);
        assertThat(runs.executed()).isTrue();
        assertThat((List<?>) runs.details().get("runs")).as("1 live + 2 seeds × 2 policies").hasSize(5);
        ToolResult metrics = edTools.getEdRunMetrics(liveRun);
        assertThat(metrics.executed()).isTrue();
        assertThat(((EdService.MetricsView) metrics.details().get("metrics")).all().counts().arrived()).isPositive();
        assertThat(edTools.getEdPatientJourney(batchRun, "1").executed()).as("a comparison run is replayed").isTrue();
        assertThat(edTools.getEdComparison(comparisonId).executed()).isTrue();
        assertThat(edTools.getEdRunMetrics(999_999L).result()).contains("no ED run 999999");
        assertThat(edTools.getEdPatientJourney(liveRun, "9999").result()).contains("no patient 9999");

        // Writing: every check, then two valid findings.
        assertThat(edTools.writeEdFinding(null, null, "A finding with no target at all.").result()).contains("exactly one target");
        assertThat(edTools.writeEdFinding(liveRun, comparisonId, "A finding about two things at once.").result()).contains("exactly one target");
        assertThat(edTools.writeEdFinding(999_999L, null, "A finding about a run that does not exist.").result()).contains("no ED run");
        assertThat(edTools.writeEdFinding(liveRun, null, "too short").result()).contains("at least 20");
        ToolResult onComparison = edTools.writeEdFinding(null, comparisonId,
                "Parallel diagnostics shortened completed stays on the with-diagnostics route; walkouts did not fall.");
        ToolResult onRun = edTools.writeEdFinding(liveRun, null,
                "Physicians were the bottleneck from late morning: first assessment had the longest queue.");
        assertThat(onComparison.executed()).isTrue();
        assertThat(onRun.executed()).isTrue();

        // Staff read the findings next to the comparison and the run.
        String staff = token("staff@clinic.local", "staff123");
        JsonNode forComparison = call(staff, HttpMethod.GET, "/api/ed/findings?comparisonId=" + comparisonId, null, JsonNode.class);
        assertThat(forComparison).hasSize(1);
        assertThat(forComparison.get(0).path("author").asText()).isEqualTo("AGENT");
        assertThat(forComparison.get(0).path("text").asText()).startsWith("Parallel diagnostics");
        assertThat(call(staff, HttpMethod.GET, "/api/ed/findings?runId=" + liveRun, null, JsonNode.class)).hasSize(1);

        // Every attempt is logged; nothing about the simulation changed.
        assertThat(jdbc.queryForList("select executed from ai_actions where tool = 'ED_WRITE_FINDING' order by id", Boolean.class))
                .containsExactly(false, false, false, false, true, true);
        assertThat(jdbc.queryForObject("select count(*) from ai_actions where tool = 'ED_READ_HISTORY'", Integer.class)).isEqualTo(6);
        assertThat(call(manager, HttpMethod.GET, "/api/ed/comparisons/" + comparisonId, null, JsonNode.class).path("report").toString())
                .isEqualTo(reportBefore);
    }

    @Test
    void theClinicDemoKeepsWorkingWhileAnEdRunGoes() {
        String manager = manager();
        long edRun = startRun(manager, 4, 1.0, "SUGGEST");
        call(manager, HttpMethod.POST, "/api/simulation/start",
                Map.of("scenario", "NORMAL", "seed", 5, "autoTick", false, "startClock", "08:00", "warmUp", false),
                SimulationController.SimulationStatus.class);
        call(manager, HttpMethod.POST, "/api/simulation/step?ticks=120", null, String.class);
        call(manager, HttpMethod.POST, "/api/ed/runs/step?minutes=120", null, JsonNode.class);

        JsonNode state = call(manager, HttpMethod.GET, "/api/clinic/state", null, JsonNode.class);
        assertThat(state.path("departments")).hasSize(4);
        assertThat(jdbc.queryForObject("select count(*) from patients", Integer.class)).as("clinic patients").isPositive();
        SimulationController.SimulationStatus clinicStatus = call(manager, HttpMethod.GET, "/api/simulation/status", null,
                SimulationController.SimulationStatus.class);
        assertThat(clinicStatus.simClock()).isEqualTo("10:00");
        assertThat(call(manager, HttpMethod.GET, "/api/ed/status", null, JsonNode.class).path("runId").asLong()).isEqualTo(edRun);
        assertThat(jdbc.queryForObject("select count(*) from alerts where message like '%XR-%'", Integer.class))
                .as("ED events stay out of the clinic's alerts").isZero();
    }
}
