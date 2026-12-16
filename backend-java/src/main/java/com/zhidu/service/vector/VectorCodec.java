package com.zhidu.service.vector;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * float[] 与 byte[] 的互转。
 *
 * <p><b>为什么不用 JSON 存向量</b>：
 * 1024 维 float，JSON 序列化后约 12KB（每个数平均 12 字符），
 * 原始二进制只有 4096 字节。5000 个 chunk 时差 40MB 内存，
 * 而这正是暴力检索要全部加载进内存的量级。
 *
 * <p><b>为什么用大端（ByteOrder.BIG_ENDIAN）</b>：
 * Java 默认大端，与大多数工具（numpy tobytes、Go binary）一致，
 * 便于导出/导入时跨语言对齐。
 */
public final class VectorCodec {

    private VectorCodec() {
    }

    /** float[] → byte[]，每个 float 占 4 字节。 */
    public static byte[] toBytes(float[] vector) {
        if (vector == null) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.allocate(vector.length * Float.BYTES)
                .order(ByteOrder.BIG_ENDIAN);
        for (float v : vector) {
            buf.putFloat(v);
        }
        return buf.array();
    }

    /** byte[] → float[]，长度必须是 4 的倍数。 */
    public static float[] toFloats(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return new float[0];
        }
        if (bytes.length % Float.BYTES != 0) {
            throw new IllegalArgumentException(
                    "向量字节长度必须是 " + Float.BYTES + " 的倍数，实际 " + bytes.length);
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        float[] out = new float[bytes.length / Float.BYTES];
        for (int i = 0; i < out.length; i++) {
            out[i] = buf.getFloat();
        }
        return out;
    }

    /**
     * 余弦相似度。
     *
     * <p>调用前会做 L2 归一化的话这里只需点积，但直接算余弦更稳
     * （不依赖上游是否归一化）。
     */
    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) {
            return 0.0;
        }
        double dot = 0.0;
        double na = 0.0;
        double nb = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        if (na == 0.0 || nb == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    /** L2 归一化（原地），用于减少存储与计算开销。 */
    public static void normalizeInPlace(float[] v) {
        double sum = 0.0;
        for (float x : v) {
            sum += (double) x * x;
        }
        if (sum == 0.0) {
            return;
        }
        float norm = (float) Math.sqrt(sum);
        for (int i = 0; i < v.length; i++) {
            v[i] /= norm;
        }
    }

    /** 批量转字节，用于入库。 */
    public static List<byte[]> toBytesBatch(List<float[]> vectors) {
        return vectors.stream().map(VectorCodec::toBytes).toList();
    }
}
