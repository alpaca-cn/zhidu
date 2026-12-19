package com.zhidu.service.parse;

import java.awt.image.BufferedImage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OCR 服务的离线行为。
 *
 * <p>这里<b>不测真实识别质量</b>——那需要装 tesseract 和一张扫描页，
 * CI 和队友机器上都不该有这个前提。测的是两件在线上真会出问题的事：
 * <ul>
 *   <li>没装 tesseract 时 {@code isAvailable()} 必须返回 false 而不是抛异常，
 *       否则整份文档解析会被一个可选能力拖垮</li>
 *   <li>中文被 Tesseract 插了空格后要能清掉，否则关键词检索全部落空</li>
 * </ul>
 */
class OcrServiceTest {

    @Test
    void 中文之间的空格会被去掉而英文单词保留() {
        // Tesseract 中文模型的通病：输出 "死 锁 的 四 个 必 要 条 件"
        String got = OcrService.despaceCjk("死 锁 的 四 个 必 要 条 件");
        assertEquals("死锁的四个必要条件", got);

        // 英文不能被揉在一起
        assertEquals("deadlock prevention", OcrService.despaceCjk("deadlock prevention"));

        // 中英混排：中文内去空格，中英边界与英文内部保留
        assertEquals("死锁 deadlock 条件", OcrService.despaceCjk("死 锁 deadlock 条 件"));
    }

    @Test
    void 空行与空串不会炸() {
        assertEquals("", OcrService.despaceCjk(null));
        assertEquals("", OcrService.despaceCjk(""));
        assertEquals("", OcrService.despaceCjk("   "));
    }

    @Test
    void 命令不存在时判定为不可用而不是抛异常() {
        // 故意给一个必然不存在的命令，模拟开发机没装 tesseract
        OcrService svc = new OcrService(
                true, "zhidu-no-such-ocr-command-abc123", "chi_sim+eng", 2);

        assertFalse(svc.isAvailable(), "找不到命令时应判定不可用");
        assertNotNull(svc.unavailableReason());
        assertTrue(svc.unavailableReason().contains("zhidu-no-such-ocr-command"),
                "不可用原因应指明是哪个命令，便于排查：" + svc.unavailableReason());

        // 不可用时识别直接返回空串，不抛
        BufferedImage img = new BufferedImage(10, 10, BufferedImage.TYPE_BYTE_GRAY);
        assertEquals("", svc.recognize(img));
    }

    @Test
    void 被显式关闭时不探测直接不可用() {
        OcrService svc = new OcrService(false, "tesseract", "chi_sim+eng", 2);
        assertFalse(svc.isAvailable());
        assertTrue(svc.unavailableReason().contains("ocr.enabled=false"));
    }

    @Test
    void 渲染参数有合理默认值() {
        OcrService svc = new OcrService(false, "tesseract", "chi_sim+eng", 2);
        // 200 DPI：150 开始丢小字，300 收益低且更吃内存
        assertEquals(200, svc.renderDpi());
        assertEquals(2, svc.maxConcurrent());
    }

    @Test
    void 并发数下限被夹到1() {
        // 传 0 或负数会让信号量永远拿不到，必须夹住
        OcrService svc = new OcrService(false, "tesseract", "chi_sim+eng", 0);
        assertEquals(1, svc.maxConcurrent());
    }
}
