package com.clinicagent.clinic.ed;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Runs a paired policy comparison ({@link EdComparison}) and stores it: the request, the report and
 * one header row per simulated day (BATCH run). The runs' patients, stages and events are not stored:
 * the simulation is deterministic, so opening a run replays it from its seed and config, giving the
 * same numbers the report was computed from.
 */
@Service
public class EdComparisonService {

    private final EdService ed;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public EdComparisonService(EdService ed, JdbcTemplate jdbc, ObjectMapper json) {
        this.ed = ed;
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Stored(Long id, Instant createdAt, String createdBy, boolean runsStored, List<Long> runIds,
                         EdComparison.Report report) {
    }

    public Stored compare(EdComparison.Request request, String user) {
        List<String> problems = EdComparison.problems(request);
        if (!problems.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.join(", ", problems));
        EdRules rules = ed.currentRules();
        EdComparison.Result result = EdComparison.run(ed.config(), request, rules, rules);
        Long id = jdbc.queryForObject("insert into ed_comparisons (created_by, request, report) values (?, ?::jsonb, ?::jsonb) returning id",
                Long.class, user, write(request), write(result.report()));
        List<Long> runIds = ed.storeBatchHeaders(result.runs().stream().map(EdComparison.Run::simulator).toList(), id, user);
        return new Stored(id, Instant.now(), user, true, runIds, result.report());
    }

    public Optional<Stored> find(long id) {
        List<Long> runIds = jdbc.queryForList("select id from ed_runs where comparison_id = ? order by id", Long.class, id);
        return jdbc.query("select * from ed_comparisons where id = ?", rs -> {
            if (!rs.next()) return Optional.<Stored>empty();
            return Optional.of(new Stored(rs.getLong("id"), rs.getTimestamp("created_at").toInstant(), rs.getString("created_by"),
                    !runIds.isEmpty(), runIds, read(rs.getString("report"))));
        }, id);
    }

    public record Listed(long id, Instant createdAt, String createdBy, Map<String, Object> request) {
    }

    @SuppressWarnings("unchecked")
    public List<Listed> list(int limit) {
        return jdbc.query("select id, created_at, created_by, request from ed_comparisons order by id desc limit ?",
                (rs, i) -> {
                    try {
                        return new Listed(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getString(3),
                                json.readValue(rs.getString(4), Map.class));
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException(e);
                    }
                }, limit);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private EdComparison.Report read(String value) {
        try {
            return json.readValue(value, EdComparison.Report.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
