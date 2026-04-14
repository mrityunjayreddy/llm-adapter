package com.llm.adapter.controller;

import com.llm.adapter.LLMEvent;
import com.llm.adapter.llmclients.LLMClientFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.util.*;
import java.util.stream.Collectors;
import java.util.LinkedHashMap;

@RestController
@RequestMapping("/v1/messages")
public class ClaudeCompatibleController {

    private final LLMClientFactory factory;

    public ClaudeCompatibleController(LLMClientFactory factory) {
        this.factory = factory;
    }

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @SuppressWarnings("unchecked")
    public Flux<String> chatStream(@RequestBody Map<String, Object> request) {
        List<Map<String, Object>> messages =
                (List<Map<String, Object>>) request.getOrDefault("messages", List.of());
        String system = extractSystem(request.get("system"));
        List<Map<String, Object>> tools =
                (List<Map<String, Object>>) request.getOrDefault("tools", List.of());
        int maxTokens = ((Number) request.getOrDefault("max_tokens", 4096)).intValue();

        String msgId = "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);

        return factory.getClient()
                .stream(messages, system, tools, maxTokens)
                .collectList()
                .flatMapMany(events -> buildSseStream(msgId, events));
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    @SuppressWarnings("unchecked")
    public reactor.core.publisher.Mono<Map<String, Object>> chatJson(@RequestBody Map<String, Object> request) {
        List<Map<String, Object>> messages =
                (List<Map<String, Object>>) request.getOrDefault("messages", List.of());
        String system = extractSystem(request.get("system"));
        List<Map<String, Object>> tools =
                (List<Map<String, Object>>) request.getOrDefault("tools", List.of());
        int maxTokens = ((Number) request.getOrDefault("max_tokens", 4096)).intValue();

        String msgId = "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);

        return factory.getClient()
                .stream(messages, system, tools, maxTokens)
                .collectList()
                .map(events -> buildJsonResponse(msgId, events));
    }

    /** Handle system as either a plain String or a list of content blocks. */
    @SuppressWarnings("unchecked")
    private String extractSystem(Object raw) {
        if (raw == null) return null;
        if (raw instanceof String s) return s;
        if (raw instanceof List<?> blocks) {
            return ((List<Map<String, Object>>) blocks).stream()
                    .filter(b -> "text".equals(b.get("type")))
                    .map(b -> (String) b.get("text"))
                    .collect(Collectors.joining("\n"));
        }
        return String.valueOf(raw);
    }

    private Map<String, Object> buildJsonResponse(String msgId, List<LLMEvent> events) {
        List<Map<String, Object>> content = new ArrayList<>();
        for (LLMEvent event : events) {
            if (event instanceof LLMEvent.TextChunk tc) {
                content.add(Map.of("type", "text", "text", tc.text()));
            } else if (event instanceof LLMEvent.ToolCall tc) {
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("type", "tool_use");
                block.put("id", tc.id());
                block.put("name", tc.name());
                block.put("input", tc.input());
                content.add(block);
            }
        }

        String stopReason = events.stream().anyMatch(e -> e instanceof LLMEvent.ToolCall)
                ? "tool_use" : "end_turn";

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", msgId);
        response.put("type", "message");
        response.put("role", "assistant");
        response.put("content", content);
        response.put("model", "local-llm");
        response.put("stop_reason", stopReason);
        response.put("stop_sequence", null);
        response.put("usage", Map.of("input_tokens", 0, "output_tokens", 0));
        return response;
    }

    private Flux<String> buildSseStream(String msgId, List<LLMEvent> events) {
        List<String> sseLines = new ArrayList<>();

        // message_start
        sseLines.add(sse("message_start",
                "{\"type\":\"message_start\",\"message\":{\"id\":\"" + msgId + "\"," +
                "\"type\":\"message\",\"role\":\"assistant\",\"content\":[]," +
                "\"model\":\"local-llm\",\"stop_reason\":null,\"stop_sequence\":null," +
                "\"usage\":{\"input_tokens\":0,\"output_tokens\":1}}}"));
        sseLines.add(sse("ping", "{\"type\":\"ping\"}"));

        int blockIndex = 0;
        for (LLMEvent event : events) {
            if (event instanceof LLMEvent.TextChunk tc) {
                sseLines.add(sse("content_block_start",
                        "{\"type\":\"content_block_start\",\"index\":" + blockIndex +
                        ",\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"));

                // Split into words to give Claude Code something to parse incrementally
                String[] parts = tc.text().split("(?<=\\s)|(?=\\s)");
                for (String part : parts) {
                    sseLines.add(sse("content_block_delta",
                            "{\"type\":\"content_block_delta\",\"index\":" + blockIndex +
                            ",\"delta\":{\"type\":\"text_delta\",\"text\":\"" +
                            jsonEscape(part) + "\"}}"));
                }

                sseLines.add(sse("content_block_stop",
                        "{\"type\":\"content_block_stop\",\"index\":" + blockIndex + "}"));
                blockIndex++;

            } else if (event instanceof LLMEvent.ToolCall tc) {
                // tool_use block: id and name are safe ASCII, no escaping needed
                sseLines.add(sse("content_block_start",
                        "{\"type\":\"content_block_start\",\"index\":" + blockIndex +
                        ",\"content_block\":{\"type\":\"tool_use\",\"id\":\"" + tc.id() +
                        "\",\"name\":\"" + jsonEscape(tc.name()) + "\",\"input\":{}}}"));

                // partial_json contains the full input JSON as a string value
                String inputJson = toJson(tc.input());
                sseLines.add(sse("content_block_delta",
                        "{\"type\":\"content_block_delta\",\"index\":" + blockIndex +
                        ",\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"" +
                        jsonEscape(inputJson) + "\"}}"));

                sseLines.add(sse("content_block_stop",
                        "{\"type\":\"content_block_stop\",\"index\":" + blockIndex + "}"));
                blockIndex++;
            }
        }

        // stop_reason is "tool_use" if any tool was called, otherwise "end_turn"
        String stopReason = events.stream().anyMatch(e -> e instanceof LLMEvent.ToolCall)
                ? "tool_use" : "end_turn";

        sseLines.add(sse("message_delta",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + stopReason +
                "\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":0}}"));
        sseLines.add(sse("message_stop", "{\"type\":\"message_stop\"}"));

        return Flux.fromIterable(sseLines);
    }

    private String sse(String eventName, String data) {
        return "event: " + eventName + "\ndata: " + data + "\n\n";
    }

    /** Escape a string value for embedding inside a JSON string literal. */
    private static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"'  -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default   -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    /** Serialize a value to a JSON string (no external dependencies). */
    private String toJson(Object value) {
        if (value == null) return "null";
        if (value instanceof String s) return "\"" + jsonEscape(s) + "\"";
        if (value instanceof Number || value instanceof Boolean) return value.toString();
        if (value instanceof List<?> list) {
            return "[" + list.stream()
                    .map(this::toJson)
                    .collect(Collectors.joining(",")) + "]";
        }
        if (value instanceof Map<?, ?> map) {
            return "{" + map.entrySet().stream()
                    .map(e -> "\"" + jsonEscape(String.valueOf(e.getKey())) + "\":" + toJson(e.getValue()))
                    .collect(Collectors.joining(",")) + "}";
        }
        return "\"" + jsonEscape(String.valueOf(value)) + "\"";
    }
}