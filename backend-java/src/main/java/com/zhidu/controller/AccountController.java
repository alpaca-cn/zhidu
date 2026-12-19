package com.zhidu.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.entity.UserEntity;
import com.zhidu.repository.UserRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.wallet.WalletService;

/**
 * 个人中心 + 余额充值（2026-12-19 补）。
 *
 * <pre>
 * GET  /api/v1/account/profile        我的资料（用户名、姓名、角色、注册时间、修改密码提示）
 * GET  /api/v1/account/wallet         钱包总览（余额、今日用量、流水、订单）
 * GET  /api/v1/account/packages       充值套餐
 * POST /api/v1/account/orders         创建充值订单 {packageCode | customAmountCents}
 * POST /api/v1/account/orders/{orderNo}/pay   模拟支付（演示用，直接置为 PAID 并入账）
 * POST /api/v1/account/orders/{orderNo}/cancel
 * </pre>
 *
 * <p>充值在演示环境不接真实支付渠道，是「模拟支付」：下单 → 点支付 → 立即到账。
 */
@RestController
@RequestMapping("/api/v1/account")
public class AccountController {

    private final WalletService wallet;
    private final UserRepository userRepository;

    public AccountController(WalletService wallet, UserRepository userRepository) {
        this.wallet = wallet;
        this.userRepository = userRepository;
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
        return ApiResponse.ok(Map.of("items", WalletService.packages(),
                "customRate", Map.of("llmPerYuan", 2_000, "embedPerYuan", 1_000)));
    }

    @PostMapping("/orders")
    public ApiResponse<Map<String, Object>> createOrder(@RequestBody Map<String, Object> body) {
        CurrentUser.Principal me = CurrentUser.require();
        String code = body.get("packageCode") == null ? "" : String.valueOf(body.get("packageCode"));
        Long customCents = null;
        Object c = body.get("customAmountCents");
        if (c instanceof Number n) {
            customCents = n.longValue();
        }
        return ApiResponse.ok(wallet.createOrder(me.userId(), code, customCents));
    }

    /** 模拟支付：演示环境没有真实支付渠道，点击「微信支付」后直接到账。 */
    @PostMapping("/orders/{orderNo}/pay")
    public ApiResponse<Map<String, Object>> pay(@PathVariable String orderNo) {
        CurrentUser.Principal me = CurrentUser.require();
        wallet.creditOrder(me.userId(), orderNo);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("orderNo", orderNo);
        m.put("status", "PAID");
        m.put("paid", true);
        return ApiResponse.ok(m);
    }

    @PostMapping("/orders/{orderNo}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@PathVariable String orderNo) {
        CurrentUser.Principal me = CurrentUser.require();
        wallet.cancelOrder(me.userId(), orderNo);
        return ApiResponse.ok(Map.of("orderNo", orderNo, "status", "CANCELLED"));
    }
}
