package com.michaelbecker.tankmaintainer.agent;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class AgentToolDefinitions {

    public static final String SEARCH_COMMENTS = "search_comments";
    public static final String GET_STATS = "get_stats";
    public static final String GET_RECORD = "get_record";

    public static final int DEFAULT_SEARCH_LIMIT = 15;
    public static final int MAX_SEARCH_LIMIT = 15;

    public List<AgentToolDefinition> all() {
        return List.of(searchComments(), getStats(), getRecord());
    }

    private AgentToolDefinition searchComments() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("query", Map.of(
                "type", "string",
                "description",
                "Full-text search query for water-change notes (English). Supports quoted phrases and simple AND/OR as in web search."
        ));
        properties.put("date_from", Map.of(
                "type", "string",
                "description", "Inclusive start date (YYYY-MM-DD). Optional."
        ));
        properties.put("date_to", Map.of(
                "type", "string",
                "description", "Inclusive end date (YYYY-MM-DD). Optional."
        ));
        properties.put("limit", Map.of(
                "type", "integer",
                "description", "Maximum matches to return. Defaults to 15, capped at 15.",
                "minimum", 1,
                "maximum", MAX_SEARCH_LIMIT
        ));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("query"));
        schema.put("additionalProperties", false);

        return new AgentToolDefinition(
                SEARCH_COMMENTS,
                "Search water-change notes with Postgres full-text search and return the top matches "
                        + "(id, date, notes, volume, tank_id, rank, headline). Use this to find comments "
                        + "about Prime, algae, parameter swings, etc.",
                schema
        );
    }

    private AgentToolDefinition getStats() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("metric", Map.of(
                "type", "string",
                "enum", List.of("by_month", "volume_summary", "notes_coverage"),
                "description",
                "Which canned aggregate to run: water-change counts by month, volume min/max/avg/sum, "
                        + "or how many records have notes."
        ));
        properties.put("date_from", Map.of(
                "type", "string",
                "description", "Inclusive start date (YYYY-MM-DD). Optional."
        ));
        properties.put("date_to", Map.of(
                "type", "string",
                "description", "Inclusive end date (YYYY-MM-DD). Optional."
        ));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("metric"));
        schema.put("additionalProperties", false);

        return new AgentToolDefinition(
                GET_STATS,
                "Run a canned read-only aggregate on water_change (counts by month, volume summary, "
                        + "or notes coverage). Does not accept arbitrary SQL.",
                schema
        );
    }

    private AgentToolDefinition getRecord() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("id", Map.of(
                "type", "string",
                "description", "UUID of the water_change row to fetch."
        ));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("id"));
        schema.put("additionalProperties", false);

        return new AgentToolDefinition(
                GET_RECORD,
                "Fetch a full structured water_change row by id (id, date, notes, volume_gallons, tank_id).",
                schema
        );
    }
}
