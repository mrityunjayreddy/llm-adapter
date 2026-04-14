package com.llm.adapter.llmclients;

import com.llm.adapter.LLMEvent;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

public interface LLMClient {
    Flux<LLMEvent> stream(List<Map<String, Object>> messages,
                          String system,
                          List<Map<String, Object>> tools,
                          int maxTokens);
}