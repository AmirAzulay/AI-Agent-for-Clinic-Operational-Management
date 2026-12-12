package com.clinicagent.clinic.simulation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Puts the clinic back in its initial state before a run: no patients, rooms, doctors and stock as
 * seeded, every department NORMAL, open alerts resolved. Then applies the scenario. History
 * (snapshots, AI decisions) is kept.
 */
@Service
public class ClinicResetService {

    private final JdbcTemplate jdbc;

    public ClinicResetService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void reset(SimulationScenario scenario) {
        reset();
        applyScenario(scenario);
    }

    /** Back to the initial state: a regular clinic, no scenario applied. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void reset() {
        jdbc.update("delete from patients");
        jdbc.update("update treatment_rooms set status = initial_status");
        jdbc.update("update doctors set available = initially_available");
        jdbc.update("update medications set stock = initial_stock");
        jdbc.update("update departments set status = 'NORMAL', status_override = null, status_override_until = null");
        jdbc.update("update restock_requests set status = 'FULFILLED', fulfilled_at = now() where status = 'OPEN'");
        jdbc.update("update alerts set active = false, resolved_at = now() where active");
    }

    /**
     * The scenario's own conditions, applied to the clinic as it is now: after a regular warm-up
     * this is the moment the scenario begins. Stock only ever drops here, never rises.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void applyScenario(SimulationScenario scenario) {
        if (scenario.oneDoctorOffPerDepartment()) {
            jdbc.update("""
                    update doctors set available = false
                    where id in (select min(id) from doctors group by department_id)
                    """);
        }
        if (scenario.lowMedicationStock()) {
            jdbc.update("update medications set stock = least(stock, threshold + 5)");
        }
    }
}
