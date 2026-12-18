package com.zhidu.service.auth;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 图形验证码：生成产物与一次性校验。
 *
 * <p>重点测「拒绝」：错码、空码、未知 id、重复使用同一张验证码——
 * 这四条任何一条漏了，验证码都等于没有。
 */
class CaptchaServiceTest {

    @Test
    @DisplayName("生成返回 PNG data URL 与 5 分钟有效期，响应里不含答案")
    void generateProducesPngDataUrl() {
        CaptchaService svc = new CaptchaService();
        CaptchaService.Challenge c = svc.generate();

        assertNotNull(c.captchaId());
        assertFalse(c.captchaId().isBlank());
        assertTrue(c.image().startsWith("data:image/png;base64,"));
        // PNG 魔数的 base64 前缀：iVBORw0KGgo
        assertTrue(c.image().substring("data:image/png;base64,".length())
                .startsWith("iVBORw0KGgo"));
        assertEquals(300, c.expiresIn());

        String code = svc.codeForTest(c.captchaId());
        assertNotNull(code);
        assertEquals(4, code.length());
        assertFalse(c.image().contains(code), "图片 data URL 不应携带明文答案");
    }

    @Test
    @DisplayName("正确验证码通过，且只能使用一次")
    void correctCodePassesOnce() {
        CaptchaService svc = new CaptchaService();
        var c = svc.generate();
        String code = svc.codeForTest(c.captchaId());

        assertDoesNotThrow(() -> svc.verify(c.captchaId(), code));
        // 第二次复用同一张验证码必须被拒
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.verify(c.captchaId(), code));
        assertTrue(e.getMessage().contains("失效"), e.getMessage());
    }

    @Test
    @DisplayName("错误验证码被拒，并且同一条码随即作废（不能在同一张图上继续试）")
    void wrongCodeRejectedAndBurned() {
        CaptchaService svc = new CaptchaService();
        var c = svc.generate();
        String right = svc.codeForTest(c.captchaId());
        String wrong = right.equals("0000") ? "1111" : "0000";

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.verify(c.captchaId(), wrong));
        assertTrue(e.getMessage().contains("验证码错误"), e.getMessage());

        // 输错一次后该 captchaId 已作废，拿正确答案也不行
        assertThrows(IllegalArgumentException.class, () -> svc.verify(c.captchaId(), right));
    }

    @Test
    @DisplayName("缺参数 / 未知 id 给出明确文案")
    void missingOrUnknownRejected() {
        CaptchaService svc = new CaptchaService();
        var c = svc.generate();

        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> svc.verify(c.captchaId(), "")).getMessage().contains("请填写验证码"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> svc.verify(null, "1234")).getMessage().contains("获取验证码"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> svc.verify("no-such-id", "1234")).getMessage().contains("失效"));
    }

    @Test
    @DisplayName("每次生成的 captchaId 都不同，验证后从内存中移除")
    void idsAreUniqueAndConsumed() {
        CaptchaService svc = new CaptchaService();
        var a = svc.generate();
        var b = svc.generate();
        assertFalse(a.captchaId().equals(b.captchaId()));
        assertEquals(2, svc.pendingCount());

        svc.verify(a.captchaId(), svc.codeForTest(a.captchaId()));
        assertEquals(1, svc.pendingCount());
    }
}
