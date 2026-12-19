package com.zhidu.service.auth;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * token 吊销表（退出登录让 token 真的失效）。
 *
 * <h3>为什么无状态 JWT 要额外做这件事</h3>
 * JWT 的设计前提是"签发后服务端不再管"，所以<b>退出登录只是把浏览器里的
 * token 删掉</b>，token 本身在到期前依然有效。如果它在别处被复制过
 * （公共机房、他人电脑、日志里泄露），对方照样能用满 12 小时。
 * 只删前端是"看起来退出了"，不是真的退出。
 *
 * <p>两种补法：
 * <ol>
 *   <li><b>黑名单</b>：退出时把 token 记进表，验签时查一下。改动小，
 *       但要为每个已退出 token 存一条记录。</li>
 *   <li><b>白名单 / 版本号</b>：用户表加 {@code token_version}，
 *       退出时 +1，验签时比对。存储小，但要查库、要改表。</li>
 * </ol>
 * 这里选黑名单，理由：单实例部署、内存足够；且不需要给 users 表加字段，
 * 也就不动 schema（我们用的是手写 SQL 建表，加字段要连带改 init-schema.sql
 * 和已有数据库，代价反而更大）。
 *
 * <h3>为什么不存完整 token</h3>
 * 只存 token 的 {@code jti}（UUID）。存完整 token 等于把凭证又抄了一份到
 * 内存里——内存 dump、日志打印都可能带出来。jti 只是随机标识，泄露无意义。
 *
 * <h3>为什么不持久化</h3>
 * 重启后吊销表清空，那些已退出的 token 会重新"复活"到原到期时间。
 * 这是有意的取舍：Redis 要多一个组件（2C4G 预算已经很紧），
 * 而"重启"在我们的部署里（Docker restart）通常伴随一次完整的发版，
 * 前端 localStorage 里那批 token 也基本到期或被覆盖了。
 * 真正的解法是白名单 + 持久化，等有多实例需求时再换。
 *
 * <p>清理用 {@code @Scheduled}：每条记录只在 token 原本到期前有意义，
 * 到期后 JWT 自己会被 {@link JwtService#parse} 拒掉，这条记录纯属占内存。
 */
@Service
public class TokenRevocationService {

    private static final Logger log = LoggerFactory.getLogger(TokenRevocationService.class);

    /**
     * jti → 该 token 原定的到期时刻（epoch millis）。
     *
     * <p>存到期时刻而不是布尔值，是为了清理时能判断"这条还有用吗"。
     * 用 ConcurrentHashMap 不加锁：写入是单次 put，读取是单次 containsKey，
     * 都不需要复合操作。清理时按 key 遍历删除，最多多删/少删一条，无害。
     */
    private final Map<String, Long> revoked = new ConcurrentHashMap<>();

    private final JwtService jwtService;

    public TokenRevocationService(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    /**
     * 吊销一个 token。
     *
     * <p>拿不到 jti 或到期时间时静默跳过并记 DEBUG：退出登录不该因为
     * "这个 token 解析不了"而报错给用户——它本来就是要扔掉的东西。
     * 前端那边已经把本地凭证删了，用户的观感是"退出了"。
     *
     * @return true 表示确实记进了吊销表
     */
    public boolean revoke(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        var claims = jwtService.parse(token);
        if (claims.isEmpty()) {
            log.debug("退出登录：token 已无效或过期，无需吊销");
            return false;
        }
        var c = claims.get();
        String jti = c.getId();
        if (jti == null || jti.isBlank()) {
            // 老版本签发的 token 没有 jti（升级前登录、还没重登的用户）
            log.warn("退出登录：token 缺 jti，无法精确吊销（老 token，等待自然过期）");
            return false;
        }
        long expireAt = c.getExpiration() == null
                ? Instant.now().plus(jwtService.ttl()).toEpochMilli()
                : c.getExpiration().getTime();
        revoked.put(jti, expireAt);
        log.info("token 已吊销：jti={} uid={} 剩余 {}s",
                jti, c.get("uid"), Math.max(0, (expireAt - System.currentTimeMillis()) / 1000));
        return true;
    }

    /**
     * 这个 jti 是否已被吊销。
     *
     * <p>顺手做过期判断：万一清理没跑到（比如刚重启还没到第一次调度），
     * 也不会把一条早该丢弃的记录当作"仍然吊销"而误伤——
     * 不过误伤在这里其实不会发生（token 本身已过期，验签先失败），
     * 这里判断只为让清理逻辑和查询逻辑保持一致。
     */
    public boolean isRevoked(String jti) {
        if (jti == null || jti.isBlank()) {
            return false;
        }
        Long expireAt = revoked.get(jti);
        if (expireAt == null) {
            return false;
        }
        if (expireAt <= System.currentTimeMillis()) {
            revoked.remove(jti, expireAt);
            return false;
        }
        return true;
    }

    /**
     * 当前吊销条数（测试与运维探针用）。
     */
    public int size() {
        return revoked.size();
    }

    /**
     * 清理已过期的吊销记录。
     *
     * <p>10 分钟一次。这些记录最多活到 token 到期（默认 12 小时），
     * 数量级是"已退出登录次数"，单实例几十上百条，不清也不会爆；
     * 但主动清是为了让 {@link #size()} 这个探针有意义。
     */
    @Scheduled(fixedDelay = 600_000L, initialDelay = 600_000L)
    public void evictExpired() {
        long now = System.currentTimeMillis();
        int before = revoked.size();
        revoked.entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= now);
        int removed = before - revoked.size();
        if (removed > 0) {
            log.debug("清理过期吊销记录 {} 条，剩余 {} 条", removed, revoked.size());
        }
    }
}
