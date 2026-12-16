package com.zhidu.service.task;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.service.embedding.FailoverEmbeddingClient;
import com.zhidu.service.vector.VectorCodec;

/**
 * 向量化任务。
 *
 * <p><b>为什么异步</b>：一个 150 页的课件有 141 个 chunk，
 * 按百炼 60ms/条（batch 10）约需 1 秒，但网络波动时可能到十几秒。
 * 上传接口不能等这么久，所以：
 * <ol>
 *   <li>上传只做入库，立即返回</li>
 *   <li>后台任务扫 {@code vectorStatus=PENDING} 的文档，逐个向量化</li>
 *   <li>前端轮询文档状态，看到 {@code COMPLETED} 才能检索</li>
 * </ol>
 *
 * <p><b>为什么不用 Kafka</b>：线上只有 2C4G，少一个中间件少一类故障。
 * 用 {@code @Scheduled} 每 3 秒扫一次表足够——这个量级完全不需要消息队列。
 *
 * <p><b>失败处理</b>：单批失败不中断整体，记录已成功的部分；
 * 全部失败则标记 {@code FAILED} 并写 errorMsg。
 */
@Service
public class VectorizeJob {

    private static final Logger log = LoggerFactory.getLogger(VectorizeJob.class);

    /** 每批送多少条给 embedding API。百炼单次上限 10。 */
    private static final int EMBED_BATCH = 10;

    private final DocumentRepository documentRepository;
    private final ChunkRepository chunkRepository;
    private final FailoverEmbeddingClient embeddingClient;

    public VectorizeJob(DocumentRepository documentRepository,
                        ChunkRepository chunkRepository,
                        FailoverEmbeddingClient embeddingClient) {
        this.documentRepository = documentRepository;
        this.chunkRepository = chunkRepository;
        this.embeddingClient = embeddingClient;
    }

    /**
     * 定时扫描待向量化的文档。
     *
     * <p>每 3 秒一轮，一次取一个文档处理（串行避免打爆 API 限流）。
     */
    @Scheduled(fixedDelay = 3000, initialDelay = 10000)
    public void scanPendingDocuments() {
        List<DocumentEntity> pending = documentRepository
                .findByVectorStatus(DocumentEntity.VectorStatus.PENDING);
        if (pending.isEmpty()) {
            return;
        }
        // 一次只处理一个，避免并发把 API 打满
        DocumentEntity doc = pending.get(0);
        try {
            vectorizeDocument(doc.getId());
        } catch (Exception e) {
            log.warn("定时向量化失败 docId={}: {}", doc.getId(), e.getMessage());
            // vectorizeDocument 内部已标记 FAILED，这里不再处理
        }
    }

    /**
     * 向量化单个文档。
     *
     * @return 成功向量化的 chunk 数
     */
    @Transactional
    public int vectorizeDocument(Long documentId) {
        DocumentEntity doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new IllegalArgumentException("文档不存在: " + documentId));

        if (doc.getVectorStatus() == DocumentEntity.VectorStatus.COMPLETED) {
            log.debug("文档已向量化，跳过 docId={}", documentId);
            return 0;
        }

        doc.setVectorStatus(DocumentEntity.VectorStatus.PROCESSING);
        doc.setUpdatedAt(LocalDateTime.now());
        documentRepository.save(doc);

        List<ChunkEntity> chunks = chunkRepository
                .findByDocumentIdOrderByPageNoAscChunkIndexAsc(documentId);
        if (chunks.isEmpty()) {
            doc.setVectorStatus(DocumentEntity.VectorStatus.FAILED);
            doc.setErrorMsg("没有可向量化的切片");
            documentRepository.save(doc);
            return 0;
        }

        log.info("开始向量化 docId={} name={} {} 个 chunk",
                documentId, doc.getName(), chunks.size());

        int done = 0;
        boolean anySuccess = false;
        String lastError = null;

        for (int i = 0; i < chunks.size(); i += EMBED_BATCH) {
            int end = Math.min(i + EMBED_BATCH, chunks.size());
            List<ChunkEntity> batch = chunks.subList(i, end);
            List<String> texts = batch.stream().map(ChunkEntity::getText).toList();

            try {
                var result = embeddingClient.embed(texts);
                List<float[]> vectors = result.vectors();

                if (vectors.size() != batch.size()) {
                    throw new IllegalStateException(
                            "返回数量不匹配：期望 " + batch.size() + "，实际 " + vectors.size());
                }

                for (int j = 0; j < batch.size(); j++) {
                    float[] v = vectors.get(j);
                    ChunkEntity c = batch.get(j);
                    c.setVector(VectorCodec.toBytes(v));
                    c.setVectorDim(v.length);
                }
                chunkRepository.saveAll(batch);
                done += batch.size();
                anySuccess = true;

                if (result.degraded()) {
                    log.warn("向量化降级到 {}（主路失败）", result.provider());
                }

            } catch (Exception e) {
                lastError = e.getMessage();
                log.warn("批次 [{}-{}) 向量化失败: {}", i, end, e.getMessage());
                // 单批失败继续下一批，尽量多存一些
            }
        }

        doc.setUpdatedAt(LocalDateTime.now());
        if (done == chunks.size()) {
            doc.setVectorStatus(DocumentEntity.VectorStatus.COMPLETED);
            doc.setErrorMsg(null);
            log.info("向量化完成 docId={} {}/{}", documentId, done, chunks.size());
        } else if (anySuccess) {
            // 部分成功：标记完成但记录警告，检索时可用已成功的部分
            doc.setVectorStatus(DocumentEntity.VectorStatus.COMPLETED);
            doc.setErrorMsg("部分成功 " + done + "/" + chunks.size() + "：" + truncate(lastError));
            log.warn("向量化部分成功 docId={} {}/{}", documentId, done, chunks.size());
        } else {
            doc.setVectorStatus(DocumentEntity.VectorStatus.FAILED);
            doc.setErrorMsg(truncate(lastError));
            log.error("向量化全部失败 docId={}: {}", documentId, lastError);
        }
        documentRepository.save(doc);

        return done;
    }

    /**
     * 手动触发（管理接口用）。
     *
     * <p>提醒前端：这里用 @Async 避免 HTTP 线程被长时间占用。
     */
    @Async
    public void vectorizeAsync(Long documentId) {
        try {
            vectorizeDocument(documentId);
        } catch (Exception e) {
            log.error("异步向量化失败 docId={}", documentId, e);
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return "未知错误";
        }
        return s.length() <= 1000 ? s : s.substring(0, 1000);
    }
}
