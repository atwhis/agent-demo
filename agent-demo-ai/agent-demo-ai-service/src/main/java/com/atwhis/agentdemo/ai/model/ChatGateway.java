package com.atwhis.agentdemo.ai.model;

import java.util.List;
import org.springframework.ai.chat.messages.Message;
import reactor.core.publisher.Flux;

@FunctionalInterface
public interface ChatGateway {
    Flux<String> stream(String modelId, String message, String traceId, List<Message> history);
}
