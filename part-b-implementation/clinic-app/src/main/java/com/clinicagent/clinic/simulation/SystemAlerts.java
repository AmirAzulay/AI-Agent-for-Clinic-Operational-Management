package com.clinicagent.clinic.simulation;

import com.clinicagent.clinic.domain.Alert;
import com.clinicagent.clinic.domain.AlertRepository;
import com.clinicagent.clinic.domain.Department;
import com.clinicagent.clinic.domain.Medication;
import com.clinicagent.clinic.model.Actor;
import com.clinicagent.clinic.model.AlertSeverity;
import com.clinicagent.clinic.model.DepartmentStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Alerts the clinic raises by itself (created by SYSTEM), with or without the AI agent: a
 * department Overloaded or Critical, a medication below its threshold, a mass-casualty event,
 * a department where many patients walk out. Each problem has at most one open alert; it is
 * updated when the problem gets worse or better and closed when the problem is over. Runs inside
 * the tick's transaction and stamps alerts with simulated time.
 */
@Service
public class SystemAlerts {

    static final String DEPARTMENT_OVERLOAD = "DEPARTMENT_OVERLOAD";
    static final String MEDICATION_SHORTAGE = "MEDICATION_SHORTAGE";
    static final String MASS_CASUALTY = "MASS_CASUALTY";
    static final String HIGH_WALKOUTS = "HIGH_WALKOUTS";

    /** Share of the last hour's arrivals that walked out, at which a department gets an alert. */
    static final double WALKOUT_ALERT_RATE = 0.20;
    /** Arrivals in the last hour below which the walkout share is too noisy to alert on. */
    static final int WALKOUT_MIN_ARRIVALS = 5;

    private final AlertRepository alerts;
    private final JdbcTemplate jdbc;

    public SystemAlerts(AlertRepository alerts, JdbcTemplate jdbc) {
        this.alerts = alerts;
        this.jdbc = jdbc;
    }

    /**
     * @param massCasualtyEnd simulated time the current mass-casualty event ends, or null if none
     * @param checkWalkouts   whether to look at walkouts this tick (they need a query; every few minutes is enough)
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void update(long runId, Instant now, List<Department> departments, Map<Long, Integer> waiting,
                       Map<Long, Double> maxWait, List<Medication> medications, Instant massCasualtyEnd,
                       boolean checkWalkouts) {
        List<Alert> open = alerts.findByActiveTrueAndCreatedByOrderByIdAsc(Actor.SYSTEM);

        for (Department d : departments) {
            DepartmentStatus status = d.getStatus();
            boolean problem = status == DepartmentStatus.OVERLOADED || status == DepartmentStatus.CRITICAL;
            AlertSeverity severity = status == DepartmentStatus.CRITICAL ? AlertSeverity.CRITICAL : AlertSeverity.WARNING;
            String message = "%s is %s: %d waiting, longest wait %d min.".formatted(d.getName(),
                    status == DepartmentStatus.CRITICAL ? "Critical" : "Overloaded",
                    waiting.getOrDefault(d.getId(), 0), Math.round(maxWait.getOrDefault(d.getId(), 0.0)));
            raiseOrClear(runId, open, DEPARTMENT_OVERLOAD, d, null, problem, severity, message, now);
        }

        for (Medication m : medications) {
            boolean low = m.getStock() < m.getThreshold();
            AlertSeverity severity = m.getStock() == 0 ? AlertSeverity.CRITICAL : AlertSeverity.WARNING;
            String message = m.getStock() == 0
                    ? "%s: out of stock (threshold %d).".formatted(m.getName(), m.getThreshold())
                    : "%s: %d left, below its threshold of %d.".formatted(m.getName(), m.getStock(), m.getThreshold());
            raiseOrClear(runId, open, MEDICATION_SHORTAGE, null, m.getName() + ":", low, severity, message, now);
        }

        raiseOrClear(runId, open, MASS_CASUALTY, null, null, massCasualtyEnd != null, AlertSeverity.CRITICAL,
                massCasualtyEnd == null ? "" : "Mass-casualty event: Emergency and Orthopedics flooded with injured "
                        + "patients until about " + ClinicModel.clock(massCasualtyEnd) + ".", now);

        if (checkWalkouts) {
            Map<Long, int[]> lastHour = arrivalsAndWalkouts(runId, now.minus(Duration.ofHours(1)));
            for (Department d : departments) {
                int[] counts = lastHour.getOrDefault(d.getId(), new int[] {0, 0});
                double rate = counts[0] == 0 ? 0 : counts[1] / (double) counts[0];
                boolean high = counts[0] >= WALKOUT_MIN_ARRIVALS && rate >= WALKOUT_ALERT_RATE;
                String message = "%s: %d%% of patients walked out in the last hour (%d of %d).".formatted(
                        d.getName(), Math.round(rate * 100), counts[1], counts[0]);
                raiseOrClear(runId, open, HIGH_WALKOUTS, d, null, high,
                        rate >= 0.4 ? AlertSeverity.CRITICAL : AlertSeverity.WARNING, message, now);
            }
        }
    }

    /**
     * Opens, updates or closes the one alert for a problem. A problem is a type plus a department,
     * or a type plus a message prefix (medications have no column of their own).
     */
    private void raiseOrClear(long runId, List<Alert> open, String type, Department department, String messagePrefix,
                              boolean problem, AlertSeverity severity, String message, Instant now) {
        Optional<Alert> existing = open.stream()
                .filter(a -> a.getType().equals(type))
                .filter(a -> department == null ? a.getDepartment() == null
                        : a.getDepartment() != null && Objects.equals(a.getDepartment().getId(), department.getId()))
                .filter(a -> messagePrefix == null || a.getMessage().startsWith(messagePrefix))
                .findFirst();
        if (problem && existing.isEmpty()) {
            alerts.save(new Alert(runId, now, type, severity, department, message, Actor.SYSTEM));
        } else if (problem) {
            // Reword only when the severity changes, so an alert does not flicker every minute.
            if (existing.get().getSeverity() != severity) existing.get().update(severity, message);
        } else {
            existing.ifPresent(a -> a.resolve(now));
        }
    }

    private Map<Long, int[]> arrivalsAndWalkouts(long runId, Instant since) {
        Map<Long, int[]> result = new HashMap<>();
        jdbc.query("""
                select department_id, count(*), count(*) filter (where status = 'LEFT')
                from patients where run_id = ? and arrived_at >= ? group by department_id
                """, rs -> {
            result.put(rs.getLong(1), new int[] {rs.getInt(2), rs.getInt(3)});
        }, runId, java.sql.Timestamp.from(since));
        return result;
    }
}
