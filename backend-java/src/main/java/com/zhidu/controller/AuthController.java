package com.zhidu.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.service.auth.AuthService;
import com.zhidu.service.auth.CaptchaService;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.auth.JwtService;

/**
 * 账号接口（docs/08 §3.1）。
 *
 * <pre>
 * GET  /api/v1/auth/captcha                                      -> {captchaId,image,expiresIn}
 * POST /api/v1/auth/register  {username,password,role,realName}  -> {userId}
 * POST /api/v1/auth/login     {username,password,captchaId,captchaCode} -> {token,expiresIn,user}
 * GET  /api/v1/auth/me                                            -> {id,name,role,primaryOrg}
 * </pre>
 *
 * <p><b>登录必须带图形验证码</b>（2026-12-18 补）：验证码在 {@code /auth/captcha}
 * 领取，5 分钟有效、一次性消费，与账号密码一起提交。校验在密码比对<b>之前</b>，
 * 验证码不过直接 400，不消耗 BCrypt 的计算，也挡掉脚本撞库。
 *
 * <p>路径是名词 + HTTP 方法：注册和登录虽然是动作，但它们在语义上是
 * "创建一个会话"和"创建一个账号"，行业内几乎所有 REST API 都保留
 * {@code /auth/login} 这个例外——改成 {@code POST /sessions} 反而更不好认。
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;
    private final JwtService jwtService;
    private final CaptchaService captchaService;

    public AuthController(AuthService authService, JwtService jwtService,
                          CaptchaService captchaService) {
        this.authService = authService;
        this.jwtService = jwtService;
        this.captchaService = captchaService;
    }

    /**
     * 领取图形验证码。
     *
     * <p>返回 {@code image} 是 PNG 的 data URL，前端直接设给 {@code <img src>}。
     * 答案只存在服务端内存里，响应中不含明文。
     */
    @GetMapping("/captcha")
    public ApiResponse<Map<String, Object>> captcha() {
        CaptchaService.Challenge c = captchaService.generate();
        return ApiResponse.ok(Map.of(
                "captchaId", c.captchaId(),
                "image", c.image(),
                "expiresIn", c.expiresIn()));
    }

    /** 注册。密码只进来一次，落库前就变成 BCrypt 哈希。 */
    @PostMapping("/register")
    public ApiResponse<Map<String, Object>> register(@RequestBody Map<String, String> body) {
        Long userId = authService.register(
                body.get("username"),
                body.get("password"),
                body.get("role"),
                body.get("realName"));
        return ApiResponse.ok(Map.of("userId", userId));
    }

    /**
     * 登录，返回 JWT。
     *
     * <p>先验验证码再验密码：验证码错误抛 {@code IllegalArgumentException}
     * → 400 INVALID_ARGUMENT（带具体文案），不走到 {@code AuthService}。
     */
    @PostMapping("/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody Map<String, String> body) {
        captchaService.verify(body.get("captchaId"), body.get("captchaCode"));
        AuthService.LoginResult r = authService.login(body.get("username"), body.get("password"));
        return ApiResponse.ok(Map.of(
                "token", r.token(),
                "expiresIn", r.expiresIn(),
                "user", Map.of(
                        "id", r.user().id(),
                        "name", r.user().name(),
                        "role", r.user().role(),
                        "username", r.user().username())));
    }

    /**
     * 当前登录用户。
     *
     * <p>直接用拦截器放进上下文的身份，不再查一次库——
     * 这个接口被前端路由守卫在每次刷新时调用，属于热路径。
     * 需要更实时信息的地方（如改完昵称）由调用方自己重新拉。
     *
     * <p>{@code primaryOrg} 按契约要返回。组织标签体系（org_tags）
     * 在 P0 范围内没有实现（课程成员关系已经够用），
     * 这里返回 {@code null} 并保留字段，避免前端改动。
     */
    @GetMapping("/me")
    public ApiResponse<Map<String, Object>> me(
            @RequestHeader(name = "Authorization", required = false) String authorization) {
        CurrentUser.Principal me = CurrentUser.require();

        // 按 docs/08 契约保留 primaryOrg 字段（当前未实现组织标签，值为 null）
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("id", me.userId());
        data.put("name", me.name());
        data.put("role", me.role());
        data.put("username", me.username());
        data.put("primaryOrg", null);
        return ApiResponse.ok(data);
    }

    /**
     * token 剩余有效期探针。
     *
     * <p>前端在长时间停留时（比如在复习页做了一小时题）用它判断
     * 要不要提前刷新，避免"点提交才发现登录过期"。
     * 不在契约文档里，但属于无害的补充接口。
     */
    @GetMapping("/session")
    public ApiResponse<Map<String, Object>> session() {
        CurrentUser.Principal me = CurrentUser.require();
        return ApiResponse.ok(Map.of(
                "userId", me.userId(),
                "ttlSeconds", jwtService.ttlSeconds()));
    }
}
