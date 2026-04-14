package com.llm.adapter.llmclients;

import com.llm.adapter.LLMEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.util.*;
import java.util.stream.Collectors;

@Component
public class OllamaClient implements LLMClient {

    private final WebClient webClient;

    @Value("${llm.model:qwen2.5-coder}")
    private String model;

    public OllamaClient(@Value("${llm.ollama.url}") String baseUrl) {
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .codecs(c -> c.defaultCodecs().maxInMemorySize(10 * 1024 * 1024))
                .build();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Flux<LLMEvent> stream(List<Map<String, Object>> messages,
                                 String system,
                                 List<Map<String, Object>> tools,
                                 int maxTokens) {
        List<Map<String, Object>> ollamaMessages = convertMessages(messages);
        if (system != null && !system.isBlank()) {
            ollamaMessages.add(0, Map.of("role", "system", "content", system));
        }

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", model);
        requestBody.put("messages", ollamaMessages);
        requestBody.put("stream", false);
        if (!tools.isEmpty()) {
            requestBody.put("tools", convertTools(tools));
        }

        return webClient.post()
                .uri("/api/chat")
                .bodyValue(requestBody)
                .retrieve()
                .bodyToMono(Map.class)
                .flatMapMany(response -> {
                    Map<String, Object> message = (Map<String, Object>) response.get("message");
                    if (message == null) return Flux.empty();

                    List<Map<String, Object>> toolCalls =
                            (List<Map<String, Object>>) message.get("tool_calls");
                    if (toolCalls != null && !toolCalls.isEmpty()) {
                        return Flux.fromIterable(parseToolCalls(toolCalls));
                    }

                    String text = (String) message.getOrDefault("content", "");
                    return Flux.just(new LLMEvent.TextChunk(text != null ? text : ""));
                });
    }

    // Convert Anthropic message format -> Ollama message format.
    // Content can be a String or a List of blocks (text, tool_use, tool_result).
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> convertMessages(List<Map<String, Object>> messages) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> msg : messages) {
            String role = (String) msg.get("role");
            Object content = msg.get("content");

            if (content instanceof String text) {
                result.add(Map.of("role", role, "content", text));
                continue;
            }

            if (!(content instanceof List<?> blocks)) continue;

            StringBuilder textBuf = new StringBuilder();
            List<Map<String, Object>> toolCalls = new ArrayList<>();
            List<Map<String, Object>> toolResults = new ArrayList<>();

            for (Object blockObj : blocks) {
                if (!(blockObj instanceof Map<?, ?> rawBlock)) continue;
                Map<String, Object> block = (Map<String, Object>) rawBlock;
                String type = (String) block.get("type");

                switch (type != null ? type : "") {
                    case "text" -> textBuf.append(block.getOrDefault("text", ""));
                    case "tool_use" -> toolCalls.add(Map.of(
                            "function", Map.of(
                                    "name", block.getOrDefault("name", ""),
                                    "arguments", block.getOrDefault("input", Map.of())
                            )
                    ));
                    case "tool_result" -> {
                        String toolText = extractToolResultText(block.get("content"));
                        toolResults.add(Map.of("role", "tool", "content", toolText));
                    }
                    default -> { /* ignore unknown block types */ }
                }
            }

            if (!toolCalls.isEmpty()) {
                Map<String, Object> assistantMsg = new HashMap<>();
                assistantMsg.put("role", "assistant");
                assistantMsg.put("content", textBuf.toString());
                assistantMsg.put("tool_calls", toolCalls);
                result.add(assistantMsg);
            } else if (!toolResults.isEmpty()) {
                if (!textBuf.isEmpty()) {
                    result.add(Map.of("role", role, "content", textBuf.toString()));
                }
                result.addAll(toolResults);
            } else {
                result.add(Map.of("role", role, "content", textBuf.toString()));
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private String extractToolResultText(Object content) {
        if (content instanceof String s) return s;
        if (content instanceof List<?> blocks) {
            return blocks.stream()
                    .filter(b -> b instanceof Map<?, ?> m && "text".equals(m.get("type")))
                    .map(b -> (String) ((Map<?, ?>) b).get("text"))
                    .filter(Objects::nonNull)
                    .collect(Collectors.joining("\n"));
        }
        return "";
    }

    // Anthropic tool: {name, description, input_schema}
    // Ollama tool:    {type: "function", function: {name, description, parameters}}
    private List<Map<String, Object>> convertTools(List<Map<String, Object>> tools) {
        return tools.stream()
                .map(tool -> Map.<String, Object>of(
                        "type", "function",
                        "function", Map.of(
                                "name", tool.getOrDefault("name", ""),
                                "description", tool.getOrDefault("description", ""),
                                "parameters", tool.getOrDefault("input_schema", Map.of())
                        )
                ))
                .collect(Collectors.toList());
    }

    @SuppressWarnings("unchecked")
    private List<LLMEvent> parseToolCalls(List<Map<String, Object>> toolCallsNode) {
        List<LLMEvent> events = new ArrayList<>();
        for (Map<String, Object> tc : toolCallsNode) {
            Map<String, Object> fn = (Map<String, Object>) tc.get("function");
            if (fn == null) continue;
            String name = (String) fn.getOrDefault("name", "");
            String toolId = "toolu_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            Object argsObj = fn.getOrDefault("arguments", Map.of());
            Map<String, Object> args = argsObj instanceof Map<?, ?> m
                    ? (Map<String, Object>) m
                    : Map.of();
            events.add(new LLMEvent.ToolCall(toolId, name, args));
        }
        return events;
    }
}