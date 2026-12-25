package com.zhidu.config;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 层配置：拦截器注册、CORS、静态资源。
 *
 * <h3>放行清单的取舍</h3>
 * 下面每一条放行都有明确理由，没有"顺手放一个"的：
 * <ul>
 *   <li>{@code /api/v1/health} {@code /api/v1/ping}：探针，部署脚本和监控要能打</li>
 *   <li>{@code /api/v1/auth/register} {@code /api/v1/auth/login}：登录前当然没有 token</li>
 *   <li>{@code /api/v1/auth/captcha}：登录页还没拿到 token 就要先取验证码</li>
 *   <li>{@code /api/v1/account/wechat/pay-callback}：微信支付服务器回调，不带知渡 JWT；
 *       安全由微信支付签名验签 + 商户/AppID/金额校验保证（见 AccountController）</li>
 *   <li>{@code /internal/v1/**}：Python Agent 调用，走 X-Internal-Token 自校验</li>
 *   <li>{@code /ws}：WebSocket 握手，token 在 query 参数里（浏览器 WS API 不能带 header）</li>
 *   <li>静态资源与 {@code index.html}：前端页面本身是公开的，
 *       数据接口才需要登录</li>
 * </ul>
 *
 * <p>{@code /api/v1/auth/me} <b>不在</b>放行清单——它本来就需要身份。
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final JwtAuthInterceptor jwtAuthInterceptor;

    /** 前端 dev server 地址，逗号分隔。线上同源部署时留空即可。 */
    @Value("${cors.allowed-origins:http://localhost:9527,http://127.0.0.1:9527}")
    private String allowedOrigins;

    public WebMvcConfig(JwtAuthInterceptor jwtAuthInterceptor) {
        this.jwtAuthInterceptor = jwtAuthInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(jwtAuthInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/v1/health",
                        "/api/v1/ping",
                        "/api/v1/auth/register",
                        "/api/v1/auth/login",
                        "/api/v1/auth/captcha",
                        "/api/v1/account/wechat/pay-callback");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        String[] origins = allowedOrigins.split(",");
        for (int i = 0; i < origins.length; i++) {
            origins[i] = origins[i].trim();
        }
        registry.addMapping("/api/**")
                // 允许携带凭证（axios withCredentials）时不能用 "*"，
                // 必须逐个列出；这里也顺手支持一下 localhost / 局域网 IP 调试
                .allowedOriginPatterns(origins)
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("X-Request-Id")
                .maxAge(3600);
    }

    /** 供测试与文档使用：放行清单的唯一来源。 */
    public static List<String> publicPaths() {
        return List.of(
                "/api/v1/health",
                "/api/v1/ping",
                "/api/v1/auth/register",
                "/api/v1/auth/login",
                "/api/v1/auth/captcha",
                "/api/v1/account/wechat/pay-callback");
    }
}
