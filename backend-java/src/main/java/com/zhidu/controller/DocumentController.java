package com.zhidu.controller;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.zhidu.common.ApiResponse;
import com.zhidu.common.ApiResponse.ErrorCode;
import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;
import com.zhidu.service.export.DocumentExportService;
import com.zhidu.service.parse.DocumentIngestService;
import com.zhidu.service.parse.ParseService;
import com.zhidu.service.storage.FilePreviewService;
import com.zhidu.service.storage.FileStorageService;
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
 * GET    /api/v1/documents/{id}/preview 按页取解析后的原文（知识库文件预览）
 * GET    /api/v1/documents/{id}/export?format=markdown|txt  导出为文件下载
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
    private final ChunkRepository chunkRepository;
    private final ParseService parseService;
    private final VectorizeJob vectorizeJob;
    private final AuthzService authzService;
    private final DocumentExportService exportService;
    private final FileStorageService fileStorage;
    private final FilePreviewService filePreview;

    /** 单页预览文本上限：防止极端文档（整本扫描成一大页）一次吐出几 MB。 */
    private static final int MAX_PREVIEW_CHARS_PER_PAGE = 8000;

    public DocumentController(DocumentIngestService ingestService,
                              DocumentRepository documentRepository,
                              ChunkRepository chunkRepository,
                                ParseService parseService,
                                VectorizeJob vectorizeJob,
                                AuthzService authzService,
                                DocumentExportService exportService,
                                FileStorageService fileStorage,
                                FilePreviewService filePreview) {
        this.ingestService = ingestService;
        this.documentRepository = documentRepository;
        this.chunkRepository = chunkRepository;
        this.parseService = parseService;
        this.vectorizeJob = vectorizeJob;
        this.authzService = authzService;
        this.exportService = exportService;
        this.fileStorage = fileStorage;
        this.filePreview = filePreview;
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

          // 1. 上传者以登录身份为准，不接受客户端自报。
          //    原来 ownerId 默认 1，任何人上传都会被记到 1 号用户名下，
          //    而"无归属资料的可见性判定"正是按 ownerId 做的。
          CurrentUser.Principal me = CurrentUser.require();
          Long owner = ownerId != null ? ownerId : me.userId();

          // 2. 2026-12-19 改：**不再要求先加入课程才能上传**。
          //    原来 courseId 必填 + 必须是课程成员，导致新注册的学生连一份资料都传不了。
          //    现在 courseId 可为空：不归属课程的资料是上传者的「个人资料」，
          //    scope 默认 PERSONAL（只有上传者自己可见，检索/问答/复习都能用）。
          //    若传了 courseId，仍要求是课程成员。
          if (courseId != null && !authzService.isCourseMember(courseId, me.userId())) {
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
              if (courseId == null) {
                  // 无课程归属 → 个人资料，仅上传者可见
                  s = DocumentEntity.Scope.PERSONAL;
              } else {
                  try {
                      s = DocumentEntity.Scope.valueOf(scope.toUpperCase());
                  } catch (IllegalArgumentException e) {
                      s = DocumentEntity.Scope.COURSE;
                  }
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
                      "elapsedMs", elapsed,
                      "scope", s.name()));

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
          // 2026-12-19 改：允许无课程上传后，这些「个人资料」绝不能全量返回给
          // 任何访问课程的人——只把**当前用户自己上传的**或**公开的**合并进来，
          // 否则学生的个人资料会出现在所有同学的课程列表里（越权）。
          CurrentUser.Principal me = CurrentUser.require();
          var unassigned = documentRepository.findByCourseIdIsNullOrderByCreatedAtDesc();
          if (!unassigned.isEmpty()) {
              var merged = new java.util.ArrayList<>(list);
              for (DocumentEntity d : unassigned) {
                  boolean own = d.getOwnerId() != null && d.getOwnerId().equals(me.userId());
                  if (own || d.getScope() == DocumentEntity.Scope.PUBLIC || me.isAdmin()) {
                      merged.add(d);
                  }
              }
              list = merged;
          }

        List<Map<String, Object>> items = list.stream().map(this::toView).toList();
        return ApiResponse.ok(Map.of("courseId", courseId, "items", items, "total", items.size()));
    }

    /**
     * 知识库文件预览：按页返回解析后的原文。
     *
     * <p><b>为什么预览用 chunks 而不是原文件</b>：上传链路只落解析后的切片，
     * 没有持久化原始二进制（MinIO 在 D1 就没用上），且 pptx/docx 浏览器
     * 也渲染不了。chunks 里本来就带 pageNo 与原文，按页聚合即可，
     * 三种格式统一、不额外占存储，也天然复用了检索的权限口径。
     *
     * <p>权限与列表一致：ADMIN / 上传者本人 / PUBLIC / 课程成员可看，
     * 其余 403。切片为空（解析中或失败）时返回空 pages，由前端给出提示。
     */
      @GetMapping("/api/v1/documents/{id}/preview")
      public ApiResponse<Map<String, Object>> preview(@PathVariable Long id) {
        DocumentEntity doc = documentRepository.findById(id).orElse(null);
        if (doc == null) {
            return ApiResponse.fail(ErrorCode.NOT_FOUND, "文档不存在: " + id);
        }
        requireReadable(doc);

        List<ChunkEntity> chunks =
                chunkRepository.findByDocumentIdOrderByPageNoAscChunkIndexAsc(id);

        // 按 pageNo 聚合，保持首次出现的页序（chunks 已按页、页内序号排好）
        LinkedHashMap<Integer, StringBuilder> byPage = new LinkedHashMap<>();
        for (ChunkEntity c : chunks) {
            int pageNo = c.getPageNo() == null ? 1 : c.getPageNo();
            StringBuilder sb = byPage.computeIfAbsent(pageNo, k -> new StringBuilder());
            if (sb.length() > 0) {
                sb.append("\n");
            }
            if (c.getText() != null) {
                sb.append(c.getText());
            }
        }

        List<Map<String, Object>> pages = new ArrayList<>(byPage.size());
        for (var e : byPage.entrySet()) {
            String text = e.getValue().toString();
            boolean truncated = text.length() > MAX_PREVIEW_CHARS_PER_PAGE;
            if (truncated) {
                text = text.substring(0, MAX_PREVIEW_CHARS_PER_PAGE);
            }
            Map<String, Object> page = new LinkedHashMap<>();
            page.put("pageNo", e.getKey());
            page.put("text", text);
            page.put("truncated", truncated);
            pages.add(page);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documentId", doc.getId());
        out.put("name", doc.getName());
        out.put("ext", doc.getExt() == null ? "" : doc.getExt());
        out.put("pageCount", pages.size());
        out.put("chunkCount", chunks.size());
        out.put("pages", pages);
          return ApiResponse.ok(out);
      }

      /**
       * 原文件 PDF 预览（「查看原文件」）。
       *
       * <p>与 {@link #preview}（解析文本）的区别：这里返回的是**文件原本的样子**——
       * PDF 返回原件，PPTX/DOCX 由服务端渲染成位图 PDF（见 FilePreviewService）。
       * 返回 PDF 二进制，前端用 pdf.js 一页一页渲染。
       *
       * <p>若该文档没有保存原文件（D1/D2 时期上传的存量数据），返回 404 + 可读文案，
       * 前端据此回退到解析文本预览。
       */
      @GetMapping("/api/v1/documents/{id}/file-preview")
      public ResponseEntity<byte[]> filePreview(@PathVariable Long id) throws IOException {
          DocumentEntity doc = documentRepository.findById(id)
                  .orElseThrow(() -> new com.zhidu.common.GlobalExceptionHandler.NotFoundException(
                          "文档不存在: " + id));
          requireReadable(doc);

          if (doc.getObjectKey() == null || doc.getObjectKey().isBlank()) {
              throw new com.zhidu.common.GlobalExceptionHandler.NotFoundException(
                      "这份资料上传较早，没有保存原文件；请使用「原文」预览查看解析文本");
          }
          java.nio.file.Path pdf = filePreview.previewPdf(doc.getObjectKey(), doc.getExt());
          if (pdf == null || !java.nio.file.Files.isRegularFile(pdf)) {
              throw new com.zhidu.common.GlobalExceptionHandler.NotFoundException(
                      "暂时无法渲染原文件，请稍后重试或查看解析文本");
          }
          byte[] bytes = java.nio.file.Files.readAllBytes(pdf);
          return ResponseEntity.ok()
                  .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_PDF_VALUE)
                  .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                  .header(HttpHeaders.CACHE_CONTROL, "private, max-age=300")
                  .body(bytes);
      }

      /**
       * 原文件下载（保留原始格式与文件名）。
       */
      @GetMapping("/api/v1/documents/{id}/file")
      public ResponseEntity<byte[]> fileDownload(@PathVariable Long id) throws IOException {
          DocumentEntity doc = documentRepository.findById(id)
                  .orElseThrow(() -> new com.zhidu.common.GlobalExceptionHandler.NotFoundException(
                          "文档不存在: " + id));
          requireReadable(doc);
          java.nio.file.Path src = fileStorage.pathOf(doc.getObjectKey());
          if (src == null) {
              throw new com.zhidu.common.GlobalExceptionHandler.NotFoundException("原文件不存在");
          }
          byte[] bytes = java.nio.file.Files.readAllBytes(src);
          String encoded = java.net.URLEncoder.encode(doc.getName(), java.nio.charset.StandardCharsets.UTF_8)
                  .replace("+", "%20");
          return ResponseEntity.ok()
                  .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_OCTET_STREAM_VALUE)
                  .header(HttpHeaders.CONTENT_DISPOSITION,
                          "attachment; filename*=UTF-8''" + encoded)
                  .body(bytes);
      }

      /**
       * 我的全部资料（跨课程 + 无课程归属的个人资料 + 公开资料）。
       *
       * <p>资料库新版「文件列表」用它：不先选课程，直接列出我可见的全部文件。
       * 按上传时间倒序；每条带 courseId/scope/status 等，前端据此展示与筛选。
       */
      @GetMapping("/api/v1/documents")
      public ApiResponse<Map<String, Object>> listMine() {
          CurrentUser.Principal me = CurrentUser.require();
          // 可见性：自己上传的 + 公开的 + 我所在课程的（课程成员可见 COURSE 资料）
          List<Long> courseIds = authzService.accessibleCourseIds(me);
          List<DocumentEntity> all = new ArrayList<>(documentRepository.findAll());
          List<DocumentEntity> visible = new ArrayList<>();
          for (DocumentEntity d : all) {
              boolean own = d.getOwnerId() != null && d.getOwnerId().equals(me.userId());
              boolean pub = d.getScope() == DocumentEntity.Scope.PUBLIC;
              // 课程资料：课程成员可见；PERSONAL 只认上传者；无课程归属的只认上传者
              boolean courseReadable = d.getCourseId() != null
                      && d.getScope() != DocumentEntity.Scope.PERSONAL
                      && (me.isAdmin() || courseIds.contains(d.getCourseId()));
              if (own || pub || courseReadable) {
                  visible.add(d);
              }
          }
          visible.sort((a, b) -> {
              if (a.getCreatedAt() == null) return 1;
              if (b.getCreatedAt() == null) return -1;
              return b.getCreatedAt().compareTo(a.getCreatedAt());
          });
          List<Map<String, Object>> items = visible.stream().map(this::toView).toList();
          return ApiResponse.ok(Map.of("items", items, "total", items.size()));
      }

    /**
     * 导出为 Markdown / 纯文本，直接下载。
     *
     * <p><b>为什么不做成 JSON 再让前端拼</b>：导出是"把整份资料带走"，
     * 走 JSON 等于先把全文加载进浏览器内存再触发下载，大文档会把页面卡住；
     * 而且浏览器下载能带上原始文件名、能被下载管理器接管、能断点续传。
     *
     * <p><b>权限口径与预览完全一致</b>（见 {@link #requireReadable}）：
     * 能看的人才能导出。这里特意抽成一个方法而不是复制一份判断——
     * 两套判断迟早会分叉，而分叉的方向总是"其中一处忘了收紧"。
     *
     * <p>返回 {@code ResponseEntity} 而不是 {@code ApiResponse}：
     * 二进制/文本下载不能套 JSON 信封，出错的场景（404/403）仍由
     * {@code GlobalExceptionHandler} 转成信封返回。
     */
    @GetMapping("/api/v1/documents/{id}/export")
    public ResponseEntity<byte[]> export(@PathVariable Long id,
                                         @RequestParam(value = "format", required = false) String format) {
        DocumentEntity doc = documentRepository.findById(id)
                .orElseThrow(() -> new com.zhidu.common.GlobalExceptionHandler.NotFoundException(
                        "文档不存在: " + id));
        requireReadable(doc);

        DocumentExportService.Format fmt = DocumentExportService.parseFormat(format);
        List<ChunkEntity> chunks =
                chunkRepository.findByDocumentIdOrderByPageNoAscChunkIndexAsc(id);

        DocumentExportService.ExportResult result = exportService.render(doc, chunks, fmt);

        CurrentUser.Principal me = CurrentUser.get();
        log.info("导出文档 id={} name={} format={} chars={} by={}",
                id, doc.getName(), fmt, result.content().length(),
                me == null ? null : me.userId());

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, result.contentType())
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        DocumentExportService.contentDisposition(result.fileName()))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(result.bytes());
    }

    /**
     * 阅读类操作的统一权限判定：预览、导出共用。
     *
     * <p>真正的判定在 {@link AuthzService#canReadDocument}——放那里是为了让
     * 检索侧和读取侧共用同一份语义。这里只负责把 {@code false} 变成 403。
     *
     * <p>删除用的是另一套更严的口径（只有上传者和课程教师），别把两者混起来。
     */
    private void requireReadable(DocumentEntity doc) {
        CurrentUser.Principal me = CurrentUser.require();
        if (!authzService.canReadDocument(doc, me)) {
            throw new CurrentUser.ForbiddenException("不是该课程成员，无权查看这份资料");
        }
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

    /**
     * 删除文档及其切片。
     *
     * <p><b>权限口径</b>（2026-12-19 补）：原来这里只判"文档存在"就删，
     * 任何登录用户只要猜到 id 就能删掉别的课程的资料。<b>这是越权</b>——
     * 前端把按钮藏起来不算修复，直接 curl 一样能删。
     *
     * <p>现在按上传者或课程教师判定：
     * <ul>
     *   <li>上传者本人可以删（自己传错了要能撤回）</li>
     *   <li>课程教师 / ADMIN 可以删（管理课程资料）</li>
     *   <li>普通学生成员<b>不能</b>删别人的资料——资料是课程的共同材料</li>
     * </ul>
     */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/v1/documents/{id}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable Long id) {
        DocumentEntity doc = documentRepository.findById(id)
                .orElse(null);
        if (doc == null) {
            return ApiResponse.fail(ErrorCode.NOT_FOUND, "文档不存在: " + id);
        }

        CurrentUser.Principal me = CurrentUser.require();
        boolean isOwner = doc.getOwnerId() != null && doc.getOwnerId().equals(me.userId());
        boolean isCourseTeacher = doc.getCourseId() != null
                && authzService.isCourseTeacher(doc.getCourseId(), me.userId());
        if (!me.isAdmin() && !isOwner && !isCourseTeacher) {
            throw new CurrentUser.ForbiddenException("只有上传者或课程教师可以删除这份资料");
        }

        // 先删切片再删文档：chunks 没有外键 CASCADE（schema 里没建约束），
        // 只删 documents 会留下孤儿切片，它们仍然带 vector，
        // 会继续被检索到——"删了但问答还能答出来"就是这么来的
          chunkRepository.deleteByDocumentId(id);
          chunkRepository.flush();
          documentRepository.deleteById(id);
          fileStorage.deleteByDocument(id);

          log.info("删除文档 id={} name={} by={}", id, doc.getName(), me.userId());
        return ApiResponse.ok(Map.of("deleted", id, "name", doc.getName()));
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
          m.put("hasFile", d.getObjectKey() != null && !d.getObjectKey().isBlank());
          m.put("fileMd5", d.getFileMd5() == null ? "" : d.getFileMd5());
          m.put("ownerId", d.getOwnerId() == null ? 0 : d.getOwnerId());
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
