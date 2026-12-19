package com.clinicagent.clinic.ed;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The ED workflow, read from {@code ed/ed-workflow.yml}. Every value in it is synthetic (see the
 * file's header). The config is validated when it is loaded, so a broken route fails at startup,
 * not in the middle of a run.
 */
public record EdConfig(
        String version,
        String notice,
        ClockConfig clock,
        Arrivals arrivals,
        List<Level> levels,
        List<Staff> staff,
        List<Station> stations,
        List<AvailabilityChange> availabilityChanges,
        LinkedHashMap<String, StageDef> stages,
        LinkedHashMap<String, Pathway> pathways,
        Map<String, ParallelGroup> parallelGroups,
        Advisor advisor,
        /** On-call doctors the AI engine may page under the AUTO advisor; null = no on-call. */
        OnCall onCall,
        /** Synthetic reasons for coming in, each for one priority level and route; empty = no reasons. */
        List<Reason> reasons,
        List<Target> targets,
        /** SHA-256 of the file the config was read from; set by {@link #load}. */
        String hash) {

    public static final String ARRIVAL = "ARRIVAL";
    public static final String DEPARTURE = "DEPARTURE";
    public static final String TRIAGE = "TRIAGE";
    public static final String FIRST_CLINICIAN = "FIRST_CLINICIAN";
    public static final String DISCHARGE = "DISCHARGE";
    public static final String ADMIT = "ADMIT";

    public enum Kind { SERVICE, DELAY }

    public record ClockConfig(String start, int arrivalMinutes, int horizonMinutes) {
        public LocalTime startTime() {
            return LocalTime.parse(start);
        }
    }

    public record Arrivals(double basePerHour, List<Double> hourlyProfile) {
    }

    public record Range(int min, int max) {
    }

    /** xrayOnlyShare: the share that needs only an X-ray (injuries), taken after diagnosticsShare; null = none. */
    public record Level(int level, double share, double diagnosticsShare, Double xrayOnlyShare, double admitShare,
                        Range patienceMinutes) {

        public double xrayOnly() {
            return xrayOnlyShare == null ? 0 : xrayOnlyShare;
        }
    }

    /** A synthetic staff member. role is the job title shown in the UI, e.g. "Nurse" (optional). */
    /** onCall: off duty until paged (only the AI engine pages, and only under the AUTO advisor). */
    public record Staff(String id, String name, String role, List<String> qualifications, Boolean onCall) {
        public boolean isOnCall() {
            return onCall != null && onCall;
        }

        /** "Nurse Daniel Katz (RN-1)", or the name alone when no role is set. */
        public String label() {
            return (role == null ? name : role + " " + name) + " (" + id + ")";
        }
    }

    public record Station(String id, String name, String type, Boolean open, Boolean standby) {
        public boolean initiallyOpen() {
            return open == null || open;
        }

        public boolean isStandby() {
            return standby != null && standby;
        }
    }

    public record AvailabilityChange(String at, String resource, boolean available, String note) {
    }

    public record StageDef(String label, String area, Kind kind, String qualification, String stationType,
                           Range minutes, String milestone) {
    }

    public record Step(String stage, List<String> after, String revealAt, String when, String group, Integer branch) {
        public List<String> prerequisites() {
            return after == null ? List.of() : after;
        }
    }

    public record Pathway(String label, List<Step> steps) {
    }

    public record ParallelGroup(String label, boolean parallelAllowed) {
    }

    public record Advisor(String stage, String stationType, int queueTrigger, int checkEveryMinutes) {
    }

    /** What the patient comes in with, as said at the door. Synthetic examples, not clinical rules. */
    public record Reason(String text, int level, String route) {
    }

    /**
     * Paging on-call doctors (like an Opsgenie escalation policy). When queueTrigger or more wait for
     * {@code stage}, or someone has waited waitTriggerMinutes, the next on-call doctor (in staff order)
     * is paged to the first closed room in {@code rooms}; they acknowledge after ackMinutes and arrive
     * travelMinutes after the page. If the queue is still over the trigger escalateAfterMinutes after
     * the last arrival, the next on-call doctor is paged. Once nobody has waited for quietMinutes, the
     * latest arrival who has stayed minimumMinutes is released.
     */
    public record OnCall(String stage, int queueTrigger, int waitTriggerMinutes, int ackMinutes, int travelMinutes,
                         int escalateAfterMinutes, int quietMinutes, int minimumMinutes, List<String> rooms) {
    }

    public record Target(String name, String from, String to, int minutes) {
    }

    /** Minutes from the start of the simulated day to a clock time such as "14:00". */
    public int minuteOf(String clockTime) {
        return (int) java.time.Duration.between(clock.startTime(), LocalTime.parse(clockTime)).toMinutes();
    }

    /** Full display name of a staff member or station: "Nurse Daniel Katz (RN-1)", "Exam bay 1 (EX-1)". */
    public String who(String id) {
        if (id == null) return null;
        for (Staff s : staff) if (s.id().equals(id)) return s.label();
        for (Station s : stations) if (s.id().equals(id)) return s.name() + " (" + id + ")";
        return id;
    }

    public StageDef stage(String code) {
        StageDef def = stages.get(code);
        if (def == null) throw new IllegalArgumentException("Unknown stage " + code);
        return def;
    }

    /** Qualification needed to staff a station type: the one its stages ask for. */
    public String qualificationFor(String stationType) {
        return stages.values().stream().filter(s -> stationType.equals(s.stationType()))
                .map(StageDef::qualification).findFirst().orElse(null);
    }

    /** Stage codes that use a station type. */
    public List<String> stagesUsing(String stationType) {
        return stages.entrySet().stream().filter(e -> stationType.equals(e.getValue().stationType()))
                .map(Map.Entry::getKey).toList();
    }

    public static EdConfig loadClasspath(String resource) {
        try (InputStream in = EdConfig.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("ED config " + resource + " not found");
            return load(in.readAllBytes());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read ED config " + resource, e);
        }
    }

    public static EdConfig load(byte[] yaml) {
        Object tree = new Yaml().load(new String(yaml, StandardCharsets.UTF_8));
        ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);
        EdConfig parsed = mapper.convertValue(tree, EdConfig.class);
        EdConfig config = new EdConfig(parsed.version, parsed.notice, parsed.clock, parsed.arrivals, parsed.levels,
                parsed.staff, parsed.stations, parsed.availabilityChanges == null ? List.of() : parsed.availabilityChanges,
                parsed.stages, parsed.pathways, parsed.parallelGroups == null ? Map.of() : parsed.parallelGroups,
                parsed.advisor, parsed.onCall, parsed.reasons == null ? List.of() : parsed.reasons, parsed.targets == null ? List.of() : parsed.targets, sha256(yaml));
        List<String> problems = config.problems();
        if (!problems.isEmpty()) throw new IllegalStateException("Invalid ED config: " + String.join(", ", problems));
        return config;
    }

    /** Everything wrong with the config; empty when it is usable. */
    List<String> problems() {
        List<String> p = new ArrayList<>();
        if (clock.arrivalMinutes() <= 0 || clock.horizonMinutes() < clock.arrivalMinutes()) {
            p.add("clock: need 0 < arrivalMinutes <= horizonMinutes");
        }
        if (arrivals.hourlyProfile().size() * 60 < clock.arrivalMinutes()) p.add("arrivals.hourlyProfile is shorter than the arrival window");
        double share = levels.stream().mapToDouble(Level::share).sum();
        if (Math.abs(share - 1.0) > 1e-6) p.add("levels: shares add up to " + share + ", not 1");
        Set<String> qualifications = new HashSet<>();
        Set<String> resourceIds = new HashSet<>();
        staff.forEach(s -> { qualifications.addAll(s.qualifications()); if (!resourceIds.add(s.id())) p.add("duplicate id " + s.id()); });
        Set<String> stationTypes = new HashSet<>();
        stations.forEach(s -> { stationTypes.add(s.type()); if (!resourceIds.add(s.id())) p.add("duplicate id " + s.id()); });
        for (AvailabilityChange c : availabilityChanges) {
            if (!resourceIds.contains(c.resource())) p.add("availabilityChanges: unknown resource " + c.resource());
        }
        stages.forEach((code, s) -> {
            if (s.minutes() == null || s.minutes().min() < 1 || s.minutes().max() < s.minutes().min()) p.add(code + ": bad minutes");
            if (s.kind() == Kind.SERVICE && !qualifications.contains(s.qualification())) {
                p.add(code + ": nobody has qualification " + s.qualification());
            }
            if (s.stationType() != null && !stationTypes.contains(s.stationType())) p.add(code + ": no station of type " + s.stationType());
        });
        pathways.forEach((name, pathway) -> {
            Set<String> seen = new HashSet<>();
            for (Step step : pathway.steps()) {
                if (!stages.containsKey(step.stage())) p.add(name + ": unknown stage " + step.stage());
                // Gates point backwards only, so a route has no cycles and every gate exists before it is needed.
                for (String gate : step.prerequisites()) {
                    if (!seen.contains(gate)) p.add(name + "." + step.stage() + ": prerequisite " + gate + " must come earlier");
                }
                if (!ARRIVAL.equals(step.revealAt()) && !seen.contains(step.revealAt())) {
                    p.add(name + "." + step.stage() + ": revealAt " + step.revealAt() + " must be ARRIVAL or an earlier stage");
                }
                if (step.when() != null && !DISCHARGE.equals(step.when()) && !ADMIT.equals(step.when())) {
                    p.add(name + "." + step.stage() + ": when must be DISCHARGE or ADMIT");
                }
                if (step.group() != null && (!parallelGroups.containsKey(step.group()) || step.branch() == null || step.branch() < 1)) {
                    p.add(name + "." + step.stage() + ": group needs a declared parallel group and a branch >= 1");
                }
                if (!seen.add(step.stage())) p.add(name + ": stage " + step.stage() + " appears twice");
            }
        });
        levels.forEach(l -> {
            if (l.xrayOnly() < 0 || l.diagnosticsShare() + l.xrayOnly() > 1 + 1e-9) {
                p.add("level " + l.level() + ": diagnosticsShare + xrayOnlyShare must be between 0 and 1");
            }
            if (l.xrayOnly() > 0 && !pathways.containsKey(EdInputs.XRAY_ONLY)) {
                p.add("level " + l.level() + ": xrayOnlyShare needs a " + EdInputs.XRAY_ONLY + " route");
            }
        });
        if (!reasons.isEmpty()) {
            reasons.forEach(r -> {
                if (!pathways.containsKey(r.route())) p.add("reasons: unknown route " + r.route() + " for " + r.text());
            });
            for (Level l : levels) {
                for (String route : List.of(EdInputs.WITH_DIAGNOSTICS, EdInputs.XRAY_ONLY, EdInputs.NO_DIAGNOSTICS)) {
                    boolean used = switch (route) {
                        case EdInputs.WITH_DIAGNOSTICS -> l.diagnosticsShare() > 0;
                        case EdInputs.XRAY_ONLY -> l.xrayOnly() > 0;
                        default -> l.diagnosticsShare() + l.xrayOnly() < 1;
                    };
                    if (used && reasons.stream().noneMatch(r -> r.level() == l.level() && r.route().equals(route))) {
                        p.add("reasons: none for level " + l.level() + " on route " + route);
                    }
                }
            }
        }
        if (onCall != null) {
            if (!stages.containsKey(onCall.stage())) p.add("onCall: unknown stage " + onCall.stage());
            if (staff.stream().noneMatch(Staff::isOnCall)) p.add("onCall: no staff member has onCall: true");
            if (onCall.rooms() == null || onCall.rooms().isEmpty()) p.add("onCall: list at least one room");
            else onCall.rooms().forEach(r -> {
                if (stations.stream().noneMatch(st -> st.id().equals(r) && st.isStandby() && !st.initiallyOpen())) {
                    p.add("onCall: room " + r + " must be a closed standby station");
                }
            });
            if (onCall.queueTrigger() < 1 || onCall.travelMinutes() < 0 || onCall.ackMinutes() < 0 || onCall.ackMinutes() > onCall.travelMinutes()) {
                p.add("onCall: need queueTrigger >= 1 and 0 <= ackMinutes <= travelMinutes");
            }
        }
        if (advisor != null) {
            if (!stages.containsKey(advisor.stage())) p.add("advisor: unknown stage " + advisor.stage());
            if (!stationTypes.contains(advisor.stationType())) p.add("advisor: unknown station type " + advisor.stationType());
            if (advisor.queueTrigger() < 1 || advisor.checkEveryMinutes() < 1) p.add("advisor: trigger and interval must be >= 1");
        }
        return p;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
