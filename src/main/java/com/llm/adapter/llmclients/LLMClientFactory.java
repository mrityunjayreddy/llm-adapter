package com.llm.adapter.llmclients;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class LLMClientFactory {

    private final OllamaClient ollama;
    private final AnthropicClient anthropic;

    @Value("${llm.provider}")
    private String provider;

    public LLMClientFactory(OllamaClient ollama, AnthropicClient anthropic) {
        this.ollama = ollama;
        this.anthropic = anthropic;
    }

    public LLMClient getClient() {
        return switch (provider.toLowerCase()) {
            case "ollama" -> ollama;
            case "anthropic" -> anthropic;
            default -> throw new RuntimeException("Unknown provider: " + provider);
        };
    }
}
