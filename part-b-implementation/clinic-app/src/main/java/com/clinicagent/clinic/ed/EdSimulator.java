package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdConfig.Kind;
import com.clinicagent.clinic.ed.EdConfig.StageDef;
import com.clinicagent.clinic.ed.EdConfig.Step;
import com.clinicagent.clinic.ed.EdInputs.PatientInput;
import com.clinicagent.clinic.ed.EdRecords.EventRecord;
import com.clinicagent.clinic.ed.EdRecords.Outcome;
import com.clinicagent.clinic.ed.EdRecords.PatientRecord;
import com.clinicagent.clinic.ed.EdRecords.Policy;
import com.clinicagent.clinic.ed.EdRecords.RunRecords;
import com.clinicagent.clinic.ed.EdRecords.StageRecord;
import com.clinicagent.clinic.ed.EdRecords.StageStatus;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A discrete-event simulation of one ED day in whole simulated minutes. Deterministic: given the
 * same config, inputs and policy, and the same actions at the same minutes, it produces exactly
 * the same records. It draws no random numbers; all randomness is in {@link EdInputs}.
 *
 * <p>Rules it enforces, whoever is asking:
 * <ul>
 *   <li>a stage starts only when every prerequisite (gate) of its route is done;</li>
 *   <li>a SERVICE stage needs the patient (who can be in one service at a time), one free, on-shift
 *       person holding the stage's qualification and, if listed, one free open station of its type,
 *       all allocated together or not at all;</li>
 *   <li>stages in a parallel group overlap only under the PARALLEL policy and only if the group
 *       allows it; otherwise branch n waits for branch n-1;</li>
 *   <li>waiting patients are served by synthetic priority level, then by how long the stage has
 *       been ready, then by arrival order; no preemption;</li>
 *   <li>when nobody eligible is available the queue is left intact and an exception is raised.</li>
 * </ul>
 * Not thread-safe; the service that owns a live run serialises access.
 */
public final class EdSimulator {

    public record ActionResult(boolean executed, String message) {
    }

    /** A person or a station, as the flow view shows it. */
    public record ResourceView(String id, String name, boolean staff, List<String> qualifications, String type,
                               boolean standby, boolean available, boolean goingOff, String busyPatient,
                               String busyStage, int busyMinutes) {
    }

    private enum EvType { ARRIVAL, STAGE_END, AVAILABILITY, WALKOUT_DUE, ADVISOR_CHECK }

    private record Ev(int time, long seq, EvType type, PatientInput input, Pat patient, Stg stage, String resource,
                      boolean available, String note) {
    }

    private static final class Res {
        final String id;
        final String name;
        final boolean staff;
        final List<String> qualifications;
        final String type;
        final boolean standby;
        boolean available;
        boolean goingOff;
        Pat busyWith;
        Stg busyStage;
        int busyMinutes;

        Res(String id, String name, boolean staff, List<String> qualifications, String type, boolean standby,
            boolean available) {
            this.id = id;
            this.name = name;
            this.staff = staff;
            this.qualifications = qualifications;
            this.type = type;
            this.standby = standby;
            this.available = available;
        }

        boolean free() {
            return available && busyWith == null;
        }
    }

    private final class Pat {
        final PatientInput in;
        final int index;
        final List<Stg> stages = new ArrayList<>();
        Stg inService;
        Outcome outcome = Outcome.IN_PROGRESS;
        Integer departed;
        Integer triageStart;
        Integer firstClinician;
        boolean walkoutDue;
        boolean routeRevealed;

        Pat(PatientInput in, int index) {
            this.in = in;
            this.index = index;
        }

        EdConfig.Pathway pathway() {
            return config.pathways().get(in.pathway());
        }

        Stg stage(String code) {
            for (Stg s : stages) if (s.code.equals(code)) return s;
            return null;
        }
    }

    private static final class Stg {
        final String code;
        final StageDef def;
        final int order;
        final List<String> prerequisites;
        StageStatus status = StageStatus.PENDING;
        Integer ready;
        Integer started;
        Integer ended;
        String staffId;
        String stationId;
        String delayReason;

        Stg(String code, StageDef def, int order, List<String> prerequisites) {
            this.code = code;
            this.def = def;
            this.order = order;
            this.prerequisites = prerequisites;
        }
    }

    private final EdConfig config;
    private final EdInputs inputs;
    private final Policy policy;
    private final int horizon;
    private final PriorityQueue<Ev> queue = new PriorityQueue<>(Comparator.comparingInt(Ev::time).thenComparingLong(Ev::seq));
    private final Map<String, Res> resources = new LinkedHashMap<>();
    private final List<Pat> patients = new ArrayList<>();
    private final Map<String, Pat> byId = new HashMap<>();
    private final List<EventRecord> log = new ArrayList<>();
    private final Set<String> openExceptions = new LinkedHashSet<>();
    private final Set<String> notedSerialGroups = new LinkedHashSet<>();
    private long seq;
    private int now;
    private boolean advisorDue;
    private boolean advisorEpisode;
    private String lastAdvisorBlock;

    public EdSimulator(EdConfig config, EdInputs inputs, Policy policy) {
        if (!config.hash().equals(inputs.configHash())) {
            throw new IllegalArgumentException("inputs were generated for another config");
        }
        this.config = config;
        this.inputs = inputs;
        this.policy = policy;
        this.horizon = config.clock().horizonMinutes();
        for (EdConfig.Staff s : config.staff()) {
            resources.put(s.id(), new Res(s.id(), s.label(), true, List.copyOf(s.qualifications()), null, false, true));
        }
        for (EdConfig.Station s : config.stations()) {
            resources.put(s.id(), new Res(s.id(), config.who(s.id()), false, List.of(), s.type(), s.isStandby(), s.initiallyOpen()));
        }
        for (PatientInput p : inputs.patients()) {
            push(new Ev(p.arrivalMinute(), 0, EvType.ARRIVAL, p, null, null, null, false, null));
        }
        for (EdConfig.AvailabilityChange c : config.availabilityChanges()) {
            int at = config.minuteOf(c.at());
            if (at >= 0 && at <= horizon) {
                push(new Ev(at, 0, EvType.AVAILABILITY, null, null, null, c.resource(), c.available(), c.note()));
            }
        }
        if (policy.advisor() != EdRecords.AdvisorMode.OFF && config.advisor() != null) {
            for (int t = config.advisor().checkEveryMinutes(); t <= horizon; t += config.advisor().checkEveryMinutes()) {
                push(new Ev(t, 0, EvType.ADVISOR_CHECK, null, null, null, null, false, null));
            }
        }
    }

    // ------------------------------------------------------------------ driving

    /** Plays every event up to and including {@code minute} (at most the horizon). */
    public void advanceTo(int minute) {
        int target = Math.min(minute, horizon);
        while (!queue.isEmpty() && queue.peek().time() <= target) {
            int t = queue.peek().time();
            now = t;
            while (!queue.isEmpty() && queue.peek().time() == t) {
                process(queue.poll());
            }
            settle();
        }
        now = Math.max(now, target);
    }

    /** Plays the whole day up to the horizon. */
    public EdSimulator runToEnd() {
        advanceTo(horizon);
        return this;
    }

    /** True once the horizon is reached or every patient has arrived and left. */
    public boolean finished() {
        if (now >= horizon) return true;
        return patients.size() == inputs.patients().size()
                && patients.stream().allMatch(p -> p.outcome != Outcome.IN_PROGRESS);
    }

    public int now() {
        return now;
    }

    public int horizon() {
        return horizon;
    }

    public Policy policy() {
        return policy;
    }

    public EdInputs inputs() {
        return inputs;
    }

    public EdConfig config() {
        return config;
    }

    // ------------------------------------------------------------------ operational actions

    /**
     * Opens a standby station, if {@link EdActionValidator#openStation} allows it now. A rejected
     * request changes nothing; it is logged with its reason and recorded for staff review.
     */
    public ActionResult openStation(String stationId, String actor, String reason) {
        ActionResult result = openStationNow(stationId, actor, reason);
        if (result.executed()) settle();
        return result;
    }

    /** A person comes on or goes off shift, or a station opens or closes (a manager's operational update). */
    public ActionResult setAvailability(String resourceId, boolean available, String actor, String reason) {
        Optional<String> rejection = EdActionValidator.reason(reason)
                .or(() -> EdActionValidator.setAvailability(!finished(), resources.containsKey(resourceId), resourceId));
        if (rejection.isPresent()) {
            record("ACTION_REJECTED", null, null, resourceId, actor,
                    "set availability of %s rejected: %s".formatted(resourceId, rejection.get()));
            return new ActionResult(false, rejection.get());
        }
        applyAvailability(resources.get(resourceId), available, actor, reason.strip());
        settle();
        return new ActionResult(true, resourceId + (available ? " available" : " unavailable"));
    }

    /** Records a suggestion for staff review. Changes nothing. */
    public ActionResult suggest(String actor, String text) {
        Optional<String> rejection = EdActionValidator.suggestion(text);
        if (rejection.isPresent()) return new ActionResult(false, rejection.get());
        record("SUGGESTION", null, null, null, actor, text.strip());
        return new ActionResult(true, "Suggestion recorded for staff review");
    }

    /** The open-station checks against the state right now, without changing anything. */
    public Optional<String> checkOpenStation(String stationId) {
        Res station = resources.get(stationId);
        boolean exists = station != null && !station.staff;
        String type = exists ? station.type : null;
        String qualification = exists ? config.qualificationFor(type) : null;
        int eligible = qualification == null ? 0 : (int) resources.values().stream()
                .filter(r -> r.staff && r.available && !r.goingOff && r.qualifications.contains(qualification)).count();
        int open = !exists ? 0 : (int) resources.values().stream()
                .filter(r -> !r.staff && type.equals(r.type) && r.available).count();
        int waiting = !exists ? 0 : (int) waitingStages().stream().filter(s -> type.equals(s.stage.def.stationType())).count();
        int trigger = config.advisor() != null && type != null && type.equals(config.advisor().stationType())
                ? config.advisor().queueTrigger() : 1;
        return EdActionValidator.openStation(new EdActionValidator.OpenStationCheck(!finished(), stationId, exists,
                exists && station.standby, exists && station.available, type,
                exists && !config.stagesUsing(type).isEmpty(), qualification, eligible, open, waiting, trigger));
    }

    private ActionResult openStationNow(String stationId, String actor, String reason) {
        Optional<String> rejection = EdActionValidator.reason(reason).or(() -> checkOpenStation(stationId));
        if (rejection.isPresent()) {
            record("ACTION_REJECTED", null, null, stationId, actor,
                    "open %s rejected: %s. Reason given: %s".formatted(stationId, rejection.get(), reason == null ? "" : reason.strip()));
            record("REVIEW_REQUESTED", null, null, stationId, actor,
                    "Not executed; recorded for staff review: open %s (%s)".formatted(stationId, rejection.get()));
            return new ActionResult(false, rejection.get());
        }
        Res station = resources.get(stationId);
        station.available = true;
        record("ACTION_EXECUTED", null, null, stationId, actor, "Opened %s. Reason: %s".formatted(station.name, reason.strip()));
        return new ActionResult(true, "Opened " + station.name);
    }

    // ------------------------------------------------------------------ events

    private void push(Ev ev) {
        queue.add(new Ev(ev.time(), seq++, ev.type(), ev.input(), ev.patient(), ev.stage(), ev.resource(), ev.available(), ev.note()));
    }

    private void process(Ev ev) {
        switch (ev.type()) {
            case ARRIVAL -> arrive(ev.input());
            case STAGE_END -> endStage(ev.patient(), ev.stage());
            case AVAILABILITY -> applyAvailability(resources.get(ev.resource()), ev.available(), "SCHEDULE", ev.note());
            case WALKOUT_DUE -> {
                Pat p = ev.patient();
                if (p.outcome == Outcome.IN_PROGRESS && p.firstClinician == null) p.walkoutDue = true;
            }
            case ADVISOR_CHECK -> advisorDue = true;
        }
    }

    private void arrive(PatientInput in) {
        Pat p = new Pat(in, patients.size());
        patients.add(p);
        byId.put(in.id(), p);
        record("ARRIVED", p.in.id(), null, null, null, "Synthetic priority level " + in.level());
        if (in.patienceMinutes() != null) {
            push(new Ev(in.arrivalMinute() + in.patienceMinutes(), 0, EvType.WALKOUT_DUE, null, p, null, null, false, null));
        }
        reveal(p, EdConfig.ARRIVAL);
        refresh(p);
    }

    private void endStage(Pat p, Stg s) {
        s.status = StageStatus.DONE;
        s.ended = now;
        if (s.def.kind() == Kind.SERVICE) {
            release(s.staffId);
            release(s.stationId);
            p.inService = null;
        }
        reveal(p, s.code);
        if (complete(p)) {
            p.outcome = EdConfig.ADMIT.equals(p.in.disposition()) ? Outcome.ADMITTED : Outcome.DISCHARGED;
            p.departed = now;
            record("DEPARTED", p.in.id(), s.code, null, null, "%s after %d min in the ED".formatted(
                    p.outcome == Outcome.ADMITTED ? "Transferred to inpatient care" : "Discharged", now - p.in.arrivalMinute()));
        } else {
            refresh(p);
        }
    }

    private void release(String resourceId) {
        if (resourceId == null) return;
        Res r = resources.get(resourceId);
        if (r.busyStage != null) r.busyMinutes += now - r.busyStage.started;
        r.busyWith = null;
        r.busyStage = null;
        if (r.goingOff) {
            r.goingOff = false;
            r.available = false;
            record("RESOURCE_UNAVAILABLE", null, null, r.id, "SCHEDULE", r.name + " is now unavailable (finished the patient in hand)");
        }
    }

    private void applyAvailability(Res r, boolean available, String actor, String note) {
        String why = note == null || note.isBlank() ? "" : " (" + note + ")";
        if (available) {
            boolean changed = !r.available || r.goingOff;
            r.available = true;
            r.goingOff = false;
            if (changed) record("RESOURCE_AVAILABLE", null, null, r.id, actor, r.name + " is available" + why);
        } else if (r.busyWith != null) {
            r.goingOff = true;
            record("RESOURCE_GOING_OFF", null, null, r.id, actor,
                    r.name + " goes off after finishing " + r.busyWith.in.id() + why);
        } else if (r.available) {
            r.available = false;
            record("RESOURCE_UNAVAILABLE", null, null, r.id, actor, r.name + " is unavailable" + why);
        }
    }

    // ------------------------------------------------------------------ routes and gates

    /** Adds the route steps that become known when {@code trigger} ends (or at arrival). */
    private void reveal(Pat p, String trigger) {
        List<String> added = new ArrayList<>();
        List<Step> steps = p.pathway().steps();
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            if (!trigger.equals(step.revealAt())) continue;
            if (step.when() != null && !step.when().equals(p.in.disposition())) continue;
            p.stages.add(new Stg(step.stage(), config.stage(step.stage()), i, gates(p.pathway(), step)));
            added.add(step.stage());
        }
        if (!EdConfig.ARRIVAL.equals(trigger) && !added.isEmpty()) {
            p.routeRevealed = true;
            record("ROUTE_DECIDED", p.in.id(), trigger, null, null, "Next: " + String.join(", ", added));
        }
    }

    /** A step's prerequisites, plus the previous branch of its group when the group runs serially. */
    private List<String> gates(EdConfig.Pathway pathway, Step step) {
        List<String> gates = new ArrayList<>(step.prerequisites());
        if (step.group() == null || step.branch() <= 1 || parallel(step.group())) return List.copyOf(gates);
        boolean firstOfBranch = step.prerequisites().stream().noneMatch(g -> pathway.steps().stream()
                .anyMatch(o -> o.stage().equals(g) && step.group().equals(o.group()) && step.branch().equals(o.branch())));
        if (firstOfBranch) {
            pathway.steps().stream()
                    .filter(o -> step.group().equals(o.group()) && o.branch() != null && o.branch() == step.branch() - 1)
                    .forEach(o -> gates.add(o.stage()));
        }
        return List.copyOf(gates);
    }

    private boolean parallel(String group) {
        boolean allowed = config.parallelGroups().get(group).parallelAllowed();
        if (policy.diagnostics() == EdRecords.Diagnostics.PARALLEL && !allowed && notedSerialGroups.add(group)) {
            record("POLICY_NOTE", null, null, null, "SYSTEM",
                    "PARALLEL policy requested but group " + group + " does not allow parallel work; it runs serially");
        }
        return policy.diagnostics() == EdRecords.Diagnostics.PARALLEL && allowed;
    }

    private boolean gatesMet(Pat p, Stg s) {
        for (String gate : s.prerequisites) {
            Stg g = p.stage(gate);
            if (g == null || g.status != StageStatus.DONE) return false;
        }
        return true;
    }

    /** Moves stages whose gates are met into their queue; a DELAY stage starts at once. */
    private void refresh(Pat p) {
        for (Stg s : p.stages) {
            if (s.status != StageStatus.PENDING || !gatesMet(p, s)) continue;
            s.status = StageStatus.WAITING;
            s.ready = now;
            if (s.def.kind() == Kind.DELAY) {
                s.status = StageStatus.IN_SERVICE;
                s.started = now;
                push(new Ev(now + p.in.minutes().get(s.code), 0, EvType.STAGE_END, null, p, s, null, false, null));
            }
        }
    }

    private boolean complete(Pat p) {
        long expected = p.pathway().steps().stream()
                .filter(st -> st.when() == null || st.when().equals(p.in.disposition())).count();
        return p.stages.size() == expected && p.stages.stream().allMatch(s -> s.status == StageStatus.DONE);
    }

    // ------------------------------------------------------------------ scheduling

    private record Candidate(Pat patient, Stg stage) {
    }

    private List<Candidate> waitingStages() {
        List<Candidate> list = new ArrayList<>();
        for (Pat p : patients) {
            if (p.outcome != Outcome.IN_PROGRESS) continue;
            for (Stg s : p.stages) {
                if (s.status == StageStatus.WAITING && s.def.kind() == Kind.SERVICE) list.add(new Candidate(p, s));
            }
        }
        return list;
    }

    private void settle() {
        schedule();
        walkouts();
        if (advisorDue) {
            advisorDue = false;
            if (advisorCheck()) schedule();
        }
        exceptions();
    }

    private void schedule() {
        List<Candidate> candidates = waitingStages();
        candidates.sort(Comparator.comparingInt((Candidate c) -> c.patient.in.level())
                .thenComparingInt(c -> c.stage.ready)
                .thenComparingInt(c -> c.patient.index)
                .thenComparingInt(c -> c.stage.order));
        for (Candidate c : candidates) {
            Pat p = c.patient;
            Stg s = c.stage;
            if (p.inService != null) {
                s.delayReason = "patient is busy with " + p.inService.def.label();
                continue;
            }
            Res person = firstFree(r -> r.staff && r.qualifications.contains(s.def.qualification()));
            Res station = s.def.stationType() == null ? null
                    : firstFree(r -> !r.staff && s.def.stationType().equals(r.type));
            if (person == null || (s.def.stationType() != null && station == null)) {
                s.delayReason = blockedReason(s.def, person == null, s.def.stationType() != null && station == null);
                continue;
            }
            s.status = StageStatus.IN_SERVICE;
            s.started = now;
            s.staffId = person.id;
            person.busyWith = p;
            person.busyStage = s;
            if (station != null) {
                s.stationId = station.id;
                station.busyWith = p;
                station.busyStage = s;
            }
            p.inService = s;
            int minutes = p.in.minutes().get(s.code);
            if (EdConfig.TRIAGE.equals(s.def.milestone()) && p.triageStart == null) p.triageStart = now;
            if (EdConfig.FIRST_CLINICIAN.equals(s.def.milestone()) && p.firstClinician == null) p.firstClinician = now;
            push(new Ev(now + minutes, 0, EvType.STAGE_END, null, p, s, null, false, null));
        }
    }

    private Res firstFree(java.util.function.Predicate<Res> eligible) {
        for (Res r : resources.values()) {
            if (eligible.test(r) && r.free()) return r;
        }
        return null;
    }

    private String blockedReason(StageDef def, boolean noPerson, boolean noStation) {
        List<String> reasons = new ArrayList<>();
        if (noPerson) {
            List<Res> eligible = resources.values().stream()
                    .filter(r -> r.staff && r.qualifications.contains(def.qualification())).toList();
            List<Res> onShift = eligible.stream().filter(r -> r.available).toList();
            if (onShift.isEmpty()) {
                reasons.add("no %s-qualified staff on shift (unavailable: %s); no eligible alternative".formatted(
                        def.qualification(), ids(eligible)));
            } else {
                reasons.add("all %d %s-qualified staff busy: %s".formatted(onShift.size(), def.qualification(),
                        onShift.stream().map(r -> r.name + (r.busyStage == null ? ""
                                        : " with " + r.busyWith.in.id() + " on " + config.stage(r.busyStage.code).label()))
                                .collect(Collectors.joining("; "))));
            }
        }
        if (noStation) {
            List<Res> ofType = resources.values().stream().filter(r -> !r.staff && def.stationType().equals(r.type)).toList();
            List<Res> open = ofType.stream().filter(r -> r.available).toList();
            List<Res> closedStandby = ofType.stream().filter(r -> !r.available && r.standby).toList();
            String standby = closedStandby.isEmpty() ? "" : "; standby " + ids(closedStandby) + " closed";
            reasons.add(open.isEmpty() ? "no %s open%s".formatted(def.stationType(), standby)
                    : "all %d open %s busy: %s%s".formatted(open.size(), def.stationType(), ids(open), standby));
        }
        return String.join("; ", reasons);
    }

    private static String ids(List<Res> list) {
        return list.stream().map(r -> r.name).collect(Collectors.joining(", "));
    }

    private void walkouts() {
        for (Pat p : patients) {
            if (p.outcome != Outcome.IN_PROGRESS || !p.walkoutDue || p.inService != null || p.firstClinician != null) continue;
            p.outcome = Outcome.WALKED_OUT;
            p.departed = now;
            for (Stg s : p.stages) {
                if (s.status != StageStatus.DONE) s.status = StageStatus.CANCELLED;
            }
            record("WALKED_OUT", p.in.id(), null, null, null,
                    "Left after %d min without seeing a clinician (synthetic patience %d min)".formatted(
                            now - p.in.arrivalMinute(), p.in.patienceMinutes()));
        }
    }

    /** Raises an exception when patients wait for something nobody eligible can provide; clears it after. */
    private void exceptions() {
        Map<String, Integer> blocked = new LinkedHashMap<>();
        Map<String, String> messages = new HashMap<>();
        for (Candidate c : waitingStages()) {
            StageDef def = c.stage.def;
            boolean anyPerson = resources.values().stream()
                    .anyMatch(r -> r.staff && r.available && r.qualifications.contains(def.qualification()));
            if (!anyPerson) {
                String key = "STAFF:" + def.qualification();
                blocked.merge(key, 1, Integer::sum);
                messages.put(key, "No %s-qualified staff on shift".formatted(def.qualification()));
            }
            if (def.stationType() != null && resources.values().stream()
                    .noneMatch(r -> !r.staff && r.available && def.stationType().equals(r.type))) {
                String key = "STATION:" + def.stationType();
                blocked.merge(key, 1, Integer::sum);
                messages.put(key, "No %s open".formatted(def.stationType()));
            }
        }
        for (var e : blocked.entrySet()) {
            if (openExceptions.add(e.getKey())) {
                record("EXCEPTION", null, null, null, "SYSTEM", "%s; %d stage(s) waiting. Queue left intact: no eligible alternative."
                        .formatted(messages.get(e.getKey()), e.getValue()));
            }
        }
        for (String key : List.copyOf(openExceptions)) {
            if (!blocked.containsKey(key)) {
                openExceptions.remove(key);
                record("EXCEPTION_CLEARED", null, null, null, "SYSTEM", key.substring(key.indexOf(':') + 1) + " available again");
            }
        }
    }

    /** The deterministic advisor. Returns true if it changed the state. */
    private boolean advisorCheck() {
        EdConfig.Advisor a = config.advisor();
        long waiting = waitingStages().stream().filter(c -> c.stage.code.equals(a.stage())).count();
        // One suggestion per congestion episode: it ends only when the queue has cleared, so a queue
        // hovering around the trigger does not repeat the same suggestion every few minutes.
        if (waiting == 0) {
            advisorEpisode = false;
            lastAdvisorBlock = null;
        }
        if (waiting < a.queueTrigger()) return false;
        if (advisorEpisode) return false;
        Res standby = resources.values().stream()
                .filter(r -> !r.staff && r.standby && !r.available && a.stationType().equals(r.type)).findFirst().orElse(null);
        if (standby == null) return false;
        String why = "%d waiting for %s, at or above the synthetic trigger of %d".formatted(waiting,
                config.stage(a.stage()).label(), a.queueTrigger());
        Optional<String> rejection = checkOpenStation(standby.id);
        if (rejection.isPresent()) {
            if (!rejection.get().equals(lastAdvisorBlock)) {
                lastAdvisorBlock = rejection.get();
                record("SUGGESTION_BLOCKED", null, a.stage(), standby.id, "ADVISOR",
                        "%s, but opening %s is not allowed: %s. Queue left intact.".formatted(why, standby.id, rejection.get()));
            }
            return false;
        }
        advisorEpisode = true;
        if (policy.advisor() == EdRecords.AdvisorMode.SUGGEST) {
            record("SUGGESTION", null, a.stage(), standby.id, "ADVISOR",
                    "Open %s: %s. Backend checks pass now (eligible staff free, adds capacity). Awaiting a manager or the agent."
                            .formatted(standby.id, why));
            return false;
        }
        return openStationNow(standby.id, "ADVISOR", "Synthetic advisor: " + why).executed();
    }

    private void record(String type, String patientId, String stage, String resourceId, String actor, String detail) {
        log.add(new EventRecord(now, type, patientId, stage, resourceId, actor, detail));
    }

    // ------------------------------------------------------------------ views

    public RunRecords records() {
        List<PatientRecord> ps = new ArrayList<>();
        List<StageRecord> ss = new ArrayList<>();
        for (Pat p : patients) {
            ps.add(new PatientRecord(p.in.id(), p.in.level(), p.in.pathway(), p.routeRevealed, p.in.arrivalMinute(),
                    p.triageStart, p.firstClinician, p.departed, p.outcome));
            for (Stg s : p.stages) {
                ss.add(new StageRecord(p.in.id(), s.code, s.order, s.status, s.prerequisites, s.ready, s.started, s.ended,
                        s.staffId, s.stationId, s.delayReason));
            }
        }
        return new RunRecords(List.copyOf(ps), List.copyOf(ss), List.copyOf(log));
    }

    public List<ResourceView> resources() {
        return resources.values().stream().map(r -> new ResourceView(r.id, r.name, r.staff, r.qualifications, r.type,
                r.standby, r.available, r.goingOff, r.busyWith == null ? null : r.busyWith.in.id(),
                r.busyStage == null ? null : r.busyStage.code,
                r.busyMinutes + (r.busyStage == null ? 0 : now - r.busyStage.started))).toList();
    }

    public List<String> openExceptions() {
        return List.copyOf(openExceptions);
    }

    public int arrived() {
        return patients.size();
    }
}
