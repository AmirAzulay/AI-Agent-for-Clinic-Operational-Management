package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdRecords.EventRecord;
import com.clinicagent.clinic.ed.EdRecords.Outcome;
import com.clinicagent.clinic.ed.EdRecords.PatientRecord;
import com.clinicagent.clinic.ed.EdRecords.RunRecords;
import com.clinicagent.clinic.ed.EdRecords.StageRecord;
import com.clinicagent.clinic.ed.EdRecords.StageStatus;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

/**
 * What the dashboard shows, built from {@link RunRecords} only, so a live run and a finished run
 * from the database look the same. No predictions: the next step is shown only when the route has
 * revealed it, and no ETA is ever invented.
 */
public final class EdViews {

    private EdViews() {
    }

    /** A simulated time: minutes since the start of the day and the clock time. */
    public record Time(int minute, String clock) {
    }

    // ------------------------------------------------------------------ patient journey

    public record JourneyStage(String stage, String label, String area, String kind, String status,
                               List<String> prerequisites, Time readyAt, Time startedAt, Time endedAt,
                               Integer waitMinutes, Integer serviceMinutes, String staffId, String stationId,
                               String delayReason, String staffName, String stationName) {
    }

    /** Time a patient spent in one area: waiting for it, being served, and waiting for results or a bed. */
    public record AreaTime(String area, int waitMinutes, int serviceMinutes, int resultOrBedMinutes, int stages) {
    }

    public record NextStep(boolean known, List<String> stages, String note) {
    }

    public record Journey(String patientId, int priorityLevel, String pathway, String pathwayLabel, String outcome,
                          Time arrivedAt, Time triageStartedAt, Time firstClinicianAt, Time departedAt,
                          Integer arrivalToTriageMinutes, Integer arrivalToFirstClinicianMinutes,
                          Integer lengthOfStayMinutes, Integer minutesInEdSoFar, String currentStage,
                          List<JourneyStage> stages, List<AreaTime> byArea, int totalWaitMinutes,
                          int totalServiceMinutes, int totalResultOrBedMinutes, NextStep next,
                          List<EventRecord> events, String note) {
    }

    public static Optional<Journey> journey(EdConfig config, RunRecords records, String patientId, int nowMinute,
                                            IntFunction<String> clock) {
        PatientRecord p = records.patients().stream().filter(x -> x.patientId().equalsIgnoreCase(patientId)).findFirst().orElse(null);
        if (p == null) return Optional.empty();
        List<StageRecord> rows = records.stages().stream().filter(s -> s.patientId().equals(p.patientId()))
                .sorted(Comparator.comparingInt((StageRecord s) -> s.startedMinute() == null ? Integer.MAX_VALUE : s.startedMinute())
                        .thenComparingInt(StageRecord::order))
                .toList();
        int end = p.departedMinute() != null ? p.departedMinute() : nowMinute;

        List<JourneyStage> stages = new ArrayList<>();
        Map<String, int[]> areas = new LinkedHashMap<>();
        int wait = 0, service = 0, delay = 0;
        for (StageRecord s : rows) {
            EdConfig.StageDef def = config.stage(s.stage());
            boolean isDelay = def.kind() == EdConfig.Kind.DELAY;
            // A stage still waiting at the end counts its wait so far.
            Integer waited = s.waitMinutes() != null ? s.waitMinutes()
                    : s.readyMinute() != null && s.startedMinute() == null ? end - s.readyMinute() : null;
            Integer served = s.serviceMinutes() != null ? s.serviceMinutes()
                    : s.startedMinute() != null && s.status() == StageStatus.IN_SERVICE ? end - s.startedMinute() : null;
            int[] a = areas.computeIfAbsent(def.area(), k -> new int[4]);
            a[3]++;
            if (!isDelay && waited != null) { a[0] += waited; wait += waited; }
            if (!isDelay && served != null) { a[1] += served; service += served; }
            if (isDelay && served != null) { a[2] += served; delay += served; }
            stages.add(new JourneyStage(s.stage(), def.label(), def.area(), def.kind().name(), s.status().name(),
                    s.prerequisites(), time(s.readyMinute(), clock), time(s.startedMinute(), clock),
                    time(s.endedMinute(), clock), isDelay ? null : waited, served, s.staffId(), s.stationId(),
                    s.delayReason(), config.who(s.staffId()), config.who(s.stationId())));
        }
        List<AreaTime> byArea = areas.entrySet().stream()
                .map(e -> new AreaTime(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2], e.getValue()[3])).toList();
        String current = rows.stream().filter(s -> s.status() == StageStatus.IN_SERVICE || s.status() == StageStatus.WAITING)
                .map(s -> config.stage(s.stage()).label() + (s.status() == StageStatus.WAITING ? " (waiting)" : ""))
                .collect(Collectors.joining(", "));
        EdConfig.Pathway pathway = config.pathways().get(p.pathway());
        List<EventRecord> events = records.events().stream().filter(e -> p.patientId().equals(e.patientId())).toList();
        return Optional.of(new Journey(p.patientId(), p.level(), p.routeRevealed() ? p.pathway() : null,
                p.routeRevealed() ? pathway.label() : "Not decided yet", p.outcome().name(),
                time(p.arrivalMinute(), clock), time(p.triageStartMinute(), clock), time(p.firstClinicianMinute(), clock),
                time(p.departedMinute(), clock), diff(p.triageStartMinute(), p.arrivalMinute()),
                diff(p.firstClinicianMinute(), p.arrivalMinute()), p.completed() ? p.lengthOfStay() : null,
                end - p.arrivalMinute(), current.isEmpty() ? null : current, stages, byArea, wait, service, delay,
                next(config, p, rows), events,
                "Waits and services of parallel stages can overlap, so the stage totals can add up to more than the "
                        + "time in the ED. All times are simulated; the patient and every value are synthetic."));
    }

    private static NextStep next(EdConfig config, PatientRecord p, List<StageRecord> rows) {
        if (p.outcome() != Outcome.IN_PROGRESS) {
            return new NextStep(true, List.of(), switch (p.outcome()) {
                case DISCHARGED -> "Journey complete: discharged.";
                case ADMITTED -> "Journey complete: transferred to inpatient care.";
                case WALKED_OUT -> "Left before seeing a clinician (walkout). Not a completed visit.";
                default -> "";
            });
        }
        List<String> eligible = rows.stream().filter(s -> s.status() == StageStatus.PENDING)
                .map(s -> config.stage(s.stage()).label() + " (after " + s.prerequisites().stream()
                        .map(g -> config.stage(g).label()).collect(Collectors.joining(" and ")) + ")")
                .toList();
        if (!p.routeRevealed()) {
            Set<String> possible = new LinkedHashSet<>();
            config.pathways().values().forEach(pw -> pw.steps().stream()
                    .filter(st -> isFirstReveal(pw, st))
                    .forEach(st -> possible.add(config.stage(st.stage()).label())));
            return new NextStep(false, eligible, "The route after the first clinician assessment is not known yet. "
                    + "Possible next stages: " + String.join(", ", possible) + ". No time estimate is given.");
        }
        EdConfig.Pathway pathway = config.pathways().get(p.pathway());
        boolean dispositionPending = pathway.steps().stream().anyMatch(st -> st.when() != null)
                && rows.stream().noneMatch(s -> pathway.steps().stream().anyMatch(st -> st.when() != null && st.stage().equals(s.stage())));
        String note = dispositionPending
                ? "Discharge or transfer to inpatient care is decided at reassessment; not known yet. No time estimate is given."
                : eligible.isEmpty() ? "Current stage in progress; no further stage is known yet." : "Next stages start when their gates are met and staff are free.";
        return new NextStep(!dispositionPending, eligible, note);
    }

    /** A step revealed at the first decision point of its route (the end of the first clinician assessment). */
    private static boolean isFirstReveal(EdConfig.Pathway pathway, EdConfig.Step step) {
        String firstTrigger = pathway.steps().stream().map(EdConfig.Step::revealAt)
                .filter(r -> !EdConfig.ARRIVAL.equals(r)).findFirst().orElse(null);
        return step.revealAt().equals(firstTrigger) && step.prerequisites().contains(firstTrigger);
    }

    // ------------------------------------------------------------------ patient list

    public record PatientRow(String patientId, int priorityLevel, String outcome, Time arrivedAt, String currentStage,
                             Integer minutesInEd, Integer lengthOfStayMinutes) {
    }

    // ------------------------------------------------------------------ run summary

    /** One patient's totals in the run summary, in simulated minutes. */
    public record PatientTotals(String patientId, int priorityLevel, String outcome, Time arrivedAt, Time departedAt,
                                int timeInEdMinutes, boolean stillInEd, int waitMinutes, int serviceMinutes,
                                int resultOrBedMinutes, Integer arrivalToTriageMinutes,
                                Integer arrivalToFirstClinicianMinutes, String currentStage) {
    }

    /** One stage over the selected patients: how many reached it, total and average wait and service. */
    public record StageTotals(String stage, String label, String area, String kind, int patients,
                              int totalWaitMinutes, Double averageWaitMinutes, Integer longestWaitMinutes,
                              int totalServiceMinutes, Double averageServiceMinutes, int waitingNow) {
    }

    public record AreaTotals(String area, int patients, int waitMinutes, int serviceMinutes, int resultOrBedMinutes) {
    }

    public record Summary(Time at, int patients, int completed, int walkedOut, int stillInEd, int totalTimeInEdMinutes,
                          int totalWaitMinutes, int totalServiceMinutes, int totalResultOrBedMinutes,
                          Double averageTimeInEdMinutes, Double averageWaitMinutes, Double averageServiceMinutes,
                          List<PatientTotals> rows, List<StageTotals> stages, List<AreaTotals> areas, String note) {
    }

    /**
     * Totals over the patients of a run that match the filters, built from the same per-patient
     * journeys as the journey view, so the two always agree. Empty filters mean all.
     */
    public static Summary summary(EdConfig config, RunRecords records, int nowMinute, IntFunction<String> clock,
                                  Set<Integer> levels, Set<String> outcomes) {
        List<Journey> journeys = records.patients().stream()
                .filter(p -> levels.isEmpty() || levels.contains(p.level()))
                .filter(p -> outcomes.isEmpty() || outcomes.contains(p.outcome().name()))
                .map(p -> journey(config, records, p.patientId(), nowMinute, clock).orElseThrow())
                .toList();
        List<PatientTotals> rows = journeys.stream().map(j -> new PatientTotals(j.patientId(), j.priorityLevel(), j.outcome(),
                j.arrivedAt(), j.departedAt(), j.lengthOfStayMinutes() != null ? j.lengthOfStayMinutes() : j.minutesInEdSoFar(),
                j.departedAt() == null, j.totalWaitMinutes(), j.totalServiceMinutes(), j.totalResultOrBedMinutes(),
                j.arrivalToTriageMinutes(), j.arrivalToFirstClinicianMinutes(), j.currentStage())).toList();

        List<StageTotals> stages = new ArrayList<>();
        for (var e : config.stages().entrySet()) {
            List<JourneyStage> at = journeys.stream().flatMap(j -> j.stages().stream())
                    .filter(st -> st.stage().equals(e.getKey()) && st.readyAt() != null).toList();
            if (at.isEmpty()) continue;
            List<Integer> waits = at.stream().map(JourneyStage::waitMinutes).filter(w -> w != null).toList();
            List<Integer> services = at.stream().map(JourneyStage::serviceMinutes).filter(v -> v != null).toList();
            int waitingNow = (int) at.stream().filter(st -> "WAITING".equals(st.status())).count();
            stages.add(new StageTotals(e.getKey(), e.getValue().label(), e.getValue().area(), e.getValue().kind().name(),
                    at.size(), sum(waits), avg(waits), waits.stream().max(Integer::compare).orElse(null),
                    sum(services), avg(services), waitingNow));
        }

        Map<String, int[]> byArea = new LinkedHashMap<>();
        for (Journey j : journeys) {
            Set<String> reached = j.stages().stream().filter(st -> st.readyAt() != null).map(JourneyStage::area)
                    .collect(Collectors.toSet());
            for (AreaTime a : j.byArea()) {
                if (!reached.contains(a.area())) continue; // routed there but not arrived yet
                int[] t = byArea.computeIfAbsent(a.area(), k -> new int[4]);
                t[0]++;
                t[1] += a.waitMinutes();
                t[2] += a.serviceMinutes();
                t[3] += a.resultOrBedMinutes();
            }
        }
        List<AreaTotals> areas = byArea.entrySet().stream()
                .map(e -> new AreaTotals(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2], e.getValue()[3])).toList();

        List<Integer> inEd = rows.stream().map(PatientTotals::timeInEdMinutes).toList();
        List<Integer> waits = rows.stream().map(PatientTotals::waitMinutes).toList();
        List<Integer> services = rows.stream().map(PatientTotals::serviceMinutes).toList();
        int completed = (int) rows.stream().filter(r -> r.outcome().equals("DISCHARGED") || r.outcome().equals("ADMITTED")).count();
        int walked = (int) rows.stream().filter(r -> r.outcome().equals("WALKED_OUT")).count();
        return new Summary(time(nowMinute, clock), rows.size(), completed, walked, rows.size() - completed - walked,
                sum(inEd), sum(waits), sum(services), rows.stream().mapToInt(PatientTotals::resultOrBedMinutes).sum(),
                avg(inEd), avg(waits), avg(services), rows, stages, areas,
                "Simulated minutes, synthetic patients. Time in the ED counts patients still in the ED up to now and "
                        + "walkouts up to when they left. Waits and services of parallel stages can overlap, so per-patient "
                        + "parts can add up to more than the time in the ED.");
    }

    private static int sum(List<Integer> values) {
        return values.stream().mapToInt(Integer::intValue).sum();
    }

    private static Double avg(List<Integer> values) {
        return values.isEmpty() ? null : Math.round(values.stream().mapToInt(Integer::intValue).average().orElse(0) * 10) / 10.0;
    }

    public static List<PatientRow> patients(EdConfig config, RunRecords records, int nowMinute, String query,
                                            IntFunction<String> clock) {
        Map<String, String> current = new LinkedHashMap<>();
        for (StageRecord s : records.stages()) {
            if (s.status() == StageStatus.IN_SERVICE || s.status() == StageStatus.WAITING) {
                current.merge(s.patientId(), config.stage(s.stage()).label() + (s.status() == StageStatus.WAITING ? " (waiting)" : ""),
                        (a, b) -> a + ", " + b);
            }
        }
        String q = query == null ? "" : query.strip().toUpperCase();
        return records.patients().stream()
                .filter(p -> q.isEmpty() || p.patientId().toUpperCase().contains(q) || p.outcome().name().contains(q))
                .map(p -> new PatientRow(p.patientId(), p.level(), p.outcome().name(), time(p.arrivalMinute(), clock),
                        current.get(p.patientId()),
                        (p.departedMinute() != null ? p.departedMinute() : nowMinute) - p.arrivalMinute(),
                        p.completed() ? p.lengthOfStay() : null))
                .toList();
    }

    // ------------------------------------------------------------------ live flow

    public record StageFlow(String stage, String label, String area, String kind, int waiting, int inProgress,
                            Integer oldestWaitMinutes, Double averageWaitMinutes, String mainReason) {
    }

    /**
     * One staff member or station. name is the full display name, role the group it is shown under,
     * busyPatient / busyPatientLevel / busyStageLabel describe the patient in hand.
     */
    public record ResourceFlow(String id, String name, String kind, List<String> qualifications, String type,
                               boolean standby, String state, String busyWith, int utilisationPercent,
                               String role, String busyPatient, Integer busyPatientLevel, String busyStageLabel) {
    }

    private static final Map<String, String> STATION_GROUP = Map.of("EXAM_BAY", "Exam bay", "XRAY_ROOM", "X-ray room");

    public record Bottleneck(String stage, String label, String explanation) {
    }

    public record Flow(Time now, int horizonMinute, boolean finished, EdMetrics.Counts counts, List<StageFlow> stages,
                       List<ResourceFlow> resources, Bottleneck bottleneck, List<String> openExceptions,
                       List<EventRecord> decisions) {
    }

    /** Event types that are decisions, recommendations or exceptions (shown in the flow view). */
    public static final Set<String> DECISION_EVENTS = Set.of("SUGGESTION", "SUGGESTION_BLOCKED", "ACTION_EXECUTED",
            "ACTION_REJECTED", "REVIEW_REQUESTED", "EXCEPTION", "EXCEPTION_CLEARED", "RESOURCE_GOING_OFF",
            "RESOURCE_UNAVAILABLE", "RESOURCE_AVAILABLE", "POLICY_NOTE", "AGENT_WAKE");

    public static Flow flow(EdConfig config, RunRecords records, List<EdSimulator.ResourceView> resources,
                            List<String> openExceptions, int nowMinute, boolean finished, IntFunction<String> clock) {
        Set<String> active = records.patients().stream().filter(p -> p.outcome() == Outcome.IN_PROGRESS)
                .map(PatientRecord::patientId).collect(Collectors.toSet());
        List<StageFlow> stages = new ArrayList<>();
        Bottleneck bottleneck = null;
        double worst = 0;
        for (var e : config.stages().entrySet()) {
            String code = e.getKey();
            EdConfig.StageDef def = e.getValue();
            List<StageRecord> rows = records.stages().stream()
                    .filter(s -> s.stage().equals(code) && active.contains(s.patientId())).toList();
            List<StageRecord> waiting = def.kind() == EdConfig.Kind.SERVICE
                    ? rows.stream().filter(s -> s.status() == StageStatus.WAITING).toList() : List.of();
            int inProgress = (int) rows.stream().filter(s -> s.status() == StageStatus.IN_SERVICE).count();
            List<Integer> waits = waiting.stream().map(s -> nowMinute - s.readyMinute()).toList();
            Integer oldest = waits.stream().max(Integer::compare).orElse(null);
            Double avg = waits.isEmpty() ? null : Math.round(waits.stream().mapToInt(i -> i).average().orElse(0) * 10) / 10.0;
            String reason = waiting.stream().map(StageRecord::delayReason).filter(r -> r != null)
                    .collect(Collectors.groupingBy(r -> r, LinkedHashMap::new, Collectors.counting()))
                    .entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
            stages.add(new StageFlow(code, def.label(), def.area(), def.kind().name(), waiting.size(), inProgress, oldest, avg, reason));
            int load = waits.stream().mapToInt(i -> i).sum();
            if (load > worst) {
                worst = load;
                bottleneck = new Bottleneck(code, def.label(), "%d waiting, longest %d min, %d patient-minutes of waiting%s"
                        .formatted(waiting.size(), oldest, load, reason == null ? "" : ": " + reason));
            }
        }
        int elapsed = Math.max(1, nowMinute);
        Map<String, Integer> levels = records.patients().stream()
                .collect(Collectors.toMap(PatientRecord::patientId, PatientRecord::level, (a, b) -> a));
        Map<String, EdConfig.Staff> staffById = config.staff().stream()
                .collect(Collectors.toMap(EdConfig.Staff::id, s -> s));
        Map<String, EdConfig.Station> stationById = config.stations().stream()
                .collect(Collectors.toMap(EdConfig.Station::id, s -> s));
        List<ResourceFlow> resourceFlows = resources.stream().map(r -> {
            EdConfig.Staff person = staffById.get(r.id());
            EdConfig.Station station = stationById.get(r.id());
            String name = person != null ? person.name() : station != null ? station.name() : r.id();
            String role = person != null ? (person.role() == null ? "Staff" : person.role())
                    : STATION_GROUP.getOrDefault(r.type(), r.type());
            String stageLabel = r.busyStage() == null ? null : config.stage(r.busyStage()).label();
            return new ResourceFlow(r.id(), name, r.staff() ? "STAFF" : "STATION", r.qualifications(), r.type(), r.standby(),
                    !r.available() ? (r.staff() ? "OFF_SHIFT" : "CLOSED") : r.busyPatient() != null ? (r.goingOff() ? "BUSY_THEN_OFF" : "BUSY") : "FREE",
                    r.busyPatient() == null ? null : r.busyPatient() + " · " + stageLabel,
                    (int) Math.round(100.0 * r.busyMinutes() / elapsed),
                    role, r.busyPatient(), r.busyPatient() == null ? null : levels.get(r.busyPatient()), stageLabel);
        }).toList();
        List<EventRecord> decisions = records.events().stream().filter(e -> DECISION_EVENTS.contains(e.type()))
                .sorted(Comparator.comparingInt(EventRecord::minute).reversed()).limit(30).toList();
        return new Flow(new Time(nowMinute, clock.apply(nowMinute)), config.clock().horizonMinutes(), finished,
                EdMetrics.of(config, records, nowMinute).counts(), stages, resourceFlows, bottleneck, openExceptions, decisions);
    }

    private static Time time(Integer minute, IntFunction<String> clock) {
        return minute == null ? null : new Time(minute, clock.apply(minute));
    }

    private static Integer diff(Integer a, Integer b) {
        return a == null || b == null ? null : a - b;
    }
}
