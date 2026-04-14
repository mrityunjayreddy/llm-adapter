package com.llm.adapter;

import java.util.Map;

public sealed interface LLMEvent {
    record TextChunk(String text) implements LLMEvent {}
    record ToolCall(String id, String name, Map<String, Object> input) implements LLMEvent {}
}
