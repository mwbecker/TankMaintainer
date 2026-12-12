package com.michaelbecker.tankmaintainer.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.michaelbecker.tankmaintainer.agent.ClaudeChatService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private final ClaudeChatService chatService;

    public ChatController(ClaudeChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping
    public ClaudeChatService.ChatResult chat(@RequestBody JsonNode request) {
        return chatService.chat(request == null ? null : request.get("messages"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalidRequest(IllegalArgumentException exception) {
        return ResponseEntity.badRequest().body(Map.of("error", exception.getMessage()));
    }

    @ExceptionHandler(ClaudeChatService.ChatConfigurationException.class)
    public ResponseEntity<Map<String, String>> missingConfiguration(RuntimeException exception) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("error", exception.getMessage()));
    }

    @ExceptionHandler(ClaudeChatService.ClaudeApiException.class)
    public ResponseEntity<Map<String, String>> claudeFailure(RuntimeException exception) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", exception.getMessage()));
    }
}
