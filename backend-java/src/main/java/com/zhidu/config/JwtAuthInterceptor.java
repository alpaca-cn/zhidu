package com.zhidu.config;

import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhidu.common.ApiResponse;
import com.zhidu.common.ApiResponse.ErrorCode;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.auth.JwtService;
import com.zhidu.service.auth.TokenRevocationService;

import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * JWT 鉴权拦截器。
 *
 * <h3>为什么是拦截器而不是 Spring Security 过滤链</h3>
 * 我们的模型是纯无状态 token：{@code Authorization: Bearer <JWT>}，
 * 没有 Session、没有表单登录、没有 CSRF 需求。
 * 引入 Security 的 FilterChain 会默认带来一套登录页跳转、CSRF token、
 * {@code SecurityContext} 传播，都要一条条关掉或适配。
 * 而实际需要的只是"验签 + 放几个人到上下文里"——二十行拦截器足够。
 *
 * <p><b>放行清单必须显式列出</b>，走白名单而不是黑名单：
 * 默认拒绝，只放行明确公开的路径。反过来（默认放行、拉黑敏感路径）
 * 一旦新增接口忘了拉黑就是越权。
 *
 * <h3>为什么不校验 X-Internal-Token 在这里</h3>
 * {@code /internal/v1/**} 是 Python 调用的内网接口，走另一套凭证。
 * 它们由各自的 Controller 校验（见 {@code ToolMockController#checkToken}），
 * 在本拦截器里整体放行——否则 Python 会被 401，而它拿不到用户 JWT。
 */
@Component
public class JwtAuthInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthInterceptor.class);

    private static final String AUTH_HEADER = "Authorization";
    private static final String BEARER = "Bearer ";

    private final JwtService jwtService;
    private final TokenRevocationService revocation;
    private final ObjectMapper mapper = new ObjectMapper();

    public JwtAuthInterceptor(JwtService jwtService, TokenRevocationService revocation) {
        this.jwtService = jwtService;
        this.revocation = revocation;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response,
                             Object handler) throws Exception {

        // CORS 预检不带 Authorization，必须放行，否则前端所有请求都失败
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        String token = extractToken(request);

        if (token == null) {
            // 没有 token 但路径在放行清单里时，preHandle 根本不会被调用
            // （见 WebMvcConfig 的 excludePathPatterns），能走到这里说明
            // 是个受保护路径却没带凭证
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                    ErrorCode.UNAUTHENTICATED, "缺少 Authorization: Bearer <token>");
            return false;
        }

        var claimsOpt = jwtService.parse(token);
        if (claimsOpt.isEmpty()) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                    ErrorCode.UNAUTHENTICATED, "token 无效或已过期");
            return false;
        }

        // 退出登录过的 token 即便签名和有效期都正常，也必须拒绝。
        // 这是"退出"能真正生效的唯一位置——前端删本地凭证不算数。
        if (revocation.isRevoked(claimsOpt.get().getId())) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED,
                    ErrorCode.UNAUTHENTICATED, "登录已失效，请重新登录");
            return false;
        }

        CurrentUser.set(toPrincipal(claimsOpt.get()));
        return true;
    }

    /**
     * 请求结束清理上下文。
     *
     * <p>放在 {@code afterCompletion} 而不是 {@code postHandle}：
     * 前者在 Controller 抛异常时也会调用，后者不会。
     * 漏清一个 ThreadLocal，下一个请求就可能读到上一个人的身份。
     */
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        CurrentUser.clear();
    }

    private static String extractToken(HttpServletRequest request) {
        String header = request.getHeader(AUTH_HEADER);
        if (header == null) {
            return null;
        }
        if (!header.startsWith(BEARER)) {
            return null;
        }
        String token = header.substring(BEARER.length()).trim();
        return token.isEmpty() ? null : token;
    }

    private static CurrentUser.Principal toPrincipal(Claims claims) {
        Long uid = claims.get("uid", Long.class);
        if (uid == null && claims.getSubject() != null) {
            uid = Long.parseLong(claims.getSubject());
        }
        String username = claims.get("username", String.class);
        String role = claims.get("role", String.class);
        String name = claims.get("name", String.class);
        return new CurrentUser.Principal(uid, username, role, name);
    }

    private void writeError(HttpServletResponse response, int status,
                            ErrorCode code, String message) throws Exception {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        String body = mapper.writeValueAsString(ApiResponse.fail(code, message));
        response.getWriter().write(body);
        log.debug("鉴权失败 {} {}: {}", status, code, message);
    }
}
