package com.zhidu.service.wallet;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 账户钱包：额度（LLM / Embedding Token）+ 变动流水 + 充值订单。
 *
 * <p>为什么要有这个：产品需要一个「个人中心 + 余额充值」页面（参考竞品），
 * 而原设计只有一张空的 {@code token_ledger} 表。这里用最小改动落一套真实可用的账本：
 * <ul>
 *   <li>新用户注册时送新手额度（LLM 10000 / Embedding 10000 Token）；</li>
 *   <li>每次问答的 LLM 用量按 prompt+completion token 扣 LLM 额度；</li>
 *   <li>充值走「模拟支付」：下单 → 确认支付 → 额度到账（演示环境不接真实支付）；</li>
 *   <li>每日额度 = 当日已用 + 剩余，按自然日统计。</li>
 * </ul>
 * 数据落在原 {@code token_ledger} 表（复用 delta/reason/balance_after），
 * 并新增 {@code wallet_orders} 表存充值订单。
 */
@Service
public class WalletService {

    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    /** 新用户赠送额度。 */
    public static final long SIGNUP_LLM = 10_000L;
    public static final long SIGNUP_EMBEDDING = 10_000L;

    private final JdbcTemplate jdbc;

    public WalletService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 建表（幂等）。Spring 没有自动 schema 迁移，且线上已有数据卷不会重跑
     * init-schema.sql，所以新表用 {@code CREATE TABLE IF NOT EXISTS} 在启动时补。
     */
    @jakarta.annotation.PostConstruct
    public void ensureSchema() {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS wallet_accounts (
                        user_id        BIGINT PRIMARY KEY,
                        llm_balance    BIGINT NOT NULL DEFAULT 0,
                        embed_balance  BIGINT NOT NULL DEFAULT 0,
                        created_at     DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        updated_at     DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='账户额度'
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS wallet_orders (
                        id             BIGINT AUTO_INCREMENT PRIMARY KEY,
                        order_no       VARCHAR(48) NOT NULL,
                        user_id        BIGINT NOT NULL,
                        package_code   VARCHAR(32) NOT NULL,
                        package_name   VARCHAR(64) NOT NULL,
                        amount_cents   INT NOT NULL DEFAULT 0,
                        llm_tokens     BIGINT NOT NULL DEFAULT 0,
                        embed_tokens   BIGINT NOT NULL DEFAULT 0,
                        status         ENUM('UNPAID','PAYING','PAID','FAILED','CANCELLED','EXPIRED') NOT NULL DEFAULT 'UNPAID',
                        pay_channel    VARCHAR(16) NOT NULL DEFAULT 'DEMO',
                        wx_code_url    VARCHAR(512) NULL,
                        wx_transaction_id VARCHAR(64) NULL,
                        expire_at      DATETIME NULL,
                        created_at     DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        updated_at     DATETIME NULL,
                        paid_at        DATETIME NULL,
                        UNIQUE KEY uk_order_no (order_no),
                        KEY idx_user (user_id, created_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='充值订单'
                    """);
            // 已有线上库不会重跑建表：幂等补支付字段 + 扩充状态枚举（2026-12-25 微信支付接入）
            ensureColumn("pay_channel", "ALTER TABLE wallet_orders ADD COLUMN pay_channel VARCHAR(16) NOT NULL DEFAULT 'DEMO'");
            ensureColumn("wx_code_url", "ALTER TABLE wallet_orders ADD COLUMN wx_code_url VARCHAR(512) NULL");
            ensureColumn("wx_transaction_id", "ALTER TABLE wallet_orders ADD COLUMN wx_transaction_id VARCHAR(64) NULL");
            ensureColumn("expire_at", "ALTER TABLE wallet_orders ADD COLUMN expire_at DATETIME NULL");
            ensureColumn("updated_at", "ALTER TABLE wallet_orders ADD COLUMN updated_at DATETIME NULL");
            jdbc.execute("ALTER TABLE wallet_orders MODIFY COLUMN status ENUM('UNPAID','PAYING','PAID','FAILED','CANCELLED','EXPIRED') NOT NULL DEFAULT 'UNPAID'");
        } catch (Exception e) {
            log.warn("钱包建表失败（可能无权限）: {}", e.getMessage());
        }
    }

    private void ensureColumn(String column, String ddl) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                        + "AND TABLE_NAME = 'wallet_orders' AND COLUMN_NAME = ?",
                Integer.class, column);
        if (count == null || count == 0) {
            jdbc.execute(ddl);
        }
    }

    /** 确保账户存在，返回 (llm, embed) 余额。 */
    @Transactional
    public long[] ensureAccount(Long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT llm_balance, embed_balance FROM wallet_accounts WHERE user_id = ?", userId);
        if (rows.isEmpty()) {
            jdbc.update("INSERT INTO wallet_accounts (user_id, llm_balance, embed_balance) VALUES (?, ?, ?)",
                    userId, SIGNUP_LLM, SIGNUP_EMBEDDING);
            return new long[] {SIGNUP_LLM, SIGNUP_EMBEDDING};
        }
        Map<String, Object> r = rows.get(0);
        return new long[] {((Number) r.get("llm_balance")).longValue(),
                ((Number) r.get("embed_balance")).longValue()};
    }

    /** 今天已用的 LLM/Embedding token（负数 delta 的绝对值和）。 */
    public long[] todayUsed(Long userId) {
        Long llm = jdbc.queryForObject(
                "SELECT COALESCE(-SUM(delta), 0) FROM token_ledger WHERE user_id = ? AND delta < 0 "
                        + "AND reason LIKE 'LLM%' AND DATE(created_at) = CURDATE()", Long.class, userId);
        Long emb = jdbc.queryForObject(
                "SELECT COALESCE(-SUM(delta), 0) FROM token_ledger WHERE user_id = ? AND delta < 0 "
                        + "AND reason LIKE 'EMBEDDING%' AND DATE(created_at) = CURDATE()", Long.class, userId);
        return new long[] {llm == null ? 0 : llm, emb == null ? 0 : emb};
    }

    /** 今日请求次数（LLM）。 */
    public long todayRequests(Long userId) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM token_ledger WHERE user_id = ? AND reason LIKE 'LLM%' "
                        + "AND DATE(created_at) = CURDATE()", Long.class, userId);
        return n == null ? 0 : n;
    }

    /** 扣减额度并记流水（delta 为负数）。余额不会小于 0。 */
    @Transactional
    public void charge(Long userId, long llmDelta, long embedDelta, String reason) {
        ensureAccount(userId);
        if (llmDelta > 0) {
            jdbc.update("UPDATE wallet_accounts SET llm_balance = GREATEST(0, llm_balance - ?) WHERE user_id = ?",
                    llmDelta, userId);
        }
        if (embedDelta > 0) {
            jdbc.update("UPDATE wallet_accounts SET embed_balance = GREATEST(0, embed_balance - ?) WHERE user_id = ?",
                    embedDelta, userId);
        }
        long[] bal = ensureAccount(userId);
        if (llmDelta > 0) {
            jdbc.update("INSERT INTO token_ledger (user_id, delta, reason, balance_after) VALUES (?, ?, ?, ?)",
                    userId, -llmDelta, reason, bal[0]);
        }
        if (embedDelta > 0) {
            jdbc.update("INSERT INTO token_ledger (user_id, delta, reason, balance_after) VALUES (?, ?, ?, ?)",
                    userId, -embedDelta, "EMBEDDING " + reason, bal[1]);
        }
    }

    /** 演示模式充值（幂等：已支付订单不重复加；已取消/过期/失败订单不允许补款）。 */
    @Transactional
    public void creditOrder(Long userId, String orderNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, status, llm_tokens, embed_tokens FROM wallet_orders "
                        + "WHERE order_no = ? AND user_id = ? FOR UPDATE",
                orderNo, userId);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("订单不存在");
        }
        Map<String, Object> o = rows.get(0);
        String status = String.valueOf(o.get("status"));
        if ("PAID".equals(status)) {
            return;
        }
        if ("CANCELLED".equals(status) || "EXPIRED".equals(status) || "FAILED".equals(status)) {
            throw new IllegalArgumentException("订单已取消、过期或失败，不能支付");
        }
        applyPaid(userId, orderNo, o, null, null, "DEMO");
    }

    /**
     * 微信支付成功入账（回调 / 主动查单共用；幂等）。
     *
     * <p>校验金额与币种后才入账；订单行使用 {@code FOR UPDATE} 锁住，与并发回调/轮询互斥；
     * 同一订单重复通知只返回 false，不会重复加额度。
     *
     * @return true 表示本次真正入账；false 表示此前已入账（重复通知）
     */
    @Transactional
    public boolean creditWechatOrder(String orderNo, String transactionId, LocalDateTime paidAt,
                                     Integer paidAmountCents, String currency) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, user_id, status, llm_tokens, embed_tokens, amount_cents FROM wallet_orders "
                        + "WHERE order_no = ? FOR UPDATE", orderNo);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("订单不存在");
        }
        Map<String, Object> o = rows.get(0);
        if (paidAmountCents == null || ((Number) o.get("amount_cents")).intValue() != paidAmountCents.intValue()) {
            throw new IllegalArgumentException("支付金额与订单不一致");
        }
        if (currency != null && !currency.isBlank() && !"CNY".equalsIgnoreCase(currency)) {
            throw new IllegalArgumentException("支付币种与订单不一致");
        }
        String status = String.valueOf(o.get("status"));
        if ("PAID".equals(status)) {
            log.info("微信支付重复通知，已入账订单忽略 order={}", orderNo);
            return false;
        }
        long userId = ((Number) o.get("user_id")).longValue();
        applyPaid(userId, orderNo, o, transactionId, paidAt, "WECHAT");
        return true;
    }

    private void applyPaid(Long userId, String orderNo, Map<String, Object> o,
                           String wxTransactionId, LocalDateTime paidAt, String channel) {
        long llm = ((Number) o.get("llm_tokens")).longValue();
        long emb = ((Number) o.get("embed_tokens")).longValue();
        long[] bal = ensureAccount(userId);
        long newLlm = bal[0] + llm;
        long newEmb = bal[1] + emb;
        jdbc.update("UPDATE wallet_accounts SET llm_balance = ?, embed_balance = ? WHERE user_id = ?",
                newLlm, newEmb, userId);
        jdbc.update("UPDATE wallet_orders SET status = 'PAID', paid_at = ?, wx_transaction_id = COALESCE(?, wx_transaction_id), "
                        + "updated_at = NOW() WHERE order_no = ?",
                paidAt == null ? LocalDateTime.now() : paidAt, wxTransactionId, orderNo);
        jdbc.update("INSERT INTO token_ledger (user_id, delta, reason, balance_after) VALUES (?, ?, ?, ?)",
                userId, llm, "RECHARGE LLM " + orderNo, newLlm);
        jdbc.update("INSERT INTO token_ledger (user_id, delta, reason, balance_after) VALUES (?, ?, ?, ?)",
                userId, emb, "RECHARGE EMBEDDING " + orderNo, newEmb);
        log.info("充值到账 channel={} user={} order={} llm={} embed={}", channel, userId, orderNo, llm, emb);
    }

    /** 订单详情（含微信二维码链接/过期时间；只允许本人查看）。 */
    public Map<String, Object> getOrderDetail(Long userId, String orderNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT order_no AS orderNo, package_code AS packageCode, package_name AS packageName, "
                        + "amount_cents AS amountCents, llm_tokens AS llmTokens, embed_tokens AS embedTokens, status, "
                        + "pay_channel AS payMode, wx_code_url AS codeUrl, expire_at AS expireAt, "
                        + "created_at AS createdAt, paid_at AS paidAt, wx_transaction_id AS transactionId "
                        + "FROM wallet_orders WHERE order_no = ? AND user_id = ?", orderNo, userId);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("订单不存在");
        }
        return rows.get(0);
    }

    /** 微信 Native 下单成功后，把 codeUrl 与过期时间挂到订单上。 */
    @Transactional
    public void attachWechatPrepay(Long userId, String orderNo, String codeUrl, LocalDateTime expireAt) {
        int n = jdbc.update(
                "UPDATE wallet_orders SET pay_channel = 'WECHAT', wx_code_url = ?, expire_at = ?, updated_at = NOW() "
                        + "WHERE order_no = ? AND user_id = ? AND status = 'UNPAID'",
                codeUrl, expireAt, orderNo, userId);
        if (n == 0) {
            throw new IllegalArgumentException("订单不存在或状态已变更");
        }
    }

    public void markOrderFailed(Long userId, String orderNo) {
        jdbc.update("UPDATE wallet_orders SET status = 'FAILED', updated_at = NOW() "
                + "WHERE order_no = ? AND user_id = ? AND status IN ('UNPAID','PAYING')", orderNo, userId);
    }

    public void markOrderPaying(Long userId, String orderNo) {
        jdbc.update("UPDATE wallet_orders SET status = 'PAYING', updated_at = NOW() "
                + "WHERE order_no = ? AND user_id = ? AND status = 'UNPAID'", orderNo, userId);
    }

    public void markOrderCancelled(Long userId, String orderNo) {
        jdbc.update("UPDATE wallet_orders SET status = 'CANCELLED', updated_at = NOW() "
                + "WHERE order_no = ? AND user_id = ? AND status IN ('UNPAID','PAYING')", orderNo, userId);
    }

    /** 本地过期标记：仅对仍未支付且已过期的订单生效；若微信已收款，回调仍可入账。 */
    public void expireOrderIfDue(Long userId, String orderNo) {
        jdbc.update("UPDATE wallet_orders SET status = 'EXPIRED', updated_at = NOW() "
                + "WHERE order_no = ? AND user_id = ? AND status IN ('UNPAID','PAYING') "
                + "AND expire_at IS NOT NULL AND expire_at < NOW()", orderNo, userId);
    }

    /** 钱包总览。 */
    public Map<String, Object> overview(Long userId) {
        long[] bal = ensureAccount(userId);
        long[] used = todayUsed(userId);
        long reqs = todayRequests(userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("llmBalance", bal[0]);
        out.put("embeddingBalance", bal[1]);
        out.put("llmUsedToday", used[0]);
        out.put("embeddingUsedToday", used[1]);
        out.put("llmRequestsToday", reqs);
        out.put("today", LocalDate.now().toString());
        // 流水（最近 30 条）
        List<Map<String, Object>> ledger = jdbc.queryForList(
                "SELECT id, delta, reason, balance_after AS balanceAfter, created_at AS createdAt "
                        + "FROM token_ledger WHERE user_id = ? ORDER BY id DESC LIMIT 30", userId);
        List<Map<String, Object>> ledgerView = new ArrayList<>();
        for (Map<String, Object> l : ledger) {
            Map<String, Object> m = new LinkedHashMap<>();
            long delta = ((Number) l.get("delta")).longValue();
            String reason = String.valueOf(l.get("reason"));
            m.put("id", l.get("id"));
            m.put("delta", delta);
            m.put("type", reason.startsWith("LLM") ? "LLM" : reason.startsWith("EMBEDDING") ? "EMBEDDING"
                    : reason.startsWith("RECHARGE") ? "RECHARGE" : "OTHER");
            m.put("reason", reason);
            m.put("balanceAfter", l.get("balanceAfter"));
            m.put("createdAt", String.valueOf(l.get("createdAt")));
            ledgerView.add(m);
        }
        out.put("ledger", ledgerView);
        // 过期订单本地标记（微信已扣款的迟到回调仍可入账）
        jdbc.update("UPDATE wallet_orders SET status = 'EXPIRED', updated_at = NOW() "
                + "WHERE user_id = ? AND status IN ('UNPAID','PAYING') "
                + "AND expire_at IS NOT NULL AND expire_at < NOW()", userId);
        // 订单
        List<Map<String, Object>> orders = jdbc.queryForList(
                "SELECT order_no AS orderNo, package_name AS packageName, amount_cents AS amountCents, "
                        + "llm_tokens AS llmTokens, embed_tokens AS embedTokens, status, pay_channel AS payMode, expire_at AS expireAt, "
                        + "created_at AS createdAt, paid_at AS paidAt FROM wallet_orders "
                        + "WHERE user_id = ? ORDER BY id DESC LIMIT 20", userId);
        out.put("orders", orders);
        return out;
    }

    /** 充值套餐。支付方式由控制器按 WX_PAY_ENABLE 决定：false=演示支付，true=微信 Native。 */
    public static List<Map<String, Object>> packages() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(pkg("starter", "新手村", 990, 200_000, 100_000, "适合轻度体验、日常问答和少量知识库上传"));
        list.add(pkg("standard", "进阶包", 2990, 800_000, 400_000, "适合一个学期的课程学习与复习"));
        list.add(pkg("team", "团队包", 9990, 3_000_000, 1_500_000, "适合班级 / 小组共同使用"));
        return list;
    }

    private static Map<String, Object> pkg(String code, String name, int cents, long llm, long emb, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("name", name);
        m.put("amountCents", cents);
        m.put("llmTokens", llm);
        m.put("embedTokens", emb);
        m.put("desc", desc);
        return m;
    }

    /** 创建订单（未支付），返回订单号。 */
    @Transactional
    public Map<String, Object> createOrder(Long userId, String packageCode, Long customAmountCents) {
        String code = packageCode == null ? "" : packageCode;
        String name;
        int cents;
        long llm;
        long emb;
        if ("custom".equals(code)) {
            long c = customAmountCents == null ? 0 : customAmountCents;
            if (c < 100) {
                throw new IllegalArgumentException("自定义金额至少 1 元");
            }
            cents = (int) Math.min(c, 10_000_000L);
            name = "自定义充值 ¥" + String.format("%.2f", cents / 100.0);
            // 1 元 = 2000 LLM + 1000 Embedding Token
            llm = (cents / 100L) * 2_000L;
            emb = (cents / 100L) * 1_000L;
        } else {
            Map<String, Object> p = packages().stream().filter(x -> code.equals(x.get("code"))).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("套餐不存在"));
            name = String.valueOf(p.get("name"));
            cents = (Integer) p.get("amountCents");
            llm = (Long) p.get("llmTokens");
            emb = (Long) p.get("embedTokens");
        }
        String orderNo = "R" + LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                + String.format("%03d", (int) (Math.random() * 1000));
        jdbc.update("INSERT INTO wallet_orders (order_no, user_id, package_code, package_name, amount_cents, "
                + "llm_tokens, embed_tokens, status) VALUES (?, ?, ?, ?, ?, ?, ?, 'UNPAID')",
                orderNo, userId, code, name, cents, llm, emb);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderNo", orderNo);
        out.put("packageName", name);
        out.put("amountCents", cents);
        out.put("llmTokens", llm);
        out.put("embedTokens", emb);
        out.put("status", "UNPAID");
        return out;
    }

    /** 取消订单（演示模式直接取消；微信模式先由控制器关单）。 */
    @Transactional
    public void cancelOrder(Long userId, String orderNo) {
        jdbc.update("UPDATE wallet_orders SET status = 'CANCELLED', updated_at = NOW() WHERE order_no = ? AND user_id = ? AND status IN ('UNPAID','PAYING')",
                orderNo, userId);
    }

    // ================================================================
    // 问答用量记账入口（由 WsBridge 在 run.end 时调用）
    // ================================================================

    /** 按 usage 里的 in/out 扣 LLM 额度。in+out 合计 1 token 记 1。 */
    @Transactional
    public void chargeLlmUsage(Long userId, long promptTokens, long completionTokens) {
        long total = promptTokens + completionTokens;
        if (userId == null || total <= 0) {
            return;
        }
        try {
            charge(userId, total, 0, "LLM 对话（in " + promptTokens + " / out " + completionTokens + "）");
        } catch (Exception e) {
            log.warn("记账失败 user={} tokens={}: {}", userId, total, e.getMessage());
        }
    }
}
