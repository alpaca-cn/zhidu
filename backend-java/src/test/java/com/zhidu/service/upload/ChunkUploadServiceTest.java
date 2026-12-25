package com.zhidu.service.upload;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.BitSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhidu.common.GlobalExceptionHandler;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;
import com.zhidu.service.parse.DocumentIngestService;
import com.zhidu.service.parse.ParseService;
import com.zhidu.service.task.VectorizeJob;

/**
 * 分片上传与断点续传核心测试（不依赖 MySQL / Redis）：
 * 覆盖分片乱序、幂等、Redis 状态丢失后从磁盘恢复、合并 MD5 校验、课程权限、取消清理。
 */
class ChunkUploadServiceTest {

    @TempDir
    Path tempDir;

    private DocumentIngestService ingestService;
    private VectorizeJob vectorizeJob;
    private AuthzService authzService;
    private ParseService parseService;
    private FakeStateStore stateStore;
    private ChunkUploadService service;

    @BeforeEach
    void setUp() {
        ingestService = mock(DocumentIngestService.class);
        vectorizeJob = mock(VectorizeJob.class);
        authzService = mock(AuthzService.class);
        parseService = mock(ParseService.class);
        stateStore = new FakeStateStore();
        when(parseService.supports(anyString())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            return name != null && (name.endsWith(".pptx") || name.endsWith(".pdf") || name.endsWith(".docx"));
        });
        when(parseService.supportedExtensions()).thenReturn(List.of("pptx", "pdf", "docx"));
        when(authzService.isCourseMember(anyLong(), anyLong())).thenReturn(true);
        service = new ChunkUploadService(tempDir.toString(), 5, 1000, 24, new ObjectMapper(),
                ingestService, vectorizeJob, authzService, parseService, stateStore);
    }

    private static String md5(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(data));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static MockMultipartFile part(byte[] data) {
        return new MockMultipartFile("file", "chunk", "application/octet-stream", data);
    }

    private static byte[] slice(byte[] source, int from, int to) {
        byte[] out = new byte[to - from];
        System.arraycopy(source, from, out, 0, out.length);
        return out;
    }

    private void stubIngest(byte[] expected, AtomicReference<byte[]> captured) throws IOException {
        when(ingestService.ingest(any(InputStream.class), anyString(), anyLong(), any(), any(), any(), anyString()))
                .thenAnswer(inv -> {
                    InputStream in = inv.getArgument(0);
                    byte[] bytes = in.readAllBytes();
                    if (captured != null) {
                        captured.set(bytes);
                    }
                    assertArrayEquals(expected, bytes);
                    return new DocumentIngestService.IngestResult(99L, 100, 141, "pptx");
                });
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> uploaded(Map<String, Object> state) {
        return (List<Integer>) state.get("uploadedChunks");
    }

    @Test
    @DisplayName("乱序上传 3 片 → init/status 返回断点 → 合并校验 MD5 → 复用现有入库并清理")
    void roundTripAndResume() throws IOException {
        byte[] content = "hello chunk!".getBytes(StandardCharsets.UTF_8); // 12 bytes → 5 + 5 + 2
        String md5 = md5(content);
        AtomicReference<byte[]> captured = new AtomicReference<>();
        stubIngest(content, captured);

        Map<String, Object> init = service.initUpload(new ChunkUploadService.InitRequest(md5, "课件.pptx", (long) content.length), 7L);
        assertEquals(md5, init.get("uploadId"));
        assertEquals(5, init.get("chunkSize"));
        assertEquals(3, init.get("totalChunks"));
        assertTrue(uploaded(init).isEmpty());
        assertEquals(0.0, init.get("progress"));

        // 先传第 2 片（中间片）和第 3 片（尾片）
        service.uploadChunk(md5, 1, part(slice(content, 5, 10)), 7L);
        Map<String, Object> afterTwo = service.uploadChunk(md5, 2, part(slice(content, 10, 12)), 7L);
        assertEquals(List.of(1, 2), uploaded(afterTwo));
        assertEquals(2, afterTwo.get("uploadedCount"));
        assertEquals(58.3, afterTwo.get("progress")); // 已传 5+2=7 字节 / 12 字节

        // 模拟刷新页面/重新选同一文件：init 返回已上传分片，不需要重传 1、2
        Map<String, Object> resumed = service.initUpload(new ChunkUploadService.InitRequest(md5, "课件.pptx", (long) content.length), 7L);
        assertEquals(List.of(1, 2), uploaded(resumed));
        assertEquals(List.of(1, 2), uploaded(service.getStatus(md5, 7L)));

        // 重复上传第 2 片：幂等成功，不重复写
        stateStore.beforeMark = null;
        service.uploadChunk(md5, 1, part(slice(content, 5, 10)), 7L);
        assertEquals(Set.of(1, 2), stateStore.bitsFor(7L, md5));

        // 补传第 1 片后合并
        Map<String, Object> doneUpload = service.uploadChunk(md5, 0, part(slice(content, 0, 5)), 7L);
        assertEquals(100.0, doneUpload.get("progress"));

        Map<String, Object> result = service.mergeUpload(md5,
                new ChunkUploadService.MergeRequest(10L, 20L, "COURSE"), 7L);
        assertEquals(99L, result.get("documentId"));
        assertEquals("课件.pptx", result.get("fileName"));
        assertEquals(141, result.get("chunkCount"));
        assertEquals("PENDING", result.get("vectorStatus"));
        assertEquals("COURSE", result.get("scope"));
        assertEquals(3, result.get("uploadedChunks"));

        assertArrayEquals(content, captured.get());
        verify(ingestService).ingest(any(InputStream.class), eq("课件.pptx"), eq(7L), eq(10L), eq(20L),
                eq(DocumentEntity.Scope.COURSE), eq(md5));
        verify(vectorizeJob).vectorizeAsync(99L);

        // 合并成功后：临时分片目录和 Redis 位图都已清理，再次查状态是 404 语义
        assertFalse(Files.exists(tempDir.resolve("_uploads").resolve("chunks").resolve("7").resolve(md5)));
        assertTrue(stateStore.bitsFor(7L, md5).isEmpty());
        assertThrows(GlobalExceptionHandler.NotFoundException.class, () -> service.getStatus(md5, 7L));
    }

    @Test
    @DisplayName("Redis 位图丢失（或 Redis 挂了）时，从磁盘分片恢复断点并回填位图")
    void resumeWhenRedisStateLost() throws IOException {
        byte[] content = "abcdefghijklmnopqrstuvwxyz".getBytes(StandardCharsets.UTF_8); // 26 bytes → 6 片
        String md5 = md5(content);
        service.initUpload(new ChunkUploadService.InitRequest(md5, "a.pdf", (long) content.length), 3L);
        // service 用 5 字节一片；test constructor 的 chunkSize=5 会把 26 切成 6 片
        service.uploadChunk(md5, 0, part(slice(content, 0, 5)), 3L);
        service.uploadChunk(md5, 1, part(slice(content, 5, 10)), 3L);
        assertEquals(Set.of(0, 1), stateStore.bitsFor(3L, md5));

        // 模拟 Redis 重启丢 key
        stateStore.clearAll();
        Map<String, Object> status = service.getStatus(md5, 3L);
        assertEquals(List.of(0, 1), uploaded(status));
        assertTrue(stateStore.bitsFor(3L, md5).containsAll(Set.of(0, 1)), "磁盘扫描后应回填 Redis 位图");

        // 模拟脏位图（Redis 说 0 已传但磁盘文件已被删）：以磁盘为准并修复
        stateStore.forceBits(3L, md5, Set.of(0, 1, 4));
        Map<String, Object> repaired = service.initUpload(new ChunkUploadService.InitRequest(md5, "a.pdf", (long) content.length), 3L);
        assertEquals(List.of(0, 1), uploaded(repaired));
        assertEquals(Set.of(0, 1), stateStore.bitsFor(3L, md5));
    }

    @Test
    @DisplayName("分片未传齐不能合并；分片大小不对/越界直接拒绝")
    void validatesChunkArgumentsAndCompleteness() throws IOException {
        byte[] content = "0123456789".getBytes(StandardCharsets.UTF_8); // 5+5
        String md5 = md5(content);
        service.initUpload(new ChunkUploadService.InitRequest(md5, "b.pptx", (long) content.length), 1L);
        service.uploadChunk(md5, 0, part(slice(content, 0, 5)), 1L);

        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> service.mergeUpload(md5, new ChunkUploadService.MergeRequest(null, null, null), 1L));
        assertTrue(missing.getMessage().contains("还有 1 个分片未上传"));
        verify(ingestService, never()).ingest(any(), anyString(), anyLong(), any(), any(), any(), anyString());

        assertThrows(IllegalArgumentException.class, () -> service.uploadChunk(md5, 0, part(new byte[]{1, 2, 3}), 1L));
        assertThrows(IllegalArgumentException.class, () -> service.uploadChunk(md5, 2, part(new byte[]{1}), 1L));
        assertThrows(IllegalArgumentException.class, () -> service.uploadChunk(md5, -1, part(new byte[]{1}), 1L));
        assertThrows(IllegalArgumentException.class, () -> service.uploadChunk(md5, 0, new MockMultipartFile("file", "x", "application/octet-stream", new byte[0]), 1L));
    }

    @Test
    @DisplayName("初始化参数校验：非法 MD5、大小、格式、分片会话归属")
    void validatesInitAndOwnership() {
        assertThrows(IllegalArgumentException.class, () -> service.initUpload(new ChunkUploadService.InitRequest("not-md5", "a.pptx", 10L), 1L));
        assertThrows(IllegalArgumentException.class, () -> service.initUpload(new ChunkUploadService.InitRequest(md5(new byte[]{1}), "a.pptx", 0L), 1L));
        assertThrows(IllegalArgumentException.class, () -> service.initUpload(new ChunkUploadService.InitRequest(md5(new byte[]{1}), "a.pptx", 1001L), 1L));
        assertThrows(IllegalArgumentException.class, () -> service.initUpload(new ChunkUploadService.InitRequest(md5(new byte[]{1}), "a.exe", 10L), 1L));
        assertThrows(IllegalArgumentException.class, () -> service.initUpload(null, 1L));

        String md5 = md5("abc".getBytes(StandardCharsets.UTF_8));
        service.initUpload(new ChunkUploadService.InitRequest(md5, "a.pptx", 3L), 1L);
        // 其他用户拿同一个 uploadId 访问不到（会话按 owner 隔离）
        assertThrows(GlobalExceptionHandler.NotFoundException.class, () -> service.getStatus(md5, 2L));
        assertThrows(GlobalExceptionHandler.NotFoundException.class, () -> service.uploadChunk(md5, 0, part("abc".getBytes()), 2L));
    }

    @Test
    @DisplayName("合并时整文件 MD5 不匹配：拒绝入库、清空坏分片，防止反复用错误文件")
    void rejectsMd5MismatchAndResetsSession() throws IOException {
        byte[] declared = "aaaaaaaaaa".getBytes(StandardCharsets.UTF_8);
        byte[] actual = "bbbbbbbbbb".getBytes(StandardCharsets.UTF_8); // 上传内容与声明 MD5 不一致
        String md5 = md5(declared);
        service.initUpload(new ChunkUploadService.InitRequest(md5, "c.pdf", (long) declared.length), 5L);
        service.uploadChunk(md5, 0, part(slice(actual, 0, 5)), 5L);
        service.uploadChunk(md5, 1, part(slice(actual, 5, 10)), 5L);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.mergeUpload(md5, new ChunkUploadService.MergeRequest(null, null, "PERSONAL"), 5L));
        assertTrue(ex.getMessage().contains("完整性校验失败"));
        verify(ingestService, never()).ingest(any(), anyString(), anyLong(), any(), any(), any(), anyString());
        assertTrue(stateStore.bitsFor(5L, md5).isEmpty());
        assertFalse(Files.exists(tempDir.resolve("_uploads").resolve("chunks").resolve("5").resolve(md5)));
        assertThrows(GlobalExceptionHandler.NotFoundException.class, () -> service.getStatus(md5, 5L));
    }

    @Test
    @DisplayName("非课程成员不能通过分片合并绕过上传权限；个人资料强制 PERSONAL")
    void enforcesCourseMembershipAndScope() throws IOException {
        byte[] content = "01234".getBytes(StandardCharsets.UTF_8);
        String md5a = md5(content);
        when(authzService.isCourseMember(10L, 7L)).thenReturn(false);
        service.initUpload(new ChunkUploadService.InitRequest(md5a, "a.pptx", 5L), 7L);
        service.uploadChunk(md5a, 0, part(content), 7L);
        assertThrows(CurrentUser.ForbiddenException.class,
                () -> service.mergeUpload(md5a, new ChunkUploadService.MergeRequest(10L, null, "COURSE"), 7L));
        verify(ingestService, never()).ingest(any(), anyString(), anyLong(), any(), any(), any(), anyString());

        // 不带 courseId：无论前端传什么 scope，都按个人资料 PERSONAL 入库
        byte[] content2 = "56789".getBytes(StandardCharsets.UTF_8);
        String md5b = md5(content2);
        stubIngest(content2, new AtomicReference<>());
        service.initUpload(new ChunkUploadService.InitRequest(md5b, "b.pdf", 5L), 7L);
        service.uploadChunk(md5b, 0, part(content2), 7L);
        Map<String, Object> res = service.mergeUpload(md5b, new ChunkUploadService.MergeRequest(null, null, "PUBLIC"), 7L);
        assertEquals("PERSONAL", res.get("scope"));
        verify(ingestService).ingest(any(InputStream.class), eq("b.pdf"), eq(7L), eq(null), eq(null),
                eq(DocumentEntity.Scope.PERSONAL), eq(md5b));
    }

    @Test
    @DisplayName("取消上传清理分片目录与位图，且幂等可重复调用")
    void cancelCleansUp() throws IOException {
        byte[] content = "abcdef".getBytes(StandardCharsets.UTF_8);
        String md5 = md5(content);
        service.initUpload(new ChunkUploadService.InitRequest(md5, "d.docx", 6L), 2L);
        service.uploadChunk(md5, 0, part(slice(content, 0, 5)), 2L);
        Map<String, Object> r = service.cancelUpload(md5, 2L);
        assertEquals(true, r.get("canceled"));
        assertFalse(Files.exists(tempDir.resolve("_uploads").resolve("chunks").resolve("2").resolve(md5)));
        assertTrue(stateStore.bitsFor(2L, md5).isEmpty());
        // 幂等：再取消一次不报错
        assertEquals(true, service.cancelUpload(md5, 2L).get("canceled"));
        // 非法 uploadId 拒绝
        assertThrows(IllegalArgumentException.class, () -> service.cancelUpload("../../etc", 2L));
    }

    /** 内存版位图，行为对齐 RedisUploadStateStore；可模拟 Redis 丢失。 */
    static class FakeStateStore implements UploadStateStore {
        final Map<String, Set<Integer>> data = new ConcurrentHashMap<>();
        volatile Runnable beforeMark;
        private static String key(long ownerId, String uploadId) {
            return ownerId + ":" + uploadId;
        }
        synchronized Set<Integer> bitsFor(long ownerId, String uploadId) {
            return new LinkedHashSet<>(data.getOrDefault(key(ownerId, uploadId), Set.of()));
        }
        synchronized void clearAll() {
            data.clear();
        }
        synchronized void forceBits(long ownerId, String uploadId, Set<Integer> bits) {
            data.put(key(ownerId, uploadId), new LinkedHashSet<>(bits));
        }
        @Override
        public synchronized Set<Integer> uploadedChunks(long ownerId, String uploadId, int totalChunks) {
            return new LinkedHashSet<>(data.getOrDefault(key(ownerId, uploadId), Set.of()));
        }
        @Override
        public boolean markUploaded(long ownerId, String uploadId, int chunkIndex, Duration ttl) {
            Runnable hook = beforeMark;
            if (hook != null) {
                hook.run();
            }
            data.computeIfAbsent(key(ownerId, uploadId), k -> new LinkedHashSet<>()).add(chunkIndex);
            return true;
        }
        @Override
        public synchronized boolean clear(long ownerId, String uploadId) {
            data.remove(key(ownerId, uploadId));
            return true;
        }
    }
}
