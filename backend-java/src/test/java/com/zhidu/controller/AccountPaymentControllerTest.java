package com.zhidu.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.zhidu.common.ApiResponse;
import com.zhidu.repository.UserRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.wallet.WalletService;
import com.zhidu.service.wallet.WxPayService;
import com.zhidu.service.wallet.WxPayService.WxOrderQuery;
import com.zhidu.service.wallet.WxPayService.WxOrderState;
import com.zhidu.service.wallet.WxPayService.WxPayNotification;

/**
 * 个人中心支付控制器：演示支付兜底、微信 Native 下单/查单/取消/回调金额与幂等入账分支。
 * 真实微信 SDK 网络调用由 WxPayService 封装，这里 mock 其返回验证控制器编排与安全边界。
 */
class AccountPaymentControllerTest {

    private WalletService wallet;
    private UserRepository userRepository;
    private WxPayService wxPayService;
    private AccountController controller;

    @BeforeEach
    void setUp() {
        wallet = mock(WalletService.class);
        userRepository = mock(UserRepository.class);
        wxPayService = mock(WxPayService.class);
        controller = new AccountController(wallet, userRepository, wxPayService);
        CurrentUser.set(new CurrentUser.Principal(1L, "teacher01", "TEACHER", "张老师"));
    }

    @AfterEach
    void tearDown() {
        CurrentUser.clear();
    }

    private static Map<String, Object> order(String orderNo, String status, String payMode) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("orderNo", orderNo);
        m.put("packageCode", "starter");
        m.put("packageName", "新手村");
        m.put("amountCents", 990);
        m.put("llmTokens", 200000L);
        m.put("embedTokens", 100000L);
        m.put("status", status);
        m.put("payMode", payMode);
        m.put("codeUrl", "WECHAT".equals(payMode) ? "weixin://wxpay/bizpayurl?pr=test" : null);
        m.put("expireAt", null);
        m.put("createdAt", "2026-12-25T23:00:00");
        m.put("paidAt", null);
        return m;
    }

    @Test
    @DisplayName("默认演示模式：套餐下发 payMode=DEMO；下单不调用微信；/pay 模拟入账")
    void demoModeCreatesOrderAndCreditsImmediately() {
        when(wxPayService.isEnabled()).thenReturn(false);
        Map<String, Object> created = order("R-DEMO", "UNPAID", "DEMO");
        when(wallet.createOrder(eq(1L), eq("starter"), eq(null))).thenReturn(created);

        ApiResponse<Map<String, Object>> pkgs = controller.packages();
        assertEquals("DEMO", pkgs.data().get("payMode"));

        ApiResponse<Map<String, Object>> resp = controller.createOrder(Map.of("packageCode", "starter"), null);
        assertEquals("DEMO", resp.data().get("payMode"));
        assertEquals("UNPAID", resp.data().get("status"));
        verify(wxPayService, never()).createNativeOrder(anyString(), anyString(), anyInt(), anyString(), any());
        verify(wallet, never()).attachWechatPrepay(anyLong(), anyString(), anyString(), any());

        ApiResponse<Map<String, Object>> paid = controller.pay("R-DEMO");
        assertEquals("PAID", paid.data().get("status"));
        assertEquals("DEMO", paid.data().get("payMode"));
        verify(wallet).creditOrder(1L, "R-DEMO");
    }

    @Test
    @DisplayName("微信模式：下单返回 codeUrl + 二维码 data URL + 过期时间，并落库")
    void wechatModeCreatesNativeOrderAndReturnsQr() {
        when(wxPayService.isEnabled()).thenReturn(true);
        when(wallet.createOrder(eq(1L), eq("starter"), eq(null))).thenReturn(order("R-WX", "UNPAID", "DEMO"));
        when(wxPayService.createNativeOrder(eq("R-WX"), anyString(), eq(990), eq("127.0.0.1"), any(LocalDateTime.class)))
                .thenReturn("weixin://wxpay/bizpayurl?pr=test123");

        ApiResponse<Map<String, Object>> resp = controller.createOrder(Map.of("packageCode", "starter"), null);
        Map<String, Object> data = resp.data();
        assertEquals("WECHAT", data.get("payMode"));
        assertEquals("weixin://wxpay/bizpayurl?pr=test123", data.get("codeUrl"));
        assertTrue(String.valueOf(data.get("qrCodeDataUrl")).startsWith("data:image/png;base64,"));
        assertNotNull(data.get("expireAt"));
        verify(wallet).attachWechatPrepay(eq(1L), eq("R-WX"), eq("weixin://wxpay/bizpayurl?pr=test123"), any(LocalDateTime.class));
        assertEquals("WECHAT", controller.packages().data().get("payMode"));
    }

    @Test
    @DisplayName("微信模式下单失败：本地订单标记 FAILED，不返回假二维码")
    void wechatPrepayFailureMarksOrderFailed() {
        when(wxPayService.isEnabled()).thenReturn(true);
        when(wallet.createOrder(eq(1L), eq("starter"), eq(null))).thenReturn(order("R-FAIL", "UNPAID", "DEMO"));
        when(wxPayService.createNativeOrder(anyString(), anyString(), anyInt(), anyString(), any()))
                .thenThrow(new IllegalStateException("微信支付下单失败，请稍后重试"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> controller.createOrder(Map.of("packageCode", "starter"), null));
        assertTrue(ex.getMessage().contains("下单失败"));
        verify(wallet).markOrderFailed(1L, "R-FAIL");
        verify(wallet, never()).attachWechatPrepay(anyLong(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("微信模式禁止调用模拟支付接口，避免绕过真实扣款白嫖额度")
    void wechatModeRejectsSimulatedPayEndpoint() {
        when(wxPayService.isEnabled()).thenReturn(true);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> controller.pay("R-WX"));
        assertTrue(ex.getMessage().contains("微信支付模式"));
        verify(wallet, never()).creditOrder(anyLong(), anyString());
    }

    @Test
    @DisplayName("订单查询主动向微信查单：SUCCESS → 幂等入账并返回 PAID；重复轮询不重复加额度")
    void orderDetailSyncsWechatSuccess() {
        when(wxPayService.isEnabled()).thenReturn(true);
        when(wallet.getOrderDetail(1L, "R-WX")).thenReturn(order("R-WX", "UNPAID", "WECHAT"), order("R-WX", "PAID", "WECHAT"));
        when(wxPayService.queryOrder("R-WX")).thenReturn(new WxOrderQuery("R-WX", WxOrderState.SUCCESS, "4200001",
                990, "CNY", "wx-app", "mch", LocalDateTime.of(2026, 12, 25, 23, 1)));
        when(wallet.creditWechatOrder(eq("R-WX"), eq("4200001"), any(LocalDateTime.class), eq(990), eq("CNY"))).thenReturn(true);

        ApiResponse<Map<String, Object>> resp = controller.orderDetail("R-WX");
        assertEquals("PAID", resp.data().get("status"));
        verify(wallet).creditWechatOrder(eq("R-WX"), eq("4200001"), any(LocalDateTime.class), eq(990), eq("CNY"));

        // 已 PAID 的订单再次查询：不再调用微信/不再入账
        ApiResponse<Map<String, Object>> paidAgain = controller.orderDetail("R-WX");
        assertEquals("PAID", paidAgain.data().get("status"));
        verify(wxPayService, org.mockito.Mockito.times(1)).queryOrder("R-WX");
    }

    @Test
    @DisplayName("未支付的微信订单详情补发二维码 data URL，供页面继续支付")
    void orderDetailReturnsQrForUnpaidWechatOrder() {
        when(wxPayService.isEnabled()).thenReturn(true);
        when(wallet.getOrderDetail(1L, "R-WX")).thenReturn(order("R-WX", "UNPAID", "WECHAT"));
        when(wxPayService.queryOrder("R-WX")).thenReturn(new WxOrderQuery("R-WX", WxOrderState.NOTPAY, null,
                null, null, "wx-app", "mch", null));

        ApiResponse<Map<String, Object>> resp = controller.orderDetail("R-WX");
        assertTrue(String.valueOf(resp.data().get("qrCodeDataUrl")).startsWith("data:image/png;base64,"));
        verify(wallet, never()).creditWechatOrder(anyString(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("微信订单取消：先查单未付再关单；若查单发现已支付则入账并拒绝取消")
    void cancelWechatOrderQueriesThenCloses() {
        when(wxPayService.isEnabled()).thenReturn(true);
        when(wallet.getOrderDetail(1L, "R-WX")).thenReturn(order("R-WX", "UNPAID", "WECHAT"));
        when(wxPayService.queryOrder("R-WX")).thenReturn(new WxOrderQuery("R-WX", WxOrderState.NOTPAY, null,
                null, null, "wx-app", "mch", null));

        ApiResponse<Map<String, Object>> resp = controller.cancel("R-WX");
        assertEquals("CANCELLED", resp.data().get("status"));
        verify(wxPayService).closeOrder("R-WX");
        verify(wallet).cancelOrder(1L, "R-WX");

        when(wallet.getOrderDetail(1L, "R-PAID")).thenReturn(order("R-PAID", "UNPAID", "WECHAT"));
        when(wxPayService.queryOrder("R-PAID")).thenReturn(new WxOrderQuery("R-PAID", WxOrderState.SUCCESS, "wxTxn",
                990, "CNY", "wx-app", "mch", LocalDateTime.now()));
        ApiResponse<Map<String, Object>> paid = controller.cancel("R-PAID");
        assertEquals("PAID", paid.data().get("status"));
        assertEquals(false, paid.data().get("canceled"));
        verify(wallet).creditWechatOrder(eq("R-PAID"), eq("wxTxn"), any(LocalDateTime.class), eq(990), eq("CNY"));
        verify(wxPayService, never()).closeOrder("R-PAID");
        verify(wallet, never()).cancelOrder(1L, "R-PAID");
    }

    @Test
    @DisplayName("微信回调：验签解析成功后幂等入账并返回 200；重复通知也返回 200")
    void wechatCallbackCreditsIdempotently() {
        when(wxPayService.isEnabled()).thenReturn(true);
        WxPayNotification n = new WxPayNotification("R-CB", "wxTxnCb", WxOrderState.SUCCESS, 990, "CNY",
                "wx-app", "mch", LocalDateTime.of(2026, 12, 25, 23, 2));
        when(wxPayService.parsePayNotification("serial", "nonce", "ts", "sig", "raw-body")).thenReturn(n);
        when(wallet.creditWechatOrder(eq("R-CB"), eq("wxTxnCb"), any(LocalDateTime.class), eq(990), eq("CNY")))
                .thenReturn(true, false);

        ResponseEntity<?> first = controller.wechatPayCallback("serial", "nonce", "ts", "sig", "raw-body");
        assertEquals(HttpStatus.OK, first.getStatusCode());
        ResponseEntity<?> duplicate = controller.wechatPayCallback("serial", "nonce", "ts", "sig", "raw-body");
        assertEquals(HttpStatus.OK, duplicate.getStatusCode());
        verify(wallet, org.mockito.Mockito.times(2))
                .creditWechatOrder(eq("R-CB"), eq("wxTxnCb"), any(LocalDateTime.class), eq(990), eq("CNY"));
    }

    @Test
    @DisplayName("微信回调：金额不符/验签失败返回 500 且不入账；未启用时直接拒绝")
    void wechatCallbackRejectsInvalidNotification() {
        when(wxPayService.isEnabled()).thenReturn(true);
        WxPayNotification n = new WxPayNotification("R-CB", "wxTxnCb", WxOrderState.SUCCESS, 1, "CNY",
                "wx-app", "mch", LocalDateTime.now());
        when(wxPayService.parsePayNotification(any(), any(), any(), any(), any())).thenReturn(n);
        when(wallet.creditWechatOrder(anyString(), any(), any(), any(), any()))
                .thenThrow(new IllegalArgumentException("支付金额与订单不一致"));

        ResponseEntity<?> badAmount = controller.wechatPayCallback("s", "n", "t", "sig", "body");
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, badAmount.getStatusCode());
        assertTrue(String.valueOf(badAmount.getBody()).contains("金额"));
        verify(wallet).creditWechatOrder(eq("R-CB"), eq("wxTxnCb"), any(LocalDateTime.class), eq(1), eq("CNY"));

        when(wxPayService.parsePayNotification(any(), any(), any(), any(), any()))
                .thenThrow(new IllegalArgumentException("微信支付回调验签失败"));
        ResponseEntity<?> badSign = controller.wechatPayCallback("s", "n", "t", "sig", "body");
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, badSign.getStatusCode());

        when(wxPayService.isEnabled()).thenReturn(false);
        ResponseEntity<?> disabled = controller.wechatPayCallback("s", "n", "t", "sig", "body");
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, disabled.getStatusCode());
        assertFalse(String.valueOf(disabled.getBody()).isEmpty());
    }
}
