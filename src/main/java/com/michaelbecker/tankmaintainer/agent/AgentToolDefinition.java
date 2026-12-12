package com.michaelbecker.tankmaintainer.agent;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

public record AgentToolDefinition(
        String name,
        String description,
        @JsonProperty("input_schema") Map<String, Object> inputSchema
) {
}
