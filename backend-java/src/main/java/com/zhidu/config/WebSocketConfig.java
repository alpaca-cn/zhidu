package com.zhidu.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

import com.zhidu.ws.WsHub;

/**
 * WebSocket 端点注册。
 *
 * <p>路径 {@code /ws}，与 docs/08 §六 的契约一致：
 * {@code ws://localhost:8081/ws?token=<JWT>&runId=<可选>}
 *
 * <h3>为什么 allowedOrigins 要放开 localhost</h3>
 * Spring 的 WebSocket 默认只允许同源。前端 dev server 在 9527，
 * 后端在 8081，属于跨源，不放开的话握手直接 403，
 * 而且浏览器控制台只显示"WebSocket 连接失败"，看不到原因。
 *
 * <p>线上由 Java 托管前端静态资源（同源），此时这条配置不起作用。
 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final WsHub wsHub;

    public WebSocketConfig(WsHub wsHub) {
        this.wsHub = wsHub;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(wsHub, "/ws")
                .setAllowedOriginPatterns(
                        "http://localhost:*",
                        "http://127.0.0.1:*",
                        "http://[::1]:*");
    }
}
