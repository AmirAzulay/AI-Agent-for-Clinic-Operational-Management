package com.clinicagent.clinic;

import com.clinicagent.clinic.auth.AuthController.LoginRequest;
import com.clinicagent.clinic.auth.AuthController.LoginResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 0 smoke test: the application starts against a real PostgreSQL, Flyway applies the
 * schema and seed data, and the health endpoint reports UP for authenticated staff.
 */
class ClinicApplicationSmokeTest extends PostgresIntegrationTest {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TestRestTemplate rest;

    @Test
    void flywayCreatesTheInitialSchema() {
        List<String> tables = jdbc.queryForList(
                "select table_name from information_schema.tables where table_schema = 'public' order by table_name",
                String.class);

        assertThat(tables).contains(
                "users", "departments", "treatment_rooms", "doctors", "patients",
                "medications", "restock_requests", "alerts",
                "simulation_runs", "ai_scans", "ai_actions");
    }

    @Test
    void seedDataIsPresent() {
        Integer departments = jdbc.queryForObject("select count(*) from departments", Integer.class);
        // Other test classes create accounts in the same database, so check the seeded ones by email.
        List<String> seededEmails = jdbc.queryForList(
                "select email from users where email like '%@clinic.local' and id <= 3 order by id", String.class);

        assertThat(departments).isEqualTo(4);
        assertThat(seededEmails).containsExactly(
                "manager@clinic.local", "reception@clinic.local", "staff@clinic.local");
    }

    @Test
    void authenticatedHealthIsUp() {
        String token = rest.postForEntity("/api/auth/login",
                new LoginRequest("manager@clinic.local", "manager123"), LoginResponse.class).getBody().token();
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        ResponseEntity<String> response = rest.exchange("/actuator/health", HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }
}
