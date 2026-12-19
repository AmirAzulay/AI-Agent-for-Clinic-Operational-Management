package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdRecords.EventRecord;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Two stored (or live) runs side by side. With the same seed, traffic and configuration both runs
 * have exactly the same patients, so every difference comes from the policy or from the actions
 * taken during the run (manager, agent, advisor). Built from the same per-patient journeys as the
 * run summary, so the numbers agree with the other views.
 */
public final class EdRunPair {

    private EdRunPair() {
    }

    /** One measure for both runs. Difference is B − A; lowerIsBetter says which way is an improvement (null: neither). */
    public record Measure(String label, Double a, Double b, Double difference, Boolean lowerIsBetter, String unit) {
    }

    public record StageDiff(String stage, String label, String area, int patientsA, int patientsB,
                            Double averageWaitA, Double averageWaitB, Integer longestWaitA, Integer longestWaitB,
                            int waitingNowA, int waitingNowB) {
    }

    public record PatientDiff(String patientId, int priorityLevel, String outcomeA, String outcomeB,
                              Integer timeInEdA, Integer timeInEdB, boolean stillInEdA, boolean stillInEdB,
                              Integer waitA, Integer waitB, Integer waitDifference,
                              Integer toFirstClinicianA, Integer toFirstClinicianB, boolean differs) {
    }

    public record Action(EdViews.Time at, String type, String actor, String resourceId, String detail) {
    }

    public record Pair(EdService.RunStatus a, EdService.RunStatus b, boolean sameInputs, List<String> differences,
                       List<String> warnings, List<Measure> measures, List<Measure> throughput, List<Measure> resources,
                       List<StageDiff> stages, List<PatientDiff> patients,
                       List<Action> actionsA, List<Action> actionsB, String note) {
    }

    private static final Set<String> ACTION_TYPES = Set.of("ACTION_EXECUTED", "ACTION_REJECTED", "SUGGESTION", "ROUTED", "AGENT_WAKE",
            "SUGGESTION_BLOCKED", "REVIEW_REQUESTED", "RESOURCE_AVAILABLE", "RESOURCE_UNAVAILABLE", "RESOURCE_GOING_OFF");
    /** Not counted as decisions: system notes, the shift schedule, and SMART's routine routing (one per choice). */
    private static final Set<String> NOT_A_DECISION = Set.of("SYSTEM", "SCHEDULE", "SMART_ORDER");

    public static Pair compare(EdConfig config, EdService.RunStatus sa, EdService.RunView va,
                               EdService.RunStatus sb, EdService.RunView vb) {
        EdViews.Summary a = EdViews.summary(config, va.records(), va.nowMinute(), va.clock(), Set.of(), Set.of());
        EdViews.Summary b = EdViews.summary(config, vb.records(), vb.nowMinute(), vb.clock(), Set.of(), Set.of());

        boolean sameInputs = Objects.equals(sa.seed(), sb.seed()) && Objects.equals(sa.traffic(), sb.traffic())
                && Objects.equals(sa.configHash(), sb.configHash());
        List<String> differences = new ArrayList<>();
        if (!Objects.equals(sa.seed(), sb.seed())) differences.add("seed %d vs %d".formatted(sa.seed(), sb.seed()));
        if (!Objects.equals(sa.traffic(), sb.traffic())) differences.add("traffic %s× vs %s×".formatted(sa.traffic(), sb.traffic()));
        if (!Objects.equals(sa.configHash(), sb.configHash())) differences.add("workflow configuration %s vs %s".formatted(sa.configHash(), sb.configHash()));
        if (sa.policy().diagnostics() != sb.policy().diagnostics())
            differences.add("diagnostics %s vs %s".formatted(sa.policy().diagnostics(), sb.policy().diagnostics()));
        if (sa.policy().advisor() != sb.policy().advisor())
            differences.add("advisor %s vs %s".formatted(sa.policy().advisor(), sb.policy().advisor()));

        List<String> warnings = new ArrayList<>();
        if (!sameInputs) {
            warnings.add("The runs do not have the same patients (different seed, traffic or configuration). Totals can be "
                    + "compared only loosely, and patients with the same ID are different people, the per-patient table is hidden.");
        }
        // A run that finished (every patient gone) can end earlier than 24:00 without being unfair.
        if (va.nowMinute() != vb.nowMinute() && !("COMPLETED".equals(sa.status()) && "COMPLETED".equals(sb.status()))) {
            warnings.add("Run #%d is at %s and run #%d at %s. Patients who arrived after the earlier time exist in one run "
                    .formatted(sa.runId(), a.at().clock(), sb.runId(), b.at().clock())
                    + "only, and patients still in the ED have not finished. For a fair result compare runs that both reached 24:00.");
        }

        List<Measure> measures = List.of(
                measure("Patients arrived", a.patients(), b.patients(), null, ""),
                measure("Completed (discharged or admitted)", a.completed(), b.completed(), false, ""),
                measure("Walked out before a clinician", a.walkedOut(), b.walkedOut(), true, ""),
                measure("Still in the ED", a.stillInEd(), b.stillInEd(), true, ""),
                measure("Average time in the ED, completed patients", completedAverage(a), completedAverage(b), true, "min"),
                measure("Average time to first clinician", average(a, EdViews.PatientTotals::arrivalToFirstClinicianMinutes),
                        average(b, EdViews.PatientTotals::arrivalToFirstClinicianMinutes), true, "min"),
                measure("Average time to triage", average(a, EdViews.PatientTotals::arrivalToTriageMinutes),
                        average(b, EdViews.PatientTotals::arrivalToTriageMinutes), true, "min"),
                measure("Total waiting for staff or rooms", a.totalWaitMinutes(), b.totalWaitMinutes(), true, "min"),
                measure("Average waiting per patient", a.averageWaitMinutes(), b.averageWaitMinutes(), true, "min"),
                measure("Total being served", a.totalServiceMinutes(), b.totalServiceMinutes(), null, "min"),
                measure("Total waiting for results or a bed", a.totalResultOrBedMinutes(), b.totalResultOrBedMinutes(), true, "min"),
                measure("Total time in the ED", a.totalTimeInEdMinutes(), b.totalTimeInEdMinutes(), true, "min"));

        Map<String, EdViews.StageTotals> stagesB = new LinkedHashMap<>();
        b.stages().forEach(s -> stagesB.put(s.stage(), s));
        Map<String, EdViews.StageTotals> stagesA = new LinkedHashMap<>();
        a.stages().forEach(s -> stagesA.put(s.stage(), s));
        List<StageDiff> stages = new ArrayList<>();
        for (var e : config.stages().entrySet()) {
            EdViews.StageTotals x = stagesA.get(e.getKey()), y = stagesB.get(e.getKey());
            if (x == null && y == null) continue;
            boolean delay = e.getValue().kind().name().equals("DELAY");
            stages.add(new StageDiff(e.getKey(), e.getValue().label(), e.getValue().area(),
                    x == null ? 0 : x.patients(), y == null ? 0 : y.patients(),
                    delay || x == null ? null : x.averageWaitMinutes(), delay || y == null ? null : y.averageWaitMinutes(),
                    delay || x == null ? null : x.longestWaitMinutes(), delay || y == null ? null : y.longestWaitMinutes(),
                    x == null ? 0 : x.waitingNow(), y == null ? 0 : y.waitingNow()));
        }

        List<PatientDiff> patients = new ArrayList<>();
        if (sameInputs) {
            Map<String, EdViews.PatientTotals> rowsA = new LinkedHashMap<>(), rowsB = new LinkedHashMap<>();
            a.rows().forEach(r -> rowsA.put(r.patientId(), r));
            b.rows().forEach(r -> rowsB.put(r.patientId(), r));
            Set<String> ids = new LinkedHashSet<>(rowsA.keySet());
            ids.addAll(rowsB.keySet());
            for (String id : ids.stream().sorted().toList()) {
                EdViews.PatientTotals x = rowsA.get(id), y = rowsB.get(id);
                EdViews.PatientTotals any = x != null ? x : y;
                Integer waitA = x == null ? null : x.waitMinutes(), waitB = y == null ? null : y.waitMinutes();
                boolean differs = x == null || y == null || !x.outcome().equals(y.outcome())
                        || x.timeInEdMinutes() != y.timeInEdMinutes() || x.waitMinutes() != y.waitMinutes();
                patients.add(new PatientDiff(id, any.priorityLevel(), x == null ? null : x.outcome(), y == null ? null : y.outcome(),
                        x == null ? null : x.timeInEdMinutes(), y == null ? null : y.timeInEdMinutes(),
                        x != null && x.stillInEd(), y != null && y.stillInEd(), waitA, waitB,
                        waitA == null || waitB == null ? null : waitB - waitA,
                        x == null ? null : x.arrivalToFirstClinicianMinutes(), y == null ? null : y.arrivalToFirstClinicianMinutes(),
                        differs));
            }
        }

        return new Pair(sa, sb, sameInputs, differences, warnings, measures, throughput(va, vb), resources(config, va, vb, a, b),
                stages, patients, actions(va), actions(vb),
                "Difference is run B minus run A. Synthetic patients, simulated minutes. With the same seed, traffic and "
                        + "configuration both runs start from identical patients, so the differences come from the settings "
                        + "and from the actions taken during the run.");
    }

    /** Patients completed (discharged or transferred) by each 4-hour mark, and how many were still in the ED then. */
    static List<Measure> throughput(EdService.RunView va, EdService.RunView vb) {
        List<Measure> out = new ArrayList<>();
        int end = Math.min(va.nowMinute(), vb.nowMinute());
        for (int mark = 240; mark <= end; mark += 240) {
            int m = mark;
            out.add(measure("Completed by " + va.clock().apply(m), completedBy(va, m), completedBy(vb, m), false, ""));
            out.add(measure("Still in the ED at " + va.clock().apply(m), inEdAt(va, m), inEdAt(vb, m), true, ""));
        }
        return out;
    }

    private static long completedBy(EdService.RunView v, int minute) {
        return v.records().patients().stream().filter(p -> p.departedMinute() != null && p.departedMinute() <= minute
                && (p.outcome() == EdRecords.Outcome.DISCHARGED || p.outcome() == EdRecords.Outcome.ADMITTED)).count();
    }

    private static long inEdAt(EdService.RunView v, int minute) {
        return v.records().patients().stream().filter(p -> p.arrivalMinute() <= minute
                && (p.departedMinute() == null || p.departedMinute() > minute)).count();
    }

    /**
     * Staff and rooms used: hours on duty (available, from the shift changes and availability actions
     * in the run), hours busy with a patient, and the busy share, per role; then per completed patient.
     */
    static List<Measure> resources(EdConfig config, EdService.RunView va, EdService.RunView vb,
                                   EdViews.Summary sa, EdViews.Summary sb) {
        Map<String, double[]> dutyA = duty(config, va), dutyB = duty(config, vb);
        Map<String, Double> busyA = busy(config, va), busyB = busy(config, vb);
        List<Measure> out = new ArrayList<>();
        double totalDutyA = 0, totalDutyB = 0, totalBusyA = 0, totalBusyB = 0;
        for (String role : config.staff().stream().map(EdConfig.Staff::role).distinct().toList()) {
            double da = dutyA.get(role)[0], db = dutyB.get(role)[0];
            double ba = busyA.getOrDefault(role, 0.0), bb = busyB.getOrDefault(role, 0.0);
            totalDutyA += da; totalDutyB += db; totalBusyA += ba; totalBusyB += bb;
            out.add(measure(role + "s: hours on duty", hours(da), hours(db), true, "h"));
            out.add(measure(role + "s: hours busy with patients", hours(ba), hours(bb), null, "h"));
            out.add(measure(role + "s: busy share of duty", percent(ba, da), percent(bb, db), null, "%"));
        }
        out.add(measure("All staff: hours on duty", hours(totalDutyA), hours(totalDutyB), true, "h"));
        out.add(measure("All staff: busy share of duty", percent(totalBusyA, totalDutyA), percent(totalBusyB, totalDutyB), null, "%"));
        out.add(measure("Staff hours on duty per completed patient", perPatient(totalDutyA, sa.completed()),
                perPatient(totalDutyB, sb.completed()), true, "h"));
        for (String type : config.stations().stream().map(EdConfig.Station::type).distinct().toList()) {
            String label = config.stations().stream().filter(st -> st.type().equals(type)).findFirst().orElseThrow().name()
                    .replaceAll(" ?\\d+.*$", "");
            out.add(measure(label + "s: hours open", hours(dutyA.get(type)[0]), hours(dutyB.get(type)[0]), true, "h"));
        }
        return out;
    }

    /** Minutes available per staff role and per station type, replaying the run's availability events. */
    private static Map<String, double[]> duty(EdConfig config, EdService.RunView v) {
        Map<String, String> groupOf = new LinkedHashMap<>();
        Map<String, Integer> since = new LinkedHashMap<>();
        config.staff().forEach(st -> { groupOf.put(st.id(), st.role()); since.put(st.id(), st.isOnCall() ? null : 0); });
        config.stations().forEach(st -> { groupOf.put(st.id(), st.type()); since.put(st.id(), st.initiallyOpen() ? 0 : null); });
        Map<String, double[]> minutes = new LinkedHashMap<>();
        groupOf.values().forEach(g -> minutes.putIfAbsent(g, new double[1]));
        int end = v.nowMinute();
        for (EventRecord e : v.records().events()) {
            if (e.resourceId() == null || !groupOf.containsKey(e.resourceId())) continue;
            String id = e.resourceId();
            boolean on = e.type().equals("RESOURCE_AVAILABLE") || (e.type().equals("ACTION_EXECUTED") && e.detail() != null
                    && e.detail().startsWith("Opened"));
            boolean off = e.type().equals("RESOURCE_UNAVAILABLE");
            if (on && since.get(id) == null) since.put(id, e.minute());
            if (off && since.get(id) != null) {
                minutes.get(groupOf.get(id))[0] += e.minute() - since.get(id);
                since.put(id, null);
            }
        }
        since.forEach((id, from) -> { if (from != null) minutes.get(groupOf.get(id))[0] += Math.max(0, end - from); });
        return minutes;
    }

    private static Map<String, Double> busy(EdConfig config, EdService.RunView v) {
        Map<String, String> roleOf = new LinkedHashMap<>();
        config.staff().forEach(st -> roleOf.put(st.id(), st.role()));
        Map<String, Double> out = new LinkedHashMap<>();
        for (EdRecords.StageRecord st : v.records().stages()) {
            if (st.staffId() == null || st.startedMinute() == null) continue;
            int to = st.endedMinute() != null ? st.endedMinute() : v.nowMinute();
            out.merge(roleOf.get(st.staffId()), (double) (to - st.startedMinute()), Double::sum);
        }
        return out;
    }

    private static double hours(double minutes) {
        return Math.round(minutes / 6.0) / 10.0;
    }

    private static Double percent(double part, double whole) {
        return whole <= 0 ? null : (double) Math.round(part * 100 / whole);
    }

    private static Double perPatient(double minutes, int patients) {
        return patients == 0 ? null : Math.round(minutes / 60.0 / patients * 100) / 100.0;
    }

    private static List<Action> actions(EdService.RunView v) {
        return v.records().events().stream()
                .filter(e -> ACTION_TYPES.contains(e.type()) && e.actor() != null && !NOT_A_DECISION.contains(e.actor()))
                .map((EventRecord e) -> new Action(new EdViews.Time(e.minute(), v.clock().apply(e.minute())), e.type(),
                        e.actor(), e.resourceId(), e.detail()))
                .toList();
    }

    private static Measure measure(String label, Number a, Number b, Boolean lowerIsBetter, String unit) {
        Double x = a == null ? null : a.doubleValue(), y = b == null ? null : b.doubleValue();
        Double d = x == null || y == null ? null : Math.round((y - x) * 10) / 10.0;
        return new Measure(label, x, y, d, lowerIsBetter, unit);
    }

    private static Double completedAverage(EdViews.Summary s) {
        return s.rows().stream().filter(r -> r.outcome().equals("DISCHARGED") || r.outcome().equals("ADMITTED"))
                .mapToInt(EdViews.PatientTotals::timeInEdMinutes).average().stream()
                .mapToObj(v -> Math.round(v * 10) / 10.0).findFirst().orElse(null);
    }

    private static Double average(EdViews.Summary s, Function<EdViews.PatientTotals, Integer> f) {
        return s.rows().stream().map(f).filter(Objects::nonNull).mapToInt(Integer::intValue).average().stream()
                .mapToObj(v -> Math.round(v * 10) / 10.0).findFirst().orElse(null);
    }
}
