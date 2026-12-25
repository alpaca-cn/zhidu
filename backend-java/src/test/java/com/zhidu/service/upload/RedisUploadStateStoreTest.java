package com.zhidu.service.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * Redis 位图编解码与降级行为：字节高位在前的位序与 PaiSmart SETBIT/GET 一致。
 */
class RedisUploadStateStoreTest {

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    @DisplayName("位图按 MSB-first 解码：第 0、2、9 位被标记")
    void decodesBitmapMsbFirst() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        byte bits0 = (byte) 0b10100000; // bit0=1, bit1=0, bit2=1 ...
        byte bits1 = (byte) 0b01000000; // 第 8+1=9 位为 1
        byte[] bitmap = new byte[]{bits0, bits1};
        when(redis.execute(any(RedisCallback.class))).thenReturn(bitmap);
        RedisUploadStateStore store = new RedisUploadStateStore(redis);

        Set<Integer> uploaded = store.uploadedChunks(9L, "0123456789abcdef0123456789abcdef", 12);
        assertEquals(Set.of(0, 2, 9), uploaded);
    }

    @SuppressWarnings("unchecked")
    @Test
    @DisplayName("markUploaded 使用 SETBIT + EXPIRE 并续期 TTL；clear 删除整个 key")
    void marksWithSetBitAndTtl() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        RedisUploadStateStore store = new RedisUploadStateStore(redis);
        String md5 = "0123456789abcdef0123456789abcdef";
        String key = "zhidu:upload:chunks:7:" + md5;

        assertTrue(store.markUploaded(7L, md5, 3, Duration.ofHours(24)));
        verify(ops).setBit(key, 3L, true);
        verify(redis).expire(key, Duration.ofHours(24));

        store.clear(7L, md5);
        verify(redis).delete(key);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    @DisplayName("Redis 连接异常时全部降级：读返回空、写返回 false，不向上抛异常")
    void degradesGracefullyWhenRedisUnavailable() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisCallback.class))).thenThrow(new RuntimeException("connection refused"));
        when(redis.opsForValue()).thenThrow(new RuntimeException("connection refused"));
        when(redis.delete(anyString())).thenThrow(new RuntimeException("connection refused"));
        RedisUploadStateStore store = new RedisUploadStateStore(redis);
        String md5 = "0123456789abcdef0123456789abcdef";

        assertEquals(Set.of(), store.uploadedChunks(1L, md5, 5));
        assertFalse(store.markUploaded(1L, md5, 0, Duration.ofHours(24)));
        assertFalse(store.clear(1L, md5));
    }
}
