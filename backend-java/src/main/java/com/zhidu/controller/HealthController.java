package com.zhidu.controller;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 健康检查与连通性探针。
 *
 * <p>D0/D1 用途：确认服务起得来，以及三服务之间能互相 ping 通。
 */
@RestController
@RequestMapping("/api/v1")
public class HealthController {

    @Value("${spring.application.name:zhidu-backend}")
    private String appName;

    @Value("${server.port:8081}")
    private String port;

    @GetMapping("/ping")
    public Map<String, Object> ping() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("service", appName);
        m.put("port", port);
        m.put("time", LocalDateTime.now().toString());
        return m;
    }
}
