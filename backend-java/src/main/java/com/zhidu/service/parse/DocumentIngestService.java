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
import com.zhidu.service.storage.FileStorageService;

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
    private final FileStorageService fileStorage;

    public DocumentIngestService(DocumentRepository documentRepository,
                                 ChunkRepository chunkRepository,
                                 ParseService parseService,
                                 PageChunker pageChunker,
                                 FileStorageService fileStorage) {
        this.documentRepository = documentRepository;
        this.chunkRepository = chunkRepository;
        this.parseService = parseService;
        this.pageChunker = pageChunker;
        this.fileStorage = fileStorage;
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
        // 先把原文件字节读进内存并留一份：解析需要流，存原件也需要流，
        // 而调用方给的 InputStream 只能读一次。课件最大 100MB，在 512MB 堆内
        // 属于可接受的临时占用（解析完成后立即释放引用）。
        byte[] original = in.readAllBytes();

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
                // 老数据可能没有存原文件（D1/D2 时期只落切片），补存一次供预览
                boolean dirty = false;
                if (doc.getObjectKey() == null || doc.getObjectKey().isBlank()) {
                    try {
                        String key = fileStorage.save(doc.getId(), fileName,
                                new java.io.ByteArrayInputStream(original));
                        doc.setObjectKey(key);
                        dirty = true;
                    } catch (Exception e) {
                        log.warn("补存原文件失败 docId={}: {}", doc.getId(), e.getMessage());
                    }
                }
                // 老数据的 size_bytes 全是 0（早期 doIngest 没写），重传同一文件时顺手修正
                if ((doc.getSizeBytes() == null || doc.getSizeBytes() == 0)
                        && original != null && original.length > 0) {
                    doc.setSizeBytes((long) original.length);
                    dirty = true;
                }
                if (dirty) {
                    doc.setUpdatedAt(LocalDateTime.now());
                    documentRepository.save(doc);
                }
                log.info("文档已存在，跳过入库: id={} name={}", doc.getId(), doc.getName());
                return new IngestResult(doc.getId(), 0, (int) chunkCount, doc.getExt());
            }
            // 存在但不完整，清掉旧切片重来
            log.info("文档存在但未完成，重新入库: id={}", doc.getId());
            chunkRepository.deleteByDocumentId(doc.getId());
            chunkRepository.flush();
            return doIngest(new java.io.ByteArrayInputStream(original), doc, fileName, courseId, folderId, scope, original);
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

        return doIngest(new java.io.ByteArrayInputStream(original), doc, fileName, courseId, folderId, scope, original);
    }

    private IngestResult doIngest(InputStream in, DocumentEntity doc, String fileName,
                                  Long courseId, Long folderId, DocumentEntity.Scope scope,
                                  byte[] original)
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
          // 文件大小在**这里**落库：所有入库路径（上传 / 种子预置 / 测试脚本）都汇到
          // doIngest，之前只在 PublicLibraryService 里回填，上传路径一直是 0。
          // 前端知识库列表按 sizeBytes 显示「—」，因而全部资料都显示不出大小。
          if (original != null && original.length > 0) {
              doc.setSizeBytes((long) original.length);
          }

          // 6. 保存原文件（供「查看原文件」预览与下载）。失败不影响入库主流程。
          if (doc.getObjectKey() == null || doc.getObjectKey().isBlank()) {
              try {
                  String key = fileStorage.save(doc.getId(), fileName,
                          new java.io.ByteArrayInputStream(original));
                  doc.setObjectKey(key);
              } catch (Exception e) {
                  log.warn("保存原文件失败 docId={} {}: {}", doc.getId(), fileName, e.getMessage());
              }
          }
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
