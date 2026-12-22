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
 * The ED AI agent: an event-driven loop over the configured model API with the backend's checked tools.
 * EdService wakes it (a queue forming, a long wait for a clinician) at most every 45 simulated
 * minutes and 20 times a run, pauses the simulated clock meanwhile, and gives it a budget. Each wake
 * sends a short text state (not the whole flow), allows at most {@value #MAX_TURNS} model turns, and
 * stops early if the next turn could exceed the budget.
 *
 * <p>It runs only when all of these hold: {@code ed.agent.llm.enabled=true} (ED_AGENT_LLM_ENABLED),
 * the model's API key is set (OPENAI_API_KEY, ANTHROPIC_API_KEY or GEMINI_API_KEY), a manager turned it on for the run going and confirmed the cost.
 * The agent never assigns urgency, orders tests or bypasses a gate: its tools cannot, and the
 * backend checks every call as it checks a manager's.
 */
@Component
public class EdAgentLoop implements EdAgentHook {

    static final int MAX_TURNS = 4;
    /** US dollars per million tokens (input, output), prompts under 100K tokens. */
    static final Map<String, double[]> PRICES = Map.of(
            OpenAiEdAgentBrain.MODEL, new double[] {0.75, 4.50},
            "claude-haiku-5-5", new double[] {0.10, 0.50},
            "claude-sonnet-5-5", new double[] {2.00, 10.00},
            "claude-opus-5-5", new double[] {4.00, 20.00},
            // Google's standard paid rates (output includes thinking). The free tier costs nothing, the cap counts as paid.
            "gemini-2.5-flash-lite", new double[] {0.10, 0.40},
            "gemini-3.1-flash-lite", new double[] {0.25, 1.50},
            "gemini-3.5-flash-lite", new double[] {0.30, 2.50});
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
            Your levers: put a nurse on discharges (or triage) first for a while when that queue is clearly the longest
            one they can work on, page an on-call doctor earlier when the doctor queue is clearly growing, open X-ray
            room 2 earlier if it is closed, reorder one patient's tests. A person kept on a stage takes that stage
            first and other work only while it is empty, use it for 30 to 90 min. The server refuses it while another
            stage that person can do has a longer queue, and only for stages in their "can do" list.
            Read the state before acting: never ask to open a room that is already open, never page when no on-call
            doctor is "at home", never repeat an action the server just refused.
            When no action clearly helps, do nothing. Use at most 2 tool calls. Give every action a short, specific
            reason (at least 10 characters). End with one sentence on what you did and why.""";

    /** The advisor: it watches the AI-improved day and only suggests, so it can never make the day worse. */
    static final String ADVISOR_SYSTEM = """
            You are the operations advisor of a SYNTHETIC emergency-department simulation (demonstration data only).
            You advise the ED manager during the day. You never act: your only tool records a suggestion for the
            manager. Never give clinical advice (urgency, tests, treatment). Talk about flow only: queues, staff,
            rooms, on-call doctors.
            The AI engine's fixed rules already: pick the best test order, see patients about to walk out sooner,
            open X-ray room 2 at a queue of 3, keep the triage nurses free, page an on-call doctor when the doctor
            queue is long. Do not suggest what the rules already do or what the state shows is already done.
            When something stands out, record ONE suggestion: name the bottleneck with its numbers (how many wait,
            the longest wait), what is likely causing it, and one concrete thing the manager could do now (for
            example move a named nurse, call extra help, prepare beds for admissions). Keep it under 60 words.
            If nothing stands out, record nothing and say "Nothing to add".""";

    /** The rule designer: after a day, proposes changing one rule setting, which the app then tests on many days. */
    static final String DESIGNER_SYSTEM = """
            You design rules for the AI engine of a SYNTHETIC emergency-department simulation (demonstration data).
            You get one finished day of the AI-improved process, the rule settings in force with their allowed
            ranges, and earlier proposals with their test results. Propose exactly ONE change to ONE setting with
            the tool, the one most likely to reduce walk-outs without completing fewer patients, judging from where
            this day's patients waited longest. Do not repeat a change already tested. The app tests your change on
            60 days with the same patients and shows a manager the result: a change that tests worse is never used.
            Give a reason of one or two sentences that names the evidence from the day.""";

    private final EdService ed;
    private final EdToolService tools;
    private final com.clinicagent.clinic.ed.EdRuleService ruleService;
    private final String model;
    private boolean enabled;
    private boolean actor;
    private EdAgentBrain brain;

    public EdAgentLoop(EdService ed, EdToolService tools, com.clinicagent.clinic.ed.EdRuleService ruleService,
                       @Value("${ed.agent.llm.enabled:false}") boolean enabled,
                       @Value("${ed.agent.model:claude-haiku-5-5}") String model,
                       @Value("${ed.agent.mode:ADVISOR}") String mode) {
        this.ed = ed;
        this.tools = tools;
        this.ruleService = ruleService;
        this.enabled = enabled;
        this.model = model;
        this.actor = "ACTOR".equalsIgnoreCase(mode);
    }

    @Override
    public boolean actsOnItsOwnDay() {
        return actor;
    }

    /** Tests: ACTOR (acts on its own copy of the day) or ADVISOR (suggestions only). */
    public void setActorForTests(boolean actor) {
        this.actor = actor;
    }

    public String mode() {
        return actor ? "ACTOR" : "ADVISOR";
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
        if (brain == null && !hasApiKey()) return Optional.of(keyName() + " is not set on this server");
        return Optional.empty();
    }

    private boolean gemini() {
        return model.startsWith("gemini-");
    }

    String keyName() {
        if (OpenAiEdAgentBrain.MODEL.equals(model)) return OpenAiEdAgentBrain.API_KEY_ENV;
        return gemini() ? GeminiEdAgentBrain.API_KEY_ENV : "ANTHROPIC_API_KEY";
    }

    private boolean hasApiKey() {
        String key = System.getenv(keyName());
        return key != null && !key.isBlank();
    }

    private synchronized EdAgentBrain brain() {
        if (brain == null) brain = OpenAiEdAgentBrain.MODEL.equals(model) ? new OpenAiEdAgentBrain()
                : gemini() ? new GeminiEdAgentBrain(model) : new AnthropicEdAgentBrain(model);
        return brain;
    }

    @Override
    public WakeResult wake(long runId, String trigger, double budgetUsd) {
        if (unavailableReason().isPresent()) return new WakeResult(0, 0, 0, 0, "Not run: " + unavailableReason().get());
        double[] price = PRICES.get(model);
        double turnCeiling = (TURN_INPUT_ESTIMATE * price[0] + AnthropicEdAgentBrain.MAX_OUTPUT_TOKENS * price[1]) / 1_000_000;
        // Offer only the tools that can work now: a small model otherwise keeps asking for what is already done.
        Map<String, String> blocked = actor ? ed.blockedAgentTools(runId) : Map.of();
        List<EdAgentBrain.ToolSpec> offered = toolSpecs().stream().filter(t -> actor ? !blocked.containsKey(t.name())
                : t.name().equals("suggest_ed_action")).toList();
        EdAgentBrain.Session session = brain().open(actor ? SYSTEM : ADVISOR_SYSTEM, offered);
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
            try {
                turn = t == 0 ? session.send("Woken because " + trigger + ".\n\n" + state(runId) + notOffered(blocked))
                        : session.sendResults(results(turn));
            } catch (OpenAiEdAgentBrain.LimitError error) {
                double cost = (in * price[0] + out * price[1]) / 1_000_000;
                return new WakeResult(cost, in, out, calls, "The agent call failed. " + error.getMessage(), error.stop);
            }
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

    /** What the rule designer did: the proposal it made (tested), or why there is none. */
    public record DesignResult(com.clinicagent.clinic.ed.EdRuleService.Proposal proposal, String note, double costUsd) {
    }

    static final EdAgentBrain.ToolSpec PROPOSE_RULE = new EdAgentBrain.ToolSpec("propose_rule_change",
            "Propose changing ONE rule setting to a new value within its allowed range. The app tests it at once on 60 "
                    + "days and a manager decides. Rejected if the setting is unknown, the value is out of range or unchanged.",
            Map.of("setting", Map.of("type", "string", "description", "the setting key, e.g. pageQueueTrigger"),
                    "value", Map.of("type", "number"),
                    "reason", Map.of("type", "string", "description", "the evidence from the day, one or two sentences")),
            List.of("setting", "value", "reason"));

    /**
     * The rule designer: reads a finished AI-improved day, proposes one rule change, and the app tests it. At most
     * two model turns (one retry if the server refuses the first proposal). Counts toward the agent's daily cap.
     */
    public DesignResult designRule(long runId, String by) {
        if (unavailableReason().isPresent()) return new DesignResult(null, "Not run: " + unavailableReason().get(), 0);
        double[] price = PRICES.get(model);
        double budget = Math.min(EdService.AGENT_RUN_CAP_USD, ed.agentBudgetLeftToday());
        double turnCeiling = (TURN_INPUT_ESTIMATE * price[0] + AnthropicEdAgentBrain.MAX_OUTPUT_TOKENS * price[1]) / 1_000_000;
        if (budget < turnCeiling) return new DesignResult(null, "Not run: today's AI agent spending cap is reached", 0);
        EdAgentBrain.Session session = brain().open(DESIGNER_SYSTEM, List.of(PROPOSE_RULE));
        long in = 0, out = 0;
        com.clinicagent.clinic.ed.EdRuleService.Proposal proposal = null;
        String note = "";
        EdAgentBrain.Turn turn;
        try {
            turn = session.send(dayText(runId) + "\nRule settings in force:\n" + ruleService.rulesText()
                + "\nEarlier proposals (setting old → new: test verdict, decision):\n" + ruleService.historyText(15));
        } catch (RuntimeException e) {
            String why = String.valueOf(e.getMessage());
            return new DesignResult(null, "The model call failed: " + (why.contains(" 429")
                    ? why.contains("daily quota") ? "the free tier's daily quota is used up, try again tomorrow" : "the model's rate limit was reached, try again in a minute"
                    : truncate(why, 200)), 0);
        }
        for (int t = 0; t < 2; t++) {
            in += turn.inputTokens();
            out += turn.outputTokens();
            if (!turn.text().isBlank()) note = turn.text();
            if (turn.calls().isEmpty()) break;
            List<EdAgentBrain.ToolOutcome> results = new ArrayList<>();
            for (EdAgentBrain.ToolCall c : turn.calls()) {
                if (proposal != null || !c.name().equals(PROPOSE_RULE.name())) {
                    results.add(new EdAgentBrain.ToolOutcome(c.id(), "only one proposal per day", true));
                    continue;
                }
                try {
                    Object v = c.input().get("value");
                    Double value = v instanceof Number n ? n.doubleValue() : v == null ? null : Double.valueOf(v.toString());
                    proposal = ruleService.propose(str(c.input(), "setting"), value, str(c.input(), "reason"), "AI agent (" + model + ")", runId);
                    results.add(new EdAgentBrain.ToolOutcome(c.id(), "Tested: " + proposal.result().summary(), false));
                } catch (org.springframework.web.server.ResponseStatusException | NumberFormatException e) {
                    String why = e instanceof org.springframework.web.server.ResponseStatusException r ? r.getReason() : "value must be a number";
                    results.add(new EdAgentBrain.ToolOutcome(c.id(), "Refused: " + why, true));
                }
            }
            if (proposal != null || t == 1) break;
            try {
                turn = session.sendResults(results);
            } catch (RuntimeException e) {
                note = "the model call failed on the retry";
                break;
            }
        }
        double cost = (in * price[0] + out * price[1]) / 1_000_000;
        String summary = proposal != null ? "Proposed %s %s → %s: %s".formatted(proposal.setting(), fmt(proposal.oldValue()),
                fmt(proposal.newValue()), proposal.verdict().toLowerCase()) : note.isBlank() ? "no proposal" : truncate(note, 300);
        ed.recordAgentCall(runId, model, "rule designer (" + by + ")",
                new WakeResult(cost, in, out, proposal == null ? 0 : 1, summary));
        return new DesignResult(proposal, summary, cost);
    }

    private static String fmt(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    /** A finished day in short for the rule designer: outcomes, where patients waited, what the rules did. */
    String dayText(long runId) {
        EdService.RunView v = ed.view(runId).orElseThrow();
        var records = v.records();
        StringBuilder s = new StringBuilder("The day (AI-improved process, run " + runId + "):\n");
        var patients = records.patients();
        long walked = patients.stream().filter(p -> p.outcome() == com.clinicagent.clinic.ed.EdRecords.Outcome.WALKED_OUT).count();
        long still = patients.stream().filter(p -> p.outcome() == com.clinicagent.clinic.ed.EdRecords.Outcome.IN_PROGRESS).count();
        s.append("Patients %d, walked out %d, still in the ED at midnight %d, completed %d.\n".formatted(patients.size(), walked,
                still, patients.size() - walked - still));
        Map<Integer, Long> walkedByLevel = patients.stream().filter(p -> p.outcome() == com.clinicagent.clinic.ed.EdRecords.Outcome.WALKED_OUT)
                .collect(Collectors.groupingBy(com.clinicagent.clinic.ed.EdRecords.PatientRecord::level, java.util.TreeMap::new, Collectors.counting()));
        if (!walkedByLevel.isEmpty()) s.append("Walked out by priority level: ").append(walkedByLevel).append(".\n");
        s.append("Waits by stage (patients, average wait min, longest wait min):\n");
        records.stages().stream().filter(st -> st.readyMinute() != null && st.startedMinute() != null)
                .collect(Collectors.groupingBy(StageRecord::stage, LinkedHashMap::new, Collectors.toList()))
                .forEach((stage, list) -> {
                    var waits = list.stream().mapToInt(st -> st.startedMinute() - st.readyMinute()).summaryStatistics();
                    if (waits.getMax() > 0) s.append("- %s: %d, %.0f, %d\n".formatted(stage, waits.getCount(), waits.getAverage(), waits.getMax()));
                });
        Map<String, Long> decisions = records.events().stream().filter(e -> !"PATIENT".equals(e.actor()))
                .filter(e -> e.type().startsWith("PAGE_") || e.type().equals("PRIORITY_RAISED") || e.type().equals("ADVISOR_ACTION")
                        || e.type().equals("ACTION_EXECUTED") || e.type().equals("SMART_ORDER"))
                .collect(Collectors.groupingBy(e -> e.type(), java.util.TreeMap::new, Collectors.counting()));
        if (!decisions.isEmpty()) s.append("What the rules did (event counts): ").append(decisions).append(".\n");
        return s.toString();
    }

    /** Runs the tool calls of the last turn through the checked tools. */
    private List<EdAgentBrain.ToolOutcome> results(EdAgentBrain.Turn turn) {
        List<EdAgentBrain.ToolOutcome> out = new ArrayList<>();
        for (EdAgentBrain.ToolCall c : turn.calls()) {
            String reason = str(c.input(), "reason");
            // The advisor never acts: whatever the model asks for, only a suggestion can go through.
            ToolResult r = !actor && !c.name().equals("suggest_ed_action")
                    ? ToolResult.rejected("the advisor only records suggestions, it cannot " + c.name())
                    : switch (c.name()) {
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
                        "Put one staff member on one stage first (e.g. nurse RN-3 on DISCHARGE) for 15 to 180 simulated minutes: "
                                + "they take that stage first and other work only when nobody waits for it. Rejected if they are off "
                                + "shift, not qualified, on call, or another stage they can do has a longer queue.",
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

    /** Tells the model which tools it does not have on this wake, and why. */
    static String notOffered(Map<String, String> blocked) {
        if (blocked.isEmpty()) return "";
        return "Not available on this wake (the server would refuse them):\n- " + blocked.entrySet().stream()
                .map(e -> e.getKey() + ": " + e.getValue()).collect(Collectors.joining("\n- ")) + "\n";
    }

    /** A short text picture of run B now: about a thousand tokens. */
    String state(long runId) {
        EdService.RunView v = ed.view(runId).orElseThrow();
        EdViews.Flow f = EdViews.flow(ed.configFor(v.runId()), v.records(), v.resources(), v.openExceptions(), v.nowMinute(), v.finished(), v.clock());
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
        s.append("Staff (id, role, can do, now):\n");
        for (EdViews.ResourceFlow r : f.resources()) {
            if (!"STAFF".equals(r.kind())) continue;
            s.append("- %s %s %s: %s\n".formatted(r.id(), r.role(), r.qualifications(), r.state()));
        }
        s.append("Rooms (id, kind, now):\n");
        List<String> openStandby = new ArrayList<>();
        for (EdViews.ResourceFlow r : f.resources()) {
            if ("STAFF".equals(r.kind())) continue;
            boolean closed = "CLOSED".equals(r.state());
            if (r.standby() && !closed) openStandby.add(r.id());
            s.append("- %s %s: %s%s\n".formatted(r.id(), r.role(), closed ? "closed" : "open, " + r.state().toLowerCase(),
                    r.standby() && closed ? " (standby room, can be opened)" : ""));
        }
        if (!openStandby.isEmpty()) s.append("Already open, do not ask to open: ").append(String.join(", ", openStandby)).append(".\n");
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
