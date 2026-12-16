package com.zhidu.service.vector;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class VectorCodecTest {

    private static final float EPS = 1e-5f;

    @Test
    @DisplayName("float[] 与 byte[] 互转无损")
    void roundTrip() {
        float[] original = {0.1f, -0.25f, 3.14159f, 0f, 1e-8f, -1e8f};
        byte[] bytes = VectorCodec.toBytes(original);
        assertEquals(original.length * 4, bytes.length, "每个 float 应占 4 字节");

        float[] restored = VectorCodec.toFloats(bytes);
        assertArrayEquals(original, restored, EPS);
    }

    @Test
    @DisplayName("1024 维向量字节长度 = 4096")
    void dimension1024() {
        float[] v = new float[1024];
        for (int i = 0; i < v.length; i++) {
            v[i] = (float) (i * 0.001);
        }
        byte[] bytes = VectorCodec.toBytes(v);
        assertEquals(4096, bytes.length, "1024 × 4 = 4096 字节");

        float[] back = VectorCodec.toFloats(bytes);
        assertArrayEquals(v, back, EPS);
    }

    @Test
    @DisplayName("null 与空数组处理")
    void nullAndEmpty() {
        assertNull(VectorCodec.toBytes(null));
        assertEquals(0, VectorCodec.toFloats(null).length);
        assertEquals(0, VectorCodec.toFloats(new byte[0]).length);
    }

    @Test
    @DisplayName("字节长度非法时报错")
    void invalidLength() {
        assertThrows(IllegalArgumentException.class,
                () -> VectorCodec.toFloats(new byte[7]));
    }

    @Test
    @DisplayName("余弦相似度：相同向量为 1")
    void cosineSelfIsOne() {
        float[] v = {0.3f, -0.2f, 0.9f, 0.1f};
        assertEquals(1.0, VectorCodec.cosine(v, v), 1e-6);
    }

    @Test
    @DisplayName("余弦相似度：正交向量为 0")
    void cosineOrthogonal() {
        float[] a = {1, 0, 0};
        float[] b = {0, 1, 0};
        assertEquals(0.0, VectorCodec.cosine(a, b), 1e-6);
    }

    @Test
    @DisplayName("余弦相似度：反向向量为 -1")
    void cosineOpposite() {
        float[] a = {1, 2, 3};
        float[] b = {-1, -2, -3};
        assertEquals(-1.0, VectorCodec.cosine(a, b), 1e-6);
    }

    @Test
    @DisplayName("余弦相似度：不受向量长度影响（只看方向）")
    void cosineScaleInvariant() {
        float[] a = {1, 1, 1};
        float[] b = {10, 10, 10};
        assertEquals(1.0, VectorCodec.cosine(a, b), 1e-6);
    }

    @Test
    @DisplayName("余弦相似度：维度不匹配返回 0 而不是抛异常")
    void cosineDimensionMismatch() {
        assertEquals(0.0, VectorCodec.cosine(new float[]{1, 2}, new float[]{1, 2, 3}), 1e-6);
        assertEquals(0.0, VectorCodec.cosine(null, new float[]{1}), 1e-6);
        assertEquals(0.0, VectorCodec.cosine(new float[0], new float[0]), 1e-6);
    }

    @Test
    @DisplayName("L2 归一化后模长为 1")
    void normalizeMakesUnitLength() {
        float[] v = {3f, 4f};
        VectorCodec.normalizeInPlace(v);
        assertEquals(0.6f, v[0], EPS);
        assertEquals(0.8f, v[1], EPS);

        double norm = Math.sqrt(v[0] * v[0] + v[1] * v[1]);
        assertEquals(1.0, norm, 1e-5);
    }

    @Test
    @DisplayName("零向量归一化不报错也不改变")
    void normalizeZeroVector() {
        float[] v = {0f, 0f, 0f};
        VectorCodec.normalizeInPlace(v);
        assertArrayEquals(new float[]{0f, 0f, 0f}, v, EPS);
    }
}
