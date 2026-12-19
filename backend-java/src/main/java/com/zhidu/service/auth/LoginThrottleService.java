package com.zhidu.service.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 登录失败限制与注册限流（文档 §2.3 方案 A）。
 *
 * <h3>为什么先做"计数锁定"而不是图形验证码</h3>
 * 验证码挡的是<b>自动化</b>撞库，计数锁定挡的是<b>从这台机器发起的暴力猜测</b>。
 * 两者都要才有意义，但成本不同：验证码要改前端的每一次登录请求，
 * 计数锁定只在内核里加一层判断，前端什么都不用动。
 * 所以先把限流做掉——**只靠验证码、没有失败限制，攻击者换一张图继续猜就行**。
 *
 * <h3>为什么是内存 Map 而不是 Redis</h3>
 * <ul>
 *   <li>Java 侧目前<b>没有 Redis 依赖</b>（pom 里没有 spring-boot-starter-data-redis），
 *       为这一件事引入连接池、序列化、超时配置，成本远大于收益；</li>
 *   <li>线上是<b>单实例</b>部署（一个 zhidu-java 容器），内存计数就是全局计数；</li>
 *   <li>重启后计数清零——这是<b>可接受</b>的：重启不是攻击者能触发的动作。</li>
 * </ul>
 * 如果将来扩容成多实例，这个类要换成 Redis 实现，届时改动只在本类内部。
 *
 * <h3>锁的是什么</h3>
 * 同时按 <b>用户名</b> 和 <b>IP</b> 计：
 * <ul>
 *   <li>只按用户名：攻击者换个用户名就能继续试，但真实目标账号仍被锁住，
 *       代价是"恶意锁死别人账号"（拿别人用户名乱试 5 次即可）；</li>
 *   <li>只按 IP：同一出口 IP 下的正常用户会被连坐（校园网 NAT 很常见）；</li>
 *   <li>两个都记：任一条触发就拒绝。<b>宁可拒绝也不放行</b>是安全侧的默认选择，
 *       这里锁定时长取 10 分钟，被连坐的用户等一会儿就能恢复。</li>
 * </ul>
 */
@Service
public class LoginThrottleService {

    private static final Logger log = LoggerFactory.getLogger(LoginThrottleService.class);

    /** 连续失败多少次后锁定。 */
    private final int maxFailures;
    /** 锁定时长。 */
    private final Duration lockDuration;
    /** 注册在同一 IP 上的时间窗。 */
    private final Duration registerWindow;
    /** 注册在同一 IP 上的次数上限。 */
    private final int registerLimit;
    /** 计数条目多久没被访问就清掉，防止内存无限增长。 */
    private final Duration idleTtl;

    /** key = "u:<username>" 或 "ip:<ip>"。 */
    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();
    /** key = "ip:<ip>"，值为窗口内的注册次数。 */
    private final Map<String, RegisterCounter> registrations = new ConcurrentHashMap<>();

    public LoginThrottleService(
            @Value("${security.login.max-failures:5}") int maxFailures,
            @Value("${security.login.lock-minutes:10}") long lockMinutes,
            @Value("${security.register.window-minutes:1}") long registerWindowMinutes,
            @Value("${security.register.max-per-window:5}") int registerLimit,
            @Value("${security.throttle.idle-minutes:60}") long idleMinutes) {
        this.maxFailures = Math.max(1, maxFailures);
        this.lockDuration = Duration.ofMinutes(Math.max(1, lockMinutes));
        this.registerWindow = Duration.ofMinutes(Math.max(1, registerWindowMinutes));
        this.registerLimit = Math.max(1, registerLimit);
        this.idleTtl = Duration.ofMinutes(Math.max(1, idleMinutes));
    }

    /** 一次尝试的计数。 */
    private static final class Attempt {
        final AtomicInteger failures = new AtomicInteger(0);
        volatile Instant lockedUntil;
        volatile Instant lastTouched = Instant.now();
    }

    /** 注册计数（滑动窗口的简化：窗口起点 + 次数）。 */
    private static final class RegisterCounter {
        volatile Instant windowStart = Instant.now();
        final AtomicInteger count = new AtomicInteger(0);
        volatile Instant lastTouched = Instant.now();
    }

    /** 被限流。由全局异常处理器映射为 429 + {@code TOO_MANY_REQUESTS}。 */
    public static class ThrottledException extends RuntimeException {
        /** 还要等多少秒。前端可以直接展示"请 N 秒后再试"。 */
        private final long retryAfterSeconds;

        public ThrottledException(String message, long retryAfterSeconds) {
            super(message);
            this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
        }

        public long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    /**
     * 登录前检查。
     *
     * @throws ThrottledException 已锁定
     */
    public void checkLogin(String username, String ip) {
        Instant now = Instant.now();

        Attempt byUser = attempts.get(userKey(username));
        if (byUser != null) {
            checkLocked(byUser, now, "账号 " + mask(username));
        }

        Attempt byIp = attempts.get(ipKey(ip));
        if (byIp != null) {
            checkLocked(byIp, now, "该 IP");
        }
    }

    private void checkLocked(Attempt a, Instant now, String who) {
        Instant until = a.lockedUntil;
        if (until != null && now.isBefore(until)) {
            long wait = Duration.between(now, until).toSeconds() + 1;
            log.warn("登录被限流：{} 还需等待 {} 秒", who, wait);
            throw new ThrottledException(
                    "尝试次数过多，请 " + wait + " 秒后再试", wait);
        }
    }

    /**
     * 记录一次失败。
     *
     * <p>达到阈值就加锁，并<b>把失败计数清零</b>——否则锁到期后
     * 计数仍是满的，用户下一次输错又被立刻锁住，实际上永远解不开。
     */
    public void recordFailure(String username, String ip) {
        int userFailures = bump(userKey(username));
        int ipFailures = bump(ipKey(ip));

        boolean lockUser = userFailures >= maxFailures;
        boolean lockIp = ipFailures >= maxFailures;

        if (lockUser) {
            lock(userKey(username));
        }
        if (lockIp) {
            lock(ipKey(ip));
        }

        if (lockUser || lockIp) {
            log.warn("登录失败达到阈值（用户 {} 次 / IP {} 次），锁定 {} 分钟：username={} ip={}",
                    userFailures, ipFailures, lockDuration.toMinutes(), mask(username), mask(ip));
        }
    }

    /** 登录成功：清掉这个用户名与该 IP 的失败计数。 */
    public void recordSuccess(String username, String ip) {
        attempts.remove(userKey(username));
        // IP 的计数不清零：同一 IP 可能既有正常用户也有攻击者，
        // 登录成功只能证明"这个用户名对了"，不能证明这个 IP 清白。
        // 但把失败数减半，避免正常用户偶发输错后一直被累积到锁定。
        Attempt ipAttempt = attempts.get(ipKey(ip));
        if (ipAttempt != null) {
            ipAttempt.failures.updateAndGet(v -> Math.max(0, v - 1));
            ipAttempt.lastTouched = Instant.now();
        }
    }

    /**
     * 注册限流：同一 IP 在窗口内最多 N 次。
     *
     * <p>注册比登录更容易被滥用（批量注册垃圾账号），而正常用户
     * 一分钟内不可能注册 5 个账号，所以窗口给得短、阈值给得小。
     *
     * @throws ThrottledException 超出频率
     */
    public void checkRegister(String ip) {
        RegisterCounter c = registrations.computeIfAbsent(ipKey(ip), k -> new RegisterCounter());
        c.lastTouched = Instant.now();

        Instant now = Instant.now();
        synchronized (c) {
            if (Duration.between(c.windowStart, now).compareTo(registerWindow) >= 0) {
                // 窗口过期，重新开窗
                c.windowStart = now;
                c.count.set(0);
            }
            if (c.count.get() >= registerLimit) {
                long wait = registerWindow.toSeconds()
                        - Duration.between(c.windowStart, now).toSeconds();
                log.warn("注册被限流：ip={} 窗口内已 {} 次", mask(ip), c.count.get());
                throw new ThrottledException(
                        "注册过于频繁，请 " + Math.max(1, wait) + " 秒后再试",
                        Math.max(1, wait));
            }
            c.count.incrementAndGet();
        }
    }

    private int bump(String key) {
        Attempt a = attempts.computeIfAbsent(key, k -> new Attempt());
        a.lastTouched = Instant.now();
        return a.failures.incrementAndGet();
    }

    private void lock(String key) {
        Attempt a = attempts.computeIfAbsent(key, k -> new Attempt());
        a.lockedUntil = Instant.now().plus(lockDuration);
        // 清零：锁到期后重新给满额度，否则用户永远解不开
        a.failures.set(0);
        a.lastTouched = Instant.now();
    }

    /**
     * 定期清理过期条目。
     *
     * <p>没有这一步，一个被扫描过几万次用户名的实例，Map 会一直涨到 OOM。
     * 清理条件：不在锁定中，且超过 idleTtl 没被访问过。
     */
    @Scheduled(fixedDelay = 600_000, initialDelay = 600_000)
    public void evictStale() {
        Instant now = Instant.now();
        int before = attempts.size();

        attempts.entrySet().removeIf(e -> {
            Attempt a = e.getValue();
            boolean locked = a.lockedUntil != null && now.isBefore(a.lockedUntil);
            boolean idle = Duration.between(a.lastTouched, now).compareTo(idleTtl) > 0;
            return !locked && idle;
        });

        registrations.entrySet().removeIf(e -> {
            RegisterCounter c = e.getValue();
            return Duration.between(c.lastTouched, now).compareTo(idleTtl) > 0;
        });

        int removed = before - attempts.size();
        if (removed > 0) {
            log.debug("限流表清理：移除 {} 条空闲记录，剩余 {}", removed, attempts.size());
        }
    }

    private static String userKey(String username) {
        return "u:" + (username == null ? "" : username.trim().toLowerCase());
    }

    private static String ipKey(String ip) {
        return "ip:" + (ip == null || ip.isBlank() ? "unknown" : ip.trim());
    }

    /** 日志里不打印完整用户名/IP，避免把"谁在试密码"写进明文日志。 */
    private static String mask(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        if (s.length() <= 2) {
            return s.charAt(0) + "*";
        }
        return s.charAt(0) + "***" + s.charAt(s.length() - 1);
    }

    /** 供测试断言当前状态。 */
    int failureCount(String username) {
        Attempt a = attempts.get(userKey(username));
        return a == null ? 0 : a.failures.get();
    }

    boolean isLocked(String username) {
        Attempt a = attempts.get(userKey(username));
        return a != null && a.lockedUntil != null && Instant.now().isBefore(a.lockedUntil);
    }
}
