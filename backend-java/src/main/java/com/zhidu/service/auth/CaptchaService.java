package com.zhidu.service.auth;

import java.awt.AWTError;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.imageio.ImageIO;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 图形验证码：生成与一次性校验。
 *
 * <h3>为什么自己画像素字，而不用 Graphics2D.drawString</h3>
 * <ul>
 *   <li>精简版容器（eclipse-temurin:17-jre-jammy）里<b>没有中文字体，
 *       甚至可能没有任何系统字体</b>，{@code drawString} 在 headless 下会直接抛错，
 *       届时登录页会变成"验证码加载失败"——整个登录不可用。</li>
 *   <li>自己用 5×7 点阵字模画 4 位数字，不依赖字体与 fontconfig，
 *       在 Windows 本机、Linux 容器、CI 里表现一致。</li>
 *   <li>返回 PNG 而不是 SVG：SVG 的文本节点会把答案明文写进响应，
 *       "验证码"形同虚设；位图必须经过识别才能读出。</li>
 * </ul>
 *
 * <h3>安全口径</h3>
 * <ul>
 *   <li>答案只存在服务端内存，响应里只有 captchaId 与图片</li>
 *   <li>一次性：无论校验成功还是失败，取出即作废，防重放/爆破</li>
 *   <li>有效期 5 分钟，过期按"已过期"处理并提示刷新</li>
 *   <li>校验不区分大小写（纯数字其实无关，但保留通用性）</li>
 * </ul>
 */
@Service
public class CaptchaService {

    private static final Logger log = LoggerFactory.getLogger(CaptchaService.class);

    /** 验证码位数。 */
    static final int CODE_LENGTH = 4;
    /** 有效期（秒）。 */
    public static final int TTL_SECONDS = 300;

    private static final int IMG_W = 128;
    private static final int IMG_H = 46;

    /**
     * 5×7 点阵字模（0-9）。每行 5 位，1 表示着色。
     *
     * <p>用点阵而不是系统字体：见类注释。字模刻意不做太工整——
     * 每个字符独立随机旋转/错位，配合干扰线，避免被简单模板匹配。
     */
    private static final String[][] GLYPHS = {
            {"01110", "10001", "10011", "10101", "11001", "10001", "01110"}, // 0
            {"00100", "01100", "00100", "00100", "00100", "00100", "01110"}, // 1
            {"01110", "10001", "00001", "00010", "00100", "01000", "11111"}, // 2
            {"11111", "00010", "00100", "00010", "00001", "10001", "01110"}, // 3
            {"00010", "00110", "01010", "10010", "11111", "00010", "00010"}, // 4
            {"11111", "10000", "11110", "00001", "00001", "10001", "01110"}, // 5
            {"00110", "01000", "10000", "11110", "10001", "10001", "01110"}, // 6
            {"11111", "00001", "00010", "00100", "01000", "01000", "01000"}, // 7
            {"01110", "10001", "10001", "01110", "10001", "10001", "01110"}, // 8
            {"01110", "10001", "10001", "01111", "00001", "00010", "01100"}, // 9
    };

    private static final Color[] INK = {
            new Color(0x0b, 0x5f, 0x55),
            new Color(0x0f, 0x7a, 0x6b),
            new Color(0x12, 0x34, 0x30),
            new Color(0x1d, 0x4c, 0x45),
    };

    private final SecureRandom random = new SecureRandom();
    /** captchaId -> 答案与过期时间。单实例部署，内存足够；过期在生成时顺带清理。 */
    private final Map<String, Entry> store = new ConcurrentHashMap<>();

    private record Entry(String code, long expiresAtMillis) {
    }

    /** 下发给前端的验证码（image 是可直接塞进 img.src 的 data URL）。 */
    public record Challenge(String captchaId, String image, int expiresIn) {
    }

    /** 生成一张新验证码。 */
    public Challenge generate() {
        long now = System.currentTimeMillis();
        // 顺手清理过期项，避免长期运行内存只增不减
        store.entrySet().removeIf(e -> e.getValue().expiresAtMillis() < now);
        // 极端情况下（被刷接口）仍限制总量，防止打爆内存
        if (store.size() > 20_000) {
            store.clear();
        }

        StringBuilder code = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            code.append((char) ('0' + random.nextInt(10)));
        }

        String id = UUID.randomUUID().toString().replace("-", "");
        store.put(id, new Entry(code.toString(), now + TTL_SECONDS * 1000L));

        return new Challenge(id, "data:image/png;base64," + renderPng(code.toString()), TTL_SECONDS);
    }

    /**
     * 校验并消费验证码。
     *
     * <p>失败统一抛 {@link IllegalArgumentException}（由全局异常处理映射成
     * 400 INVALID_ARGUMENT），文案区分"未填 / 过期 / 错误"三种，
     * 前端拿到后刷新图片即可。
     */
    public void verify(String captchaId, String captchaCode) {
        String input = captchaCode == null ? "" : captchaCode.trim();
        if (captchaId == null || captchaId.isBlank()) {
            throw new IllegalArgumentException("请先获取验证码");
        }
        if (input.isEmpty()) {
            throw new IllegalArgumentException("请填写验证码");
        }

        Entry entry = store.remove(captchaId);
        if (entry == null) {
            throw new IllegalArgumentException("验证码已失效，请点击图片刷新");
        }
        if (entry.expiresAtMillis() < System.currentTimeMillis()) {
            throw new IllegalArgumentException("验证码已过期，请点击图片刷新");
        }
        if (!entry.code().equalsIgnoreCase(input)) {
            throw new IllegalArgumentException("验证码错误，请重新输入");
        }
    }

    /** 测试用：直接读当前存了多少条（验证一次性消费与清理）。 */
    int pendingCount() {
        return store.size();
    }

    /** 测试用：取某张验证码的答案。仅包内可见，不对外暴露。 */
    String codeForTest(String captchaId) {
        Entry e = store.get(captchaId);
        return e == null ? null : e.code();
    }

    // ================================================================
    // 绘图
    // ================================================================

    private String renderPng(String code) {
        BufferedImage img = new BufferedImage(IMG_W, IMG_H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            // 底：很浅的青白，带一点上下渐变
            g.setColor(new Color(0xf4, 0xfb, 0xf9));
            g.fillRect(0, 0, IMG_W, IMG_H);
            g.setColor(new Color(0xe3, 0xf1, 0xee));
            g.fillRect(0, IMG_H / 2, IMG_W, IMG_H / 2);

            // 干扰线
            for (int i = 0; i < 5; i++) {
                g.setColor(alpha(INK[random.nextInt(INK.length)], 70 + random.nextInt(50)));
                g.setStroke(new BasicStroke(1.1f + random.nextFloat() * 0.8f));
                int x1 = random.nextInt(IMG_W / 3);
                int y1 = random.nextInt(IMG_H);
                int x2 = IMG_W - random.nextInt(IMG_W / 3);
                int y2 = random.nextInt(IMG_H);
                g.drawLine(x1, y1, x2, y2);
            }

            // 干扰点
            for (int i = 0; i < 55; i++) {
                g.setColor(alpha(INK[random.nextInt(INK.length)], 50 + random.nextInt(70)));
                int x = random.nextInt(IMG_W);
                int y = random.nextInt(IMG_H);
                g.fillOval(x, y, 1 + random.nextInt(2), 1 + random.nextInt(2));
            }

            // 逐字符绘制：各自随机旋转、上下偏移
            // cell=5：字宽 25px、高 35px；格间多画 1px 让点连成实心笔画，
            // 否则 3×3 小方块之间全是缝，缩到 128px 宽时像一排噪点、人眼难认
            int cell = 5;
            int glyphW = 5 * cell;
            int glyphH = 7 * cell;
            int gap = (IMG_W - CODE_LENGTH * glyphW) / (CODE_LENGTH + 1);

            for (int i = 0; i < code.length(); i++) {
                String[] glyph = GLYPHS[code.charAt(i) - '0'];
                BufferedImage chi = new BufferedImage(glyphW + 4, glyphH + 4, BufferedImage.TYPE_INT_ARGB);
                Graphics2D cg = chi.createGraphics();
                try {
                    Color ink = INK[random.nextInt(INK.length)];
                    for (int row = 0; row < glyph.length; row++) {
                        String line = glyph[row];
                        for (int col = 0; col < line.length(); col++) {
                            if (line.charAt(col) == '1') {
                                cg.setColor(ink);
                                cg.fillRect(2 + col * cell, 2 + row * cell, cell + 1, cell + 1);
                            }
                        }
                    }
                } finally {
                    cg.dispose();
                }

                AffineTransform old = g.getTransform();
                int cx = gap + i * (glyphW + gap) + glyphW / 2;
                int cy = IMG_H / 2 + random.nextInt(9) - 4;
                double angle = Math.toRadians(random.nextDouble() * 34 - 17);
                // 轻微错切，让字形更像"液态"而不是贴上去的方块
                double shear = (random.nextDouble() - 0.5) * 0.28;
                g.rotate(angle, cx, cy);
                g.shear(shear, 0);
                g.drawImage(chi, cx - glyphW / 2 - 2, cy - glyphH / 2 - 2, null);
                g.setTransform(old);
            }
        } finally {
            g.dispose();
        }

        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(img, "png", out);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (IOException | AWTError e) {
            // AWT 不可用（极少见，例如容器裁掉了 java.desktop 模块）时明确报错，
            // 不要返回一张空白图让用户永远输不对
            log.error("生成验证码图片失败", e);
            throw new IllegalStateException("验证码服务暂不可用，请稍后重试");
        }
    }

    private static Color alpha(Color c, int a) {
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), Math.max(0, Math.min(255, a)));
    }
}
