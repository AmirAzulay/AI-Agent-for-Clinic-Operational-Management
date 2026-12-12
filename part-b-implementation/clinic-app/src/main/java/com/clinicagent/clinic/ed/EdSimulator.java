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
 *   <li>stages in a parallel group overlap only under the PARALLEL or SMART policy and only if the
 *       group allows it; otherwise branch n waits for branch n-1;</li>
 *   <li>within such an any-order group, SMART sends a free patient to the free station that is
 *       estimated to finish the whole group earliest, and a routing action may ask for one ready
 *       station first; neither adds, skips or passes a gate, and SMART never leaves a free station
 *       unused to wait for a busy one;</li>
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

    private enum EvType { ARRIVAL, STAGE_END, AVAILABILITY, WALKOUT_DUE, ADVISOR_CHECK, ROUTE_LAPSE }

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
        /** A routing request (manager or agent): this ready stage first, until the given minute. */
        String preferredStage;
        int preferredUntil;
        String preferredBy;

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

    /**
     * Asks that a patient take one ready station of an any-order group first (for at most
     * {@value #ROUTE_HOLD_LIMIT_MINUTES} minutes). It changes only the order among stations the
     * patient must visit anyway; {@link EdActionValidator#route} rejects anything else.
     */
    public ActionResult routePatient(String patientId, String stageCode, String actor, String reason) {
        Pat p = patientId == null ? null : byId.get(patientId.strip());
        Stg s = p == null || stageCode == null ? null : p.stage(stageCode.strip());
        String group = s == null ? null : step(p, s).group();
        int others = s == null || group == null ? 0 : (int) readyInGroup(p, group).stream().filter(x -> x != s).count();
        Optional<String> rejection = EdActionValidator.reason(reason).or(() -> EdActionValidator.route(new EdActionValidator.RouteCheck(
                !finished(), patientId, p != null, p != null && p.outcome == Outcome.IN_PROGRESS, stageCode, s != null,
                s == null ? null : s.status.name(), s != null && s.def.kind() == Kind.SERVICE,
                group == null ? null : config.parallelGroups().get(group).label(), group != null && parallel(group), others)));
        if (rejection.isPresent()) {
            record("ACTION_REJECTED", p == null ? null : p.in.id(), stageCode, null, actor,
                    "route %s to %s rejected: %s".formatted(patientId, stageCode, rejection.get()));
            return new ActionResult(false, rejection.get());
        }
        p.preferredStage = s.code;
        p.preferredUntil = now + ROUTE_HOLD_LIMIT_MINUTES;
        p.preferredBy = actor;
        push(new Ev(p.preferredUntil, 0, EvType.ROUTE_LAPSE, null, p, null, null, false, null));
        record("ACTION_EXECUTED", p.in.id(), s.code, null, actor, "Routed %s: %s first, until %s. Reason: %s".formatted(
                p.in.id(), s.def.label(), clockOf(p.preferredUntil), reason.strip()));
        settle();
        return new ActionResult(true, "%s goes to %s next (request lasts until %s)".formatted(p.in.id(), s.def.label(),
                clockOf(p.preferredUntil)));
    }

    /** Records a suggestion for staff review. Changes nothing. */
    /** A note in the run's timeline about an AI agent wake (what woke it, what it did, what it cost). */
    public void agentNote(String detail) {
        record("AGENT_WAKE", null, null, null, "AGENT", detail);
    }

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
            case ROUTE_LAPSE -> {
                // Nothing to do: the settle after this minute lets the lapsed request go.
            }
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
        boolean overlap = policy.diagnostics() != EdRecords.Diagnostics.SEQUENTIAL;
        if (overlap && !allowed && notedSerialGroups.add(group)) {
            record("POLICY_NOTE", null, null, null, "SYSTEM", policy.diagnostics()
                    + " policy requested but group " + group + " does not allow parallel work; it runs serially");
        }
        return overlap && allowed;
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
        Map<Pat, Decision> decisions = new HashMap<>();
        for (Candidate c : candidates) {
            Pat p = c.patient;
            Stg s = c.stage;
            if (p.inService != null) {
                s.delayReason = "patient is busy with " + p.inService.def.label();
                continue;
            }
            Decision decision = inAnyOrderGroup(p, s) ? decisions.computeIfAbsent(p, this::decide) : NO_DECISION;
            if (decision.stage() != null && decision.stage() != s) {
                s.delayReason = decision.why();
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
            if (decision.stage() == s) routed(p, s, decision);
            int minutes = p.in.minutes().get(s.code);
            if (EdConfig.TRIAGE.equals(s.def.milestone()) && p.triageStart == null) p.triageStart = now;
            if (EdConfig.FIRST_CLINICIAN.equals(s.def.milestone()) && p.firstClinician == null) p.firstClinician = now;
            push(new Ev(now + minutes, 0, EvType.STAGE_END, null, p, s, null, false, null));
        }
    }

    // ------------------------------------------------------------------ order within an any-order group

    /** How long a routing request may hold a patient for one station before it lapses. */
    public static final int ROUTE_HOLD_LIMIT_MINUTES = 30;

    /** A choice among a patient's ready stages in one any-order group; stage null means no choice made. */
    private record Decision(Stg stage, String why, String actor, String detail) {
    }

    private static final Decision NO_DECISION = new Decision(null, null, null, null);

    private Step step(Pat p, Stg s) {
        return p.pathway().steps().get(s.order);
    }

    /** True if the stage belongs to a parallel group that currently runs in any order. */
    private boolean inAnyOrderGroup(Pat p, Stg s) {
        String group = step(p, s).group();
        return group != null && parallel(group);
    }

    /** The patient's ready (WAITING) service stages in the same any-order group as {@code s}. */
    private List<Stg> readyInGroup(Pat p, String group) {
        return p.stages.stream().filter(x -> x.status == StageStatus.WAITING && x.def.kind() == Kind.SERVICE
                && group.equals(step(p, x).group())).toList();
    }

    private boolean canStartNow(StageDef def) {
        return firstFree(r -> r.staff && r.qualifications.contains(def.qualification())) != null
                && (def.stationType() == null || firstFree(r -> !r.staff && def.stationType().equals(r.type)) != null);
    }

    /**
     * Which ready stage of an any-order group a free patient takes next. A routing request wins while
     * it lasts (and may hold the patient for its station); otherwise, under SMART, the patient takes
     * the free station estimated to finish the whole group earliest. No choice is made when fewer than
     * two stages are ready, and SMART never holds a patient while a ready station is free.
     */
    private Decision decide(Pat p) {
        Stg any = p.stages.stream().filter(x -> x.status == StageStatus.WAITING && inAnyOrderGroup(p, x)).findFirst().orElse(null);
        if (any == null) return NO_DECISION;
        List<Stg> ready = readyInGroup(p, step(p, any).group());
        if (p.preferredStage != null) {
            Stg preferred = p.stage(p.preferredStage);
            if (preferred != null && preferred.status == StageStatus.WAITING && now < p.preferredUntil && ready.contains(preferred)) {
                return new Decision(preferred, "routed by %s: %s first (until %s)".formatted(p.preferredBy,
                        preferred.def.label(), clockOf(p.preferredUntil)), p.preferredBy,
                        "%s first, as routed by %s".formatted(preferred.def.label(), p.preferredBy));
            }
            p.preferredStage = null;
        }
        if (policy.diagnostics() != EdRecords.Diagnostics.SMART || ready.size() < 2) return NO_DECISION;
        List<Stg> free = ready.stream().filter(x -> canStartNow(x.def)).toList();
        if (free.size() < 2) return NO_DECISION;
        Stg best = null;
        List<String> estimates = new ArrayList<>();
        double bestScore = Double.MAX_VALUE;
        for (Stg option : free) {
            double finish = estimateGroupFinish(p, option);
            double displaced = displacement(p, option);
            double score = (finish - now) + displaced;
            estimates.add("%s first: done ≈ %s%s".formatted(option.def.label(), clockOf((int) Math.round(finish)),
                    displaced > 0 ? ", and someone waiting for it is pushed back ≈ " + Math.round(displaced) + " min" : ""));
            if (score < bestScore - 1e-9) {
                best = option;
                bestScore = score;
            }
        }
        String detail = "%s first (%s; all free now)".formatted(best.def.label(), String.join("; ", estimates));
        return new Decision(best, "smart order: " + best.def.label() + " first, the group is estimated to finish earlier",
                "SMART_ORDER", detail);
    }

    /**
     * The minutes by which taking {@code option} now pushes back someone already waiting for the
     * same stage: the stage's mean duration if every free server it has would otherwise go to
     * another waiting patient, else zero.
     */
    private double displacement(Pat p, Stg option) {
        StageDef def = option.def;
        long freePeople = resources.values().stream().filter(r -> r.staff && r.free() && r.qualifications.contains(def.qualification())).count();
        long freeServers = def.stationType() == null ? freePeople : Math.min(freePeople,
                resources.values().stream().filter(r -> !r.staff && r.free() && def.stationType().equals(r.type)).count());
        long othersWaiting = waitingStages().stream()
                .filter(c -> c.patient != p && c.patient.inService == null && c.stage.code.equals(option.code)).count();
        return othersWaiting >= freeServers ? mean(def) : 0;
    }

    /** Logs a choice when the chosen stage starts. */
    private void routed(Pat p, Stg s, Decision decision) {
        if (p.preferredStage != null && p.preferredStage.equals(s.code)) p.preferredStage = null;
        record("ROUTED", p.in.id(), s.code, null, decision.actor(), decision.detail());
    }

    private static double mean(StageDef def) {
        return (def.minutes().min() + def.minutes().max()) / 2.0;
    }

    /**
     * Estimated minute at which the whole group is done if the patient starts {@code first} now and
     * then takes the remaining stages in whatever order frees earliest. Uses the configured mean
     * durations (never the patient's own drawn durations) and the queues as they are now; staff
     * shared with other stages are not modelled, so it is an estimate, not a promise.
     */
    private double estimateGroupFinish(Pat p, Stg first) {
        String group = step(p, first).group();
        Map<Integer, List<Stg>> branches = new java.util.TreeMap<>();
        for (Stg x : p.stages) {
            Step st = step(p, x);
            if (group.equals(st.group()) && x.status != StageStatus.DONE) {
                branches.computeIfAbsent(st.branch() == null ? 0 : st.branch(), k -> new ArrayList<>()).add(x);
            }
        }
        Map<Integer, Double> branchTime = new java.util.TreeMap<>();
        Map<Integer, java.util.ArrayDeque<Stg>> left = new java.util.TreeMap<>();
        for (var e : branches.entrySet()) {
            java.util.ArrayDeque<Stg> q = new java.util.ArrayDeque<>(e.getValue().stream()
                    .sorted(Comparator.comparingInt(x -> x.order)).toList());
            double t = now;
            while (!q.isEmpty() && q.peek().def.kind() == Kind.DELAY) {
                Stg d = q.poll();
                t = d.status == StageStatus.IN_SERVICE ? Math.max(now, d.started + mean(d.def)) : t + mean(d.def);
            }
            branchTime.put(e.getKey(), t);
            left.put(e.getKey(), q);
        }
        double patientFree = now;
        int firstBranch = step(p, first).branch() == null ? 0 : step(p, first).branch();
        boolean forced = true;
        for (int guard = 0; guard < 50; guard++) {
            Integer pick = null;
            double pickStart = Double.MAX_VALUE;
            for (var e : left.entrySet()) {
                if (e.getValue().isEmpty() || (forced && e.getKey() != firstBranch)) continue;
                Stg next = e.getValue().peek();
                double readyAt = Math.max(patientFree, branchTime.get(e.getKey()));
                double start = forced ? now : estimateStart(p, next, readyAt);
                if (start < pickStart) {
                    pickStart = start;
                    pick = e.getKey();
                }
            }
            if (pick == null) break;
            forced = false;
            java.util.ArrayDeque<Stg> q = left.get(pick);
            Stg service = q.poll();
            patientFree = pickStart + mean(service.def);
            double t = patientFree;
            while (!q.isEmpty() && q.peek().def.kind() == Kind.DELAY) t += mean(q.poll().def);
            branchTime.put(pick, t);
        }
        return branchTime.values().stream().mapToDouble(Double::doubleValue).max().orElse(now);
    }

    /**
     * When the patient, free from {@code readyAt}, would start stage {@code s}: the stage's servers
     * (eligible people, and stations if it needs one) free up at their estimated times, and each
     * free server takes the first patient in the queue who is free at that moment, so a patient
     * still busy elsewhere loses the turn to the next in line.
     */
    private double estimateStart(Pat p, Stg s, double readyAt) {
        StageDef def = s.def;
        List<Double> people = freeTimes(r -> r.staff && r.available && !r.goingOff && r.qualifications.contains(def.qualification()));
        List<Double> stations = def.stationType() == null ? null
                : freeTimes(r -> !r.staff && r.available && def.stationType().equals(r.type));
        int servers = stations == null ? people.size() : Math.min(people.size(), stations.size());
        if (servers == 0) return now + 10_000;
        PriorityQueue<Double> slots = new PriorityQueue<>();
        for (int i = 0; i < servers; i++) slots.add(stations == null ? people.get(i) : Math.max(people.get(i), stations.get(i)));
        int myReady = s.status == StageStatus.WAITING ? s.ready : (int) Math.ceil(readyAt);
        List<Pat> queue = new ArrayList<>();
        boolean placed = false;
        for (Candidate c : waitingStages().stream().filter(c -> c.stage.code.equals(s.code) && c.patient != p)
                .sorted(Comparator.comparingInt((Candidate c) -> c.patient.in.level()).thenComparingInt(c -> c.stage.ready)
                        .thenComparingInt(c -> c.patient.index)).toList()) {
            if (!placed && before(p, myReady, c)) {
                queue.add(p);
                placed = true;
            }
            queue.add(c.patient);
        }
        if (!placed) queue.add(p);
        double service = mean(def);
        for (int guard = 0; guard < 500 && !slots.isEmpty(); guard++) {
            double t = slots.poll();
            Pat taker = null;
            for (Pat q : queue) {
                if (q != p || t >= readyAt) {
                    taker = q;
                    break;
                }
            }
            if (taker == null) return readyAt; // only this patient is left; the server waits for them
            if (taker == p) return Math.max(t, readyAt);
            queue.remove(taker);
            slots.add(t + service);
        }
        return now + 10_000;
    }

    private boolean before(Pat p, int myReady, Candidate other) {
        if (p.in.level() != other.patient.in.level()) return p.in.level() < other.patient.in.level();
        if (myReady != other.stage.ready) return myReady < other.stage.ready;
        return p.index < other.patient.index;
    }

    /** Estimated minutes at which each matching resource is free, earliest first. */
    private List<Double> freeTimes(java.util.function.Predicate<Res> eligible) {
        return resources.values().stream().filter(eligible)
                .map(r -> r.busyStage == null ? (double) now : Math.max(now + 1.0, r.busyStage.started + mean(r.busyStage.def)))
                .sorted().toList();
    }

    private String clockOf(int minute) {
        int ofDay = config.clock().startTime().toSecondOfDay() / 60 + minute;
        return ofDay == 24 * 60 ? "24:00" : config.clock().startTime().plusMinutes(minute).toString();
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
