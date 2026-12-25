package com.zhidu.service.upload;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 基于 Redis Bitmap 的分片进度缓存。
 *
 * <p>与 PaiSmart 的 `upload:{userId}:{fileMd5}` 位图一致：
 * {@code SETBIT key chunkIndex 1} 标记分片，{@code EXPIRE} 续期；
 * 读取时一次 {@code GET} 取回整块位图（最多 50 片 = 7 字节），按 MSB-first 解位。
 *
 * <p>所有操作都吞掉 Redis 连接异常并返回失败标记：上传主流程降级为磁盘扫描，
 * 不会因为 Redis 短暂不可用导致用户传不了文件。
 */
@Component
public class RedisUploadStateStore implements UploadStateStore {

    private static final Logger log = LoggerFactory.getLogger(RedisUploadStateStore.class);
    private static final String KEY_PREFIX = "zhidu:upload:chunks:";

    private final StringRedisTemplate redis;

    public RedisUploadStateStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    static String key(long ownerId, String uploadId) {
        return KEY_PREFIX + ownerId + ":" + uploadId;
    }

    @Override
    public Set<Integer> uploadedChunks(long ownerId, String uploadId, int totalChunks) {
        Set<Integer> out = new LinkedHashSet<>();
        if (totalChunks <= 0) {
            return out;
        }
        String key = key(ownerId, uploadId);
        try {
            byte[] bitmap = redis.execute((RedisCallback<byte[]>) connection ->
                    connection.get(key.getBytes(StandardCharsets.UTF_8)));
            if (bitmap == null || bitmap.length == 0) {
                return out;
            }
            for (int i = 0; i < totalChunks; i++) {
                int byteIndex = i / 8;
                int bitPosition = 7 - (i % 8); // Redis bitmap：一个字节里高位在前
                if (byteIndex < bitmap.length && (bitmap[byteIndex] & (1 << bitPosition)) != 0) {
                    out.add(i);
                }
            }
        } catch (Exception e) {
            log.debug("读取 Redis 分片位图失败，回退磁盘扫描: key={}, err={}", key, e.getMessage());
            return new LinkedHashSet<>();
        }
        return out;
    }

    @Override
    public boolean markUploaded(long ownerId, String uploadId, int chunkIndex, Duration ttl) {
        if (chunkIndex < 0) {
            return false;
        }
        String key = key(ownerId, uploadId);
        try {
            redis.opsForValue().setBit(key, chunkIndex, true);
            if (ttl != null && !ttl.isZero() && !ttl.isNegative()) {
                redis.expire(key, ttl);
            }
            return true;
        } catch (Exception e) {
            log.debug("写入 Redis 分片位图失败（不影响上传，磁盘为准）: key={}, index={}, err={}",
                    key, chunkIndex, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean clear(long ownerId, String uploadId) {
        String key = key(ownerId, uploadId);
        try {
            redis.delete(key);
            return true;
        } catch (Exception e) {
            log.debug("清理 Redis 分片位图失败（等待 TTL 过期）: key={}, err={}", key, e.getMessage());
            return false;
        }
    }
}
