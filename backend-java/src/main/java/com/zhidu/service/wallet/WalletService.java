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
                        status         ENUM('UNPAID','PAID','CANCELLED') NOT NULL DEFAULT 'UNPAID',
                        created_at     DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        paid_at        DATETIME NULL,
                        UNIQUE KEY uk_order_no (order_no),
                        KEY idx_user (user_id, created_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='充值订单'
                    """);
        } catch (Exception e) {
            log.warn("钱包建表失败（可能无权限）: {}", e.getMessage());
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

    /** 充值（幂等：已支付订单不重复加）。 */
    @Transactional
    public void creditOrder(Long userId, String orderNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, status, llm_tokens, embed_tokens FROM wallet_orders WHERE order_no = ? AND user_id = ?",
                orderNo, userId);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("订单不存在");
        }
        Map<String, Object> o = rows.get(0);
        if ("PAID".equals(String.valueOf(o.get("status")))) {
            return;
        }
        long llm = ((Number) o.get("llm_tokens")).longValue();
        long emb = ((Number) o.get("embed_tokens")).longValue();
        long[] bal = ensureAccount(userId);
        long newLlm = bal[0] + llm;
        long newEmb = bal[1] + emb;
        jdbc.update("UPDATE wallet_accounts SET llm_balance = ?, embed_balance = ? WHERE user_id = ?",
                newLlm, newEmb, userId);
        jdbc.update("UPDATE wallet_orders SET status = 'PAID', paid_at = NOW() WHERE order_no = ?", orderNo);
        jdbc.update("INSERT INTO token_ledger (user_id, delta, reason, balance_after) VALUES (?, ?, ?, ?)",
                userId, llm, "RECHARGE LLM " + orderNo, newLlm);
        jdbc.update("INSERT INTO token_ledger (user_id, delta, reason, balance_after) VALUES (?, ?, ?, ?)",
                userId, emb, "RECHARGE EMBEDDING " + orderNo, newEmb);
        log.info("充值到账 user={} order={} llm={} embed={}", userId, orderNo, llm, emb);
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
        // 订单
        List<Map<String, Object>> orders = jdbc.queryForList(
                "SELECT order_no AS orderNo, package_name AS packageName, amount_cents AS amountCents, "
                        + "llm_tokens AS llmTokens, embed_tokens AS embedTokens, status, "
                        + "created_at AS createdAt, paid_at AS paidAt FROM wallet_orders "
                        + "WHERE user_id = ? ORDER BY id DESC LIMIT 20", userId);
        out.put("orders", orders);
        return out;
    }

    /** 充值套餐（演示：不接真实支付，模拟微信支付）。 */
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

    /** 取消订单。 */
    @Transactional
    public void cancelOrder(Long userId, String orderNo) {
        jdbc.update("UPDATE wallet_orders SET status = 'CANCELLED' WHERE order_no = ? AND user_id = ? AND status = 'UNPAID'",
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
