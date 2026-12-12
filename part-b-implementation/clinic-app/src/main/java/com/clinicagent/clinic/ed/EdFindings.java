package com.clinicagent.clinic.ed;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Written conclusions about one ED run or one comparison (table {@code ed_findings}). Writing a
 * finding is validated like any tool action: it must name exactly one existing run or comparison
 * and carry enough text to be read on its own. It never changes a simulation.
 */
@Service
public class EdFindings {

    public static final int MIN_LENGTH = 20;
    public static final int MAX_LENGTH = 4000;

    private final JdbcTemplate jdbc;

    public EdFindings(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Finding(long id, Instant createdAt, Long runId, Long comparisonId, String author, String text) {
    }

    /** Why a finding cannot be saved, or empty if it can. */
    public Optional<String> check(Long runId, Long comparisonId, String text) {
        if ((runId == null) == (comparisonId == null)) {
            return Optional.of("name exactly one target: an ED run id or a comparison id");
        }
        if (runId != null && !exists("ed_runs", runId)) return Optional.of("no ED run " + runId);
        if (comparisonId != null && !exists("ed_comparisons", comparisonId)) return Optional.of("no comparison " + comparisonId);
        String t = text == null ? "" : text.strip();
        if (t.length() < MIN_LENGTH) return Optional.of("a finding needs at least " + MIN_LENGTH + " characters");
        if (t.length() > MAX_LENGTH) return Optional.of("a finding can have at most " + MAX_LENGTH + " characters");
        return Optional.empty();
    }

    /** Saves a finding that passed {@link #check}. */
    public long save(Long runId, Long comparisonId, String author, String text) {
        return jdbc.queryForObject("insert into ed_findings (ed_run_id, comparison_id, author, text) values (?, ?, ?, ?) returning id",
                Long.class, runId, comparisonId, author, text.strip());
    }

    public List<Finding> list(Long runId, Long comparisonId) {
        return jdbc.query("""
                select * from ed_findings
                where (?::bigint is null or ed_run_id = ?) and (?::bigint is null or comparison_id = ?)
                order by id desc limit 100""",
                (rs, i) -> new Finding(rs.getLong("id"), rs.getTimestamp("created_at").toInstant(),
                        (Long) rs.getObject("ed_run_id"), (Long) rs.getObject("comparison_id"), rs.getString("author"),
                        rs.getString("text")),
                runId, runId, comparisonId, comparisonId);
    }

    private boolean exists(String table, long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from " + table + " where id = ?)", Boolean.class, id));
    }
}
