package com.clinicagent.clinic.simulation;

import com.clinicagent.clinic.PostgresIntegrationTest;
import com.clinicagent.clinic.domain.SimulationRun;
import com.clinicagent.clinic.domain.SimulationRunRepository;
import com.clinicagent.clinic.model.StopReason;
import com.clinicagent.clinic.simulation.SimulationEngine.StartRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The engine against a real PostgreSQL, with manual ticks so runs are fast and deterministic. */
public class SimulationEngineTest extends PostgresIntegrationTest {

    @Autowired
    SimulationEngine engine;

    @Autowired
    SimulationRunRepository runs;

    @Autowired
    JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        cleanSimulationData(engine, jdbc);
    }

    /** Stops any run and removes everything simulations wrote, so other test classes see the seeded clinic. */
    public static void cleanSimulationData(SimulationEngine engine, JdbcTemplate jdbc) {
        try {
            engine.stop();
        } catch (ResponseStatusException notRunning) {
            // nothing running
        }
        jdbc.update("delete from ai_actions");
        jdbc.update("delete from ai_scans");
        jdbc.update("delete from alerts");
        jdbc.update("delete from restock_requests");
        jdbc.update("delete from department_snapshots");
        jdbc.update("delete from medication_snapshots");
        jdbc.update("delete from patients");
        jdbc.update("delete from alerts where created_by = 'SYSTEM'");
        jdbc.update("delete from simulation_runs");
        jdbc.update("update treatment_rooms set status = initial_status");
        jdbc.update("update doctors set available = initially_available");
        jdbc.update("update medications set stock = initial_stock");
        jdbc.update("update departments set status = 'NORMAL', status_override = null, status_override_until = null");
    }

    private SimulationRun start(SimulationScenario scenario, long seed) {
        return engine.start(new StartRequest(scenario, seed, null, null, null, false));
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    @Test
    void theSameSeedProducesTheSameRun() {
        String query = """
                select string_agg(concat_ws(',', tick, department_id, status, waiting_count, avg_wait_min,
                                            max_wait_min, rooms_available, left_count), ';' order by tick, department_id)
                from department_snapshots where run_id = ?
                """;
        long first = start(SimulationScenario.NORMAL, 7).getId();
        engine.step(300);
        engine.stop();
        long second = start(SimulationScenario.NORMAL, 7).getId();
        engine.step(300);

        String a = jdbc.queryForObject(query, String.class, first);
        String b = jdbc.queryForObject(query, String.class, second);
        assertThat(a).isNotBlank().isEqualTo(b);
    }

    @Test
    void aNormalDayProducesOverloadsWalkoutsRoomShortagesAndLowStockOnItsOwn() {
        long run = start(SimulationScenario.NORMAL, 42).getId();
        engine.step(1440);

        assertThat(count("select count(*) from department_snapshots where run_id = ? and status <> 'NORMAL'", run))
                .as("snapshots with a department under pressure").isPositive();
        assertThat(count("select count(*) from department_snapshots where run_id = ? and status in ('OVERLOADED', 'CRITICAL')", run))
                .as("overloaded or critical snapshots").isPositive();
        assertThat(count("select count(*) from department_snapshots where run_id = ? and rooms_available = 0", run))
                .as("snapshots with every room taken").isPositive();
        assertThat(count("select count(*) from patients where run_id = ? and status = 'LEFT'", run))
                .as("walkouts").isPositive();
        assertThat(count("select count(*) from medication_snapshots where run_id = ? and stock < threshold", run))
                .as("medication below threshold").isPositive();
    }

    @Test
    void aRunStopsByItselfAfterMaxTicksWithASnapshotEveryFiveMinutes() {
        long run = engine.start(new StartRequest(SimulationScenario.NORMAL, 3L, null, null, 60, false)).getId();

        List<TickService.TickResult> results = engine.step(100);

        assertThat(results).hasSize(60);
        assertThat(results.getLast().runCompleted()).isTrue();
        SimulationRun finished = runs.findById(run).orElseThrow();
        assertThat(finished.isRunning()).isFalse();
        assertThat(finished.getStopReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(finished.getCurrentTick()).isEqualTo(60);
        assertThat(count("select count(distinct tick) from department_snapshots where run_id = ?", run)).isEqualTo(12);
    }

    @Test
    void startingAnotherRunResetsTheClinic() {
        engine.start(new StartRequest(SimulationScenario.NORMAL, 1L, null, null, null, false, 1.8, null, java.time.LocalTime.of(8, 0), false));
        engine.step(120);
        engine.stop();
        assertThat(count("select count(*) from patients")).isPositive();

        long second = start(SimulationScenario.NORMAL, 2).getId();

        assertThat(count("select count(*) from patients")).isZero();
        assertThat(count("select count(*) from treatment_rooms where status <> initial_status")).isZero();
        assertThat(count("select count(*) from medications where stock <> initial_stock")).isZero();
        assertThat(count("select count(*) from departments where status <> 'NORMAL'")).isZero();
        assertThat(runs.findById(second).orElseThrow().getCurrentTick()).isZero();
    }

    @Test
    void scenariosChangeTheStartingConditions() {
        start(SimulationScenario.STAFF_SHORTAGE, 1);
        assertThat(count("select count(*) from doctors where not available")).isEqualTo(4);
        engine.stop();

        start(SimulationScenario.MEDICATION_SHORTAGE, 1);
        assertThat(count("select count(*) from medications where stock <> threshold + 5")).isZero();
    }

    @Test
    void aDisasterOverwhelmsEveryDepartmentWithinTheMorning() {
        long run = start(SimulationScenario.DISASTER, 42).getId();
        assertThat(count("select count(*) from doctors where not available")).isEqualTo(4);
        assertThat(count("select count(*) from medications where stock <> threshold + 5")).isZero();

        engine.step(240);   // 08:00 to 12:00

        // With one patient per doctor, a queue can stop short of its maximum because patients give up first.
        assertThat(count("select count(distinct department_id) from department_snapshots where run_id = ? and status in ('OVERLOADED', 'CRITICAL')", run))
                .as("departments that reached OVERLOADED or CRITICAL").isEqualTo(4);
        assertThat(count("select count(distinct department_id) from department_snapshots where run_id = ? and status = 'CRITICAL'", run))
                .as("departments that reached CRITICAL").isGreaterThanOrEqualTo(3);
        assertThat(count("select count(distinct medication_id) from medication_snapshots where run_id = ? and stock < threshold", run))
                .as("medications that fell below threshold").isPositive();
        int arrived = count("select count(*) from patients where run_id = ?", run);
        int left = count("select count(*) from patients where run_id = ? and status = 'LEFT'", run);
        assertThat(left * 3).as("at least a third walk out").isGreaterThanOrEqualTo(arrived);
    }

    @Test
    void onlyOneRunAtATimeAndStoppingNeedsARunningOne() {
        start(SimulationScenario.NORMAL, 1);
        assertThatThrownBy(() -> start(SimulationScenario.NORMAL, 2))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("already running");

        engine.stop();
        assertThatThrownBy(engine::stop).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> engine.step(1)).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void theTrafficBarChangesArrivalsWhileTheRunGoes() {
        start(SimulationScenario.NORMAL, 9);
        int calm = engine.step(120).stream().mapToInt(TickService.TickResult::arrivals).sum();
        assertThat(engine.setTraffic(5.0)).isEqualTo(5.0);
        int busy = engine.step(120).stream().mapToInt(TickService.TickResult::arrivals).sum();

        assertThat(busy).as("arrivals in the next two hours at 5×").isGreaterThan(calm * 3);
        assertThatThrownBy(() -> engine.setTraffic(7.0)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> engine.setTraffic(0.5)).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void aMassCasualtyEventFloodsEmergencyWithUrgentPatients() {
        long run = start(SimulationScenario.NORMAL, 4).getId();
        engine.step(60);
        int emergencyBefore = count("""
                select count(*) from patients p join departments d on d.id = p.department_id
                where p.run_id = ? and d.name = 'Emergency'""", run);

        MassCasualtyPlan.Event event = engine.triggerMassCasualty();
        assertThat(event.start()).isEqualTo(60);
        assertThat(engine.liveConditions().orElseThrow().massCasualty()).isEqualTo(event);
        engine.step(60);

        int emergencyDuring = count("""
                select count(*) from patients p join departments d on d.id = p.department_id
                where p.run_id = ? and d.name = 'Emergency'""", run) - emergencyBefore;
        int urgentDuring = count("""
                select count(*) from patients p join departments d on d.id = p.department_id
                where p.run_id = ? and d.name = 'Emergency' and p.urgency = 'HIGH'
                  and p.arrived_at >= (select sim_started_at from simulation_runs where id = ?) + interval '60 minutes'""",
                run, run);
        assertThat(emergencyDuring).as("Emergency arrivals in the event's first hour").isGreaterThan(emergencyBefore * 3);
        assertThat(urgentDuring * 4).as("at least a quarter urgent (15 % on a regular day)").isGreaterThanOrEqualTo(emergencyDuring);
    }

    @Test
    void warHasMassCasualtyEventsByItselfAndCovidSendsDoctorsHome() {
        long war = start(SimulationScenario.WAR, 42).getId();
        engine.step(1440);
        assertThat(count("select count(distinct department_id) from department_snapshots where run_id = ? and status = 'CRITICAL'", war))
                .as("departments driven CRITICAL by the day's mass-casualty events").isPositive();
        // the run completes by itself after a simulated day

        start(SimulationScenario.COVID, 42);
        assertThat(count("select count(*) from doctors where not available")).isEqualTo(4);
    }

    @Test
    void theClinicRaisesItsOwnAlertsAndClosesThemWhenTheProblemIsOver() {
        start(SimulationScenario.DISASTER, 42);
        engine.step(240);

        assertThat(count("select count(distinct department_id) from alerts where created_by = 'SYSTEM' and type = 'DEPARTMENT_OVERLOAD'"))
                .as("departments with an overload alert").isEqualTo(4);
        assertThat(count("select count(*) from alerts where created_by = 'SYSTEM' and type = 'MEDICATION_SHORTAGE'"))
                .as("medication alerts").isPositive();
        assertThat(count("select count(*) from alerts where created_by = 'SYSTEM' and type = 'HIGH_WALKOUTS'"))
                .as("walkout alerts").isPositive();
        assertThat(count("""
                select count(*) from (select type, department_id, message from alerts
                where created_by = 'SYSTEM' and active and type <> 'MEDICATION_SHORTAGE'
                group by type, department_id, message having count(*) > 1) d"""))
                .as("one open alert per problem").isZero();

        engine.setTraffic(1.0);
        engine.step(600);   // the evening and night drain the queues
        assertThat(count("select count(*) from alerts where created_by = 'SYSTEM' and type = 'DEPARTMENT_OVERLOAD' and resolved_at is not null"))
                .as("overload alerts closed once departments recovered").isPositive();
    }

    @Test
    void aMassCasualtyEventRaisesAnAlertForItsDuration() {
        start(SimulationScenario.NORMAL, 4);
        engine.step(10);
        engine.triggerMassCasualty();
        engine.step(1);
        assertThat(count("select count(*) from alerts where type = 'MASS_CASUALTY' and active")).isEqualTo(1);
        engine.step(160);
        assertThat(count("select count(*) from alerts where type = 'MASS_CASUALTY' and active")).isZero();
    }
}
