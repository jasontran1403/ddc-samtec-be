package com.ddc.reconcile.ecus;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
@EnableAsync
@EnableScheduling
@RequiredArgsConstructor
public class EcusWebSocketConfig implements WebSocketConfigurer {

    private final EcusWebSocketHandler handler;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/api/ecus/ws")
                .setAllowedOriginPatterns("*"); // Tool Rust connect từ máy user
    }
}
