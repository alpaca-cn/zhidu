package com.zhidu.service.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * token 吊销表。
 *
 * <p>测的是"退出登录之后，那个 token 还能不能用"——这是整件事的唯一目的。
 * 所以每个用例都拿真 JWT 走一遍：签发 → 吊销 → 查表。
 */
class TokenRevocationServiceTest {

    private static final String SECRET = "unit-test-secret-key-at-least-32-bytes-long!!";

    private JwtService jwtService(long ttlMinutes) {
        return new JwtService(SECRET, ttlMinutes, "zhidu-test");
    }

    private TokenRevocationService service(long ttlMinutes) {
        return new TokenRevocationService(jwtService(ttlMinutes));
    }

    private String token(JwtService jwt) {
        return jwt.issue(7L, "wangwei", "STUDENT", "王伟");
    }

    @Test
    @DisplayName("签发的 token 带 jti，且每次不同")
    void tokenCarriesJti() {
        JwtService jwt = jwtService(60);
        String a = token(jwt);
        String b = token(jwt);

        String jtiA = jwt.parse(a).orElseThrow().getId();
        String jtiB = jwt.parse(b).orElseThrow().getId();

        assertTrue(jtiA != null && !jtiA.isBlank(), "jti 不能为空，否则吊销不了");
        assertNotEquals(jtiA, jtiB, "同一用户两次签发的 jti 必须不同");
    }

    @Test
    @DisplayName("吊销后 isRevoked 为 true——这就是退出登录生效的地方")
    void revokeThenRevoked() {
        JwtService jwt = jwtService(60);
        TokenRevocationService svc = service(60);
        String t = token(jwt);
        String jti = jwt.parse(t).orElseThrow().getId();

        assertFalse(svc.isRevoked(jti), "刚签发不该是吊销状态");
        assertTrue(svc.revoke(t), "正常 token 应该吊销成功");
        assertTrue(svc.isRevoked(jti));
        assertEquals(1, svc.size());
    }

    @Test
    @DisplayName("吊销一个 token 不影响同用户的另一个 token")
    void revokeIsPerToken() {
        JwtService jwt = jwtService(60);
        TokenRevocationService svc = service(60);
        String phone = token(jwt);
        String laptop = token(jwt);

        svc.revoke(phone);

        String jtiPhone = jwt.parse(phone).orElseThrow().getId();
        String jtiLaptop = jwt.parse(laptop).orElseThrow().getId();
        assertTrue(svc.isRevoked(jtiPhone));
        assertFalse(svc.isRevoked(jtiLaptop), "手机退出不该把电脑也踢下线");
    }

    @Test
    @DisplayName("空 token / null / 乱码：吊销返回 false，不抛异常")
    void revokeGarbageIsHarmless() {
        TokenRevocationService svc = service(60);

        assertFalse(svc.revoke(null));
        assertFalse(svc.revoke(""));
        assertFalse(svc.revoke("   "));
        assertFalse(svc.revoke("not-a-jwt"));
        assertEquals(0, svc.size());
    }

    @Test
    @DisplayName("别的密钥签的 token 不能进吊销表——验签先失败")
    void foreignTokenRejected() {
        TokenRevocationService svc = service(60);
        JwtService other = new JwtService("another-secret-key-at-least-32-bytes-long!!", 60, "zhidu-test");
        String forged = token(other);

        assertFalse(svc.revoke(forged), "验签不过就不该受理");
        assertEquals(0, svc.size());
    }

    @Test
    @DisplayName("已过期的 token 不占吊销表——它本来就无效了")
    void expiredTokenNotStored() {
        // ttl 给 0 分钟：签发即过期
        JwtService jwt = new JwtService(SECRET, 0, "zhidu-test");
        TokenRevocationService svc = new TokenRevocationService(jwt);
        String t = jwt.issue(1L, "u", "STUDENT", "U");

        assertFalse(svc.revoke(t));
        assertEquals(0, svc.size());
    }

    @Test
    @DisplayName("isRevoked 收到 null / 空串返回 false，不炸")
    void isRevokedHandlesBlank() {
        TokenRevocationService svc = service(60);
        assertFalse(svc.isRevoked(null));
        assertFalse(svc.isRevoked(""));
        assertFalse(svc.isRevoked("不存在的-jti"));
    }

    @Test
    @DisplayName("清理只删已过期的，还在有效期内的吊销记录要留着")
    void evictKeepsLiveEntries() {
        JwtService jwt = jwtService(60);
        TokenRevocationService svc = new TokenRevocationService(jwt);
        String t = token(jwt);
        svc.revoke(t);
        assertEquals(1, svc.size());

        // 此刻还没到期，清理不该删
        svc.evictExpired();
        assertEquals(1, svc.size(), "有效期内的吊销记录被误删会导致 token 复活");

        String jti = jwt.parse(t).orElseThrow().getId();
        assertTrue(svc.isRevoked(jti));
    }

    @Test
    @DisplayName("重复吊销同一个 token 是幂等的，不会叠加计数")
    void revokeTwiceIsIdempotent() {
        JwtService jwt = jwtService(60);
        TokenRevocationService svc = new TokenRevocationService(jwt);
        String t = token(jwt);

        assertTrue(svc.revoke(t));
        assertTrue(svc.revoke(t));
        assertEquals(1, svc.size(), "按 jti 去重，同一 token 只该占一条");
    }
}
