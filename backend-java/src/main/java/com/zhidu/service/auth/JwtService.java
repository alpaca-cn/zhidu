package com.zhidu.service.auth;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.SecretKey;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

/**
 * JWT 签发与校验（HS256）。
 *
 * <h3>为什么是 HS256 而不是 RS256</h3>
 * 契约里 Python Agent 要"只验不签"（docs/08 §二）。HS256 是共享密钥，
 * 三方拿到同一个 {@code JWT_SECRET} 就能互验；RS256 要分发公钥、
 * 轮换密钥，对一个三人六天的项目是纯负担。
 *
 * <p>代价（必须写进作品说明的"已知限制"）：<b>任何持有密钥的服务都能签发 token</b>。
 * 我们的密钥只存在于 Java 与 Python 两个进程的环境变量里，
 * 不经过前端、不进仓库。演示规模下这个取舍是合理的。
 *
 * <h3>密钥长度</h3>
 * HS256 要求密钥至少 256 bit（32 字节）。{@code Keys.hmacShaKeyFor} 在
 * 密钥太短时直接抛异常——这是好事，但异常发生在<b>构造时</b>，
 * 表现为应用启动失败而不是登录失败，所以下面显式给出可读的错误信息。
 */
@Service
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);

    /** 密钥最短长度：HS256 的硬性要求，32 字节 = 256 bit。 */
    private static final int MIN_SECRET_BYTES = 32;

    /** 本地开发默认密钥。用它会打 WARN，提醒上线前必须换。 */
    private static final String DEV_DEFAULT_SECRET =
            "zhidu-local-dev-secret-please-change-in-prod-32bytes";

    private final SecretKey key;
    private final Duration ttl;
    private final String issuer;

    public JwtService(
            @Value("${jwt.secret:}") String secret,
            @Value("${jwt.ttl-minutes:720}") long ttlMinutes,
            @Value("${jwt.issuer:zhidu}") String issuer) {

        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "未配置 jwt.secret。请在环境变量里设置 JWT_SECRET（至少 32 字节），"
                            + "例如 `openssl rand -base64 48`。"
                            + "本地开发可直接用 application.yml 的默认值。");
        }

        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "jwt.secret 太短：当前 " + bytes.length + " 字节，HS256 至少需要 "
                            + MIN_SECRET_BYTES + " 字节。");
        }

        this.key = Keys.hmacShaKeyFor(bytes);
        this.ttl = Duration.ofMinutes(ttlMinutes);
        this.issuer = issuer;

        if (DEV_DEFAULT_SECRET.equals(secret)) {
            // 显式告警而不是拒绝启动：本地开发要能一条命令跑起来，
            // 但要让这条 WARN 在日志里足够显眼
            log.warn("========================================================");
            log.warn("  正在使用【内置开发密钥】签发 JWT。");
            log.warn("  任何人都能用这个密钥伪造 token，仅限本地开发！");
            log.warn("  上线前必须设置环境变量 JWT_SECRET（≥32 字节），");
            log.warn("  并与 Python Agent 的 JWT_SECRET 保持一致。");
            log.warn("========================================================");
        }

        log.info("JWT 就绪：issuer={} ttl={} 分钟 key={} 字节",
                issuer, ttlMinutes, bytes.length);
    }

    /**
     * 签发 token。
     *
     * <p>claims 里放 {@code uid}、{@code role}、{@code name}。
     * 不放密码、不放学号——token 会被浏览器存到 localStorage，
     * 前端能读到内容（只是不能改）。这是经常被忽略的一点。
     *
     * <p>带 {@code jti}（2026-12-20 补）：退出登录时把这个 id 记进吊销表，
     * 拦截器据此拒绝该 token。无状态方案下这是唯一能让 token 提前失效的办法。
     * 生成随机串即可，不需要与用户或时间关联——吊销表按 jti 精确匹配。
     */
    public String issue(Long userId, String username, String role, String realName) {
        Instant now = Instant.now();
        return Jwts.builder()
                .issuer(issuer)
                .subject(String.valueOf(userId))
                .id(UUID.randomUUID().toString())
                .claim("uid", userId)
                .claim("username", username)
                .claim("role", role)
                .claim("name", realName == null ? username : realName)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ttl)))
                .signWith(key)
                .compact();
    }

    /**
     * 校验并解析。
     *
     * <p>签名不对、过期、格式错，一律返回 {@link Optional#empty()}，
     * 由调用方统一转成 401。不向上抛不同异常——对客户端来说
     * "你的凭证不能用"就是一件事，区分原因只会泄露信息给攻击者。
     */
    public Optional<Claims> parse(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(issuer)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            return Optional.of(claims);
        } catch (JwtException | IllegalArgumentException e) {
            log.debug("token 校验失败: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** token 有效期（秒），登录响应里返回给前端做提前刷新。 */
    public long ttlSeconds() {
        return ttl.getSeconds();
    }

    /** token 有效期本身，吊销表按它算什么时候能忘掉一条记录。 */
    public Duration ttl() {
        return ttl;
    }
}
