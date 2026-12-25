package com.zhidu.service.upload;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhidu.common.GlobalExceptionHandler.NotFoundException;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;
import com.zhidu.service.parse.DocumentIngestService;
import com.zhidu.service.parse.ParseService;
import com.zhidu.service.task.VectorizeJob;

/**
 * 分片上传 + 断点续传。
 *
 * <p>参考 PaiSmart 的 UploadService（分片校验、幂等、Redis Bitmap、合并前完整性检查），
 * 按知渡的现状做了三点适配：
 * <ul>
 *   <li><b>不用 MinIO / Kafka / 分片表</b>：知渡线上精简版没有 MinIO，原文件落本地卷。
 *       分片保存在 {@code {zhidu.storage.dir}/_uploads/chunks/{ownerId}/{fileMd5}/}，
 *       合并校验通过后直接交给现有 {@link DocumentIngestService} 入库并触发异步向量化。</li>
 *   <li><b>Redis 只做位图快路径</b>：{@link UploadStateStore} 用 Bitmap 记已上传分片；
 *       Redis 不可用或重启丢 key 时，扫描磁盘分片自动恢复并回填，不阻断上传。</li>
 *   <li><b>会话按 用户 + 文件MD5 隔离</b>：同一用户同一文件重复 init 直接返回已上传分片，
 *       换浏览器/刷新页面后重新选择同一个文件即可从断点继续。</li>
 * </ul>
 *
 * <p>一次上传的生命周期：
 * {@code POST /api/v1/uploads/init} → 逐片 {@code POST /api/v1/uploads/{md5}/chunks}
 * → {@code POST /api/v1/uploads/{md5}/merge}（校验全部分片 + 整文件 MD5 → 入库）。
 */
@Service
public class ChunkUploadService {

    private static final Logger log = LoggerFactory.getLogger(ChunkUploadService.class);
    private static final Pattern MD5_PATTERN = Pattern.compile("^[a-fA-F0-9]{32}$");
    private static final int COPY_BUFFER = 64 * 1024;

    /** 会话锁：同一用户同一文件同一时间只允许一个合并/取消操作。 */
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    private final Path chunksRoot;
    private final int chunkSize;
    private final long maxFileSize;
    private final int ttlHours;
    private final ObjectMapper objectMapper;
    private final DocumentIngestService ingestService;
    private final VectorizeJob vectorizeJob;
    private final AuthzService authzService;
    private final ParseService parseService;
    private final UploadStateStore stateStore;

    public ChunkUploadService(
            @Value("${zhidu.storage.dir:./data/files}") String storageDir,
            @Value("${zhidu.upload.chunk-size:2097152}") long chunkSize,
            @Value("${zhidu.upload.max-file-size:104857600}") long maxFileSize,
            @Value("${zhidu.upload.ttl-hours:24}") int ttlHours,
            ObjectMapper objectMapper,
            DocumentIngestService ingestService,
            VectorizeJob vectorizeJob,
            AuthzService authzService,
            ParseService parseService,
            UploadStateStore stateStore) {
        if (chunkSize <= 0 || chunkSize > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("zhidu.upload.chunk-size 配置非法: " + chunkSize);
        }
        if (maxFileSize <= 0) {
            throw new IllegalArgumentException("zhidu.upload.max-file-size 配置非法: " + maxFileSize);
        }
        this.chunksRoot = Paths.get(storageDir).toAbsolutePath().normalize().resolve("_uploads").resolve("chunks");
        this.chunkSize = (int) chunkSize;
        this.maxFileSize = maxFileSize;
        this.ttlHours = Math.max(1, ttlHours);
        this.objectMapper = objectMapper;
        this.ingestService = ingestService;
        this.vectorizeJob = vectorizeJob;
        this.authzService = authzService;
        this.parseService = parseService;
        this.stateStore = stateStore;
        try {
            Files.createDirectories(chunksRoot);
        } catch (IOException e) {
            log.warn("创建分片上传目录失败 {}: {}", chunksRoot, e.getMessage());
        }
        log.info("分片上传目录: {}（chunkSize={}B, maxFileSize={}B, ttl={}h）", chunksRoot, this.chunkSize, this.maxFileSize, this.ttlHours);
    }

    // ---------------- API 数据结构 ----------------

    public record InitRequest(String fileMd5, String fileName, Long totalSize) {
    }

    public record MergeRequest(Long courseId, Long folderId, String scope) {
    }

    /** 上传会话元数据，落在分片目录的 meta.json；Redis 只缓存位图，磁盘为准。 */
    public record UploadMeta(
            String uploadId,
            long ownerId,
            String fileName,
            long totalSize,
            int totalChunks,
            int chunkSize,
            long createdAt
    ) {
    }

    // ---------------- 对外能力 ----------------

    /**
     * 初始化（或接续）一个上传会话。
     * 返回服务端规定的 chunkSize、总分片数与已上传分片，前端据此跳过已传分片。
     */
    public Map<String, Object> initUpload(InitRequest req, Long ownerId) {
        Objects.requireNonNull(ownerId, "ownerId");
        if (req == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String uploadId = normalizeUploadId(req.fileMd5());
        String fileName = normalizeFileName(req.fileName());
        Long totalSizeReq = req.totalSize();
        if (totalSizeReq == null || totalSizeReq <= 0) {
            throw new IllegalArgumentException("文件大小必须大于 0");
        }
        if (totalSizeReq > maxFileSize) {
            throw new IllegalArgumentException("文件超过大小上限（最大 " + formatSize(maxFileSize) + "）");
        }
        if (!parseService.supports(fileName)) {
            throw new IllegalArgumentException("不支持的文件格式，可用: " + String.join(" / ", parseService.supportedExtensions())
                    + "（.ppt / .doc 请先转成新格式）");
        }
        long totalSize = totalSizeReq;
        int totalChunks = (int) ((totalSize + chunkSize - 1) / chunkSize);
        if (totalChunks <= 0 || totalChunks > 10_000) {
            throw new IllegalArgumentException("分片数量超出限制");
        }
        Object lock = lockFor(ownerId, uploadId);
        synchronized (lock) {
            try {
                Path dir = uploadDir(ownerId, uploadId);
                Path metaPath = metaPath(ownerId, uploadId);
                UploadMeta meta = null;
                if (Files.isRegularFile(metaPath)) {
                    try {
                        meta = readMetaFile(metaPath);
                    } catch (Exception e) {
                        log.warn("分片会话元数据损坏，重建: owner={}, uploadId={}, err={}", ownerId, uploadId, e.getMessage());
                    }
                }
                boolean reusable = meta != null
                        && meta.ownerId() == ownerId
                        && uploadId.equals(meta.uploadId())
                        && meta.totalSize() == totalSize
                        && meta.chunkSize() == chunkSize
                        && meta.totalChunks() == totalChunks;
                if (meta != null && !reusable) {
                    // 同一 MD5 但大小/分片配置对不上：旧目录作废重建（正常不会发生，防脏状态）
                    log.warn("分片会话参数不一致，清理重建: owner={}, uploadId={}, oldSize={}, newSize={}",
                            ownerId, uploadId, meta.totalSize(), totalSize);
                    deleteDirQuietly(dir);
                    stateStore.clear(ownerId, uploadId);
                    meta = null;
                }
                if (meta == null) {
                    if (Files.exists(dir)) {
                        deleteDirQuietly(dir);
                    }
                    Files.createDirectories(dir);
                    meta = new UploadMeta(uploadId, ownerId, fileName, totalSize, totalChunks, chunkSize, System.currentTimeMillis());
                    writeMeta(meta);
                    log.info("分片会话初始化: owner={}, uploadId={}, name={}, size={}, chunks={}",
                            ownerId, uploadId, fileName, totalSize, totalChunks);
                }
                List<Integer> uploaded = listUploaded(meta);
                if (!uploaded.isEmpty()) {
                    log.info("分片会话续传: owner={}, uploadId={}, name={}, uploaded={}/{}",
                            ownerId, uploadId, meta.fileName(), uploaded.size(), totalChunks);
                }
                return stateMap(meta, uploaded);
            } catch (IOException e) {
                log.error("初始化分片上传失败 owner={}, uploadId={}", ownerId, uploadId, e);
                throw new IllegalStateException("初始化上传会话失败，请稍后重试");
            } finally {
                locks.remove(lockKey(ownerId, uploadId), lock);
            }
        }
    }

    /** 查询一个上传会话的当前进度（刷新页面/换浏览器后可据此续传）。 */
    public Map<String, Object> getStatus(String rawUploadId, Long ownerId) {
        String uploadId = normalizeUploadId(rawUploadId);
        UploadMeta meta = readMetaOrThrow(ownerId, uploadId);
        return stateMap(meta, listUploaded(meta));
    }

    /**
     * 上传一个分片。幂等：已存在且大小正确的分片直接返回成功；
     * 先写临时文件再原子改名，避免半截分片被当成已上传。
     */
    public Map<String, Object> uploadChunk(String rawUploadId, int index, MultipartFile file, Long ownerId) {
        String uploadId = normalizeUploadId(rawUploadId);
        UploadMeta meta = readMetaOrThrow(ownerId, uploadId);
        if (index < 0 || index >= meta.totalChunks()) {
            throw new IllegalArgumentException("chunkIndex 越界: " + index + "（总分片 " + meta.totalChunks() + "）");
        }
        long expectedSize = expectedChunkSize(meta, index);
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("分片内容为空");
        }
        if (file.getSize() != expectedSize) {
            throw new IllegalArgumentException("分片大小不正确：期望 " + expectedSize + " 字节，实际 " + file.getSize() + " 字节");
        }
        Path dir = uploadDir(ownerId, uploadId);
        Path part = dir.resolve(index + ".part");
        try {
            if (!Files.isDirectory(dir)) {
                throw new NotFoundException("上传会话不存在或已过期，请重新上传");
            }
            // 幂等：磁盘已有大小正确的分片 → 补一下 Redis 位图直接返回（PaiSmart 同一思路）
            if (Files.isRegularFile(part) && Files.size(part) == expectedSize) {
                stateStore.markUploaded(ownerId, uploadId, index, ttl());
                touchMeta(dir);
                return stateMap(meta, listUploaded(meta));
            }
            Path tmp = Files.createTempFile(dir, "chunk-" + index + "-", ".tmp");
            try {
                try (InputStream in = file.getInputStream()) {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                }
                if (Files.size(tmp) != expectedSize) {
                    throw new IOException("临时分片大小异常");
                }
                try {
                    Files.move(tmp, part, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, part, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            stateStore.markUploaded(ownerId, uploadId, index, ttl());
            touchMeta(dir);
            log.debug("分片上传成功 owner={}, uploadId={}, index={}/{}, bytes={}",
                    ownerId, uploadId, index + 1, meta.totalChunks(), expectedSize);
            return stateMap(meta, listUploaded(meta));
        } catch (NotFoundException e) {
            throw e;
        } catch (IOException e) {
            log.error("保存分片失败 owner={}, uploadId={}, index={}", ownerId, uploadId, index, e);
            throw new IllegalStateException("保存分片失败，请稍后重试");
        }
    }

    /**
     * 合并所有分片并入库。
     * 校验顺序：分片数量 → 每片大小 → 整文件 MD5 → 入库；入库成功后清理分片与会话。
     */
    public Map<String, Object> mergeUpload(String rawUploadId, MergeRequest req, Long ownerId) {
        String uploadId = normalizeUploadId(rawUploadId);
        MergeRequest safeReq = req == null ? new MergeRequest(null, null, null) : req;
        Object lock = lockFor(ownerId, uploadId);
        synchronized (lock) {
            try {
                UploadMeta meta = readMetaOrThrow(ownerId, uploadId);
                List<Integer> uploaded = listUploaded(meta);
                if (uploaded.size() < meta.totalChunks()) {
                    throw new IllegalArgumentException("还有 " + (meta.totalChunks() - uploaded.size()) + " 个分片未上传，无法合并");
                }
                Long courseId = safeReq.courseId();
                Long folderId = safeReq.folderId();
                if (courseId != null && !authzService.isCourseMember(courseId, ownerId)) {
                    throw new CurrentUser.ForbiddenException("不是该课程成员，无权限上传资料");
                }
                DocumentEntity.Scope scope = resolveScope(courseId, safeReq.scope());

                Path dir = uploadDir(ownerId, uploadId);
                Path merged = dir.resolve("merged-" + UUID.randomUUID() + ".tmp");
                long contentBytes = 0;
                String actualMd5;
                try {
                    MessageDigest md5 = MessageDigest.getInstance("MD5");
                    try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(merged), COPY_BUFFER)) {
                        byte[] buf = new byte[COPY_BUFFER];
                        for (int i = 0; i < meta.totalChunks(); i++) {
                            Path part = dir.resolve(i + ".part");
                            if (!Files.isRegularFile(part) || Files.size(part) != expectedChunkSize(meta, i)) {
                                throw new IllegalArgumentException("分片 " + i + " 缺失或大小不正确，请重新上传该分片");
                            }
                            try (InputStream in = Files.newInputStream(part)) {
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    out.write(buf, 0, n);
                                    md5.update(buf, 0, n);
                                    contentBytes += n;
                                }
                            }
                        }
                    }
                    actualMd5 = HexFormat.of().formatHex(md5.digest());
                } catch (IOException | NoSuchAlgorithmException e) {
                    deleteFileQuietly(merged);
                    log.error("合并分片失败 owner={}, uploadId={}", ownerId, uploadId, e);
                    throw new IllegalStateException("合并分片失败，请稍后重试");
                } catch (IllegalArgumentException e) {
                    deleteFileQuietly(merged);
                    throw e;
                }

                if (contentBytes != meta.totalSize()) {
                    deleteFileQuietly(merged);
                    throw new IllegalArgumentException("分片总大小与文件大小不一致，无法合并");
                }
                if (!actualMd5.equalsIgnoreCase(uploadId)) {
                    // 分片内容与声明的文件 MD5 不符：清空会话，让客户端重新传，避免反复用坏分片合并
                    deleteFileQuietly(merged);
                    deleteDirQuietly(dir);
                    stateStore.clear(ownerId, uploadId);
                    log.warn("合并完整性校验失败，已清空会话 owner={}, uploadId={}, actualMd5={}", ownerId, uploadId, actualMd5);
                    throw new IllegalArgumentException("文件完整性校验失败（MD5 不一致），已清空分片，请重新上传");
                }

                long started = System.currentTimeMillis();
                DocumentIngestService.IngestResult result;
                try (InputStream in = Files.newInputStream(merged)) {
                    result = ingestService.ingest(in, meta.fileName(), ownerId, courseId, folderId, scope, uploadId);
                } catch (Exception e) {
                    deleteFileQuietly(merged);
                    log.error("分片合并后入库失败 owner={}, uploadId={}, name={}", ownerId, uploadId, meta.fileName(), e);
                    throw new IllegalStateException("入库失败: " + rootMessage(e));
                }
                long elapsed = System.currentTimeMillis() - started;
                // 合并后的原文件已由 ingestService 复制进正式目录，临时分片可以清理
                deleteFileQuietly(merged);
                deleteDirQuietly(dir);
                stateStore.clear(ownerId, uploadId);
                vectorizeJob.vectorizeAsync(result.documentId());
                log.info("分片合并成功并入库 owner={}, uploadId={}, name={}, docId={}, chunks={}, chunksDisk={}, elapsedMs={}",
                        ownerId, uploadId, meta.fileName(), result.documentId(), result.chunkCount(), meta.totalChunks(), elapsed);

                Map<String, Object> data = new LinkedHashMap<>();
                data.put("documentId", result.documentId());
                data.put("fileName", meta.fileName());
                data.put("format", result.format());
                data.put("pageCount", result.pageCount());
                data.put("chunkCount", result.chunkCount());
                data.put("vectorStatus", "PENDING");
                data.put("elapsedMs", elapsed);
                data.put("scope", scope.name());
                data.put("uploadedChunks", meta.totalChunks());
                return data;
            } finally {
                locks.remove(lockKey(ownerId, uploadId), lock);
            }
        }
    }

    /** 取消一次上传，清理临时分片与 Redis 位图（幂等）。 */
    public Map<String, Object> cancelUpload(String rawUploadId, Long ownerId) {
        String uploadId = normalizeUploadId(rawUploadId);
        Object lock = lockFor(ownerId, uploadId);
        synchronized (lock) {
            try {
                deleteDirQuietly(uploadDir(ownerId, uploadId));
                stateStore.clear(ownerId, uploadId);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("uploadId", uploadId);
                data.put("canceled", true);
                log.info("取消分片上传 owner={}, uploadId={}", ownerId, uploadId);
                return data;
            } finally {
                locks.remove(lockKey(ownerId, uploadId), lock);
            }
        }
    }

    /** 每小时清理一次超过 TTL 仍未完成的上传，避免长期占用本地卷与 Redis 内存。 */
    @Scheduled(fixedDelay = 3_600_000L, initialDelay = 600_000L)
    public void cleanupExpiredUploads() {
        if (!Files.isDirectory(chunksRoot)) {
            return;
        }
        long cutoff = System.currentTimeMillis() - Duration.ofHours(ttlHours).toMillis();
        int removed = 0;
        try (var owners = Files.list(chunksRoot)) {
            for (Path ownerDir : owners.toList()) {
                if (!Files.isDirectory(ownerDir)) {
                    continue;
                }
                String ownerName = ownerDir.getFileName().toString();
                long ownerId;
                try {
                    ownerId = Long.parseLong(ownerName);
                } catch (NumberFormatException e) {
                    continue;
                }
                try (var sessions = Files.list(ownerDir)) {
                    for (Path sessionDir : sessions.toList()) {
                        if (!Files.isDirectory(sessionDir)) {
                            continue;
                        }
                        Path metaFile = sessionDir.resolve("meta.json");
                        long lastActive = Files.isRegularFile(metaFile)
                                ? Files.getLastModifiedTime(metaFile).toMillis()
                                : Files.getLastModifiedTime(sessionDir).toMillis();
                        if (lastActive < cutoff) {
                            String uploadId = sessionDir.getFileName().toString();
                            deleteDirQuietly(sessionDir);
                            stateStore.clear(ownerId, uploadId);
                            removed++;
                        }
                    }
                } catch (IOException e) {
                    log.debug("扫描分片目录失败 {}: {}", ownerDir, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.debug("清理过期分片失败: {}", e.getMessage());
        }
        if (removed > 0) {
            log.info("已清理 {} 个过期分片上传会话（TTL={}h）", removed, ttlHours);
        }
    }

    // ---------------- 内部工具 ----------------

    private static String normalizeUploadId(String raw) {
        if (raw == null || !MD5_PATTERN.matcher(raw.trim()).matches()) {
            throw new IllegalArgumentException("uploadId 必须是 32 位十六进制文件 MD5");
        }
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeFileName(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException("fileName 不能为空");
        }
        String name = raw.trim();
        if (name.length() > 255) {
            throw new IllegalArgumentException("fileName 过长");
        }
        return name;
    }

    private Path uploadDir(long ownerId, String uploadId) {
        return chunksRoot.resolve(String.valueOf(ownerId)).resolve(uploadId);
    }

    private Path metaPath(long ownerId, String uploadId) {
        return uploadDir(ownerId, uploadId).resolve("meta.json");
    }

    private UploadMeta readMetaFile(Path metaPath) throws IOException {
        return objectMapper.readValue(metaPath.toFile(), UploadMeta.class);
    }

    private UploadMeta readMetaOrThrow(Long ownerId, String uploadId) {
        Path path = metaPath(ownerId, uploadId);
        if (!Files.isRegularFile(path)) {
            throw new NotFoundException("上传会话不存在或已过期，请重新上传");
        }
        try {
            UploadMeta meta = readMetaFile(path);
            if (meta.ownerId() != ownerId || !uploadId.equals(meta.uploadId())) {
                throw new NotFoundException("上传会话不存在或已过期，请重新上传");
            }
            return meta;
        } catch (NotFoundException e) {
            throw e;
        } catch (IOException e) {
            log.warn("读取分片会话元数据失败 owner={}, uploadId={}: {}", ownerId, uploadId, e.getMessage());
            throw new NotFoundException("上传会话已损坏或过期，请重新上传");
        }
    }

    private void writeMeta(UploadMeta meta) throws IOException {
        Path dir = uploadDir(meta.ownerId(), meta.uploadId());
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "meta-", ".tmp");
        try {
            objectMapper.writeValue(tmp.toFile(), meta);
            Path target = dir.resolve("meta.json");
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void touchMeta(Path dir) {
        Path meta = dir.resolve("meta.json");
        if (Files.isRegularFile(meta)) {
            try {
                Files.setLastModifiedTime(meta, FileTime.from(Instant.now()));
            } catch (IOException ignored) {
                // 心跳只影响过期清理，失败不影响上传
            }
        }
    }

    private long expectedChunkSize(UploadMeta meta, int index) {
        long start = (long) index * meta.chunkSize();
        long remain = meta.totalSize() - start;
        return Math.min(meta.chunkSize(), remain);
    }

    /** 以磁盘为准扫描已上传且大小正确的分片；Redis 位图只作快路径与回填对象。 */
    private List<Integer> listUploaded(UploadMeta meta) {
        Path dir = uploadDir(meta.ownerId(), meta.uploadId());
        Set<Integer> disk = new LinkedHashSet<>();
        for (int i = 0; i < meta.totalChunks(); i++) {
            Path part = dir.resolve(i + ".part");
            try {
                if (Files.isRegularFile(part) && Files.size(part) == expectedChunkSize(meta, i)) {
                    disk.add(i);
                }
            } catch (IOException ignored) {
                // 读大小失败按未上传处理
            }
        }
        Set<Integer> cached = stateStore.uploadedChunks(meta.ownerId(), meta.uploadId(), meta.totalChunks());
        if (cached != null && !cached.isEmpty()) {
            if (cached.equals(disk)) {
                return new ArrayList<>(disk);
            }
            // Redis 位图与磁盘不一致（Redis 丢 key / 残留旧位）：清掉重刷，磁盘为准
            stateStore.clear(meta.ownerId(), meta.uploadId());
            backfillState(meta, disk);
            return new ArrayList<>(disk);
        }
        if (!disk.isEmpty()) {
            backfillState(meta, disk);
        }
        return new ArrayList<>(disk);
    }

    private void backfillState(UploadMeta meta, Set<Integer> disk) {
        for (Integer idx : disk) {
            if (!stateStore.markUploaded(meta.ownerId(), meta.uploadId(), idx, ttl())) {
                break; // Redis 不可用：不反复尝试，磁盘扫描仍可正常续传
            }
        }
    }

    private Map<String, Object> stateMap(UploadMeta meta, List<Integer> uploaded) {
        long uploadedBytes = 0;
        for (Integer idx : uploaded) {
            uploadedBytes += expectedChunkSize(meta, idx);
        }
        double progress = meta.totalSize() > 0
                ? Math.round(uploadedBytes * 1000.0 / meta.totalSize()) / 10.0
                : 0.0;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("uploadId", meta.uploadId());
        data.put("fileName", meta.fileName());
        data.put("totalSize", meta.totalSize());
        data.put("chunkSize", meta.chunkSize());
        data.put("totalChunks", meta.totalChunks());
        data.put("uploadedChunks", uploaded);
        data.put("uploadedCount", uploaded.size());
        data.put("uploadedBytes", uploadedBytes);
        data.put("progress", progress);
        return data;
    }

    private static DocumentEntity.Scope resolveScope(Long courseId, String rawScope) {
        if (courseId == null) {
            return DocumentEntity.Scope.PERSONAL;
        }
        if (rawScope == null || rawScope.isBlank()) {
            return DocumentEntity.Scope.COURSE;
        }
        try {
            return DocumentEntity.Scope.valueOf(rawScope.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return DocumentEntity.Scope.COURSE;
        }
    }

    private Duration ttl() {
        return Duration.ofHours(ttlHours);
    }

    private Object lockFor(long ownerId, String uploadId) {
        return locks.computeIfAbsent(lockKey(ownerId, uploadId), ignored -> new Object());
    }

    private static String lockKey(long ownerId, String uploadId) {
        return ownerId + ":" + uploadId;
    }

    private static void deleteDirQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 清理失败不影响主流程
                }
            });
        } catch (IOException ignored) {
            // 清理失败不影响主流程
        }
    }

    private static void deleteFileQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 清理临时文件失败不影响主流程
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.0f MB", bytes / (1024.0 * 1024.0));
        }
        return bytes + " B";
    }
}
