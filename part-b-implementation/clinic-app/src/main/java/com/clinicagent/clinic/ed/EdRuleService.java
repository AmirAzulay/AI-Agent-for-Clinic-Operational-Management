package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdRecords.AdvisorMode;
import com.clinicagent.clinic.ed.EdRecords.Diagnostics;
import com.clinicagent.clinic.ed.EdRecords.Outcome;
import com.clinicagent.clinic.ed.EdRecords.PatientRecord;
import com.clinicagent.clinic.ed.EdRecords.Policy;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The AI engine's rules in force, and changes to them. A change (proposed by the AI agent as rule designer, or by a
 * manager) is tested at once on the same {@value #DAYS} days at three traffic levels, the current rules against the
 * changed ones with the same patients and no model calls. A manager then approves or rejects it; only approved
 * changes apply, to the AI-improved days started after that.
 */
@Service
public class EdRuleService {

    public static final int DAYS = 20;
    public static final long FIRST_SEED = 5001;
    public static final List<Double> TRAFFIC = List.of(1.0, 1.4, 1.8);
    static final Policy AI_IMPROVED = new Policy(Diagnostics.SMART, AdvisorMode.AUTO);

    private final EdService ed;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();

    public EdRuleService(EdService ed, JdbcTemplate jdbc) {
        this.ed = ed;
        this.jdbc = jdbc;
    }

    @PostConstruct
    void install() {
        ed.setRulesSource(this::current);
    }

    /** The defaults from the config with every approved change applied, oldest first. */
    public EdRules current() {
        EdRules rules = EdRules.defaults(ed.config());
        for (Map<String, Object> row : jdbc.queryForList(
                "select setting, new_value from ed_rule_proposals where status = 'APPROVED' order by decided_at, id")) {
            String key = (String) row.get("setting");
            double v = ((Number) row.get("new_value")).doubleValue();
            if (EdRules.check(key, v).isEmpty()) rules = rules.with(key, v);
        }
        return rules;
    }

    /** One setting as shown to people: what the rule does, its value now, its default and range. */
    public record RuleView(String key, String rule, String label, String description, double value, double defaultValue,
                           double min, double max, double step) {
    }

    public List<RuleView> rules() {
        EdRules now = current();
        EdRules defaults = EdRules.defaults(ed.config());
        return EdRules.KNOBS.stream().map(k -> new RuleView(k.key(), k.rule(), k.label(), k.description(), now.get(k.key()),
                defaults.get(k.key()), k.min(), k.max(), k.step())).toList();
    }

    /** Totals over the test days at one traffic level, for the rules now and the changed rules. */
    public record Totals(int walkedOut, int completed, int stillInEd, double averageTimeInEdMinutes) {
    }

    public record LevelResult(double traffic, Totals now, Totals changed) {
    }

    public record TestResult(int days, long firstSeed, List<LevelResult> levels, Totals now, Totals changed, String verdict,
                             String summary, Map<String, Double> rulesNow) {
    }

    public record Proposal(long id, Instant createdAt, String proposedBy, Long basedOnRun, String setting, String rule,
                           String label, double oldValue, double newValue, String why, String status, String verdict,
                           TestResult result, String decidedBy, Instant decidedAt) {
    }

    /** Checks and tests one rule change, and stores it as TESTED for a manager to approve or reject. */
    public Proposal propose(String setting, Double value, String why, String proposedBy, Long basedOnRun) {
        Optional<String> problem = EdRules.check(setting, value);
        if (problem.isEmpty() && (why == null || why.strip().length() < 10)) problem = Optional.of("give a reason of at least 10 characters");
        EdRules now = current();
        if (problem.isEmpty() && now.get(setting) == EdRules.knob(setting).map(k -> snap(value, k)).orElse(value))
            problem = Optional.of("%s is already %s".formatted(setting, EdRules.fmt(now.get(setting))));
        if (problem.isPresent()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, problem.get());
        double v = snap(value, EdRules.knob(setting).orElseThrow());
        TestResult result = test(now, now.with(setting, v));
        Long id = jdbc.queryForObject("""
                insert into ed_rule_proposals (proposed_by, based_on_run, setting, old_value, new_value, why, status, verdict, result)
                values (?, ?, ?, ?, ?, ?, 'TESTED', ?, ?::jsonb) returning id""", Long.class,
                proposedBy, basedOnRun, setting, now.get(setting), v, why.strip(), result.verdict(), write(result));
        return find(id).orElseThrow();
    }

    /** The same days with the rules now and with the changed rules: same patients, no model calls. */
    public TestResult test(EdRules now, EdRules changed) {
        List<LevelResult> levels = new ArrayList<>();
        for (double traffic : TRAFFIC) {
            List<PatientRecord> a = new ArrayList<>();
            List<PatientRecord> b = new ArrayList<>();
            for (long seed = FIRST_SEED; seed < FIRST_SEED + DAYS; seed++) {
                EdInputs inputs = EdInputs.generate(ed.config(), seed, traffic);
                a.addAll(new EdSimulator(ed.config(), inputs, AI_IMPROVED, now).runToEnd().records().patients());
                b.addAll(new EdSimulator(ed.config(), inputs, AI_IMPROVED, changed).runToEnd().records().patients());
            }
            levels.add(new LevelResult(traffic, totals(a), totals(b)));
        }
        Totals n = sum(levels, true);
        Totals c = sum(levels, false);
        String verdict = verdict(n, c);
        String summary = "Over %d days at each of %d traffic levels: walk-outs %d → %d, completed %d → %d, still in the ED at "
                + "midnight %d → %d, average time in the ED %.0f → %.0f min.";
        return new TestResult(DAYS, FIRST_SEED, levels, n, c, verdict, summary.formatted(DAYS, TRAFFIC.size(), n.walkedOut(),
                c.walkedOut(), n.completed(), c.completed(), n.stillInEd(), c.stillInEd(), n.averageTimeInEdMinutes(),
                c.averageTimeInEdMinutes()), now.values());
    }

    /** Better: fewer walk-outs without fewer completed, or more completed without more walk-outs. */
    static String verdict(Totals now, Totals changed) {
        int walk = Integer.compare(changed.walkedOut(), now.walkedOut());
        int done = Integer.compare(changed.completed(), now.completed());
        if (walk == 0 && done == 0) return "SAME";
        if (walk <= 0 && done >= 0) return "BETTER";
        if (walk >= 0 && done <= 0) return "WORSE";
        return "MIXED";
    }

    public Proposal approve(long id, String user) {
        Proposal p = find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no rule change " + id));
        if (!"TESTED".equals(p.status())) throw new ResponseStatusException(HttpStatus.CONFLICT, "this change is already " + p.status().toLowerCase());
        if (!current().values().equals(p.result().rulesNow()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "the rules changed since this was tested, propose it again to retest it");
        jdbc.update("update ed_rule_proposals set status = 'APPROVED', decided_by = ?, decided_at = now() where id = ?", user, id);
        return find(id).orElseThrow();
    }

    public Proposal reject(long id, String user) {
        Proposal p = find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no rule change " + id));
        if (!"TESTED".equals(p.status())) throw new ResponseStatusException(HttpStatus.CONFLICT, "this change is already " + p.status().toLowerCase());
        jdbc.update("update ed_rule_proposals set status = 'REJECTED', decided_by = ?, decided_at = now() where id = ?", user, id);
        return find(id).orElseThrow();
    }

    /** Undoes an approved change (the rules go back to what they were without it). */
    public Proposal revert(long id, String user) {
        Proposal p = find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no rule change " + id));
        if (!"APPROVED".equals(p.status())) throw new ResponseStatusException(HttpStatus.CONFLICT, "only an approved change can be undone");
        jdbc.update("update ed_rule_proposals set status = 'REJECTED', decided_by = ?, decided_at = now() where id = ?",
                user + " (undone)", id);
        return find(id).orElseThrow();
    }

    public List<Proposal> list(int limit) {
        return jdbc.query("select * from ed_rule_proposals order by id desc limit ?", (rs, i) -> map(rs), limit);
    }

    public Optional<Proposal> find(long id) {
        return jdbc.query("select * from ed_rule_proposals where id = ?", (rs, i) -> map(rs), id).stream().findFirst();
    }

    private Proposal map(java.sql.ResultSet rs) throws java.sql.SQLException {
        String setting = rs.getString("setting");
        EdRules.Knob k = EdRules.knob(setting).orElse(null);
        TestResult result;
        try {
            result = json.readValue(rs.getString("result"), TestResult.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable rule test result", e);
        }
        java.sql.Timestamp decided = rs.getTimestamp("decided_at");
        long run = rs.getLong("based_on_run");
        return new Proposal(rs.getLong("id"), rs.getTimestamp("created_at").toInstant(), rs.getString("proposed_by"),
                rs.wasNull() ? null : run, setting, k == null ? setting : k.rule(), k == null ? setting : k.label(),
                rs.getDouble("old_value"), rs.getDouble("new_value"), rs.getString("why"), rs.getString("status"),
                rs.getString("verdict"), result, rs.getString("decided_by"), decided == null ? null : decided.toInstant());
    }

    private static double snap(double v, EdRules.Knob k) {
        double steps = Math.round((v - k.min()) / k.step());
        return Math.round((k.min() + steps * k.step()) * 100) / 100.0;
    }

    private static Totals totals(List<PatientRecord> patients) {
        int walked = 0, done = 0, still = 0;
        long minutes = 0;
        int counted = 0;
        for (PatientRecord p : patients) {
            if (p.outcome() == Outcome.WALKED_OUT) walked++;
            else if (p.outcome() == Outcome.IN_PROGRESS) still++;
            else done++;
            if (p.departedMinute() != null && p.outcome() != Outcome.WALKED_OUT) {
                minutes += p.departedMinute() - p.arrivalMinute();
                counted++;
            }
        }
        return new Totals(walked, done, still, counted == 0 ? 0 : Math.round(10.0 * minutes / counted) / 10.0);
    }

    private static Totals sum(List<LevelResult> levels, boolean now) {
        int w = 0, c = 0, s = 0;
        double t = 0;
        for (LevelResult l : levels) {
            Totals x = now ? l.now() : l.changed();
            w += x.walkedOut();
            c += x.completed();
            s += x.stillInEd();
            t += x.averageTimeInEdMinutes();
        }
        return new Totals(w, c, s, Math.round(10.0 * t / levels.size()) / 10.0);
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The rules now, as text for the agent: each setting, its value, default and range. */
    public String rulesText() {
        StringBuilder s = new StringBuilder();
        for (RuleView r : rules()) {
            s.append("- %s = %s (default %s, allowed %s to %s): %s\n".formatted(r.key(), EdRules.fmt(r.value()),
                    EdRules.fmt(r.defaultValue()), EdRules.fmt(r.min()), EdRules.fmt(r.max()), r.description()));
        }
        return s.toString();
    }

    /** Past proposals in short, so the agent does not propose the same thing twice. */
    public String historyText(int limit) {
        StringBuilder s = new StringBuilder();
        for (Proposal p : list(limit)) {
            s.append("- %s %s → %s: %s, %s\n".formatted(p.setting(), EdRules.fmt(p.oldValue()), EdRules.fmt(p.newValue()),
                    p.verdict().toLowerCase(), p.status().toLowerCase()));
        }
        return s.isEmpty() ? "(none yet)\n" : s.toString();
    }
}
