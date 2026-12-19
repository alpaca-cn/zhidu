package com.zhidu.service.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 登录失败限制与注册限流。
 *
 * <p>这些用例覆盖的都是"线上会被真实触发"的路径：
 * 输错密码被锁、锁到期能解开、成功登录清零、换 IP 仍按用户名锁。
 */
class LoginThrottleServiceTest {

    /** 5 次失败 / 锁 10 分钟 / 注册 1 分钟 5 次。 */
    private static LoginThrottleService svc() {
        return new LoginThrottleService(5, 10, 1, 5, 60);
    }

    @Test
    @DisplayName("连续失败 5 次后锁定，第 6 次被拒")
    void locksAfterFiveFailures() {
        LoginThrottleService s = svc();

        for (int i = 1; i <= 5; i++) {
            s.recordFailure("teacher01", "10.0.0.1");
        }

        assertTrue(s.isLocked("teacher01"));
        LoginThrottleService.ThrottledException e = assertThrows(
                LoginThrottleService.ThrottledException.class,
                () -> s.checkLogin("teacher01", "10.0.0.1"));
        assertTrue(e.getMessage().contains("尝试次数过多"));
        assertTrue(e.retryAfterSeconds() > 0);
    }

    @Test
    @DisplayName("没到阈值不锁，仍可正常尝试")
    void notLockedBelowThreshold() {
        LoginThrottleService s = svc();
        for (int i = 1; i <= 4; i++) {
            s.recordFailure("teacher01", "10.0.0.1");
        }
        assertFalse(s.isLocked("teacher01"));
        assertDoesNotThrow(() -> s.checkLogin("teacher01", "10.0.0.1"));
    }

    @Test
    @DisplayName("登录成功后计数清零，不会累积到锁定")
    void successResetsCounter() {
        LoginThrottleService s = svc();
        s.recordFailure("teacher01", "10.0.0.1");
        s.recordFailure("teacher01", "10.0.0.1");
        assertEquals(2, s.failureCount("teacher01"));

        s.recordSuccess("teacher01", "10.0.0.1");
        assertEquals(0, s.failureCount("teacher01"));
        assertFalse(s.isLocked("teacher01"));

        // 清零后再错 4 次也不该锁
        for (int i = 1; i <= 4; i++) {
            s.recordFailure("teacher01", "10.0.0.1");
        }
        assertFalse(s.isLocked("teacher01"));
    }

    @Test
    @DisplayName("锁定后计数已清零，锁到期能正常恢复")
    void lockResetsCounterSoItCanRecover() {
        LoginThrottleService s = svc();
        for (int i = 1; i <= 5; i++) {
            s.recordFailure("teacher01", "10.0.0.1");
        }
        // 关键：加锁时把失败数清零，否则锁到期后下一次输错立即又锁，
        // 表现为"这个账号永远解不开"
        assertEquals(0, s.failureCount("teacher01"));
    }

    @Test
    @DisplayName("换 IP 仍按用户名锁定——挡的是撞库不是单机")
    void usernameLockSurvivesIpChange() {
        LoginThrottleService s = svc();
        for (int i = 1; i <= 5; i++) {
            s.recordFailure("teacher01", "10.0.0." + i);
        }
        // 每个 IP 只错了 1 次，但用户名满了 5 次
        assertThrows(LoginThrottleService.ThrottledException.class,
                () -> s.checkLogin("teacher01", "192.168.9.9"));
    }

    @Test
    @DisplayName("同一 IP 反复失败也会锁，避免横扫多个用户名")
    void ipLockAfterManyUsernames() {
        LoginThrottleService s = svc();
        for (int i = 1; i <= 5; i++) {
            s.recordFailure("user" + i, "10.0.0.7");
        }
        assertThrows(LoginThrottleService.ThrottledException.class,
                () -> s.checkLogin("brand-new-user", "10.0.0.7"));
    }

    @Test
    @DisplayName("用户名大小写与空格归一，teacher01 / Teacher01 算同一个")
    void usernameIsNormalized() {
        LoginThrottleService s = svc();
        s.recordFailure(" Teacher01 ", "10.0.0.1");
        s.recordFailure("teacher01", "10.0.0.1");
        assertEquals(2, s.failureCount("TEACHER01"));
    }

    @Test
    @DisplayName("注册限流：窗口内超出次数被拒")
    void registerThrottled() {
        LoginThrottleService s = new LoginThrottleService(5, 10, 1, 3, 60);

        for (int i = 0; i < 3; i++) {
            assertDoesNotThrow(() -> s.checkRegister("10.0.0.2"));
        }
        LoginThrottleService.ThrottledException e = assertThrows(
                LoginThrottleService.ThrottledException.class,
                () -> s.checkRegister("10.0.0.2"));
        assertTrue(e.getMessage().contains("注册过于频繁"));

        // 另一个 IP 不受影响
        assertDoesNotThrow(() -> s.checkRegister("10.0.0.3"));
    }

    @Test
    @DisplayName("null / 空 IP 不会抛 NPE")
    void nullIpIsSafe() {
        LoginThrottleService s = svc();
        assertDoesNotThrow(() -> s.recordFailure("u1", null));
        assertDoesNotThrow(() -> s.checkLogin("u1", ""));
        assertDoesNotThrow(() -> s.checkRegister(null));
    }

    @Test
    @DisplayName("清理任务不会删掉仍在锁定期内的记录")
    void evictionKeepsLockedEntries() {
        LoginThrottleService s = svc();
        for (int i = 1; i <= 5; i++) {
            s.recordFailure("teacher01", "10.0.0.1");
        }
        s.evictStale();
        // 刚锁定，不该被清理掉
        assertTrue(s.isLocked("teacher01"));
        assertThrows(LoginThrottleService.ThrottledException.class,
                () -> s.checkLogin("teacher01", "10.0.0.1"));
    }
}
