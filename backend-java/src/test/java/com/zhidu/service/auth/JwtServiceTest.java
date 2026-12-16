package com.zhidu.service.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.jsonwebtoken.Claims;

/**
 * JWT 签发与校验。
 *
 * <p>重点测<b>拒绝</b>而不是"接受"：token 被篡改、用别的密钥签、
 * 已过期，这三种情况只要有一种漏过，鉴权就等于没有。
 */
class JwtServiceTest {

    /** 刻意不用 application.yml 里的默认密钥，避免测试通过但生产忘改。 */
    private static final String SECRET = "unit-test-secret-key-at-least-32-bytes-long!!";

    private JwtService service() {
        return new JwtService(SECRET, 60, "zhidu-test");
    }

    @Test
    @DisplayName("签发的 token 能被自己校验，claims 完整")
    void roundTrip() {
        JwtService jwt = service();
        String token = jwt.issue(42L, "hejiajin", "TEACHER", "何家劲");

        Optional<Claims> parsed = jwt.parse(token);
        assertTrue(parsed.isPresent());
        Claims c = parsed.get();
        assertEquals("42", c.getSubject());
        assertEquals(42, c.get("uid", Integer.class));
        assertEquals("hejiajin", c.get("username", String.class));
        assertEquals("TEACHER", c.get("role", String.class));
        assertEquals("何家劲", c.get("name", String.class));
        assertEquals("zhidu-test", c.getIssuer());
    }

    @Test
    @DisplayName("realName 为空时用 username 兜底，前端不用处理 null")
    void nameFallsBackToUsername() {
        JwtService jwt = service();
        Claims c = jwt.parse(jwt.issue(1L, "alice", "STUDENT", null)).orElseThrow();
        assertEquals("alice", c.get("name", String.class));
    }

    @Test
    @DisplayName("token 里不放密码与学号")
    void noSensitiveClaims() {
        // token 存在浏览器 localStorage，内容前端可读。
        // 这条测试防的是后来有人"顺手"把 password/studentNo 塞进 claims
        JwtService jwt = service();
        Claims c = jwt.parse(jwt.issue(1L, "bob", "STUDENT", "Bob")).orElseThrow();
        assertTrue(c.get("password") == null);
        assertTrue(c.get("studentNo") == null);
        assertTrue(c.get("pwd") == null);
    }

    @Test
    @DisplayName("换一个密钥签发的 token 校验失败")
    void rejectsForeignSignature() {
        String foreign = new JwtService(
                "another-secret-key-also-32-bytes-long-xxxxx", 60, "zhidu-test")
                .issue(1L, "eve", "ADMIN", "Eve");

        assertTrue(service().parse(foreign).isEmpty(),
                "密钥不同的 token 必须被拒，否则任何人都能伪造身份");
    }

    @Test
    @DisplayName("payload 被篡改后校验失败")
    void rejectsTamperedPayload() {
        JwtService jwt = service();
        String token = jwt.issue(7L, "student", "STUDENT", "学生");

        // 改掉 payload 里的 role，签名就对不上了
        String[] parts = token.split("\\.");
        String forgedPayload = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"uid\":7,\"role\":\"ADMIN\",\"username\":\"student\","
                        + "\"name\":\"学生\",\"iss\":\"zhidu-test\","
                        + "\"sub\":\"7\",\"iat\":9999999999,\"exp\":9999999999}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertNotEquals(parts[1], forgedPayload);
        String forged = parts[0] + "." + forgedPayload + "." + parts[2];

        assertTrue(jwt.parse(forged).isEmpty(), "改过 payload 的 token 必须被拒");
    }

    @Test
    @DisplayName("过期 token 校验失败")
    void rejectsExpired() {
        // ttl 传 -1 分钟：过期时间落在过去。
        // 不用 0，因为 exp == iat 时 jjwt 的判定依赖精确到毫秒的时点，
        // 可能偶发通过——测试不该有"看运气"的分支
        JwtService expiredIssuer = new JwtService(SECRET, -1, "zhidu-test");
        String token = expiredIssuer.issue(1L, "late", "STUDENT", "迟到");

        assertTrue(service().parse(token).isEmpty(), "过期 token 必须被拒");
    }

    @Test
    @DisplayName("issuer 不一致时校验失败")
    void rejectsWrongIssuer() {
        String otherIssuer = new JwtService(SECRET, 60, "another-app")
                .issue(1L, "x", "STUDENT", "X");
        assertTrue(service().parse(otherIssuer).isEmpty());
    }

    @Test
    @DisplayName("空串、null、纯垃圾字符串都返回 empty，不抛异常")
    void malformedInputs() {
        JwtService jwt = service();
        assertTrue(jwt.parse(null).isEmpty());
        assertTrue(jwt.parse("").isEmpty());
        assertTrue(jwt.parse("   ").isEmpty());
        assertTrue(jwt.parse("not-a-jwt").isEmpty());
        assertTrue(jwt.parse("a.b.c").isEmpty());
        assertTrue(jwt.parse("....").isEmpty());
    }

    @Test
    @DisplayName("密钥太短直接拒绝启动，而不是运行到登录时才报错")
    void shortSecretFailsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new JwtService("too-short", 60, "zhidu"));
        assertTrue(e.getMessage().contains("32"), "异常信息应说明长度要求：" + e.getMessage());
    }

    @Test
    @DisplayName("密钥为空或纯空白同样拒绝启动")
    void blankSecretFailsFast() {
        assertThrows(IllegalStateException.class, () -> new JwtService("", 60, "zhidu"));
        assertThrows(IllegalStateException.class, () -> new JwtService("     ", 60, "zhidu"));
    }

    @Test
    @DisplayName("ttlSeconds 与配置一致，供前端做提前刷新")
    void ttlSeconds() {
        assertEquals(3600, new JwtService(SECRET, 60, "zhidu").ttlSeconds());
    }
}
