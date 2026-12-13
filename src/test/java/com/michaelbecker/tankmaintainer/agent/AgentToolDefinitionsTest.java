package com.michaelbecker.tankmaintainer.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentToolDefinitionsTest {

    @Test
    void exposesTheClaudeTools() {
        List<AgentToolDefinition> tools = new AgentToolDefinitions().all();
        assertEquals(4, tools.size());
        assertEquals("search_comments", tools.get(0).name());
        assertEquals("get_recent_water_changes", tools.get(1).name());
        assertEquals("get_stats", tools.get(2).name());
        assertEquals("get_record", tools.get(3).name());
        assertTrue(tools.get(0).inputSchema().containsKey("properties"));
    }
}
