package com.zhidu.service.parse;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.service.chunk.PageChunker;

/**
 * 文档入库：解析 → 切片 → 落 documents + chunks 两张表。
 *
 * <p><b>这个服务只做落库，不做向量化</b>。向量化是异步的（要调外部 API），
 * 由 {@code VectorizeJob} 单独处理。这样设计的原因：
 * <ul>
 *   <li>上传后用户要立刻看到"已上传、索引中"，不能等向量化完成才返回</li>
 *   <li>向量化失败（API 限流、余额不足）时，文本数据已经安全落库，
 *       可以重试而不必重新上传</li>
 * </ul>
 *
 * <p><b>事务边界</b>：整个入库在一个事务里。如果 chunks 写入失败，
 * documents 状态也要回滚——避免出现"文档显示完成但查不到切片"的脏数据
 * （PaiSmart 有这个问题的反面案例：解析出 0 块仍标记完成）。
 */
@Service
public class DocumentIngestService {

    private static final Logger log = LoggerFactory.getLogger(DocumentIngestService.class);

    private final DocumentRepository documentRepository;
    private final ChunkRepository chunkRepository;
    private final ParseService parseService;
    private final PageChunker pageChunker;

    public DocumentIngestService(DocumentRepository documentRepository,
                                 ChunkRepository chunkRepository,
                                 ParseService parseService,
                                 PageChunker pageChunker) {
        this.documentRepository = documentRepository;
        this.chunkRepository = chunkRepository;
        this.parseService = parseService;
        this.pageChunker = pageChunker;
    }

    /** 入库结果。 */
    public record IngestResult(Long documentId, int pageCount, int chunkCount, String format) {
    }

    /**
     * 完整的入库流程。
     *
     * @param in       文件流（调用方负责关闭）
     * @param fileName 原始文件名
     * @param ownerId  上传者
     * @param courseId 所属课程（可为 null 表示个人库）
     * @param folderId 所属文件夹（可为 null）
     * @param scope    可见性
     * @param fileMd5  文件指纹，用于去重
     */
    @Transactional
    public IngestResult ingest(InputStream in,
                               String fileName,
                               Long ownerId,
                               Long courseId,
                               Long folderId,
                               DocumentEntity.Scope scope,
                               String fileMd5) throws IOException {

        // 0. 去重：同一用户同一文件已有记录则直接复用
        var existing = documentRepository.findByFileMd5AndOwnerId(fileMd5, ownerId);
        if (existing.isPresent()) {
            DocumentEntity doc = existing.get();

            // 去重命中时要**先把课程归属补齐**再决定是否提前返回。
            // 否则会出现：同一个文件先被传进 A 课程，再传进 B 课程时，
            // 直接复用 A 的记录，B 课程里永远看不到这份资料，
            // 而用户明明上传成功了。存量 course_id=NULL 的文档走这条路也会被修正。
            if (courseId != null && !courseId.equals(doc.getCourseId())) {
                log.info("去重命中但课程归属不一致，改为 {} → {}（docId={}）",
                        doc.getCourseId(), courseId, doc.getId());
                doc.setCourseId(courseId);
                doc.setFolderId(folderId);
                doc.setUpdatedAt(LocalDateTime.now());
                documentRepository.save(doc);
                // 切片上的冗余 course_id 也要一起改，否则按课程过滤仍然查不到
                chunkRepository.updateCourseIdByDocumentId(doc.getId(), courseId, folderId);
            }

            long chunkCount = chunkRepository.countByDocumentId(doc.getId());
            if (doc.getStatus() == DocumentEntity.Status.COMPLETED && chunkCount > 0) {
                log.info("文档已存在，跳过入库: id={} name={}", doc.getId(), doc.getName());
                return new IngestResult(doc.getId(), 0, (int) chunkCount, doc.getExt());
            }
            // 存在但不完整，清掉旧切片重来
            log.info("文档存在但未完成，重新入库: id={}", doc.getId());
            chunkRepository.deleteByDocumentId(doc.getId());
            chunkRepository.flush();
            return doIngest(in, doc, fileName, courseId, folderId, scope);
        }

        // 1. 建文档记录（状态 UPLOADING）
        DocumentEntity doc = new DocumentEntity();
        doc.setFileMd5(fileMd5);
        doc.setName(fileName);
        doc.setExt(extensionOf(fileName));
        doc.setOwnerId(ownerId);
        doc.setCourseId(courseId);
        doc.setFolderId(folderId);
        doc.setScope(scope);
        doc.setStatus(DocumentEntity.Status.UPLOADING);
        doc.setVectorStatus(DocumentEntity.VectorStatus.PENDING);
        doc.setCreatedAt(LocalDateTime.now());
        doc.setUpdatedAt(LocalDateTime.now());
        doc = documentRepository.save(doc);

        return doIngest(in, doc, fileName, courseId, folderId, scope);
    }

    private IngestResult doIngest(InputStream in, DocumentEntity doc, String fileName,
                                  Long courseId, Long folderId, DocumentEntity.Scope scope)
            throws IOException {

        // 2. 解析
        doc.setStatus(DocumentEntity.Status.PARSING);
        documentRepository.save(doc);

        ParsedDocument parsed;
        try {
            parsed = parseService.parse(in, fileName);
        } catch (Exception e) {
            log.warn("解析失败 {}: {}", fileName, e.getMessage());
            doc.setStatus(DocumentEntity.Status.FAILED);
            doc.setErrorMsg(truncate("解析失败: " + e.getMessage(), 1000));
            doc.setUpdatedAt(LocalDateTime.now());
            documentRepository.save(doc);
            throw e;
        }

        // 3. 切片
        List<PageChunker.PageChunk> pageChunks = pageChunker.chunk(parsed);
        if (pageChunks.isEmpty()) {
            // 与 PaiSmart 的教训一致：解析出 0 块绝不能标记成功
            doc.setStatus(DocumentEntity.Status.FAILED);
            doc.setErrorMsg("解析成功但未切出任何有效内容（" + parsed.totalChars() + " 字，" +
                    parsed.pageCount() + " 页），可能是扫描件或格式不支持");
            doc.setUpdatedAt(LocalDateTime.now());
            documentRepository.save(doc);
            throw new IOException(doc.getErrorMsg());
        }

        // 4. 落 chunks（保留页码是核心）
        List<ChunkEntity> entities = new ArrayList<>(pageChunks.size());
        for (PageChunker.PageChunk pc : pageChunks) {
            ChunkEntity c = new ChunkEntity();
            c.setDocumentId(doc.getId());
            c.setCourseId(courseId);
            c.setFolderId(folderId);
            c.setChunkIndex(pc.index());
            c.setText(pc.text());
            c.setPageNo(pc.pageNo());
            c.setCreatedAt(LocalDateTime.now());
            entities.add(c);
        }
        chunkRepository.saveAll(entities);

        // 5. 更新文档状态
        doc.setStatus(DocumentEntity.Status.COMPLETED);
        doc.setChunkCount(entities.size());
        doc.setVectorStatus(DocumentEntity.VectorStatus.PENDING);
        doc.setErrorMsg(null);
        doc.setUpdatedAt(LocalDateTime.now());
        documentRepository.save(doc);

        log.info("入库完成: id={} name={} {} 页 → {} chunk",
                doc.getId(), fileName, parsed.pageCount(), entities.size());

        return new IngestResult(doc.getId(), parsed.pageCount(), entities.size(), parsed.format());
    }

    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase();
    }

    private static String truncate(String s, int max) {
        return s == null ? null : (s.length() <= max ? s : s.substring(0, max));
    }
}
