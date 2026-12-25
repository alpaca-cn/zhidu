package com.zhidu.service.wallet;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 微信支付封装在未配置凭证时的安全降级 + 二维码生成 + 配置校验。
 * 真实商户下单/回调需要真实凭证与 HTTPS 回调地址，不在单测中发起外部网络请求。
 */
class WxPayServiceTest {

    @Test
    @DisplayName("默认关闭：不建 SDK 客户端、不联网；所有真实支付调用都被拒绝")
    void disabledModeIsSafeAndRejectsAllRealPayCalls() {
        WxPayProperties props = new WxPayProperties();
        // 默认 enable=false 且所有凭证为空，也应能正常构造
        WxPayService service = new WxPayService(props);
        assertFalse(service.isEnabled());

        assertThrows(IllegalStateException.class,
                () -> service.createNativeOrder("R1", "知渡-测试", 990, "127.0.0.1", LocalDateTime.now().plusMinutes(30)));
        assertThrows(IllegalStateException.class, () -> service.queryOrder("R1"));
        assertThrows(IllegalStateException.class, () -> service.closeOrder("R1"));
        assertThrows(IllegalStateException.class,
                () -> service.parsePayNotification("serial", "nonce", "ts", "sig", "{}"));
    }

    @Test
    @DisplayName("启用但缺配置：启动失败并逐个列出缺失的 WX_PAY_* 字段，不暴露密钥")
    void validateForEnableListsMissingFields() {
        WxPayProperties props = new WxPayProperties();
        props.setEnable(true);
        IllegalStateException ex = assertThrows(IllegalStateException.class, props::validateForEnable);
        String msg = ex.getMessage();
        assertTrue(msg.contains("WX_PAY_APP_ID"));
        assertTrue(msg.contains("WX_PAY_MERCHANT_ID"));
        assertTrue(msg.contains("WX_PAY_PRIVATE_KEY"));
        assertTrue(msg.contains("WX_PAY_MERCHANT_SERIAL_NUMBER"));
        assertTrue(msg.contains("WX_PAY_API_V3_KEY"));
        assertTrue(msg.contains("WX_PAY_NOTIFY_URL"));
    }

    @Test
    @DisplayName("启用配置校验：回调必须 HTTPS；APIv3 密钥必须 32 位")
    void validateForEnableChecksNotifyUrlAndApiV3Key() {
        WxPayProperties props = new WxPayProperties();
        props.setEnable(true);
        props.setAppId("wx-app");
        props.setMerchantId("mch");
        props.setPrivateKey("-----BEGIN PRIVATE KEY-----\nX\n-----END PRIVATE KEY-----");
        props.setMerchantSerialNumber("SERIAL");
        props.setApiV3Key("short");
        props.setPayNotifyUrl("http://121.40.103.221/api/v1/account/wechat/pay-callback");
        IllegalStateException httpEx = assertThrows(IllegalStateException.class, props::validateForEnable);
        assertTrue(httpEx.getMessage().contains("HTTPS"));

        props.setPayNotifyUrl("https://pay.example.com/api/v1/account/wechat/pay-callback");
        IllegalStateException keyEx = assertThrows(IllegalStateException.class, props::validateForEnable);
        assertTrue(keyEx.getMessage().contains("32 位"));

        props.setApiV3Key("12345678901234567890123456789012");
        props.validateForEnable(); // 不抛异常即通过
    }

    @Test
    @DisplayName("私钥支持 PEM 文本、文件路径、Base64 三种方式")
    void privateKeySupportsPemPathAndBase64(@TempDir Path tempDir) throws Exception {
        String pem = "-----BEGIN PRIVATE KEY-----\nTEST-KEY\n-----END PRIVATE KEY-----";
        WxPayProperties p1 = new WxPayProperties();
        p1.setPrivateKey(pem);
        assertTrue(p1.getPrivateKeyContent().contains("TEST-KEY"));

        Path file = tempDir.resolve("apiclient_key.pem");
        Files.writeString(file, pem);
        WxPayProperties p2 = new WxPayProperties();
        p2.setPrivateKey(file.toString());
        assertTrue(p2.getPrivateKeyContent().contains("TEST-KEY"));

        WxPayProperties p3 = new WxPayProperties();
        p3.setPrivateKey(Base64.getEncoder().encodeToString(pem.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertTrue(p3.getPrivateKeyContent().contains("TEST-KEY"));

        WxPayProperties p4 = new WxPayProperties();
        p4.setPrivateKey("/definitely/not/exist/apiclient_key.pem");
        assertThrows(IllegalStateException.class, p4::getPrivateKeyContent);
    }

    @Test
    @DisplayName("微信 codeUrl 能生成合法 PNG 二维码 data URL")
    void qrCodeDataUrlProducesPng() {
        String dataUrl = WxPayService.qrCodeDataUrl("weixin://wxpay/bizpayurl?pr=zhidu-smoke", 260);
        assertNotNull(dataUrl);
        assertTrue(dataUrl.startsWith("data:image/png;base64,"));
        byte[] png = Base64.getDecoder().decode(dataUrl.substring("data:image/png;base64,".length()));
        assertTrue(png.length > 100);
        byte[] signature = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < signature.length; i++) {
            org.junit.jupiter.api.Assertions.assertEquals(signature[i], png[i], "PNG 文件头");
        }
    }
}
