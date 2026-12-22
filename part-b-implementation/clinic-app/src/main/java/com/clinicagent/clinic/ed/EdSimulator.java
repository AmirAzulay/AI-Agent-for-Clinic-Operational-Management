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
import java.util.HashSet;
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

    private enum EvType { ARRIVAL, STAGE_END, AVAILABILITY, WALKOUT_DUE, ADVISOR_CHECK, ROUTE_LAPSE, PAGE_ACK, PAGE_ARRIVE, FOCUS_END }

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
    /** The AI engine's rule settings (used only where the policy turns the AI engine on). */
    private final EdRules rules;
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

    // On-call paging (AUTO advisor only): who is paged, on the way or on site, and in which room.
    private enum OnCallState { PAGED, ON_THE_WAY, ON_SITE }
    private final Map<String, OnCallState> onCallState = new LinkedHashMap<>();
    /** Staff the AI agent asked to work on one stage only, until a time (staff id → focus). */
    private final Map<String, Focus> focus = new LinkedHashMap<>();

    private record Focus(String stage, int until) {
    }

    /** Shortest and longest time the AI agent may keep a person on one stage. */
    public static final int FOCUS_MIN_MINUTES = 15;
    public static final int FOCUS_MAX_MINUTES = 180;
    private final Map<String, String> onCallRoom = new HashMap<>();
    private final Map<String, Integer> onCallArrived = new HashMap<>();
    private int alertNo;
    private boolean alertOpen;
    private int quietSince = -1;

    public EdSimulator(EdConfig config, EdInputs inputs, Policy policy) {
        this(config, inputs, policy, EdRules.defaults(config));
    }

    public EdSimulator(EdConfig config, EdInputs inputs, Policy policy, EdRules rules) {
        if (!config.hash().equals(inputs.configHash())) {
            throw new IllegalArgumentException("inputs were generated for another config");
        }
        this.config = config;
        this.inputs = inputs;
        this.policy = policy;
        this.rules = rules == null ? EdRules.defaults(config) : rules;
        this.horizon = config.clock().horizonMinutes();
        for (EdConfig.Staff s : config.staff()) {
            resources.put(s.id(), new Res(s.id(), s.label(), true, List.copyOf(s.qualifications()), null, s.isOnCall(), !s.isOnCall()));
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
    /** Events recorded so far, from {@code index} on (for forwarding pages to a pager as they happen). */
    public List<EventRecord> eventsFrom(int index) {
        return index >= log.size() ? List.of() : List.copyOf(log.subList(index, log.size()));
    }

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

    public EdRules rules() {
        return rules;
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
    private java.util.Set<String> deniedTools = java.util.Set.of();

    void restrictTools(java.util.Set<String> denied) {
        deniedTools = java.util.Set.copyOf(denied);
    }

    private ActionResult denied(String tool) {
        String reason = "Disabled by the clinic manager: " + tool;
        record("ACTION_REJECTED", null, null, null, "AGENT", reason);
        return new ActionResult(false, reason);
    }

    public ActionResult openStation(String stationId, String actor, String reason) {
        if ("AGENT".equals(actor) && deniedTools.contains("open_ed_station")) return denied("open_ed_station");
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
        if ("AGENT".equals(actor) && deniedTools.contains("route_ed_patient")) return denied("route_ed_patient");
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
        record("ACTION_EXECUTED", p.in.id(), s.code, null, actor, "Routed patient %s: %s first, until %s. Reason: %s".formatted(
                p.in.id(), s.def.label(), clockOf(p.preferredUntil), reason.strip()));
        settle();
        return new ActionResult(true, "Patient %s goes to %s next (request lasts until %s)".formatted(p.in.id(), s.def.label(),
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

    /**
     * Keeps one person on one stage for a while (the AI agent's tool): they take only that stage, and
     * take it before anyone else. For example a nurse kept on discharges while beds are blocked.
     * It changes who does a stage, never what a patient needs or the order of urgency.
     */
    public ActionResult focusStaff(String staffId, String stageCode, Integer minutes, String actor, String reason) {
        if ("AGENT".equals(actor) && deniedTools.contains("keep_staff_on_stage")) return denied("keep_staff_on_stage");
        Res r = staffId == null ? null : resources.get(staffId.strip());
        EdConfig.StageDef def = stageCode == null ? null : config.stages().get(stageCode.strip());
        Optional<String> rejection = EdActionValidator.reason(reason).or(() -> {
            if (finished()) return Optional.of("the day is over");
            if (r == null || !r.staff) return Optional.of("no staff member " + staffId);
            if (!r.available || r.goingOff) return Optional.of(r.name + " is not on shift");
            if (onCallRoom.containsKey(r.id)) return Optional.of(r.name + " is on call and works in their own room");
            if (def == null || def.kind() != Kind.SERVICE || def.qualification() == null)
                return Optional.of(stageCode + " is not a stage that staff do");
            if (!r.qualifications.contains(def.qualification()))
                return Optional.of(r.name + " is not qualified for " + def.label());
            if (minutes == null || minutes < FOCUS_MIN_MINUTES || minutes > FOCUS_MAX_MINUTES)
                return Optional.of("minutes must be between %d and %d".formatted(FOCUS_MIN_MINUTES, FOCUS_MAX_MINUTES));
            String longer = longerQueueElsewhere(r, stageCode.strip());
            if (longer != null) return Optional.of(longer);
            String left = stageLeftWithNobody(r, stageCode.strip());
            if (left != null) return Optional.of("nobody else on shift could do " + left + " meanwhile");
            return Optional.empty();
        });
        if (rejection.isPresent()) {
            record("ACTION_REJECTED", null, stageCode, staffId, actor,
                    "keep %s on %s rejected: %s".formatted(staffId, stageCode, rejection.get()));
            return new ActionResult(false, rejection.get());
        }
        int until = now + minutes;
        String code = stageCode.strip();
        focus.put(r.id, new Focus(code, until));
        push(new Ev(until, 0, EvType.FOCUS_END, null, null, null, r.id, false, null));
        record("ACTION_EXECUTED", null, code, r.id, actor, "Kept %s on %s first, until %s. Reason: %s".formatted(
                r.name, def.label().toLowerCase(), clockOf(until), reason.strip()));
        settle();
        return new ActionResult(true, "%s takes %s first until %s, and other work when none waits".formatted(r.name, def.label().toLowerCase(), clockOf(until)));
    }

    /**
     * Pages the next on-call doctor now (the AI agent's tool), before the AI engine's own thresholds
     * would. Rejected unless someone is waiting for that doctor's stage and a doctor and a room are free.
     */
    /**
     * Keeping someone on one stage only helps when that is where the work is: refused while another stage they can
     * do has a longer queue (patients not busy elsewhere).
     */
    private String longerQueueElsewhere(Res person, String keptOn) {
        Map<String, Long> queues = waitingStages().stream().filter(c -> c.patient.inService == null)
                .collect(Collectors.groupingBy(c -> c.stage.code, Collectors.counting()));
        long here = queues.getOrDefault(keptOn, 0L);
        for (var e : queues.entrySet()) {
            EdConfig.StageDef d = config.stages().get(e.getKey());
            if (e.getKey().equals(keptOn) || d == null || d.qualification() == null
                    || !person.qualifications.contains(d.qualification()) || e.getValue() <= here) continue;
            return "%s has a longer queue (%d waiting) than %s (%d), keeping %s on %s would take them from it"
                    .formatted(d.label().toLowerCase(), e.getValue(), config.stage(keptOn).label().toLowerCase(), here, person.name,
                            config.stage(keptOn).label().toLowerCase());
        }
        return null;
    }

    /** A stage that only this person (among staff on shift and not kept elsewhere) can do, other than the kept one. */
    private String stageLeftWithNobody(Res person, String keptOn) {
        for (var e : config.stages().entrySet()) {
            EdConfig.StageDef d = e.getValue();
            if (e.getKey().equals(keptOn) || d.kind() != Kind.SERVICE || d.qualification() == null
                    || !person.qualifications.contains(d.qualification())) continue;
            boolean someoneElse = resources.values().stream().anyMatch(o -> o != person && o.staff && o.available && !o.goingOff
                    && !onCallRoom.containsKey(o.id) && o.qualifications.contains(d.qualification())
                    && (focusOf(o.id) == null || focusOf(o.id).equals(e.getKey())));
            if (!someoneElse) return d.label().toLowerCase();
        }
        return null;
    }

    public ActionResult pageOnCall(String actor, String reason) {
        if ("AGENT".equals(actor) && deniedTools.contains("page_on_call_doctor")) return denied("page_on_call_doctor");
        EdConfig.OnCall oc = config.onCall();
        Res doctor = pageableDoctor();
        String room = freeOverflowRoom();
        long waiting = waitingForOnCallStage();
        Optional<String> rejection = EdActionValidator.reason(reason).or(this::checkPage);
        if (rejection.isPresent()) {
            record("ACTION_REJECTED", null, oc == null ? null : oc.stage(), null, actor, "page on-call rejected: " + rejection.get());
            return new ActionResult(false, rejection.get());
        }
        sendPage(doctor, room, "%d waiting for %s. Reason: %s".formatted(waiting, config.stage(oc.stage()).label().toLowerCase(),
                reason.strip()), actor);
        record("ACTION_EXECUTED", null, oc.stage(), doctor.id, actor, "Paged %s to %s. Reason: %s".formatted(plain(doctor.id),
                plain(room), reason.strip()));
        settle();
        return new ActionResult(true, "Paged %s, arrives at %s in %s".formatted(plain(doctor.id),
                clockOf(now + oc.travelMinutes()), plain(room)));
    }

    /** What the AI agent needs to know beyond the flow: on-call doctors and who is kept on one stage. */
    private Res pageableDoctor() {
        EdConfig.OnCall oc = config.onCall();
        return oc == null ? null : resources.values().stream().filter(r -> r.staff && r.standby && !r.available
                && !onCallState.containsKey(r.id) && r.qualifications.contains(config.stage(oc.stage()).qualification()))
                .findFirst().orElse(null);
    }

    private String freeOverflowRoom() {
        EdConfig.OnCall oc = config.onCall();
        return oc == null ? null : oc.rooms().stream().filter(id -> !resources.get(id).available && !onCallRoom.containsValue(id))
                .findFirst().orElse(null);
    }

    private long waitingForOnCallStage() {
        EdConfig.OnCall oc = config.onCall();
        return oc == null ? 0 : waitingStages().stream().filter(c -> c.stage.code.equals(oc.stage()) && c.patient.inService == null).count();
    }

    /** Why paging an on-call doctor would be refused now (no side effects), or empty if it would work. */
    public Optional<String> checkPage() {
        EdConfig.OnCall oc = config.onCall();
        if (finished()) return Optional.of("the day is over");
        if (oc == null) return Optional.of("this ED has no on-call doctors");
        if (policy.advisor() != EdRecords.AdvisorMode.AUTO)
            return Optional.of("on-call doctors are released only by the AI engine, which is off on this day");
        if (waitingForOnCallStage() == 0) return Optional.of("nobody is waiting for " + config.stage(oc.stage()).label().toLowerCase());
        if (pageableDoctor() == null) return Optional.of("every on-call doctor is already paged");
        if (freeOverflowRoom() == null) return Optional.of("no overflow room is free");
        return Optional.empty();
    }

    /**
     * The AI agent's tools that cannot work right now, with why. The agent is offered only the others, so it does
     * not spend its calls on actions the server would refuse anyway.
     */
    public Map<String, String> blockedAgentTools() {
        Map<String, String> blocked = new LinkedHashMap<>();
        List<String> standby = resources.values().stream().filter(r -> !r.staff && r.standby).map(r -> r.id).toList();
        List<String> why = standby.stream().map(id -> checkOpenStation(id).orElse(null)).toList();
        if (standby.isEmpty()) blocked.put("open_ed_station", "this ED has no standby room");
        else if (why.stream().allMatch(java.util.Objects::nonNull)) blocked.put("open_ed_station", String.join(", ", why));
        checkPage().ifPresent(w -> blocked.put("page_on_call_doctor", w));
        boolean routable = patients.stream().anyMatch(p -> p.outcome == Outcome.IN_PROGRESS && p.inService == null
                && p.stages.stream().filter(s -> s.status == StageStatus.WAITING
                        && (s.code.equals("LAB_DRAW") || s.code.equals("TRANSFER_TO_IMAGING"))).count() > 1);
        if (!routable) blocked.put("route_ed_patient", "no patient is ready for both test branches");
        if (finished()) {
            blocked.put("keep_staff_on_stage", "the day is over");
        }
        deniedTools.forEach(tool -> blocked.put(tool, "disabled by the clinic manager"));
        return blocked;
    }

    public List<String> agentFacts() {
        List<String> facts = new ArrayList<>();
        EdConfig.OnCall oc = config.onCall();
        if (oc != null) {
            resources.values().stream().filter(r -> r.staff && r.standby).forEach(r -> {
                OnCallState st = onCallState.get(r.id);
                facts.add("On call %s (%s): %s".formatted(r.id, r.name, st == null ? "at home, can be paged"
                        : st == OnCallState.ON_SITE ? "on site in " + plain(onCallRoom.get(r.id)) : st.name().toLowerCase().replace('_', ' ')));
            });
        }
        focus.forEach((id, f) -> {
            if (f.until() > now) facts.add("%s kept on %s first until %s".formatted(id, f.stage(), clockOf(f.until())));
        });
        return facts;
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
                ? rules.xrayQueueTrigger() : 1;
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
                    "Not executed, recorded for staff review: open %s (%s)".formatted(stationId, rejection.get()));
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
            case FOCUS_END -> {
                Focus f = focus.get(ev.resource());
                if (f != null && f.until() <= now) {
                    focus.remove(ev.resource());
                    record("FOCUS_ENDED", null, f.stage(), ev.resource(), "AGENT", "%s is back on all their usual work"
                            .formatted(plain(ev.resource())));
                }
            }
            case PAGE_ACK -> {
                onCallState.put(ev.resource(), OnCallState.ON_THE_WAY);
                record("PAGE_ACKED", null, null, ev.resource(), "ADVISOR", "%s acknowledged alert #%d: on the way to %s, arrives at %s"
                        .formatted(plain(ev.resource()), alertNo, plain(ev.note()),
                                clockOf(now + config.onCall().travelMinutes() - config.onCall().ackMinutes())));
            }
            case PAGE_ARRIVE -> {
                onCallState.put(ev.resource(), OnCallState.ON_SITE);
                onCallArrived.put(ev.resource(), now);
                applyAvailability(resources.get(ev.note()), true, "ADVISOR", "opened for the on-call doctor");
                applyAvailability(resources.get(ev.resource()), true, "ADVISOR", "on call, arrived");
                record("PAGE_ARRIVED", null, null, ev.resource(), "ADVISOR", "%s arrived at %s and is seeing patients"
                        .formatted(plain(ev.resource()), plain(ev.note())));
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
                    r.name + " goes off after finishing patient " + r.busyWith.in.id() + why);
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
                    + " policy requested but group " + group + " does not allow parallel work, it runs serially");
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
            onCallCheck();
        }
        exceptions();
    }

    /**
     * Under the AUTO advisor (the AI engine acts by itself), a level 3-5 patient who has not yet seen a
     * clinician and has waited at least this share of the shortest synthetic patience of their level is
     * served ahead of level 3+ patients, never ahead of levels 1-2. The engine only knows the level's
     * configured range, not the patient's own patience. Without it, faster diagnostics bring second
     * doctor visits forward and the lower levels wait until they walk out.
     */
    static final double NEAR_WALKOUT_SHARE = 0.7;

    /** Queue rank: the level, or 2.5 (after levels 1-2, before level 3) for a patient near walking out. */
    /** Rule "discharges first": on, the AI engine on, and more waiting for discharge than for any other nursing work. */
    private boolean dischargesFirstNow(List<Candidate> candidates) {
        if (!rules.dischargeFirst() || policy.advisor() != EdRecords.AdvisorMode.AUTO) return false;
        EdConfig.StageDef discharge = config.stages().get("DISCHARGE");
        if (discharge == null || discharge.qualification() == null) return false;
        Map<String, Long> nursing = candidates.stream().filter(c -> c.patient.inService == null
                        && discharge.qualification().equals(c.stage.def.qualification()))
                .collect(Collectors.groupingBy(c -> c.stage.code, Collectors.counting()));
        long d = nursing.getOrDefault("DISCHARGE", 0L);
        return d > 0 && nursing.entrySet().stream().allMatch(e -> e.getKey().equals("DISCHARGE") || e.getValue() < d);
    }

    private double rank(Pat p) {
        return nearWalkout(p) ? 2.5 : p.in.level();
    }

    private boolean nearWalkout(Pat p) {
        if (policy.advisor() != EdRecords.AdvisorMode.AUTO || p.firstClinician != null || p.in.level() < 3) return false;
        EdConfig.Range patience = config.levels().stream().filter(l -> l.level() == p.in.level()).findFirst()
                .map(EdConfig.Level::patienceMinutes).orElse(null);
        return patience != null && now - p.in.arrivalMinute() >= rules.nearWalkoutShare() * patience.min();
    }

    private final java.util.Set<String> raisedLogged = new java.util.HashSet<>();

    private void schedule() {
        List<Candidate> candidates = waitingStages();
        Map<Pat, Double> ranks = new HashMap<>();
        for (Candidate c : candidates) ranks.computeIfAbsent(c.patient, this::rank);
        boolean dischargesFirst = dischargesFirstNow(candidates);
        candidates.sort(Comparator.comparingDouble((Candidate c) -> dischargesFirst && c.stage.code.equals("DISCHARGE")
                        ? Math.min(ranks.get(c.patient), 2.5) : ranks.get(c.patient))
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
            Res person = pickPerson(s.def.qualification(), s.code);
            Res station = stationFor(person, s.def.stationType());
            if (person != null && s.def.stationType() != null && station == null) {
                // The only free room of this type may be an on-call doctor's: then that doctor takes the patient.
                Res onCall = onCallDoctorWithFreeRoom(s.def.qualification(), s.def.stationType());
                if (onCall != null) {
                    person = onCall;
                    station = resources.get(onCallRoom.get(onCall.id));
                }
            }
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
            if (ranks.get(p) < p.in.level()) {
                long passed = candidates.stream().filter(o -> o.patient != p && o.stage.status == StageStatus.WAITING
                        && o.stage.code.equals(s.code) && o.patient.in.level() < p.in.level() && ranks.get(o.patient) > ranks.get(p)).count();
                if (passed > 0 && raisedLogged.add(p.in.id() + ":" + s.code)) {
                    record("PRIORITY_RAISED", p.in.id(), s.code, person.id, "ADVISOR",
                            "Saw patient %s (level %d, waiting %d min, close to walking out) for %s before %d higher-priority patient%s who could wait"
                                    .formatted(p.in.id(), p.in.level(), now - p.in.arrivalMinute(), s.def.label(), passed, passed == 1 ? "" : "s"));
                }
            }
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
        String detail = "%s first (%s · all free now)".formatted(best.def.label(), String.join(" · ", estimates));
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

    /**
     * Who does a stage. Normally the first free qualified person in config order. Under the AUTO advisor
     * (the AI engine acts by itself) the free qualified person with the fewest other skills goes first,
     * so people with scarce skills stay free for them: a nurse who can also triage is not used for vital
     * signs or a discharge while a nurse who cannot triage is free.
     */
    private Res pickPerson(String qualification, String stage) {
        // Someone the AI agent kept on this stage goes first. Kept on another stage, they take this work only while
        // nobody waits for their own stage: "first", never "only", so a kept person is never idle while work waits.
        Res focused = firstFree(r -> r.staff && r.qualifications.contains(qualification) && stage.equals(focusOf(r.id)));
        if (focused != null) return focused;
        Set<String> busyFocus = new HashSet<>();
        for (Res r : resources.values()) {
            String f = focusOf(r.id);
            if (f != null && !f.equals(stage) && hasReadyWork(f)) busyFocus.add(r.id);
        }
        if (policy.advisor() != EdRecords.AdvisorMode.AUTO)
            return firstFree(r -> r.staff && r.qualifications.contains(qualification) && !busyFocus.contains(r.id));
        Res best = null;
        for (Res r : resources.values()) {
            if (!r.staff || !r.free() || !r.qualifications.contains(qualification) || busyFocus.contains(r.id)) continue;
            if (best == null || r.qualifications.size() < best.qualifications.size()) best = r;
        }
        return best;
    }

    /** A patient is waiting for this stage and free to have it now. */
    private boolean hasReadyWork(String stage) {
        for (Pat p : patients) {
            if (p.outcome != Outcome.IN_PROGRESS || p.inService != null) continue;
            for (Stg s : p.stages) if (s.status == StageStatus.WAITING && s.code.equals(stage)) return true;
        }
        return false;
    }

    /** The stage a person is kept on right now, or null. */
    private String focusOf(String staffId) {
        Focus f = focus.get(staffId);
        return f == null || f.until() <= now ? null : f.stage();
    }

    /**
     * The room for a stage: an on-call doctor works in the room they were paged to; nobody else uses
     * that room while they are there.
     */
    private Res stationFor(Res person, String type) {
        if (type == null) return null;
        String own = person == null ? null : heldRoom(person.id);
        if (own != null && type.equals(resources.get(own).type) && resources.get(own).free()) return resources.get(own);
        Set<String> held = new HashSet<>();
        onCallRoom.keySet().forEach(d -> { String h = heldRoom(d); if (h != null) held.add(h); });
        return firstFree(r -> !r.staff && type.equals(r.type) && !held.contains(r.id));
    }

    private String heldRoom(String doctorId) {
        return onCallState.get(doctorId) == OnCallState.ON_SITE ? onCallRoom.get(doctorId) : null;
    }

    private Res onCallDoctorWithFreeRoom(String qualification, String type) {
        for (String d : onCallRoom.keySet()) {
            String room = heldRoom(d);
            Res doctor = resources.get(d);
            if (room != null && doctor.free() && doctor.qualifications.contains(qualification)
                    && type.equals(resources.get(room).type) && resources.get(room).free()) return doctor;
        }
        return null;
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
                reasons.add("no %s-qualified staff on shift (unavailable: %s), no eligible alternative".formatted(
                        def.qualification(), ids(eligible)));
            } else {
                reasons.add("all %d %s-qualified staff busy: %s".formatted(onShift.size(), def.qualification(),
                        onShift.stream().map(r -> r.name + (r.busyStage == null ? ""
                                        : " with patient " + r.busyWith.in.id() + " on " + config.stage(r.busyStage.code).label()))
                                .collect(Collectors.joining(" · "))));
            }
        }
        if (noStation) {
            List<Res> ofType = resources.values().stream().filter(r -> !r.staff && def.stationType().equals(r.type)).toList();
            List<Res> open = ofType.stream().filter(r -> r.available).toList();
            List<Res> closedStandby = ofType.stream().filter(r -> !r.available && r.standby).toList();
            String standby = closedStandby.isEmpty() ? "" : ", standby " + ids(closedStandby) + " closed";
            reasons.add(open.isEmpty() ? "no %s open%s".formatted(def.stationType(), standby)
                    : "all %d open %s busy: %s%s".formatted(open.size(), def.stationType(), ids(open), standby));
        }
        return String.join(" · ", reasons);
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
                record("EXCEPTION", null, null, null, "SYSTEM", "%s, %d stage(s) waiting. Queue left intact: no eligible alternative."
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

    /**
     * Pages on-call doctors like an on-call escalation tool (Opsgenie-style): opens an alert and pages
     * the next on-call doctor to a named overflow room when too many wait (or wait too long) for
     * {@code onCall.stage}; escalates to the next doctor if the queue is still long well after the last
     * one arrived; releases them one at a time once the queue has been empty for a while. AUTO only.
     */
    /** A person's or room's plain name for page texts: "Dr. Eli Cohen", "Exam bay 4 (overflow)". */
    private String plain(String id) {
        return config.staff().stream().filter(st -> st.id().equals(id)).map(EdConfig.Staff::name).findFirst()
                .or(() -> config.stations().stream().filter(st -> st.id().equals(id)).map(EdConfig.Station::name).findFirst())
                .orElse(id);
    }

    private void onCallCheck() {
        EdConfig.OnCall oc = config.onCall();
        if (oc == null || policy.advisor() != EdRecords.AdvisorMode.AUTO) return;
        List<Candidate> waiting = waitingStages().stream().filter(c -> c.stage.code.equals(oc.stage()) && c.patient.inService == null).toList();
        int queued = waiting.size();
        int oldest = waiting.stream().mapToInt(c -> now - c.stage.ready).max().orElse(0);
        String stageLabel = config.stage(oc.stage()).label().toLowerCase();
        if (queued >= rules.pageQueueTrigger() || (queued > 0 && oldest >= rules.pageWaitMinutes())) {
            quietSince = -1;
            if (onCallState.values().stream().anyMatch(st -> st != OnCallState.ON_SITE)) return;
            int lastArrival = onCallArrived.values().stream().max(Integer::compare).orElse(-1);
            if (!onCallState.isEmpty() && now - lastArrival < rules.escalateAfterMinutes()) return;
            Res doctor = resources.values().stream().filter(r -> r.staff && r.standby && !r.available
                    && !onCallState.containsKey(r.id) && r.qualifications.contains(config.stage(oc.stage()).qualification()))
                    .findFirst().orElse(null);
            String room = oc.rooms().stream().filter(id -> !resources.get(id).available && !onCallRoom.containsValue(id))
                    .findFirst().orElse(null);
            if (doctor == null || room == null) return;
            sendPage(doctor, room, "%d waiting for %s, longest %d min".formatted(queued, stageLabel, oldest), "ADVISOR");
            return;
        }
        if (queued > 0) {
            quietSince = -1;
            return;
        }
        if (quietSince < 0) quietSince = now;
        if (now - quietSince < oc.quietMinutes()) return;
        String release = onCallState.entrySet().stream()
                .filter(e -> e.getValue() == OnCallState.ON_SITE && now - onCallArrived.get(e.getKey()) >= oc.minimumMinutes())
                .map(Map.Entry::getKey).max(Comparator.comparingInt(onCallArrived::get)).orElse(null);
        if (release == null) return;
        Res doctor = resources.get(release);
        Res room = resources.get(onCallRoom.get(release));
        record("PAGE_RELEASED", null, oc.stage(), release, "ADVISOR", "%s released after %d min: nobody has waited for %s for %d min, %s closes"
                .formatted(plain(doctor.id), now - onCallArrived.get(release), stageLabel, now - quietSince, plain(room.id)));
        applyAvailability(doctor, false, "ADVISOR", "on call, released");
        applyAvailability(room, false, "ADVISOR", "overflow room closed");
        onCallState.remove(release);
        onCallRoom.remove(release);
        onCallArrived.remove(release);
        quietSince = now;
        if (onCallState.isEmpty()) {
            alertOpen = false;
            record("PAGE_CLOSED", null, oc.stage(), null, "ADVISOR", "Alert #%d closed: queue cleared, all on-call doctors released".formatted(alertNo));
        }
    }

    private void sendPage(Res doctor, String room, String why, String actor) {
        EdConfig.OnCall oc = config.onCall();
        String stageLabel = config.stage(oc.stage()).label().toLowerCase();
        boolean escalation = alertOpen;
        if (!alertOpen) {
            alertOpen = true;
            alertNo++;
            record("PAGE_ALERT", null, oc.stage(), null, actor, "Alert #%d opened (P2): %s".formatted(alertNo, why));
        }
        int level = onCallState.size() + 1;
        record(escalation ? "PAGE_ESCALATED" : "PAGE_SENT", null, oc.stage(), doctor.id, actor,
                "%s%s, on call (level %d): go to %s to help with %s. %s".formatted(
                        escalation ? "Alert #%d escalated, still %s after the last doctor arrived. ".formatted(alertNo, why) : "",
                        plain(doctor.id), level, plain(room), stageLabel, escalation ? "" : why.substring(0, 1).toUpperCase() + why.substring(1) + "."));
        onCallState.put(doctor.id, OnCallState.PAGED);
        onCallRoom.put(doctor.id, room);
        push(new Ev(now + oc.ackMinutes(), 0, EvType.PAGE_ACK, null, null, null, doctor.id, false, room));
        push(new Ev(now + oc.travelMinutes(), 0, EvType.PAGE_ARRIVE, null, null, null, doctor.id, false, room));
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
        if (waiting < rules.xrayQueueTrigger()) return false;
        if (advisorEpisode) return false;
        Res standby = resources.values().stream()
                .filter(r -> !r.staff && r.standby && !r.available && a.stationType().equals(r.type)).findFirst().orElse(null);
        if (standby == null) return false;
        String why = "%d waiting for %s, at or above the synthetic trigger of %d".formatted(waiting,
                config.stage(a.stage()).label(), rules.xrayQueueTrigger());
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
                    p.triageStart, p.firstClinician, p.departed, p.outcome, p.in.reason()));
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
