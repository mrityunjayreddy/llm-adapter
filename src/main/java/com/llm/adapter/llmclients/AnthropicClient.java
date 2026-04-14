package com.llm.adapter.llmclients;

import com.llm.adapter.LLMEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.util.*;

@Component
public class AnthropicClient implements LLMClient {

    private final WebClient webClient;
    private final String model;

    public AnthropicClient(@Value("${llm.anthropic.url}") String url,
                           @Value("${llm.anthropic.apiKey:}") String apiKey,
                           @Value("${llm.anthropic.model:claude-sonnet-4-6}") String model) {
        this.model = model;
        this.webClient = WebClient.builder()
                .baseUrl(url)
                .defaultHeader("x-api-key", apiKey)
                .defaultHeader("anthropic-version", "2023-06-01")
                .defaultHeader("content-type", "application/json")
                .codecs(c -> c.defaultCodecs().maxInMemorySize(10 * 1024 * 1024))
                .build();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Flux<LLMEvent> stream(List<Map<String, Object>> messages,
                                 String system,
                                 List<Map<String, Object>> tools,
                                 int maxTokens) {
        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", model);
        requestBody.put("messages", messages);
        requestBody.put("max_tokens", maxTokens);
        if (system != null && !system.isBlank()) {
            requestBody.put("system", system);
        }
        if (!tools.isEmpty()) {
            requestBody.put("tools", tools);
        }

        return webClient.post()
                .uri("/v1/messages")
                .bodyValue(requestBody)
                .retrieve()
                .bodyToMono(Map.class)
                .flatMapMany(response -> {
                    List<Map<String, Object>> content =
                            (List<Map<String, Object>>) response.get("content");
                    if (content == null) return Flux.empty();

                    List<LLMEvent> events = new ArrayList<>();
                    for (Map<String, Object> block : content) {
                        String type = (String) block.get("type");
                        if ("text".equals(type)) {
                            String text = (String) block.getOrDefault("text", "");
                            events.add(new LLMEvent.TextChunk(text));
                        } else if ("tool_use".equals(type)) {
                            String id = (String) block.get("id");
                            String name = (String) block.get("name");
                            Map<String, Object> input = (Map<String, Object>)
                                    block.getOrDefault("input", Map.of());
                            events.add(new LLMEvent.ToolCall(id, name, input));
                        }
                    }
                    return Flux.fromIterable(events);
                });
    }
}