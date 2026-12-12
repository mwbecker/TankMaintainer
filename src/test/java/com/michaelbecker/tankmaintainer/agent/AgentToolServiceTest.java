package com.michaelbecker.tankmaintainer.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentToolServiceTest {

    @Mock
    private NamedParameterJdbcTemplate agentJdbcTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private AgentToolService service;

    @BeforeEach
    void setUp() {
        service = new AgentToolService(agentJdbcTemplate, objectMapper);
    }

    @Test
    void clampLimitDefaultsAndCapsAtFifteen() {
        assertEquals(15, AgentToolService.clampLimit(null));
        assertEquals(15, AgentToolService.clampLimit(99));
        assertEquals(1, AgentToolService.clampLimit(0));
        assertEquals(8, AgentToolService.clampLimit(8));
    }

    @Test
    void unknownToolReturnsError() throws Exception {
        JsonNode json = objectMapper.readTree(service.invoke("drop_table", "{}"));
        assertEquals("unknown_tool", json.get("error").asText());
    }

    @Test
    void searchCommentsRequiresQuery() throws Exception {
        JsonNode json = objectMapper.readTree(service.invoke("search_comments", "{}"));
        assertEquals("invalid_input", json.get("error").asText());
    }

    @Test
    void searchCommentsUsesFullTextSqlAndCappedLimit() {
        when(agentJdbcTemplate.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of());

        service.invoke("search_comments", """
                {"query":"prime","date_from":"2024-01-01","limit":50}
                """);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<MapSqlParameterSource> params = ArgumentCaptor.forClass(MapSqlParameterSource.class);
        verify(agentJdbcTemplate).query(sql.capture(), params.capture(), any(RowMapper.class));

        assertTrue(sql.getValue().contains("websearch_to_tsquery"));
        assertTrue(sql.getValue().contains("wc.fts @@ q.tsq"));
        assertEquals("prime", params.getValue().getValue("query"));
        assertEquals(15, params.getValue().getValue("limit"));
    }

    @Test
    void getRecordRejectsNonUuid() throws Exception {
        JsonNode json = objectMapper.readTree(service.invoke("get_record", "{\"id\":\"not-a-uuid\"}"));
        assertEquals("invalid_input", json.get("error").asText());
    }

    @Test
    void getRecordReturnsNotFound() throws Exception {
        when(agentJdbcTemplate.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of());

        UUID id = UUID.randomUUID();
        JsonNode json = objectMapper.readTree(service.invoke("get_record", "{\"id\":\"" + id + "\"}"));
        assertEquals("not_found", json.get("error").asText());
    }

    @Test
    void getStatsRejectsUnknownMetric() throws Exception {
        JsonNode json = objectMapper.readTree(service.invoke("get_stats", "{\"metric\":\"delete_all\"}"));
        assertEquals("invalid_input", json.get("error").asText());
    }

    @Test
    void getStatsByMonthUsesAggregateSql() {
        when(agentJdbcTemplate.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of(Map.of("month", "2024-06", "change_count", 3)));

        String raw = service.invoke("get_stats", "{\"metric\":\"by_month\",\"date_from\":\"2024-01-01\"}");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(agentJdbcTemplate).query(sql.capture(), any(MapSqlParameterSource.class), any(RowMapper.class));
        assertTrue(sql.getValue().contains("to_char(date, 'YYYY-MM')"));
        assertTrue(raw.contains("by_month"));
        assertTrue(raw.contains("2024-06"));
    }
}
