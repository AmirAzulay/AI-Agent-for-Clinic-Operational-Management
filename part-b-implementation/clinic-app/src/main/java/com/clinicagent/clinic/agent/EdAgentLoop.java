package com.clinicagent.clinic.agent;

import com.clinicagent.clinic.ed.EdAgentHook;
import com.clinicagent.clinic.ed.EdRecords.StageRecord;
import com.clinicagent.clinic.ed.EdRecords.StageStatus;
import com.clinicagent.clinic.ed.EdService;
import com.clinicagent.clinic.ed.EdViews;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The ED AI agent: an event-driven loop over the Claude API with the backend's checked tools.
 * EdService wakes it (a queue forming, a long wait for a clinician) at most every 45 simulated
 * minutes and 20 times a run, pauses the simulated clock meanwhile, and gives it a budget. Each wake
 * sends a short text state (not the whole flow), allows at most {@value #MAX_TURNS} model turns, and
 * stops early if the next turn could exceed the budget.
 *
 * <p>It runs only when all of these hold: {@code ed.agent.llm.enabled=true} (ED_AGENT_LLM_ENABLED),
 * ANTHROPIC_API_KEY is set, a manager turned it on for the run going and confirmed the cost.
 * The agent never assigns urgency, orders tests or bypasses a gate: its tools cannot, and the
 * backend checks every call as it checks a manager's.
 */
@Component
public class EdAgentLoop implements EdAgentHook {

    static final int MAX_TURNS = 4;
    /** US dollars per million tokens (input, output), prompts under 100K tokens. */
    static final Map<String, double[]> PRICES = Map.of(
            "claude-haiku-5-5", new double[] {0.10, 0.50},
            "claude-sonnet-5-5", new double[] {2.00, 10.00},
            "claude-opus-5-5", new double[] {4.00, 20.00});
    /** A rough ceiling for one turn's input, to check the budget before calling. */
    static final long TURN_INPUT_ESTIMATE = 6_000;

    static final String SYSTEM = """
            You are the operations agent of a SYNTHETIC emergency-department simulation (demonstration data only).
            Goal: fewer walkouts, shorter waits and more patients completed, with no more staff hours than needed.
            You may only use your tools, the backend checks every call and rejects anything not allowed.
            Hard rules: never assign or change clinical urgency, never order or skip tests, never move a patient
            past a required gate. You decide operations only: which ready station first, opening the standby room,
            and suggestions for staff.
            You run your own copy of the day (the same patients) on top of the AI engine's rules, which already:
            pick the best test order, see patients about to walk out sooner, open X-ray room 2 at a queue of 3, and page
            an on-call doctor at 4 waiting for a doctor or a 45 min wait. Your results are compared with the same day
            without you, so act only where you add something the rules do not.
            What is known about this ED: discharges (nurses) and the single X-ray room are the usual bottlenecks once
            the on-call doctors are in. Patients walk out while waiting for a first doctor.
            Your levers: keep a nurse on discharges (or triage) for a while when that queue grows, page an on-call
            doctor earlier when the doctor queue is clearly growing, open X-ray room 2 earlier, reorder one patient's
            tests. Keeping a person on one stage takes them off everything else, use it for 30 to 90 min and only
            when another qualified person still covers the other stages.
            When no action clearly helps, do nothing. Use at most 2 tool calls. Give every action a short, specific
            reason (at least 10 characters). End with one sentence on what you did and why.""";

    private final EdService ed;
    private final EdToolService tools;
    private final String model;
    private boolean enabled;
    private EdAgentBrain brain;

    public EdAgentLoop(EdService ed, EdToolService tools,
                       @Value("${ed.agent.llm.enabled:false}") boolean enabled,
                       @Value("${ed.agent.model:claude-haiku-5-5}") String model) {
        this.ed = ed;
        this.tools = tools;
        this.enabled = enabled;
        this.model = model;
    }

    @PostConstruct
    void install() {
        ed.setAgent(this);
    }

    /** Tests only: a scripted model instead of the Claude API, and the server flag on. */
    public void useForTests(EdAgentBrain fake) {
        this.brain = fake;
        this.enabled = fake != null;
    }

    @Override
    public String model() {
        return model;
    }

    @Override
    public Optional<String> unavailableReason() {
        if (!enabled) return Optional.of("The AI agent is switched off on this server (set ED_AGENT_LLM_ENABLED=true to allow it)");
        if (!PRICES.containsKey(model)) return Optional.of("No price is known for model " + model + ", so its cost cannot be capped");
        if (brain == null && !hasApiKey()) return Optional.of("ANTHROPIC_API_KEY is not set on this server");
        return Optional.empty();
    }

    private static boolean hasApiKey() {
        String key = System.getenv("ANTHROPIC_API_KEY");
        return key != null && !key.isBlank();
    }

    private synchronized EdAgentBrain brain() {
        if (brain == null) brain = new AnthropicEdAgentBrain(model);
        return brain;
    }

    @Override
    public WakeResult wake(long runId, String trigger, double budgetUsd) {
        if (unavailableReason().isPresent()) return new WakeResult(0, 0, 0, 0, "Not run: " + unavailableReason().get());
        double[] price = PRICES.get(model);
        double turnCeiling = (TURN_INPUT_ESTIMATE * price[0] + AnthropicEdAgentBrain.MAX_OUTPUT_TOKENS * price[1]) / 1_000_000;
        EdAgentBrain.Session session = brain().open(SYSTEM, toolSpecs());
        long in = 0, out = 0;
        int calls = 0;
        String said = "";
        EdAgentBrain.Turn turn = null;
        for (int t = 0; t < MAX_TURNS; t++) {
            double spent = (in * price[0] + out * price[1]) / 1_000_000;
            if (spent + turnCeiling > budgetUsd) {
                said = "stopped early to stay within the budget";
                break;
            }
            turn = t == 0 ? session.send("Woken because " + trigger + ".\n\n" + state(runId)) : session.sendResults(results(turn));
            in += turn.inputTokens();
            out += turn.outputTokens();
            if (!turn.text().isBlank()) said = turn.text();
            if (turn.calls().isEmpty()) break;
            calls += turn.calls().size();
            if (t == MAX_TURNS - 1) said = "stopped after " + MAX_TURNS + " turns";
        }
        double cost = (in * price[0] + out * price[1]) / 1_000_000;
        return new WakeResult(cost, in, out, calls, said.isBlank() ? "no action" : truncate(said, 400));
    }

    /** Runs the tool calls of the last turn through the checked tools. */
    private List<EdAgentBrain.ToolOutcome> results(EdAgentBrain.Turn turn) {
        List<EdAgentBrain.ToolOutcome> out = new ArrayList<>();
        for (EdAgentBrain.ToolCall c : turn.calls()) {
            String reason = str(c.input(), "reason");
            ToolResult r = switch (c.name()) {
                case "open_ed_station" -> tools.openEdStation(str(c.input(), "stationId"), reason);
                case "route_ed_patient" -> tools.routeEdPatient(str(c.input(), "patientId"), str(c.input(), "stage"), reason);
                case "suggest_ed_action" -> tools.suggestEdAction(str(c.input(), "suggestion"));
                case "keep_staff_on_stage" -> tools.focusEdStaff(str(c.input(), "staffId"), str(c.input(), "stage"),
                        integer(c.input(), "minutes"), reason);
                case "page_on_call_doctor" -> tools.pageEdOnCall(reason);
                default -> ToolResult.rejected("unknown tool " + c.name());
            };
            out.add(new EdAgentBrain.ToolOutcome(c.id(), r.result(), !r.executed()));
        }
        return out;
    }

    private static Integer integer(Map<String, Object> input, String key) {
        Object v = input == null ? null : input.get(key);
        if (v instanceof Number n) return n.intValue();
        try {
            return v == null ? null : Integer.valueOf(v.toString().strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String str(Map<String, Object> input, String key) {
        Object v = input == null ? null : input.get(key);
        return v == null ? null : v.toString();
    }

    static List<EdAgentBrain.ToolSpec> toolSpecs() {
        Map<String, Object> string = Map.of("type", "string");
        return List.of(
                new EdAgentBrain.ToolSpec("open_ed_station",
                        "Open the standby station (XR-2). Rejected unless its queue is at the trigger and a qualified person is free.",
                        Map.of("stationId", string, "reason", string), List.of("stationId", "reason")),
                new EdAgentBrain.ToolSpec("route_ed_patient",
                        "Send a patient to one READY station of an any-order group first (LAB_DRAW, TRANSFER_TO_IMAGING). "
                                + "Only the order changes, the request lapses after 30 simulated minutes.",
                        Map.of("patientId", string, "stage", string, "reason", string), List.of("patientId", "stage", "reason")),
                new EdAgentBrain.ToolSpec("keep_staff_on_stage",
                        "Keep one staff member on one stage only (e.g. nurse N-3 on DISCHARGE) for 15 to 180 simulated minutes: "
                                + "they take that stage first and nothing else. Rejected if they are off shift, not qualified or on call.",
                        Map.of("staffId", string, "stage", string, "minutes", Map.of("type", "integer"), "reason", string),
                        List.of("staffId", "stage", "minutes", "reason")),
                new EdAgentBrain.ToolSpec("page_on_call_doctor",
                        "Page the next on-call doctor now (arrives in about 20 min, opens an overflow exam room). Rejected unless "
                                + "someone is waiting for a first assessment and a doctor and a room are free.",
                        Map.of("reason", string), List.of("reason")),
                new EdAgentBrain.ToolSpec("suggest_ed_action",
                        "Write a suggestion for staff (e.g. staffing, a walkout risk). Changes nothing in the simulation.",
                        Map.of("suggestion", string), List.of("suggestion")));
    }

    /** A short text picture of run B now: about a thousand tokens. */
    String state(long runId) {
        EdService.RunView v = ed.view(runId).orElseThrow();
        EdViews.Flow f = EdViews.flow(ed.config(), v.records(), v.resources(), v.openExceptions(), v.nowMinute(), v.finished(), v.clock());
        StringBuilder s = new StringBuilder();
        s.append("Time ").append(f.now().clock()).append(" (arrivals stop 20:00, day ends 24:00).\n");
        s.append("Counts: arrived %d, in ED %d, completed %d, walked out %d.\n".formatted(f.counts().arrived(),
                f.counts().inProgress(), f.counts().completed(), f.counts().walkedOut()));
        if (f.bottleneck() != null) s.append("Bottleneck: ").append(f.bottleneck().label()).append(".\n");
        s.append("Stages (waiting / in progress / longest wait min):\n");
        for (EdViews.StageFlow st : f.stages()) {
            if (st.kind().equals("DELAY") || (st.waiting() == 0 && st.inProgress() == 0)) continue;
            s.append("- %s (%s): %d / %d / %s\n".formatted(st.stage(), st.label(), st.waiting(), st.inProgress(),
                    st.oldestWaitMinutes() == null ? "-" : st.oldestWaitMinutes()));
        }
        s.append("Staff and rooms:\n");
        for (EdViews.ResourceFlow r : f.resources()) {
            s.append("- %s %s: %s%s\n".formatted(r.id(), r.role(), r.state(), r.standby() ? " (standby)" : ""));
        }
        List<String> facts = v.live() ? ed.agentFacts(runId) : List.of();
        if (!facts.isEmpty()) s.append("On call and kept staff:\n- ").append(String.join("\n- ", facts)).append('\n');
        Set<String> anyOrder = Set.of("LAB_DRAW", "TRANSFER_TO_IMAGING");
        Map<String, List<String>> both = v.records().stages().stream()
                .filter(st -> st.status() == StageStatus.WAITING && anyOrder.contains(st.stage()))
                .collect(Collectors.groupingBy(StageRecord::patientId, LinkedHashMap::new,
                        Collectors.mapping(StageRecord::stage, Collectors.toList())));
        List<String> routable = both.entrySet().stream().filter(e -> e.getValue().size() > 1).limit(8)
                .map(e -> e.getKey() + " " + e.getValue()).toList();
        if (!routable.isEmpty()) s.append("Patients ready for both diagnostics branches: ").append(String.join(", ", routable)).append(".\n");
        List<String> recent = f.decisions().stream().limit(5)
                .map(e -> v.clock().apply(e.minute()) + " " + e.type() + " " + truncate(e.detail() == null ? "" : e.detail(), 120)).toList();
        if (!recent.isEmpty()) s.append("Recent decisions:\n- ").append(String.join("\n- ", recent)).append('\n');
        return s.toString();
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }
}
