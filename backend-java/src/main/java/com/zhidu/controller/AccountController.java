package com.zhidu.controller;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.entity.UserEntity;
import com.zhidu.repository.UserRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.wallet.WalletService;
import com.zhidu.service.wallet.WxPayService;
import com.zhidu.service.wallet.WxPayService.WxOrderQuery;
import com.zhidu.service.wallet.WxPayService.WxPayNotification;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 个人中心 + 余额充值（2026-12-25 接微信支付 Native，复用 PaiSmart 的 WxPayService 思路）。
 *
 * <pre>
 * GET  /api/v1/account/profile        我的资料
 * GET  /api/v1/account/wallet         钱包总览（余额、今日用量、流水、订单）
 * GET  /api/v1/account/packages       充值套餐 + payMode（WECHAT / DEMO）
 * POST /api/v1/account/orders         创建充值订单 {packageCode | customAmountCents}
 *                                     → DEMO: 仅建单；WECHAT: 同时 Native 下单并返回 codeUrl/qrCodeDataUrl/expireAt
 * GET  /api/v1/account/orders/{orderNo}       查询订单（微信模式会主动向微信查单兜底并幂等入账）
 * POST /api/v1/account/orders/{orderNo}/pay   仅演示模式：模拟支付立即到账；微信模式下拒绝
 * POST /api/v1/account/orders/{orderNo}/cancel 取消（微信模式先查单、再关单，避免已付款被取消）
 * POST /api/v1/account/wechat/pay-callback    微信支付 v3 回调（免登录，验签解密 + 校验金额 + 幂等入账）
 * </pre>
 *
 * <p>开关：{@code WX_PAY_ENABLE=false}（默认）走演示支付；配置真实商户凭证 + 公网 HTTPS 回调地址后改为 true
 * 即启用真实微信 Native 扫码支付，无需改代码。凭证说明见 docs/微信支付接入说明.md。
 */
@RestController
@RequestMapping("/api/v1/account")
public class AccountController {

    private static final Logger log = LoggerFactory.getLogger(AccountController.class);
    private static final int PAY_EXPIRE_MINUTES = 30;

    private final WalletService wallet;
    private final UserRepository userRepository;
    private final WxPayService wxPayService;

    public AccountController(WalletService wallet, UserRepository userRepository, WxPayService wxPayService) {
        this.wallet = wallet;
        this.userRepository = userRepository;
        this.wxPayService = wxPayService;
    }

    private String payMode() {
        return wxPayService.isEnabled() ? "WECHAT" : "DEMO";
    }

    @GetMapping("/profile")
    public ApiResponse<Map<String, Object>> profile() {
        CurrentUser.Principal me = CurrentUser.require();
        UserEntity u = userRepository.findById(me.userId()).orElse(null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", me.userId());
        m.put("username", me.username());
        m.put("name", me.name());
        m.put("role", me.role());
        if (u != null) {
            m.put("createdAt", u.getCreatedAt() == null ? "" : u.getCreatedAt().toString());
            m.put("studentNo", u.getStudentNo() == null ? "" : u.getStudentNo());
        }
        return ApiResponse.ok(m);
    }

    @GetMapping("/wallet")
    public ApiResponse<Map<String, Object>> wallet() {
        CurrentUser.Principal me = CurrentUser.require();
        return ApiResponse.ok(wallet.overview(me.userId()));
    }

    @GetMapping("/packages")
    public ApiResponse<Map<String, Object>> packages() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", WalletService.packages());
        out.put("customRate", Map.of("llmPerYuan", 2_000, "embedPerYuan", 1_000));
        out.put("payMode", payMode());
        return ApiResponse.ok(out);
    }

    @PostMapping("/orders")
    public ApiResponse<Map<String, Object>> createOrder(@RequestBody Map<String, Object> body,
                                                        HttpServletRequest request) {
        CurrentUser.Principal me = CurrentUser.require();
        String code = body.get("packageCode") == null ? "" : String.valueOf(body.get("packageCode"));
        Long customCents = null;
        Object c = body.get("customAmountCents");
        if (c instanceof Number n) {
            customCents = n.longValue();
        }
        Map<String, Object> order = wallet.createOrder(me.userId(), code, customCents);
        String orderNo = String.valueOf(order.get("orderNo"));
        if (!wxPayService.isEnabled()) {
            order.put("payMode", "DEMO");
            return ApiResponse.ok(order);
        }
        int cents = ((Number) order.get("amountCents")).intValue();
        String description = "知渡-" + order.get("packageName");
        LocalDateTime expireAt = LocalDateTime.now().plusMinutes(PAY_EXPIRE_MINUTES);
        try {
            String codeUrl = wxPayService.createNativeOrder(orderNo, description, cents, clientIp(request), expireAt);
            wallet.attachWechatPrepay(me.userId(), orderNo, codeUrl, expireAt);
            order.put("payMode", "WECHAT");
            order.put("codeUrl", codeUrl);
            order.put("qrCodeDataUrl", WxPayService.qrCodeDataUrl(codeUrl, 360));
            order.put("expireAt", expireAt.toString());
            return ApiResponse.ok(order);
        } catch (Exception e) {
            wallet.markOrderFailed(me.userId(), orderNo);
            log.warn("创建微信支付订单失败 user={} orderNo={}: {}", me.userId(), orderNo, e.getMessage());
            String msg = e.getMessage();
            throw new IllegalStateException(msg == null || msg.isBlank() ? "微信支付下单失败，请稍后重试" : msg);
        }
    }

    /** 查询订单状态；微信模式下主动向微信查单并同步（回调丢失时兜底）。 */
    @GetMapping("/orders/{orderNo}")
    public ApiResponse<Map<String, Object>> orderDetail(@PathVariable String orderNo) {
        CurrentUser.Principal me = CurrentUser.require();
        Map<String, Object> order = wallet.getOrderDetail(me.userId(), orderNo);
        String status = String.valueOf(order.get("status"));
        if (wxPayService.isEnabled() && "WECHAT".equals(String.valueOf(order.get("payMode")))
                && !"PAID".equals(status) && !"CANCELLED".equals(status)) {
            try {
                WxOrderQuery q = wxPayService.queryOrder(orderNo);
                switch (q.state()) {
                    case SUCCESS -> {
                        boolean credited = wallet.creditWechatOrder(orderNo, q.transactionId(),
                                q.successTime() != null ? q.successTime() : LocalDateTime.now(),
                                q.amountTotal(), q.currency());
                        log.info("主动查单同步微信支付成功 orderNo={} credited={}", orderNo, credited);
                    }
                    case USERPAYING -> wallet.markOrderPaying(me.userId(), orderNo);
                    case CLOSED, REVOKED, PAYERROR -> wallet.markOrderFailed(me.userId(), orderNo);
                    default -> {
                        // NOTPAY / UNKNOWN：保持本地状态，下方按过期时间处理
                    }
                }
            } catch (Exception e) {
                // 查单失败不阻断页面：回调仍会入账；页面可继续轮询
                log.warn("主动查单失败 orderNo={}: {}", orderNo, e.getMessage());
            }
            wallet.expireOrderIfDue(me.userId(), orderNo);
            order = wallet.getOrderDetail(me.userId(), orderNo);
        }
        String finalStatus = String.valueOf(order.get("status"));
        Object codeUrl = order.get("codeUrl");
        if ("WECHAT".equals(String.valueOf(order.get("payMode")))
                && codeUrl instanceof String s && !s.isBlank()
                && ("UNPAID".equals(finalStatus) || "PAYING".equals(finalStatus))) {
            order.put("qrCodeDataUrl", WxPayService.qrCodeDataUrl(s, 360));
        }
        return ApiResponse.ok(order);
    }

    /** 模拟支付：仅演示模式可用；微信支付开启后拒绝，必须等真实支付回调/查单。 */
    @PostMapping("/orders/{orderNo}/pay")
    public ApiResponse<Map<String, Object>> pay(@PathVariable String orderNo) {
        if (wxPayService.isEnabled()) {
            throw new IllegalStateException("当前为微信支付模式，请使用微信扫码完成支付");
        }
        CurrentUser.Principal me = CurrentUser.require();
        wallet.creditOrder(me.userId(), orderNo);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("orderNo", orderNo);
        m.put("status", "PAID");
        m.put("paid", true);
        m.put("payMode", "DEMO");
        return ApiResponse.ok(m);
    }

    @PostMapping("/orders/{orderNo}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@PathVariable String orderNo) {
        CurrentUser.Principal me = CurrentUser.require();
        Map<String, Object> order = wallet.getOrderDetail(me.userId(), orderNo);
        String status = String.valueOf(order.get("status"));
        if ("PAID".equals(status)) {
            throw new IllegalArgumentException("订单已支付，不能取消");
        }
        boolean open = "UNPAID".equals(status) || "PAYING".equals(status);
        if (open && wxPayService.isEnabled() && "WECHAT".equals(String.valueOf(order.get("payMode")))) {
            // 先查一次：若已支付则直接入账并按已支付返回，避免误关已付款订单
            WxOrderQuery q = null;
            try {
                q = wxPayService.queryOrder(orderNo);
            } catch (Exception e) {
                log.warn("取消前查单失败 orderNo={}: {}", orderNo, e.getMessage());
            }
            if (q != null && q.state() == WxPayService.WxOrderState.SUCCESS) {
                wallet.creditWechatOrder(orderNo, q.transactionId(),
                        q.successTime() != null ? q.successTime() : LocalDateTime.now(),
                        q.amountTotal(), q.currency());
                Map<String, Object> paid = new LinkedHashMap<>();
                paid.put("orderNo", orderNo);
                paid.put("status", "PAID");
                paid.put("canceled", false);
                return ApiResponse.ok(paid);
            }
            try {
                wxPayService.closeOrder(orderNo);
            } catch (Exception e) {
                throw new IllegalStateException("关闭微信支付订单失败，请稍后重试");
            }
        }
        wallet.cancelOrder(me.userId(), orderNo);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderNo", orderNo);
        out.put("status", "CANCELLED");
        out.put("canceled", true);
        return ApiResponse.ok(out);
    }

    /**
     * 微信支付 v3 回调：验签 → 解密 → 校验 appId/mchId/金额/币种 → 幂等入账。
     * 成功返回 HTTP 200（空响应体）；失败返回 HTTP 500 + JSON，微信会按其重试策略重发。
     * 本接口在 JwtAuthInterceptor 中免登录（微信服务器不带知渡 JWT）。
     */
    @PostMapping("/wechat/pay-callback")
    public ResponseEntity<?> wechatPayCallback(
            @RequestHeader(value = "Wechatpay-Serial", required = false) String serial,
            @RequestHeader(value = "Wechatpay-Nonce", required = false) String nonce,
            @RequestHeader(value = "Wechatpay-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "Wechatpay-Signature", required = false) String signature,
            @RequestBody(required = false) String body) {
        try {
            if (!wxPayService.isEnabled()) {
                log.warn("收到微信支付回调但 WX_PAY_ENABLE=false，拒绝处理");
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body(Map.of("code", "FAIL", "message", "微信支付未启用"));
            }
            WxPayNotification n = wxPayService.parsePayNotification(serial, nonce, timestamp, signature, body);
            if (n.state() != WxPayService.WxOrderState.SUCCESS) {
                log.info("微信支付回调非成功状态，忽略 orderNo={} state={}", n.outTradeNo(), n.state());
                return ResponseEntity.status(HttpStatus.OK).build();
            }
            boolean credited = wallet.creditWechatOrder(n.outTradeNo(), n.transactionId(),
                    n.successTime() != null ? n.successTime() : LocalDateTime.now(),
                    n.amountTotal(), n.currency());
            log.info("微信支付回调入账成功 orderNo={} transactionId={} credited={}",
                    n.outTradeNo(), n.transactionId(), credited);
            return ResponseEntity.status(HttpStatus.OK).build();
        } catch (IllegalArgumentException e) {
            log.error("微信支付回调拒绝: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("code", "FAIL", "message", e.getMessage() == null ? "回调校验失败" : e.getMessage()));
        } catch (Exception e) {
            log.error("微信支付回调处理异常", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("code", "FAIL", "message", "处理失败"));
        }
    }

    private static String clientIp(HttpServletRequest request) {
        if (request == null) {
            return "127.0.0.1";
        }
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "127.0.0.1" : remote;
    }
}
