package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdRecords.Outcome;
import com.clinicagent.clinic.ed.EdRecords.PatientRecord;
import com.clinicagent.clinic.ed.EdRecords.RunRecords;
import com.clinicagent.clinic.ed.EdRecords.StageRecord;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * ED measures from a run's records, in simulated minutes, always with their sample size.
 * <ul>
 *   <li>Arrival to triage / first clinician: over patients who reached that milestone.</li>
 *   <li>Length of stay: arrival to physical departure or inpatient transfer, completed visits only.
 *       Walkouts and patients still in the ED are counted separately, never as completed.</li>
 *   <li>Stage wait (ready to start) and service (start to end): over stages that started / ended.
 *       Stages still waiting are reported as a count, not folded into the wait statistic.</li>
 *   <li>A median is shown from {@value #MIN_N_MEDIAN} values and a p90 from {@value #MIN_N_P90};
 *       below that only n is shown. p90 is the nearest-rank percentile.</li>
 * </ul>
 */
public final class EdMetrics {

    public static final int MIN_N_MEDIAN = 5;
    public static final int MIN_N_P90 = 20;

    private EdMetrics() {
    }

    /** n always; median and p90 only when there are enough values (otherwise null). */
    public record Stat(int n, Double median, Double p90, Double mean) {
        public static Stat of(Collection<Integer> values) {
            List<Integer> sorted = values.stream().sorted().toList();
            int n = sorted.size();
            if (n == 0) return new Stat(0, null, null, null);
            double mean = sorted.stream().mapToInt(Integer::intValue).average().orElse(0);
            Double median = n < MIN_N_MEDIAN ? null
                    : n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0;
            Double p90 = n < MIN_N_P90 ? null : (double) sorted.get((int) Math.ceil(0.9 * n) - 1);
            return new Stat(n, median, p90, Math.round(mean * 10) / 10.0);
        }
    }

    public record Counts(int arrived, int completed, int discharged, int admitted, int walkedOut, int inProgress) {
    }

    public record StageStat(String stage, String label, String area, Stat waitMinutes, Stat serviceMinutes, int stillWaiting) {
    }

    /** A synthetic demonstration target: how many patients exceeded it, out of how many it applies to. */
    public record TargetCheck(String name, int syntheticMinutes, int violations, int denominator, String basis) {
    }

    public record RunMetrics(Counts counts, String walkoutRate, Stat arrivalToTriage, Stat arrivalToFirstClinician,
                             Stat lengthOfStay, List<StageStat> stages, List<TargetCheck> targets,
                             double completedPerHour, int observedMinutes) {
    }

    public static RunMetrics of(EdConfig config, RunRecords records, int nowMinute) {
        return of(config, records, nowMinute, p -> true);
    }

    public static RunMetrics of(EdConfig config, RunRecords records, int nowMinute, Predicate<PatientRecord> slice) {
        List<PatientRecord> patients = records.patients().stream().filter(slice).toList();
        Set<String> ids = patients.stream().map(PatientRecord::patientId).collect(Collectors.toSet());
        Counts counts = new Counts(patients.size(),
                (int) patients.stream().filter(PatientRecord::completed).count(),
                count(patients, Outcome.DISCHARGED), count(patients, Outcome.ADMITTED),
                count(patients, Outcome.WALKED_OUT), count(patients, Outcome.IN_PROGRESS));
        Stat triage = Stat.of(patients.stream().filter(p -> p.triageStartMinute() != null)
                .map(p -> p.triageStartMinute() - p.arrivalMinute()).toList());
        Stat clinician = Stat.of(patients.stream().filter(p -> p.firstClinicianMinute() != null)
                .map(p -> p.firstClinicianMinute() - p.arrivalMinute()).toList());
        Stat los = Stat.of(patients.stream().filter(PatientRecord::completed).map(PatientRecord::lengthOfStay).toList());

        List<StageStat> stages = new ArrayList<>();
        config.stages().forEach((code, def) -> {
            List<StageRecord> rows = records.stages().stream()
                    .filter(s -> s.stage().equals(code) && ids.contains(s.patientId())).toList();
            if (rows.isEmpty()) return;
            stages.add(new StageStat(code, def.label(), def.area(),
                    Stat.of(rows.stream().map(StageRecord::waitMinutes).filter(w -> w != null).toList()),
                    Stat.of(rows.stream().map(StageRecord::serviceMinutes).filter(w -> w != null).toList()),
                    (int) rows.stream().filter(s -> s.status() == EdRecords.StageStatus.WAITING).count()));
        });

        List<TargetCheck> targets = config.targets().stream().map(t -> target(t, patients, nowMinute)).toList();
        int observed = Math.max(1, Math.min(nowMinute, config.clock().horizonMinutes()));
        String walkoutRate = patients.isEmpty() ? "0 of 0"
                : "%d of %d (%.1f%%)".formatted(counts.walkedOut(), counts.arrived(), 100.0 * counts.walkedOut() / counts.arrived());
        return new RunMetrics(counts, walkoutRate, triage, clinician, los, stages, targets,
                Math.round(counts.completed() * 600.0 / observed) / 10.0, observed);
    }

    /**
     * A patient counts against a target if they reached the milestone late, or if they had already
     * waited longer than the target without reaching it (walked out, or still waiting at the end).
     * Patients who have not reached it and have not yet waited that long are left out of the
     * denominator: it is not yet known. For length of stay, walkouts are left out: they are not visits.
     */
    static TargetCheck target(EdConfig.Target t, List<PatientRecord> patients, int nowMinute) {
        int violations = 0;
        int denominator = 0;
        for (PatientRecord p : patients) {
            boolean departure = EdConfig.DEPARTURE.equals(t.to());
            if (departure && p.outcome() == Outcome.WALKED_OUT) continue;
            Integer reached = switch (t.to()) {
                case EdConfig.TRIAGE -> p.triageStartMinute();
                case EdConfig.FIRST_CLINICIAN -> p.firstClinicianMinute();
                case EdConfig.DEPARTURE -> p.completed() ? p.departedMinute() : null;
                default -> null;
            };
            if (reached != null) {
                denominator++;
                if (reached - p.arrivalMinute() > t.minutes()) violations++;
                continue;
            }
            int until = p.departedMinute() != null ? p.departedMinute() : nowMinute;
            if (until - p.arrivalMinute() > t.minutes()) {
                denominator++;
                violations++;
            }
        }
        String basis = EdConfig.DEPARTURE.equals(t.to())
                ? "completed visits, plus patients still in the ED past the target; walkouts excluded"
                : "patients who reached the milestone, plus those who waited past the target without reaching it";
        return new TargetCheck(t.name(), t.minutes(), violations, denominator, basis);
    }

    private static int count(List<PatientRecord> patients, Outcome outcome) {
        return (int) patients.stream().filter(p -> p.outcome() == outcome).count();
    }
}
