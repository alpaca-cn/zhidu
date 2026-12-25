package com.zhidu.service.wallet;

import java.io.ByteArrayOutputStream;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.EnumMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.wechat.pay.java.core.RSAAutoCertificateConfig;
import com.wechat.pay.java.core.notification.NotificationParser;
import com.wechat.pay.java.core.notification.RequestParam;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.nativepay.NativePayService;
import com.wechat.pay.java.service.payments.nativepay.model.Amount;
import com.wechat.pay.java.service.payments.nativepay.model.CloseOrderRequest;
import com.wechat.pay.java.service.payments.nativepay.model.PrepayRequest;
import com.wechat.pay.java.service.payments.nativepay.model.PrepayResponse;
import com.wechat.pay.java.service.payments.nativepay.model.QueryOrderByOutTradeNoRequest;
import com.wechat.pay.java.service.payments.nativepay.model.SceneInfo;

/**
 * 微信支付 Native（PC 扫码）封装。
 *
 * <p>复用 PaiSmart 的接入思路与 SDK（wechatpay-java 0.2.17）：
 * {@code WxPayConfig} 同源字段、NativePay 下单拿 codeUrl、回调用 NotificationParser 验签解密、
 * 主动查单兜底；按知渡需要补了官方 {@code timeExpire}、关单、回调字段提取与二维码生成。
 *
 * <p><b>默认关闭</b>：{@code WX_PAY_ENABLE=false} 时不创建 SDK 客户端、不发起任何外部请求，
 * 知渡保持原有演示支付。启用需要真实商户凭证与 HTTPS 回调地址（见 docs/微信支付接入说明.md）。
 */
@Service
public class WxPayService {

    private static final Logger log = LoggerFactory.getLogger(WxPayService.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter WX_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

    private final WxPayProperties props;
    private final RSAAutoCertificateConfig sdkConfig;
    private final NativePayService nativePayService;
    private final NotificationParser notificationParser;

    public WxPayService(WxPayProperties props) {
        this.props = props;
        if (!props.isEnable()) {
            this.sdkConfig = null;
            this.nativePayService = null;
            this.notificationParser = null;
            log.info("微信支付未启用（WX_PAY_ENABLE=false），当前为演示支付模式");
            return;
        }
        props.validateForEnable();
        try {
            this.sdkConfig = new RSAAutoCertificateConfig.Builder()
                    .merchantId(props.getMerchantId())
                    .privateKey(props.getPrivateKeyContent())
                    .merchantSerialNumber(props.getMerchantSerialNumber())
                    .apiV3Key(props.getApiV3Key())
                    .build();
            this.nativePayService = new NativePayService.Builder().config(sdkConfig).build();
            this.notificationParser = new NotificationParser(sdkConfig);
            log.info("微信支付 Native 已启用: appId={}, merchantId={}", props.getAppId(), props.getMerchantId());
        } catch (Exception e) {
            throw new IllegalStateException("微信支付初始化失败，请检查商户号/证书序列号/商户私钥/APIv3 密钥: " + e.getMessage(), e);
        }
    }

    public boolean isEnabled() {
        return props.isEnable() && nativePayService != null;
    }

    /**
     * Native 下单，返回微信生成的 codeUrl（内容形如 weixin://wxpay/bizpayurl?pr=...）。
     */
    public String createNativeOrder(String orderNo, String description, int amountCents, String clientIp, LocalDateTime expireAt) {
        requireEnabled();
        DateSupport.check(amountCents <= 0, "订单金额必须大于 0");
        PrepayRequest request = new PrepayRequest();
        request.setAppid(props.getAppId());
        request.setMchid(props.getMerchantId());
        request.setDescription(description);
        request.setOutTradeNo(orderNo);
        request.setNotifyUrl(props.getPayNotifyUrl());
        request.setTimeExpire(WX_TIME.format(expireAt.atZone(ZONE)));
        Amount amount = new Amount();
        amount.setTotal(amountCents);
        amount.setCurrency("CNY");
        request.setAmount(amount);
        SceneInfo sceneInfo = new SceneInfo();
        sceneInfo.setPayerClientIp(clientIp == null || clientIp.isBlank() ? "127.0.0.1" : clientIp);
        request.setSceneInfo(sceneInfo);
        try {
            PrepayResponse response = nativePayService.prepay(request);
            if (response == null || response.getCodeUrl() == null || response.getCodeUrl().isBlank()) {
                throw new IllegalStateException("微信下单未返回二维码链接");
            }
            log.info("微信 Native 下单成功 orderNo={} amountCents={} expireAt={}", orderNo, amountCents, expireAt);
            return response.getCodeUrl();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.error("微信 Native 下单失败 orderNo={}: {}", orderNo, e.getMessage(), e);
            throw new IllegalStateException("微信支付下单失败，请稍后重试");
        }
    }

    /** 主动查单（回调丢失/页面轮询时兜底）。 */
    public WxOrderQuery queryOrder(String orderNo) {
        requireEnabled();
        QueryOrderByOutTradeNoRequest request = new QueryOrderByOutTradeNoRequest();
        request.setMchid(props.getMerchantId());
        request.setOutTradeNo(orderNo);
        try {
            Transaction tx = nativePayService.queryOrderByOutTradeNo(request);
            if (tx == null) {
                throw new IllegalStateException("微信查单无返回");
            }
            Integer total = tx.getAmount() == null ? null : tx.getAmount().getTotal();
            String currency = tx.getAmount() == null ? null : tx.getAmount().getCurrency();
            if (!props.getAppId().equals(tx.getAppid()) || !props.getMerchantId().equals(tx.getMchid())) {
                throw new IllegalArgumentException("微信查单返回的商户信息不匹配");
            }
            return new WxOrderQuery(tx.getOutTradeNo(), mapState(tx.getTradeState()), tx.getTransactionId(),
                    total, currency, tx.getAppid(), tx.getMchid(), parseWxTime(tx.getSuccessTime()));
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.error("微信查单失败 orderNo={}: {}", orderNo, e.getMessage(), e);
            throw new IllegalStateException("查询微信支付订单失败，请稍后重试");
        }
    }

    /** 关闭未支付的微信订单（用户取消时调用）；已支付订单会由微信拒绝关闭。 */
    public void closeOrder(String orderNo) {
        requireEnabled();
        CloseOrderRequest request = new CloseOrderRequest();
        request.setMchid(props.getMerchantId());
        request.setOutTradeNo(orderNo);
        try {
            nativePayService.closeOrder(request);
            log.info("微信订单已关闭 orderNo={}", orderNo);
        } catch (Exception e) {
            log.warn("关闭微信订单失败 orderNo={}: {}", orderNo, e.getMessage());
            throw new IllegalStateException("关闭微信支付订单失败，请稍后重试");
        }
    }

    /**
     * 验证并解密微信支付回调通知（Wechatpay-Serial / Nonce / Timestamp / Signature 头 + 原始 body）。
     */
    public WxPayNotification parsePayNotification(String serial, String nonce, String timestamp, String signature, String body) {
        requireEnabled();
        if (isBlank(serial) || isBlank(nonce) || isBlank(timestamp) || isBlank(signature) || isBlank(body)) {
            throw new IllegalArgumentException("微信支付回调缺少验签头或请求体");
        }
        RequestParam requestParam = new RequestParam.Builder()
                .serialNumber(serial)
                .nonce(nonce)
                .timestamp(timestamp)
                .signature(signature)
                .body(body)
                .build();
        try {
            Transaction tx = notificationParser.parse(requestParam, Transaction.class);
            if (tx == null) {
                throw new IllegalArgumentException("微信支付回调解密结果为空");
            }
            Integer total = tx.getAmount() == null ? null : tx.getAmount().getTotal();
            String currency = tx.getAmount() == null ? null : tx.getAmount().getCurrency();
            if (!props.getAppId().equals(tx.getAppid()) || !props.getMerchantId().equals(tx.getMchid())) {
                throw new IllegalArgumentException("微信回调商户信息不匹配");
            }
            return new WxPayNotification(tx.getOutTradeNo(), tx.getTransactionId(), mapState(tx.getTradeState()),
                    total, currency, tx.getAppid(), tx.getMchid(), parseWxTime(tx.getSuccessTime()));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("微信支付回调验签/解密失败: {}", e.getMessage());
            throw new IllegalArgumentException("微信支付回调验签失败");
        }
    }

    /** 把微信返回的 codeUrl 转成可直接放 <img src> 的 PNG data URL（不依赖前端 QR 库）。 */
    public static String qrCodeDataUrl(String content, int size) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("二维码内容为空");
        }
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(EncodeHintType.MARGIN, 1);
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            BitMatrix matrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MatrixToImageWriter.writeToStream(matrix, "PNG", out);
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Exception e) {
            throw new IllegalStateException("生成支付二维码失败");
        }
    }

    private void requireEnabled() {
        if (!isEnabled()) {
            throw new IllegalStateException("微信支付未启用（当前为演示支付模式）");
        }
    }

    private static WxOrderState mapState(Transaction.TradeStateEnum state) {
        if (state == null) {
            return WxOrderState.UNKNOWN;
        }
        return switch (state) {
            case SUCCESS -> WxOrderState.SUCCESS;
            case NOTPAY -> WxOrderState.NOTPAY;
            case USERPAYING -> WxOrderState.USERPAYING;
            case CLOSED -> WxOrderState.CLOSED;
            case REVOKED -> WxOrderState.REVOKED;
            case PAYERROR -> WxOrderState.PAYERROR;
            case REFUND -> WxOrderState.REFUND;
            default -> WxOrderState.UNKNOWN;
        };
    }

    private static LocalDateTime parseWxTime(String successTime) {
        if (successTime == null || successTime.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(successTime, WX_TIME).atZoneSameInstant(ZONE).toLocalDateTime();
        } catch (Exception e) {
            try {
                return LocalDateTime.parse(successTime, WX_TIME);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    public enum WxOrderState {
        SUCCESS, NOTPAY, USERPAYING, CLOSED, REVOKED, PAYERROR, REFUND, UNKNOWN
    }

    public record WxOrderQuery(String outTradeNo, WxOrderState state, String transactionId,
                               Integer amountTotal, String currency, String appId, String mchId,
                               LocalDateTime successTime) {
    }

    public record WxPayNotification(String outTradeNo, String transactionId, WxOrderState state,
                                    Integer amountTotal, String currency, String appId, String mchId,
                                    LocalDateTime successTime) {
    }

    /** 简单断言工具，避免到处写 if。 */
    private static final class DateSupport {
        static void check(boolean condition, String message) {
            if (condition) {
                throw new IllegalArgumentException(message);
            }
        }
    }
}
