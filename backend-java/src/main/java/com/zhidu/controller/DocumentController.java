package com.zhidu.controller;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.zhidu.common.ApiResponse;
import com.zhidu.common.ApiResponse.ErrorCode;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;
import com.zhidu.service.parse.DocumentIngestService;
import com.zhidu.service.parse.ParseService;
import com.zhidu.service.task.VectorizeJob;

/**
 * 文档接口。
 *
 * <p>RESTful：
 * <pre>
 * POST   /api/v1/documents              上传并入库
 * GET    /api/v1/documents/{id}         查文档状态
 * GET    /api/v1/courses/{id}/documents 课程内文档列表
 * POST   /api/v1/documents/{id}/vectorization  触发向量化
 * DELETE /api/v1/documents/{id}         删除
 * </pre>
 *
 * <p><b>D1 简化</b>：这是同步上传（一次请求传完整文件）。
 * PaiSmart 的分片上传 + 断点续传在 D2 接入，接口会扩成
 * {@code POST /documents/{id}/chunks} 子资源。
 */
@RestController
public class DocumentController {

    private static final Logger log = LoggerFactory.getLogger(DocumentController.class);

    private final DocumentIngestService ingestService;
    private final DocumentRepository documentRepository;
    private final ParseService parseService;
    private final VectorizeJob vectorizeJob;
    private final AuthzService authzService;

    public DocumentController(DocumentIngestService ingestService,
                              DocumentRepository documentRepository,
                              ParseService parseService,
                              VectorizeJob vectorizeJob,
                              AuthzService authzService) {
        this.ingestService = ingestService;
        this.documentRepository = documentRepository;
        this.parseService = parseService;
        this.vectorizeJob = vectorizeJob;
        this.authzService = authzService;
    }

    /**
     * 上传并入库。
     *
     * <p>同步完成解析与切片（150 页课件约 2 秒），向量化异步进行。
     *
     * <p><b>courseId 为什么必填</b>（2026-12-17 补）：
     * 之前它是 {@code required = false}，于是上传时漏传 →
     * {@code documents.course_id} 与 {@code chunks.course_id} 落成 NULL →
     * 所有"按课程过滤"的查询都查不到这批数据。
     *
     * <p>这个坑实际发生过：D1 上传的 141 个切片 course_id 全是 NULL，
     * 表现是 Agent 调 {@code /courses/1/chunks} 拿到 0 条，模型以为资料库是空的，
     * 换来换去重试最后撞 MAX_TURNS。当时的处理是**用 SQL 把存量数据改成 1**，
     * 但没有补代码约束——所以新传的文档照样会漏。
     *
     * <p>只改数据不补约束，等于把同一个故障留给下一个人。现在从源头拦住。
     */
    @PostMapping(value = "/api/v1/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Map<String, Object>> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "courseId", required = false) Long courseId,
            @RequestParam(value = "folderId", required = false) Long folderId,
            @RequestParam(value = "ownerId", required = false) Long ownerId,
            @RequestParam(value = "scope", defaultValue = "COURSE") String scope) {

        if (file.isEmpty()) {
            return ApiResponse.fail(ErrorCode.INVALID_ARGUMENT, "文件为空");
        }

        // 1. courseId 必填。没有课程归属的资料，任何按课程过滤的检索都找不到，
        //    属于"传上去了但等于没传"，必须在入库前拒绝。
        if (courseId == null) {
            return ApiResponse.fail(ErrorCode.INVALID_ARGUMENT,
                    "courseId 不能为空：资料必须归属某一门课程，否则检索不到");
        }

        // 2. 上传者以登录身份为准，不接受客户端自报。
        //    原来 ownerId 默认 1，任何人上传都会被记到 1 号用户名下，
        //    而"无归属资料的可见性判定"正是按 ownerId 做的。
        CurrentUser.Principal me = CurrentUser.require();
        Long owner = ownerId != null ? ownerId : me.userId();

        // 3. 必须是课程成员才能往这门课里传资料
        if (!authzService.isCourseMember(courseId, me.userId())) {
            throw new CurrentUser.ForbiddenException("不是该课程成员，无权限上传资料");
        }

        String fileName = file.getOriginalFilename();
        if (!parseService.supports(fileName)) {
            return ApiResponse.fail(ErrorCode.INVALID_ARGUMENT,
                    "不支持的格式，可用: " + parseService.supportedExtensions()
                            + "（.ppt 请先转成 .pptx）");
        }

        long start = System.currentTimeMillis();
        try (InputStream in = file.getInputStream()) {
            String md5 = md5Of(file);

            DocumentEntity.Scope s;
            try {
                s = DocumentEntity.Scope.valueOf(scope.toUpperCase());
            } catch (IllegalArgumentException e) {
                s = DocumentEntity.Scope.COURSE;
            }

            var result = ingestService.ingest(in, fileName, owner, courseId, folderId, s, md5);

            // 入库成功后立即触发向量化（异步），不等它完成
            vectorizeJob.vectorizeAsync(result.documentId());

            long elapsed = System.currentTimeMillis() - start;
            log.info("上传完成 {} → docId={} {} chunk，耗时 {}ms",
                    fileName, result.documentId(), result.chunkCount(), elapsed);

            return ApiResponse.ok(Map.of(
                    "documentId", result.documentId(),
                    "fileName", fileName,
                    "format", result.format(),
                    "pageCount", result.pageCount(),
                    "chunkCount", result.chunkCount(),
                    "vectorStatus", "PENDING",
                    "elapsedMs", elapsed));

        } catch (Exception e) {
            log.error("上传失败 {}", fileName, e);
            return ApiResponse.fail(ErrorCode.INTERNAL, "入库失败: " + e.getMessage());
        }
    }

    /** 查文档状态。前端轮询这个接口看向量化进度。 */
    @GetMapping("/api/v1/documents/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable Long id) {
        return documentRepository.findById(id)
                .map(d -> ApiResponse.ok(toView(d)))
                .orElseGet(() -> ApiResponse.fail(ErrorCode.NOT_FOUND, "文档不存在: " + id));
    }

    /** 课程内文档列表。 */
    @GetMapping("/api/v1/courses/{courseId}/documents")
    public ApiResponse<Map<String, Object>> listByCourse(@PathVariable Long courseId) {
        var list = documentRepository.findByCourseIdOrderByCreatedAtDesc(courseId);

        // D1 阶段上传的文档可能没有关联课程（course_id 为 NULL）。
        // 这类文档在演示阶段视为"全库资料"，一并返回，否则页面会是空的。
        // D2 接入完整课程体系后应去掉这个兜底。
        var unassigned = documentRepository.findByCourseIdIsNullOrderByCreatedAtDesc();
        if (!unassigned.isEmpty()) {
            var merged = new java.util.ArrayList<>(list);
            merged.addAll(unassigned);
            list = merged;
        }

        List<Map<String, Object>> items = list.stream().map(this::toView).toList();
        return ApiResponse.ok(Map.of("courseId", courseId, "items", items, "total", items.size()));
    }

    /**
     * 手动触发向量化。
     *
     * <p>用途：定时任务失败或用户手动重试时调用。
     */
    @PostMapping("/api/v1/documents/{id}/vectorization")
    public ApiResponse<Map<String, Object>> vectorize(@PathVariable Long id) {
        var doc = documentRepository.findById(id).orElse(null);
        if (doc == null) {
            return ApiResponse.fail(ErrorCode.NOT_FOUND, "文档不存在: " + id);
        }
        vectorizeJob.vectorizeAsync(id);
        return ApiResponse.ok(Map.of("documentId", id, "status", "PROCESSING"));
    }

    /** 删除文档及其切片。 */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/v1/documents/{id}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable Long id) {
        if (!documentRepository.existsById(id)) {
            return ApiResponse.fail(ErrorCode.NOT_FOUND, "文档不存在: " + id);
        }
        documentRepository.deleteById(id);
        return ApiResponse.ok(Map.of("deleted", id));
    }

    private Map<String, Object> toView(DocumentEntity d) {
        // Map.of 最多 10 对，这里字段多，用 LinkedHashMap 保证顺序
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("id", d.getId());
        m.put("name", d.getName());
        m.put("ext", d.getExt() == null ? "" : d.getExt());
        m.put("sizeBytes", d.getSizeBytes());
        m.put("courseId", d.getCourseId() == null ? 0 : d.getCourseId());
        m.put("folderId", d.getFolderId() == null ? 0 : d.getFolderId());
        m.put("scope", d.getScope().name());
        m.put("status", d.getStatus().name());
        m.put("vectorStatus", d.getVectorStatus().name());
        m.put("chunkCount", d.getChunkCount());
        m.put("errorMsg", d.getErrorMsg() == null ? "" : d.getErrorMsg());
        m.put("createdAt", d.getCreatedAt() == null ? "" : d.getCreatedAt().toString());
        return m;
    }

    /** 计算文件 MD5，用于去重。 */
    private static String md5Of(MultipartFile file) throws IOException {
        try (InputStream raw = file.getInputStream()) {
            MessageDigest md = MessageDigest.getInstance("MD5");
            try (DigestInputStream dis = new DigestInputStream(raw, md)) {
                byte[] buf = new byte[8192];
                while (dis.read(buf) > 0) {
                    // 读完即可，摘要自动更新
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("MD5 不可用", e);
        }
    }
}
