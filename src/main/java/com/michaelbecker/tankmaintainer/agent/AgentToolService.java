package com.michaelbecker.tankmaintainer.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.format.DateTimeFormatter;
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
                   t.name AS tank_name,
                   t.archived AS tank_archived,
                   ts_rank(wc.fts, q.tsq) AS rank,
                   ts_headline('english', COALESCE(wc.notes, ''), q.tsq) AS headline
            FROM water_change wc
            JOIN tank t ON t.id = wc.tank_id
            CROSS JOIN q
            WHERE wc.fts @@ q.tsq
              AND (:includeArchived OR t.archived = FALSE)
              AND (CAST(:dateFrom AS date) IS NULL OR wc.date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR wc.date < CAST(:dateTo AS date) + INTERVAL '1 day')
            ORDER BY rank DESC
            LIMIT :limit
            """;

    private static final String STATS_BY_MONTH_SQL = """
            SELECT to_char(wc.date, 'YYYY-MM') AS month,
                   COUNT(*) AS change_count,
                   COALESCE(SUM(wc.volume_gallons), 0) AS total_volume_gallons,
                   COALESCE(AVG(wc.volume_gallons), 0) AS avg_volume_gallons
            FROM water_change wc
            JOIN tank t ON t.id = wc.tank_id
            WHERE (:includeArchived OR t.archived = FALSE)
              AND (CAST(:dateFrom AS date) IS NULL OR wc.date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR wc.date < CAST(:dateTo AS date) + INTERVAL '1 day')
            GROUP BY 1
            ORDER BY 1
            """;

    private static final String RECENT_WATER_CHANGES_SQL = """
            SELECT wc.id, wc.date, wc.notes, wc.volume_gallons, wc.tank_id,
                   t.name AS tank_name, t.archived AS tank_archived
            FROM water_change wc
            JOIN tank t ON t.id = wc.tank_id
            WHERE (:includeArchived OR t.archived = FALSE)
              AND (CAST(:tankId AS uuid) IS NULL OR wc.tank_id = CAST(:tankId AS uuid))
              AND (CAST(:tankName AS text) IS NULL OR LOWER(t.name) = LOWER(CAST(:tankName AS text)))
              AND (CAST(:dateFrom AS date) IS NULL OR wc.date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR wc.date < CAST(:dateTo AS date) + INTERVAL '1 day')
            ORDER BY wc.date DESC
            LIMIT :limit
            """;

    private static final String STATS_VOLUME_SUMMARY_SQL = """
            SELECT COUNT(*) AS change_count,
                   COALESCE(SUM(wc.volume_gallons), 0) AS total_volume_gallons,
                   COALESCE(AVG(wc.volume_gallons), 0) AS avg_volume_gallons,
                   MIN(wc.volume_gallons) AS min_volume_gallons,
                   MAX(wc.volume_gallons) AS max_volume_gallons
            FROM water_change wc
            JOIN tank t ON t.id = wc.tank_id
            WHERE (:includeArchived OR t.archived = FALSE)
              AND (CAST(:dateFrom AS date) IS NULL OR wc.date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR wc.date < CAST(:dateTo AS date) + INTERVAL '1 day')
            """;

    private static final String STATS_NOTES_COVERAGE_SQL = """
            SELECT COUNT(*) AS total_records,
                   COUNT(*) FILTER (WHERE wc.notes IS NOT NULL AND BTRIM(wc.notes) <> '') AS with_notes,
                   COUNT(*) FILTER (WHERE wc.notes IS NULL OR BTRIM(wc.notes) = '') AS without_notes
            FROM water_change wc
            JOIN tank t ON t.id = wc.tank_id
            WHERE (:includeArchived OR t.archived = FALSE)
              AND (CAST(:dateFrom AS date) IS NULL OR wc.date >= CAST(:dateFrom AS date))
              AND (CAST(:dateTo AS date) IS NULL OR wc.date < CAST(:dateTo AS date) + INTERVAL '1 day')
            """;

    private static final String GET_RECORD_SQL = """
            SELECT wc.id, wc.date, wc.notes, wc.volume_gallons, wc.tank_id,
                   t.name AS tank_name, t.archived AS tank_archived
            FROM water_change wc
            JOIN tank t ON t.id = wc.tank_id
            WHERE wc.id = :id
              AND (:includeArchived OR t.archived = FALSE)
            """;

    private final NamedParameterJdbcTemplate agentJdbcTemplate;
    private final ObjectMapper objectMapper;

    @Value("${claude.time-zone:America/New_York}")
    private String timeZone = "America/New_York";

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
                case AgentToolDefinitions.GET_RECENT_WATER_CHANGES -> getRecentWaterChanges(input);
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
                .addValue("includeArchived", optionalBoolean(input, "include_archived"))
                .addValue("limit", clampLimit(optionalInt(input, "limit")));

        return agentJdbcTemplate.query(SEARCH_SQL, params, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getObject("id", UUID.class));
            row.put("date", formatTimestamp(rs.getObject("date", OffsetDateTime.class)));
            row.put("notes", rs.getString("notes"));
            row.put("volume_gallons", rs.getBigDecimal("volume_gallons"));
            row.put("tank_id", rs.getObject("tank_id", UUID.class));
            row.put("tank_name", rs.getString("tank_name"));
            row.put("tank_archived", rs.getBoolean("tank_archived"));
            row.put("rank", rs.getDouble("rank"));
            row.put("headline", rs.getString("headline"));
            return row;
        });
    }

    List<Map<String, Object>> getRecentWaterChanges(JsonNode input) {
        MapSqlParameterSource params = dateParams(input)
                .addValue("tankId", optionalUuid(input, "tank_id"))
                .addValue("tankName", optionalText(input, "tank_name"))
                .addValue("includeArchived", optionalBoolean(input, "include_archived"))
                .addValue("limit", clampHistoryLimit(optionalInt(input, "limit")));

        return agentJdbcTemplate.query(RECENT_WATER_CHANGES_SQL, params, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getObject("id", UUID.class));
            row.put("date", formatTimestamp(rs.getObject("date", OffsetDateTime.class)));
            row.put("notes", rs.getString("notes"));
            row.put("volume_gallons", rs.getBigDecimal("volume_gallons"));
            row.put("tank_id", rs.getObject("tank_id", UUID.class));
            row.put("tank_name", rs.getString("tank_name"));
            row.put("tank_archived", rs.getBoolean("tank_archived"));
            return row;
        });
    }

    Map<String, Object> getStats(JsonNode input) {
        String metric = requiredText(input, "metric");
        MapSqlParameterSource params = dateParams(input)
                .addValue("includeArchived", optionalBoolean(input, "include_archived"));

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
                new MapSqlParameterSource("id", id)
                        .addValue("includeArchived", optionalBoolean(input, "include_archived")),
                (rs, rowNum) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", rs.getObject("id", UUID.class));
                    row.put("date", formatTimestamp(rs.getObject("date", OffsetDateTime.class)));
                    row.put("notes", rs.getString("notes"));
                    row.put("volume_gallons", rs.getBigDecimal("volume_gallons"));
                    row.put("tank_id", rs.getObject("tank_id", UUID.class));
                    row.put("tank_name", rs.getString("tank_name"));
                    row.put("tank_archived", rs.getBoolean("tank_archived"));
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

    private static String optionalText(JsonNode input, String field) {
        JsonNode node = input.get(field);
        if (node == null || node.isNull() || node.asText().isBlank()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new IllegalArgumentException(field + " must be text");
        }
        return node.asText().trim();
    }

    private static UUID optionalUuid(JsonNode input, String field) {
        String value = optionalText(input, field);
        if (value == null) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + " must be a UUID");
        }
    }

    private static boolean optionalBoolean(JsonNode input, String field) {
        JsonNode node = input.get(field);
        if (node == null || node.isNull()) {
            return false;
        }
        if (!node.isBoolean()) {
            throw new IllegalArgumentException(field + " must be a boolean");
        }
        return node.booleanValue();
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

    static int clampHistoryLimit(Integer limit) {
        if (limit == null) {
            return AgentToolDefinitions.DEFAULT_HISTORY_LIMIT;
        }
        return Math.max(1, Math.min(AgentToolDefinitions.MAX_HISTORY_LIMIT, limit));
    }

    private String formatTimestamp(OffsetDateTime timestamp) {
        return timestamp == null ? null : timestamp.atZoneSameInstant(ZoneId.of(timeZone))
                .format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
    }

    private String formatTimestamp(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().atZone(ZoneId.of(timeZone))
                .format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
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
