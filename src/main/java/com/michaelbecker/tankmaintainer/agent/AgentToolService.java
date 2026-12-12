package com.michaelbecker.tankmaintainer.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class AgentToolService {

    private static final String SEARCH_SQL = """
            WITH q AS (
                SELECT websearch_to_tsquery('english', :query) AS tsq
            )
            SELECT wc.id,
                   wc.date,
                   wc.notes,
                   wc.volume_gallons,
                   wc.tank_id,
                   ts_rank(wc.fts, q.tsq) AS rank,
                   ts_headline('english', COALESCE(wc.notes, ''), q.tsq) AS headline
            FROM water_change wc
            CROSS JOIN q
            WHERE wc.fts @@ q.tsq
              AND (CAST(:dateFrom AS date) IS NULL OR wc.date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR wc.date < CAST(:dateTo AS date) + INTERVAL '1 day')
            ORDER BY rank DESC
            LIMIT :limit
            """;

    private static final String STATS_BY_MONTH_SQL = """
            SELECT to_char(date, 'YYYY-MM') AS month,
                   COUNT(*) AS change_count,
                   COALESCE(SUM(volume_gallons), 0) AS total_volume_gallons,
                   COALESCE(AVG(volume_gallons), 0) AS avg_volume_gallons
            FROM water_change
            WHERE (CAST(:dateFrom AS date) IS NULL OR date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR date < CAST(:dateTo AS date) + INTERVAL '1 day')
            GROUP BY 1
            ORDER BY 1
            """;

    private static final String STATS_VOLUME_SUMMARY_SQL = """
            SELECT COUNT(*) AS change_count,
                   COALESCE(SUM(volume_gallons), 0) AS total_volume_gallons,
                   COALESCE(AVG(volume_gallons), 0) AS avg_volume_gallons,
                   MIN(volume_gallons) AS min_volume_gallons,
                   MAX(volume_gallons) AS max_volume_gallons
            FROM water_change
            WHERE (CAST(:dateFrom AS date) IS NULL OR date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR date < CAST(:dateTo AS date) + INTERVAL '1 day')
            """;

    private static final String STATS_NOTES_COVERAGE_SQL = """
            SELECT COUNT(*) AS total_records,
                   COUNT(*) FILTER (WHERE notes IS NOT NULL AND BTRIM(notes) <> '') AS with_notes,
                   COUNT(*) FILTER (WHERE notes IS NULL OR BTRIM(notes) = '') AS without_notes
            FROM water_change
            WHERE (CAST(:dateFrom AS date) IS NULL OR date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR date < CAST(:dateTo AS date) + INTERVAL '1 day')
            """;

    private static final String GET_RECORD_SQL = """
            SELECT id, date, notes, volume_gallons, tank_id
            FROM water_change
            WHERE id = :id
            """;

    private final NamedParameterJdbcTemplate agentJdbcTemplate;
    private final ObjectMapper objectMapper;

    public AgentToolService(
            @Qualifier("agentJdbcTemplate") NamedParameterJdbcTemplate agentJdbcTemplate,
            ObjectMapper objectMapper
    ) {
        this.agentJdbcTemplate = agentJdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public String invoke(String toolName, String inputJson) {
        try {
            JsonNode input = parseInput(inputJson);
            Object result = switch (toolName) {
                case AgentToolDefinitions.SEARCH_COMMENTS -> searchComments(input);
                case AgentToolDefinitions.GET_STATS -> getStats(input);
                case AgentToolDefinitions.GET_RECORD -> getRecord(input);
                default -> error("unknown_tool", "Unknown tool: " + toolName);
            };
            return objectMapper.writeValueAsString(result);
        } catch (IllegalArgumentException e) {
            return writeError("invalid_input", e.getMessage());
        } catch (DataAccessException e) {
            return writeError("query_failed", "The database query failed.");
        } catch (JsonProcessingException e) {
            return writeError("serialize_failed", "Could not serialize tool result.");
        }
    }

    List<Map<String, Object>> searchComments(JsonNode input) {
        String query = requiredText(input, "query");
        if (query.isBlank()) {
            throw new IllegalArgumentException("query must not be blank");
        }

        MapSqlParameterSource params = dateParams(input)
                .addValue("query", query)
                .addValue("limit", clampLimit(optionalInt(input, "limit")));

        return agentJdbcTemplate.query(SEARCH_SQL, params, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getObject("id", UUID.class));
            row.put("date", formatTimestamp(rs.getTimestamp("date")));
            row.put("notes", rs.getString("notes"));
            row.put("volume_gallons", rs.getBigDecimal("volume_gallons"));
            row.put("tank_id", rs.getObject("tank_id", UUID.class));
            row.put("rank", rs.getDouble("rank"));
            row.put("headline", rs.getString("headline"));
            return row;
        });
    }

    Map<String, Object> getStats(JsonNode input) {
        String metric = requiredText(input, "metric");
        MapSqlParameterSource params = dateParams(input);

        return switch (metric) {
            case "by_month" -> Map.of(
                    "metric", metric,
                    "rows", queryMaps(STATS_BY_MONTH_SQL, params)
            );
            case "volume_summary" -> {
                List<Map<String, Object>> rows = queryMaps(STATS_VOLUME_SUMMARY_SQL, params);
                yield Map.of(
                        "metric", metric,
                        "summary", rows.isEmpty() ? Map.of() : rows.get(0)
                );
            }
            case "notes_coverage" -> {
                List<Map<String, Object>> rows = queryMaps(STATS_NOTES_COVERAGE_SQL, params);
                yield Map.of(
                        "metric", metric,
                        "summary", rows.isEmpty() ? Map.of() : rows.get(0)
                );
            }
            default -> throw new IllegalArgumentException(
                    "metric must be one of: by_month, volume_summary, notes_coverage"
            );
        };
    }

    Map<String, Object> getRecord(JsonNode input) {
        UUID id;
        try {
            id = UUID.fromString(requiredText(input, "id"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("id must be a UUID");
        }

        List<Map<String, Object>> rows = agentJdbcTemplate.query(
                GET_RECORD_SQL,
                new MapSqlParameterSource("id", id),
                (rs, rowNum) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", rs.getObject("id", UUID.class));
                    row.put("date", formatTimestamp(rs.getTimestamp("date")));
                    row.put("notes", rs.getString("notes"));
                    row.put("volume_gallons", rs.getBigDecimal("volume_gallons"));
                    row.put("tank_id", rs.getObject("tank_id", UUID.class));
                    return row;
                }
        );

        if (rows.isEmpty()) {
            return error("not_found", "No water_change row for id " + id);
        }
        return rows.get(0);
    }

    private List<Map<String, Object>> queryMaps(String sql, MapSqlParameterSource params) {
        return agentJdbcTemplate.query(sql, params, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            int columnCount = rs.getMetaData().getColumnCount();
            for (int i = 1; i <= columnCount; i++) {
                String label = rs.getMetaData().getColumnLabel(i);
                Object value = rs.getObject(i);
                if (value instanceof Timestamp timestamp) {
                    value = formatTimestamp(timestamp);
                }
                row.put(label, value);
            }
            return row;
        });
    }

    private MapSqlParameterSource dateParams(JsonNode input) {
        return new MapSqlParameterSource()
                .addValue("dateFrom", optionalDate(input, "date_from"))
                .addValue("dateTo", optionalDate(input, "date_to"));
    }

    private JsonNode parseInput(String inputJson) {
        if (inputJson == null || inputJson.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(inputJson);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Tool input must be JSON");
        }
    }

    private static String requiredText(JsonNode input, String field) {
        JsonNode node = input.get(field);
        if (node == null || node.isNull() || !node.isValueNode()) {
            throw new IllegalArgumentException(field + " is required");
        }
        String value = node.asText();
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.trim();
    }

    private static Integer optionalInt(JsonNode input, String field) {
        JsonNode node = input.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isNumber() && !node.isTextual()) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
        try {
            return node.isNumber() ? node.intValue() : Integer.parseInt(node.asText());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(field + " must be an integer");
        }
    }

    private static LocalDate optionalDate(JsonNode input, String field) {
        JsonNode node = input.get(field);
        if (node == null || node.isNull() || node.asText().isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(node.asText());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(field + " must be YYYY-MM-DD");
        }
    }

    static int clampLimit(Integer limit) {
        if (limit == null) {
            return AgentToolDefinitions.DEFAULT_SEARCH_LIMIT;
        }
        return Math.max(1, Math.min(AgentToolDefinitions.MAX_SEARCH_LIMIT, limit));
    }

    private static String formatTimestamp(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime().toString();
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("error", code);
        error.put("message", message);
        return error;
    }

    private String writeError(String code, String message) {
        try {
            return objectMapper.writeValueAsString(error(code, message));
        } catch (JsonProcessingException e) {
            return "{\"error\":\"serialize_failed\"}";
        }
    }
}
