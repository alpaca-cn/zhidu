package com.zhidu.service.upload;

import java.time.Duration;
import java.util.Set;

/**
 * 分片上传进度缓存（参考 PaiSmart 的 Redis Bitmap 思路）。
 *
 * <p>Redis 只做快路径：`zhidu:upload:chunks:{ownerId}:{uploadId}` 的第 N 位表示第 N 片已上传。
 * 本地卷上的分片文件才是事实来源；Redis 挂了或重启丢 key，都能从磁盘扫描恢复并回填。
 */
public interface UploadStateStore {

    /** 返回缓存中已上传的分片索引；Redis 无记录或不可用时返回空集合。 */
    Set<Integer> uploadedChunks(long ownerId, String uploadId, int totalChunks);

    /** 标记某个分片已上传并续期 TTL；缓存不可用时返回 false（不抛异常，不阻断上传）。 */
    boolean markUploaded(long ownerId, String uploadId, int chunkIndex, Duration ttl);

    /** 清空一个上传会话的位图；缓存不可用时返回 false。 */
    boolean clear(long ownerId, String uploadId);
}
