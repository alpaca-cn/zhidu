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
import com.zhidu.service.auth.LoginThrottleService;
import com.zhidu.service.auth.TokenRevocationService;

import jakarta.servlet.http.HttpServletRequest;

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

    private static final String BEARER = "Bearer ";

    private final AuthService authService;
    private final JwtService jwtService;
    private final CaptchaService captchaService;
    private final LoginThrottleService throttle;
    private final TokenRevocationService revocation;

    public AuthController(AuthService authService, JwtService jwtService,
                          CaptchaService captchaService, LoginThrottleService throttle,
                          TokenRevocationService revocation) {
        this.authService = authService;
        this.jwtService = jwtService;
        this.captchaService = captchaService;
        this.throttle = throttle;
        this.revocation = revocation;
    }

    /**
     * 取客户端真实 IP。
     *
     * <p>线上 nginx 反代到 java，{@code getRemoteAddr()} 拿到的是容器网络里
     * nginx 的地址（172.x），所有人共用一个 IP——限流就变成了"全校连坐，
     * 5 次错锁所有人"。所以优先读转发头。
     *
     * <p>只用<b>第一个</b> {@code X-Forwarded-For}：这是最靠近客户端的地址，
     * 后面的是代理链。注意这个头客户端可伪造，但限流场景下伪造只能
     * 绕过自己的锁定，不足以成为攻击面（真正的认证仍然靠密码 + 验证码）。
     */
    static String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            String first = comma > 0 ? xff.substring(0, comma) : xff;
            String ip = first.trim();
            if (!ip.isEmpty()) {
                return ip;
            }
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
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

    /**
     * 注册。密码只进来一次，落库前就变成 BCrypt 哈希。
     *
     * <p><b>按 IP 限流</b>（2026-12-19 补）：注册是唯一能匿名创建资源的接口，
     * 不限流等于给批量注册垃圾账号留门。限流只针对 IP，不针对用户名——
     * 用户名在注册前还不存在，没意义。
     */
    @PostMapping("/register")
    public ApiResponse<Map<String, Object>> register(@RequestBody Map<String, String> body,
                                                     HttpServletRequest request) {
        throttle.checkRegister(clientIp(request));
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
     *
     * <p><b>失败计数</b>（2026-12-19 补）：验证码挡自动化，但人工换图继续猜
     * 是挡不住的。连续失败 5 次锁 10 分钟，成功一次清零。
     * 注意计数只在"验证码已通过、密码错了"时累加——验证码本身输错
     * 不该算进密码尝试次数，否则用户手滑打错验证码也会被锁。
     */
    @PostMapping("/login")
    public ApiResponse<Map<String, Object>> login(@RequestBody Map<String, String> body,
                                                  HttpServletRequest request) {
        String username = body.get("username");
        String ip = clientIp(request);

        // 先看是否已锁定：已锁定就别浪费一次验证码，直接 429
        throttle.checkLogin(username, ip);

        captchaService.verify(body.get("captchaId"), body.get("captchaCode"));

        AuthService.LoginResult r;
        try {
            r = authService.login(username, body.get("password"));
        } catch (AuthService.InvalidCredentialException e) {
            throttle.recordFailure(username, ip);
            throw e;
        }
        throttle.recordSuccess(username, ip);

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
     * 修改自己的密码。
     *
     * <pre>POST /api/v1/auth/password  {"oldPassword":"...","newPassword":"..."}</pre>
     *
     * <p><b>为什么这条不能再靠 SQL</b>（2026-12-19 补）：上线检查清单里
     * 「种子账号密码已改」一直是人工卡点——没有接口时只能手算 BCrypt 哈希
     * 再 {@code UPDATE users SET password=...}，操作的人要装 htpasswd、
     * 要小心引号转义，一步错就把账号锁死。有接口之后这件事变成点两下。
     *
     * <p>必须验旧密码：token 若被复制走，只验 token 就能改密，
     * 等于把账号永久交出去。
     */
    @PostMapping("/password")
    public ApiResponse<Map<String, Object>> changePassword(@RequestBody Map<String, String> body) {
        CurrentUser.Principal me = CurrentUser.require();
        authService.changePassword(me.userId(), body.get("oldPassword"), body.get("newPassword"));
        return ApiResponse.ok(Map.of("ok", true));
    }

    /**
     * 退出登录：让当前 token 立即失效。
     *
     * <p>前端调这个接口之后才删本地凭证。<b>顺序很重要</b>：先删本地再调接口，
     * 请求就没有 Authorization 头了，服务端不知道该吊销谁。
     *
     * <p>即使前端漏调也不会报错——token 到期就会自己失效，这只是让
     * "退出"更彻底一点。所以这里对失败一律宽容：无论能不能吊销都返回 ok，
     * 前端不需要为退出登录写错误分支。
     */
    @PostMapping("/logout")
    public ApiResponse<Map<String, Object>> logout(
            @RequestHeader(name = "Authorization", required = false) String authorization) {
        String token = null;
        if (authorization != null && authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            token = authorization.substring(BEARER.length()).trim();
        }
        boolean revoked = revocation.revoke(token);
        return ApiResponse.ok(Map.of("revoked", revoked));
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
