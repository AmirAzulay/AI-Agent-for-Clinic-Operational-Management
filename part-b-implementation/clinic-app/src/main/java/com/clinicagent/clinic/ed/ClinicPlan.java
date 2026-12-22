package com.clinicagent.clinic.ed;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

/** Per-day template multiplicities. The server owns qualifications, shifts and valid tool IDs. */
public record ClinicPlan(Map<String, Integer> quantities, Set<String> deniedTools) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TOOLS = Set.of("page_on_call_doctor", "open_ed_station",
            "keep_staff_on_stage", "route_ed_patient");
    public static final ClinicPlan DEFAULT = new ClinicPlan(Map.of(), Set.of());

    public ClinicPlan {
        quantities = Collections.unmodifiableMap(new TreeMap<>(Objects.requireNonNull(quantities)));
        deniedTools = Collections.unmodifiableSet(new TreeSet<>(Objects.requireNonNull(deniedTools)));
    }

    private static void require(boolean ok, String reason) {
        if (!ok) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    String json() {
        try { return JSON.writeValueAsString(this); }
        catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }

    static ClinicPlan parse(String value) {
        if (value == null) return DEFAULT;
        try { return JSON.readValue(value, ClinicPlan.class); }
        catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }

    private List<String> ids(String id) {
        int count = quantities.getOrDefault(id, 1);
        List<String> result = new ArrayList<>();
        for (int i=1; i<=count; i++) result.add(i==1 ? id : id+"-"+i);
        return result;
    }

    EdConfig apply(EdConfig base) {
        if (equals(DEFAULT)) return base;
        Set<String> known = new HashSet<>();
        base.staff().forEach(s -> known.add(s.id()));
        base.stations().forEach(s -> known.add(s.id()));
        require(known.containsAll(quantities.keySet()), "Unknown staff or room template");
        require(TOOLS.containsAll(deniedTools), "Unknown agent permission");
        quantities.forEach((id, n) -> require(n != null && n >= 0 && n <= 5, "Choose 0 to 5 for "+id));
        List<EdConfig.Staff> staff = new ArrayList<>();
        for (var s : base.staff()) for (String id : ids(s.id())) {
            staff.add(id.equals(s.id()) ? s : new EdConfig.Staff(id, "Additional "+s.role()+" "+id,
                    s.role(), s.qualifications(), s.onCall()));
        }
        List<EdConfig.Station> rooms = new ArrayList<>();
        for (var s : base.stations()) for (String id : ids(s.id())) {
            rooms.add(id.equals(s.id()) ? s : new EdConfig.Station(id, s.name()+" · "+id, s.type(), s.open(), s.standby()));
        }
        var shifts = base.availabilityChanges().stream().flatMap(c -> ids(c.resource()).stream()
                .map(id -> new EdConfig.AvailabilityChange(c.at(), id, c.available(), c.note()))).toList();
        for (var stage : base.stages().values()) {
            if (stage.kind()!=EdConfig.Kind.SERVICE) continue;
            require(staff.stream().anyMatch(s -> !s.isOnCall() && s.qualifications().contains(stage.qualification())),
                    "Keep a scheduled staff member qualified for "+stage.label());
            if (stage.stationType()!=null) require(rooms.stream().anyMatch(r -> r.initiallyOpen() && r.type().equals(stage.stationType())),
                    "Keep an open room for "+stage.label());
        }
        var oc = base.onCall();
        if (oc!=null) {
            var bays = oc.rooms().stream().flatMap(id -> ids(id).stream()).toList();
            oc = bays.isEmpty() || staff.stream().noneMatch(EdConfig.Staff::isOnCall) ? null :
                    new EdConfig.OnCall(oc.stage(), oc.queueTrigger(), oc.waitTriggerMinutes(), oc.ackMinutes(),
                            oc.travelMinutes(), oc.escalateAfterMinutes(), oc.quietMinutes(), oc.minimumMinutes(), bays);
        }
        String hash = EdConfig.sha256((base.hash()+json()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var result = new EdConfig(base.version(),base.notice(),base.clock(),base.arrivals(),base.levels(),
                List.copyOf(staff),List.copyOf(rooms),shifts,base.stages(),base.pathways(),base.parallelGroups(),
                base.advisor(),oc,base.reasons(),base.targets(),hash);
        var problems = result.problems();
        require(problems.isEmpty(), String.join(", ",problems));
        return result;
    }
}
