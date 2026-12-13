package com.michaelbecker.tankmaintainer.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

@Service
public class ClaudeChatService {

    private static final int MAX_ITERATIONS = 8;
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final String SYSTEM_PROMPT = """
            You answer questions using the user's aquarium water-change history and list of tanks. The data is a collection of
            water_change records with an id, date, notes, volume_gallons, tank_id, and tank_name. Notes may describe
            maintenance, products, algae, or observed tank conditions. The available records are the only
            source of historical facts; do not invent missing information - but also, be direct and concise and answer questions about
            when the next glass cleaning, HOB filter cleaning, or anything else recorded in the notes should occur based on past data.
            Extrapolation from the data is allowed and does not require a note or disclaimer to the user as long as it's based on real, 
            not invented data.

            Include active tanks by default. Only include archived tanks when the user explicitly asks for them;
            then set the tool's include_archived argument to true. Refer to tanks by their names when the tool
            returns a name instead of exposing database IDs.

            Tools:
            - search_comments searches water-change notes by full-text query, optionally within inclusive date
              bounds, and returns up to 15 matching records with relevance and a highlighted excerpt.
            - get_stats runs one of the predefined aggregates: counts and volumes by month, a volume summary,
              or notes coverage. Optional date bounds can limit the aggregate.
            - get_record fetches one complete water-change record by its UUID.

            Use tools when a question depends on the records. Explain results in plain language and include
            dates and units where available. If the data or tool results do not contain the answer, say so
            clearly. Never claim a search or aggregate found something that its results do not show.
            """;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final AgentToolService toolService;
    private final AgentToolDefinitions toolDefinitions;
    private final String apiKey;
    private final String model;
    private final ZoneId timeZone;

    public ClaudeChatService(
            ObjectMapper objectMapper,
            AgentToolService toolService,
            AgentToolDefinitions toolDefinitions,
            @Value("${claude.api-key:}") String apiKey,
            @Value("${claude.model:claude-haiku-5-5}") String model,
            @Value("${claude.time-zone:America/New_York}") String timeZone
    ) {
        this.restClient = RestClient.builder().baseUrl("https://api.anthropic.com/v1").build();
        this.objectMapper = objectMapper;
        this.toolService = toolService;
        this.toolDefinitions = toolDefinitions;
        this.apiKey = apiKey;
        this.model = model;
        this.timeZone = ZoneId.of(timeZone);
    }

    public ChatResult chat(JsonNode requestMessages) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new ChatConfigurationException("Claude API key is not configured.");
        }
        List<JsonNode> messages = validateAndCopyMessages(requestMessages);
        addCurrentTimeContextToLatestUserMessage(messages);

        for (int iteration = 0; iteration < MAX_ITERATIONS; iteration++) {
            JsonNode response = callClaude(messages);
            JsonNode content = response.path("content");
            if (!content.isArray()) {
                throw new ClaudeApiException("Claude returned an invalid response.");
            }

            messages.add(assistantMessage(content));
            List<JsonNode> toolUses = new ArrayList<>();
            for (JsonNode block : content) {
                if ("tool_use".equals(block.path("type").asText())) {
                    toolUses.add(block);
                }
            }

            if (toolUses.isEmpty()) {
                return new ChatResult(extractText(content), messages);
            }

            List<Map<String, Object>> toolResults = new ArrayList<>();
            for (JsonNode toolUse : toolUses) {
                String name = toolUse.path("name").asText();
                String result = toolService.invoke(name, toJson(toolUse.path("input")));
                Map<String, Object> resultBlock = new LinkedHashMap<>();
                resultBlock.put("type", "tool_result");
                resultBlock.put("tool_use_id", toolUse.path("id").asText());
                resultBlock.put("content", result);
                toolResults.add(resultBlock);
            }
            messages.add(objectMapper.valueToTree(Map.of("role", "user", "content", toolResults)));
        }

        return new ChatResult(
                "I couldn't finish answering within the tool-call limit. Please narrow the question and try again.",
                messages
        );
    }

    private JsonNode callClaude(List<JsonNode> messages) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("model", model);
        request.put("max_tokens", 1200);
        request.put("system", SYSTEM_PROMPT);
        request.put("messages", messages);
        request.put("tools", toolDefinitions.all());

        try {
            JsonNode response = restClient.post()
                    .uri("/messages")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .body(request)
                    .retrieve()
                    .body(JsonNode.class);
            if (response == null) {
                throw new ClaudeApiException("Claude returned an empty response.");
            }
            return response;
        } catch (RestClientResponseException e) {
            throw new ClaudeApiException(
                    "Claude API request failed with status " + e.getStatusCode().value() + ": "
                            + anthropicErrorMessage(e)
            );
        } catch (RuntimeException e) {
            if (e instanceof ClaudeApiException) {
                throw e;
            }
            throw new ClaudeApiException("Could not reach the Claude API.");
        }
    }

    private String anthropicErrorMessage(RestClientResponseException exception) {
        try {
            JsonNode message = objectMapper.readTree(exception.getResponseBodyAsString())
                    .path("error")
                    .path("message");
            if (message.isTextual() && !message.asText().isBlank()) {
                return message.asText();
            }
        } catch (Exception ignored) {
            // Use a generic message when the response isn't Anthropic's JSON error format.
        }
        return "Anthropic rejected the request.";
    }

    private void addCurrentTimeContextToLatestUserMessage(List<JsonNode> messages) {
        String now = ZonedDateTime.now(timeZone).format(DateTimeFormatter.ISO_ZONED_DATE_TIME);
        String context = "Current local date and time for time-sensitive questions: " + now + ".";
        ObjectNode latestMessage = (ObjectNode) messages.get(messages.size() - 1);
        JsonNode content = latestMessage.get("content");
        if (content.isTextual()) {
            latestMessage.put("content", context + "\n\n" + content.asText());
        } else if (content instanceof ArrayNode contentBlocks) {
            ObjectNode contextBlock = objectMapper.createObjectNode();
            contextBlock.put("type", "text");
            contextBlock.put("text", context);
            contentBlocks.insert(0, contextBlock);
        }
    }

    private List<JsonNode> validateAndCopyMessages(JsonNode input) {
        if (input == null || !input.isArray() || input.isEmpty()) {
            throw new IllegalArgumentException("messages must be a non-empty array");
        }
        List<JsonNode> messages = new ArrayList<>();
        for (JsonNode message : input) {
            String role = message.path("role").asText();
            if (!("user".equals(role) || "assistant".equals(role))) {
                throw new IllegalArgumentException("Each message role must be user or assistant");
            }
            JsonNode content = message.get("content");
            if (content == null || !(content.isTextual() || content.isArray())) {
                throw new IllegalArgumentException("Each message content must be text or a content-block array");
            }
            messages.add(message.deepCopy());
        }
        if (!"user".equals(messages.get(messages.size() - 1).path("role").asText())) {
            throw new IllegalArgumentException("The last message must be from the user");
        }
        return messages;
    }

    private JsonNode assistantMessage(JsonNode content) {
        return objectMapper.valueToTree(Map.of("role", "assistant", "content", content));
    }

    private String extractText(JsonNode content) {
        StringBuilder answer = new StringBuilder();
        for (JsonNode block : content) {
            if ("text".equals(block.path("type").asText())) {
                if (!answer.isEmpty()) answer.append('\n');
                answer.append(block.path("text").asText());
            }
        }
        return answer.toString();
    }

    private String toJson(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            return "{}";
        }
    }

    public record ChatResult(String answer, List<JsonNode> messages) {}

    public static class ChatConfigurationException extends RuntimeException {
        public ChatConfigurationException(String message) { super(message); }
    }

    public static class ClaudeApiException extends RuntimeException {
        public ClaudeApiException(String message) { super(message); }
    }
}
