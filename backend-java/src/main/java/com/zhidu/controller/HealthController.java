package com.zhidu.controller;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 服务探针。
 *
 * <p>RESTful 习惯：探针挂在根路径的 {@code /api/v1/health}，
 * 而不是 {@code /api/v1/ping}（ping 是动词）。
 */
@RestController
@RequestMapping("/api/v1")
public class HealthController {

    @Value("${spring.application.name:zhidu-backend}")
    private String appName;

    @Value("${server.port:8081}")
    private String port;

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("service", appName);
        m.put("port", port);
        m.put("time", LocalDateTime.now().toString());
        return m;
    }

    /** 兼容保留：部分脚本用 /ping 探活。 */
    @GetMapping("/ping")
    public Map<String, Object> ping() {
        return health();
    }
}
