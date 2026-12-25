package com.zhidu.service.wallet;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 微信支付配置（前缀 wx.pay）。
 *
 * <p>字段与 PaiSmart 的 WxPayConfig 对齐：默认关闭（enable=false），不配置任何凭证也能正常启动并走演示支付；
 * 启用时在 /opt/zhidu/deploy/.env 配置 WX_PAY_* 环境变量即可，私钥支持文件路径 / PEM 文本 / Base64 三种形式。
 */
@Component
@ConfigurationProperties(prefix = "wx.pay")
public class WxPayProperties {

    /** 是否启用真实微信支付；默认 false（演示模式）。 */
    private boolean enable = false;
    private String appId;
    private String merchantId;
    /** 商户 API 私钥：文件路径（如 cert/apiclient_key.pem）/ PEM 文本 / Base64。 */
    private String privateKey;
    /** 商户 API 证书序列号（openssl x509 -in apiclient_cert.pem -noout -serial）。 */
    private String merchantSerialNumber;
    /** APIv3 密钥（32 位）。 */
    private String apiV3Key;
    /** 支付通知地址，必须是公网可达的 HTTPS 地址。 */
    private String payNotifyUrl;
    private String refundNotifyUrl;

    public boolean isEnable() {
        return enable;
    }

    public void setEnable(boolean enable) {
        this.enable = enable;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public String getMerchantId() {
        return merchantId;
    }

    public void setMerchantId(String merchantId) {
        this.merchantId = merchantId;
    }

    public String getPrivateKey() {
        return privateKey;
    }

    public void setPrivateKey(String privateKey) {
        this.privateKey = privateKey;
    }

    public String getMerchantSerialNumber() {
        return merchantSerialNumber;
    }

    public void setMerchantSerialNumber(String merchantSerialNumber) {
        this.merchantSerialNumber = merchantSerialNumber;
    }

    public String getApiV3Key() {
        return apiV3Key;
    }

    public void setApiV3Key(String apiV3Key) {
        this.apiV3Key = apiV3Key;
    }

    public String getPayNotifyUrl() {
        return payNotifyUrl;
    }

    public void setPayNotifyUrl(String payNotifyUrl) {
        this.payNotifyUrl = payNotifyUrl;
    }

    public String getRefundNotifyUrl() {
        return refundNotifyUrl;
    }

    public void setRefundNotifyUrl(String refundNotifyUrl) {
        this.refundNotifyUrl = refundNotifyUrl;
    }

    /** 启用前检查必填项，缺失时给出明确字段名（不打印任何密钥值）。 */
    public void validateForEnable() {
        if (!enable) {
            return;
        }
        StringBuilder missing = new StringBuilder();
        if (isBlank(appId)) missing.append(" WX_PAY_APP_ID");
        if (isBlank(merchantId)) missing.append(" WX_PAY_MERCHANT_ID");
        if (isBlank(privateKey)) missing.append(" WX_PAY_PRIVATE_KEY");
        if (isBlank(merchantSerialNumber)) missing.append(" WX_PAY_MERCHANT_SERIAL_NUMBER");
        if (isBlank(apiV3Key)) missing.append(" WX_PAY_API_V3_KEY");
        if (isBlank(payNotifyUrl)) missing.append(" WX_PAY_NOTIFY_URL");
        if (missing.length() > 0) {
            throw new IllegalStateException("微信支付已启用但缺少配置:" + missing);
        }
        if (!payNotifyUrl.startsWith("https://")) {
            throw new IllegalStateException("WX_PAY_NOTIFY_URL 必须是公网可达的 HTTPS 地址");
        }
        if (apiV3Key.length() != 32) {
            throw new IllegalStateException("WX_PAY_API_V3_KEY 必须是 32 位");
        }
    }

    /**
     * 读取私钥正文。兼容三种传入方式（与 PaiSmart WxPayConfig 一致）：
     * 1) 直接 PEM 文本；2) Base64；3) 文件路径（支持容器内绝对路径与相对工作目录路径）。
     */
    public String getPrivateKeyContent() {
        if (isBlank(privateKey)) {
            throw new IllegalStateException("WX_PAY_PRIVATE_KEY 未配置");
        }
        String value = privateKey.trim();
        if (value.contains("-----BEGIN PRIVATE KEY") || value.contains("-----BEGIN RSA PRIVATE KEY")) {
            return value.replace("\\n", "\n");
        }
        // 文件路径（.pem 结尾、包含路径分隔符或文件存在）
        Path path = Paths.get(value);
        if (Files.isRegularFile(path)) {
            try {
                return Files.readString(path, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("读取微信支付商户私钥文件失败: " + value, e);
            }
        }
        if (value.endsWith(".pem") || value.contains("/") || value.contains("\\")) {
            // 再尝试 classpath（例如放在 src/main/resources/cert/apiclient_key.pem）
            String resource = value.startsWith("/") ? value.substring(1) : value;
            try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
                if (in != null) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                throw new IllegalStateException("读取 classpath 微信支付商户私钥失败: " + value, e);
            }
            throw new IllegalStateException("找不到微信支付商户私钥文件: " + value);
        }
        // Base64 文本
        try {
            return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("WX_PAY_PRIVATE_KEY 格式无效：需为 PEM 文本、Base64 或可读文件路径");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
