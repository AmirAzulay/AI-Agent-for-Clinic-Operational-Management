package com.clinicagent.clinic.simulation;

import com.clinicagent.clinic.PostgresIntegrationTest;
import com.clinicagent.clinic.auth.AuthController.LoginRequest;
import com.clinicagent.clinic.auth.AuthController.LoginResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Simulation and history over HTTP, including who may do what. */
class SimulationApiTest extends PostgresIntegrationTest {

    @Autowired
    TestRestTemplate rest;

    @Autowired
    SimulationEngine engine;

    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        SimulationEngineTest.cleanSimulationData(engine, jdbc);
    }

    private HttpEntity<Object> as(String email, String password, Object body) {
        String token = rest.postForEntity("/api/auth/login", new LoginRequest(email, password), LoginResponse.class)
                .getBody().token();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return new HttpEntity<>(body, headers);
    }

    private HttpEntity<Object> manager(Object body) {
        return as("manager@clinic.local", "manager123", body);
    }

    private HttpEntity<Object> staff() {
        return as("staff@clinic.local", "staff123", null);
    }

    @Test
    void theManagerStartsStepsAndStopsARun() {
        ResponseEntity<SimulationController.SimulationStatus> started = rest.exchange("/api/simulation/start",
                HttpMethod.POST, manager(Map.of("scenario", "NORMAL", "seed", 5, "autoTick", false, "trafficMultiplier", 1.8, "startClock", "08:00")),
                SimulationController.SimulationStatus.class);
        assertThat(started.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(started.getBody().running()).isTrue();
        assertThat(started.getBody().scenario()).isEqualTo("NORMAL");
        assertThat(started.getBody().trafficMultiplier()).isEqualTo(1.8);
        assertThat(started.getBody().simClock()).isEqualTo("08:00");

        ResponseEntity<List<TickService.TickResult>> stepped = rest.exchange("/api/simulation/step?ticks=90",
                HttpMethod.POST, manager(null), new ParameterizedTypeReference<>() {});
        assertThat(stepped.getBody()).hasSize(90);

        SimulationController.SimulationStatus status = rest.exchange("/api/simulation/status", HttpMethod.GET,
                staff(), SimulationController.SimulationStatus.class).getBody();
        assertThat(status.tick()).as("120 warm-up ticks, then 90").isEqualTo(210);
        assertThat(status.simClock()).isEqualTo("09:30");

        ResponseEntity<SimulationController.SimulationStatus> stopped = rest.exchange("/api/simulation/stop",
                HttpMethod.POST, manager(null), SimulationController.SimulationStatus.class);
        assertThat(stopped.getBody().running()).isFalse();
        assertThat(stopped.getBody().stopReason()).hasToString("STOPPED");
    }

    @Test
    void onlyTheManagerControlsTheSimulation() {
        assertThat(rest.exchange("/api/simulation/start", HttpMethod.POST, staff(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rest.exchange("/api/simulation/stop", HttpMethod.POST, staff(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rest.exchange("/api/simulation/step", HttpMethod.POST, staff(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(rest.getForEntity("/api/simulation/status", String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void conflictsAndBadInputAreRejected() {
        assertThat(rest.exchange("/api/simulation/stop", HttpMethod.POST, manager(null), String.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(rest.exchange("/api/simulation/start", HttpMethod.POST,
                manager(Map.of("tickIntervalSeconds", 0)), String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        rest.exchange("/api/simulation/start", HttpMethod.POST, manager(Map.of("autoTick", false, "startClock", "08:00")), String.class);
        assertThat(rest.exchange("/api/simulation/start", HttpMethod.POST, manager(null), String.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void theManagerChangesTrafficAndTriggersAMassCasualtyEventWhileTheRunGoes() {
        assertThat(rest.exchange("/api/simulation/traffic", HttpMethod.PUT, manager(Map.of("multiplier", 2.5)), String.class)
                .getStatusCode()).as("no run yet").isEqualTo(HttpStatus.CONFLICT);
        rest.exchange("/api/simulation/start", HttpMethod.POST, manager(Map.of("scenario", "WAR", "seed", 3, "autoTick", false, "startClock", "08:00")), String.class);

        SimulationController.SimulationStatus changed = rest.exchange("/api/simulation/traffic", HttpMethod.PUT,
                manager(Map.of("multiplier", 2.5)), SimulationController.SimulationStatus.class).getBody();
        assertThat(changed.trafficMultiplier()).isEqualTo(2.5);
        assertThat(rest.exchange("/api/simulation/traffic", HttpMethod.PUT, manager(Map.of("multiplier", 6.5)), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.exchange("/api/simulation/traffic", HttpMethod.PUT,
                as("staff@clinic.local", "staff123", Map.of("multiplier", 2.0)), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        rest.exchange("/api/simulation/step?ticks=30", HttpMethod.POST, manager(null), String.class);
        SimulationController.SimulationStatus surge = rest.exchange("/api/simulation/mass-casualty", HttpMethod.POST,
                manager(null), SimulationController.SimulationStatus.class).getBody();
        assertThat(surge.massCasualty()).isNotNull();
        assertThat(surge.massCasualty().manual()).isTrue();
        assertThat(surge.massCasualty().startedClock()).isEqualTo("08:30");
        assertThat(surge.massCasualty().endsClock()).isEqualTo("11:00");   // 15 ramp + 90 hold + 45 ease
    }

    @Test
    void byDefaultTheClockStartsAtTheRealTimeAndRunsAtRealSpeedUntilTheManagerChangesIt() {
        SimulationController.SimulationStatus started = rest.exchange("/api/simulation/start", HttpMethod.POST,
                manager(Map.of("autoTick", false)), SimulationController.SimulationStatus.class).getBody();
        java.time.LocalTime realNow = java.time.LocalTime.now(ClinicModel.ZONE);
        java.time.LocalTime simClock = java.time.LocalTime.parse(started.simClock());
        assertThat(Math.abs(java.time.Duration.between(simClock, realNow.withSecond(0).withNano(0)).toMinutes()) % (24 * 60 - 1))
                .as("simulated clock vs the real time in Israel").isLessThanOrEqualTo(1);
        assertThat(started.speed()).isEqualTo(1.0);
        assertThat(started.tick()).as("two simulated hours played before the start").isEqualTo(120);
        assertThat(jdbc.queryForObject("select count(*) from patients", Integer.class)).as("patients already there").isPositive();

        SimulationController.SimulationStatus faster = rest.exchange("/api/simulation/speed", HttpMethod.PUT,
                manager(Map.of("speed", 6)), SimulationController.SimulationStatus.class).getBody();
        assertThat(faster.speed()).isEqualTo(6.0);
        assertThat(rest.exchange("/api/simulation/speed", HttpMethod.PUT, manager(Map.of("speed", 61)), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.exchange("/api/simulation/speed", HttpMethod.PUT,
                as("staff@clinic.local", "staff123", Map.of("speed", 2)), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void aRunWarmsUpAsARegularDayAndItsScenarioBeginsWhenItBecomesVisible() {
        rest.exchange("/api/simulation/start", HttpMethod.POST,
                manager(Map.of("scenario", "STAFF_SHORTAGE", "seed", 8, "autoTick", false, "startClock", "08:00")), String.class);
        Integer warmUpWithAllDoctors = jdbc.queryForObject("""
                select count(*) from patients where doctor_id in (select min(id) from doctors group by department_id)""", Integer.class);
        assertThat(warmUpWithAllDoctors).as("the doctors sent home later still treated patients in the warm-up").isPositive();
        assertThat(jdbc.queryForObject("select count(*) from doctors where not available", Integer.class)).isEqualTo(4);
        rest.exchange("/api/simulation/stop", HttpMethod.POST, manager(null), String.class);

        rest.exchange("/api/simulation/start", HttpMethod.POST,
                manager(Map.of("scenario", "MEDICATION_SHORTAGE", "seed", 8, "autoTick", false, "startClock", "08:00")), String.class);
        assertThat(jdbc.queryForObject("select count(*) from medications where stock > threshold + 5", Integer.class)).isZero();
    }

    @Test
    void historyServesSnapshotsAndTrendsForTheLatestRun() {
        rest.exchange("/api/simulation/start", HttpMethod.POST,
                manager(Map.of("seed", 11, "autoTick", false, "startClock", "08:00")), String.class);
        rest.exchange("/api/simulation/step?ticks=60", HttpMethod.POST, manager(null), String.class);

        Map<String, Object> series = rest.exchange("/api/history/snapshots?lastMinutes=30", HttpMethod.GET, staff(),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        List<?> departments = (List<?>) series.get("departments");
        List<?> medications = (List<?>) series.get("medications");
        assertThat(departments).hasSize(7 * 4);   // ticks 30, 35, …, 60 for 4 departments
        assertThat(medications).hasSize(7 * 8);

        Map<String, Object> trends = rest.exchange("/api/history/trends?minutes=15", HttpMethod.GET, staff(),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat((List<?>) trends.get("departments")).hasSize(4);
        assertThat((List<?>) trends.get("medications")).hasSize(8);
    }

    @Test
    @SuppressWarnings("unchecked")
    void theActivityFeedMatchesThePatientsTable() {
        rest.exchange("/api/simulation/start", HttpMethod.POST, manager(Map.of("seed", 21, "autoTick", false, "trafficMultiplier", 1.8, "startClock", "08:00")), String.class);
        rest.exchange("/api/simulation/step?ticks=180", HttpMethod.POST, manager(null), String.class);

        Map<String, Object> activity = rest.exchange("/api/clinic/activity?minutes=1440&limit=10", HttpMethod.GET, staff(),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        Map<String, Integer> total = (Map<String, Integer>) activity.get("total");
        List<Map<String, Object>> events = (List<Map<String, Object>>) activity.get("events");

        int count = jdbc.queryForObject("select count(*) from patients", Integer.class);
        assertThat(total.get("arrived")).isEqualTo(count).isPositive();
        assertThat(total.get("treated")).isEqualTo(jdbc.queryForObject("select count(*) from patients where status = 'DONE'", Integer.class));
        assertThat(total.get("walkedOut")).isEqualTo(jdbc.queryForObject("select count(*) from patients where status = 'LEFT'", Integer.class)).isPositive();
        assertThat(events).hasSize(10);
        assertThat(activity.get("simClock")).isEqualTo("11:00");
        assertThat((List<?>) activity.get("departments")).hasSize(4);
    }

    @Test
    void theActivityFeedIsEmptyBeforeAnyRunAndNeedsALogin() {
        assertThat(rest.getForEntity("/api/clinic/activity", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        Map<String, Object> activity = rest.exchange("/api/clinic/activity", HttpMethod.GET, staff(),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        assertThat(activity.get("runId")).isNull();
        assertThat((List<?>) activity.get("events")).isEmpty();
    }

    @Test
    void theClinicViewUsesTheSimulatedClock() {
        rest.exchange("/api/simulation/start", HttpMethod.POST, manager(Map.of("seed", 11, "autoTick", false, "startClock", "08:00")), String.class);
        rest.exchange("/api/simulation/step?ticks=120", HttpMethod.POST, manager(null), String.class);

        Map<String, Object> status = rest.exchange("/api/simulation/status", HttpMethod.GET, staff(),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
        Map<String, Object> state = rest.exchange("/api/clinic/state", HttpMethod.GET, staff(),
                new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();

        assertThat(state.get("generatedAt")).isEqualTo(status.get("simNow"));
    }
}
