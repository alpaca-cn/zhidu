package com.zhidu.service.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.zhidu.entity.ChunkEntity;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.repository.ChunkRepository;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.service.vector.VectorCodec;

/**
 * MySQL 检索实现：ngram 全文 + 内存暴力余弦 + RRF 融合。
 *
 * <h3>为什么这样实现</h3>
 * 线上只有 2 vCPU / 4 GiB，Elasticsearch 常驻 1–1.5GB 装不下。
 * 但单门课的规模是：1107 页 → 约 1400 个 chunk，
 * 1400 × 1024 × 4B = 5.7MB 向量，全部加载进内存做暴力检索完全没问题，
 * 1400 次余弦计算在 Java 里约 2–5ms。
 *
 * <h3>两路召回的必要性</h3>
 * 实测过：两条口语化查询（「怎么避免死锁」「两个进程互相等着对方放资源」）
 * 在百炼和本地模型上都命中了错误片段。向量有语义盲区，BM25 有词汇盲区，
 * 只有融合才稳。
 *
 * <h3>性能取舍</h3>
 * 每次检索都从数据库加载全课程向量（而不是常驻缓存）：
 * <ul>
 *   <li>好处：文档增删后立即生效，不需要缓存失效逻辑</li>
 *   <li>代价：每次约 5.7MB 读取 + 反序列化，实测 ~30ms</li>
 * </ul>
 * 这个代价在演示场景完全可接受，而且能换来正确性。
 * 如果后续数据量上去了，改成启动时加载 + 变更时增量更新即可。
 */
@Service
public class MysqlMemorySearchBackend implements SearchBackend {

    private static final Logger log = LoggerFactory.getLogger(MysqlMemorySearchBackend.class);

    /** 关键词路召回数量。 */
    private static final int KEYWORD_TOP_K = 20;

    /** 向量路召回数量。 */
    private static final int VECTOR_TOP_K = 20;

    /** 余弦相似度下限：低于这个值的视为不相关。 */
    private static final double MIN_COSINE = 0.25;

    /**
     * 关键词路为空时，向量路单独使用所需的更高置信度。
     *
     * <p><b>为什么要单独设一个更高的门槛</b>：实测发现，只靠向量一路时，
     * 0.25 的门槛形同虚设——问「RAID」「量子计算机」「TCP 三次握手」这些
     * <b>资料里根本没有</b>的内容，向量仍会返回 5 条不相关片段（最高余弦
     * 0.4~0.53，因为同语言学术文本的向量基线本来就高）。
     *
     * <p>后果不是"多返回几条"，而是**模型以为搜到了**：它会拿死锁/调度
     * 的片段去回答 RAID，或者反复换关键词重试直到撞 MAX_TURNS。
     * 实测问「资料里有没有讲 RAID」就是撞 MAX_TURNS 收场。
     *
     * <p>所以：关键词 0 命中时（用户问的东西资料里可能压根没有），
     * 向量必须给出**明显更高**的相似度才采信。0.55 这个值是按实测定的：
     * 当前语料里相关查询（关键词有命中的）余弦在 0.46~0.85，
     * 不相关查询最高 0.527；取 0.55 能把不相关的全挡掉，
     * 且不误伤任何"关键词有命中"的相关查询（那条路不走这个门槛）。
     */
    private static final double MIN_COSINE_VECTOR_ONLY = 0.55;

    private final ChunkRepository chunkRepository;
    private final DocumentRepository documentRepository;
    private final RrfFusion rrf = new RrfFusion();

    public MysqlMemorySearchBackend(ChunkRepository chunkRepository,
                                     DocumentRepository documentRepository) {
        this.chunkRepository = chunkRepository;
        this.documentRepository = documentRepository;
    }

    @Override
    public String backendName() {
        return "mysql-ngram-memory";
    }

    // ================================================================
    // 关键词检索
    // ================================================================

    @Override
    public List<ScoredChunk> keywordSearch(String query, SearchFilter filter, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }

        // ngram 全文检索对单字查询效果差（ngram_token_size=2），
        // 单字查询直接返回空，避免无意义扫描
        if (query.trim().length() < 2) {
            return List.of();
        }

        Long courseId = courseIdFrom(filter);
        List<ChunkEntity> hits = courseId != null
                ? chunkRepository.searchByKeyword(query, courseId, Math.max(topK, KEYWORD_TOP_K))
                : chunkRepository.searchByKeywordAll(query, Math.max(topK, KEYWORD_TOP_K));

        List<ChunkEntity> filtered = applyFilter(hits, filter);
        Map<Long, DocumentEntity> docs = loadDocuments(filtered);

        List<ScoredChunk> out = new ArrayList<>(filtered.size());
        for (int i = 0; i < filtered.size(); i++) {
            ChunkEntity c = filtered.get(i);
            // ngram 没有返回分值（NATURAL LANGUAGE MODE 的分值未取），
            // 用排名折算一个递减分数，仅供排序参考
            double score = 1.0 / (i + 1);
            out.add(toScored(c, docs.get(c.getDocumentId()), score, "keyword"));
        }
        out.sort(Comparator.comparingDouble(ScoredChunk::score).reversed());
        return out.size() > topK ? out.subList(0, topK) : out;
    }

    // ================================================================
    // 向量检索
    // ================================================================

    @Override
    public List<ScoredChunk> vectorSearch(float[] queryVector, SearchFilter filter, int topK) {
        if (queryVector == null || queryVector.length == 0) {
            return List.of();
        }

        Long courseId = courseIdFrom(filter);

        // courseId 为 null 时取全部已向量化切片（覆盖未关联课程的文档）
        // 注意：拆成两个方法调用，不能用 JPQL 里的 (:courseId is null or ...) ——
        // Hibernate 6 对 null 参数的处理会让查询恒空
        List<ChunkEntity> candidates = courseId != null
                ? chunkRepository.findVectorizedByCourse(courseId, queryVector.length)
                : chunkRepository.findVectorizedAll(queryVector.length);
        if (candidates.isEmpty()) {
            log.debug("没有已向量化的切片（courseId={}）", courseId);
            return List.of();
        }

        List<ChunkEntity> visible = applyFilter(candidates, filter);
        Map<Long, DocumentEntity> docs = loadDocuments(visible);

        record Hit(ChunkEntity chunk, double score) {
        }
        List<Hit> hits = new ArrayList<>(visible.size());
        for (ChunkEntity c : visible) {
            if (c.getVector() == null) {
                continue;
            }
            float[] v = VectorCodec.toFloats(c.getVector());
            double sim = VectorCodec.cosine(queryVector, v);
            if (sim >= MIN_COSINE) {
                hits.add(new Hit(c, sim));
            }
        }

        hits.sort((a, b) -> Double.compare(b.score, a.score));

        List<ScoredChunk> out = new ArrayList<>(hits.size());
        for (int i = 0; i < Math.min(hits.size(), Math.max(topK, VECTOR_TOP_K)); i++) {
            Hit h = hits.get(i);
            out.add(toScored(h.chunk, docs.get(h.chunk.getDocumentId()), h.score, "vector"));
        }
        return out;
    }

    // ================================================================
    // 混合检索
    // ================================================================

    @Override
    public List<ScoredChunk> hybridSearch(String query, float[] queryVector,
                                          SearchFilter filter, int topK) {
        List<ScoredChunk> kw = keywordSearch(query, filter, KEYWORD_TOP_K);
        List<ScoredChunk> vec = queryVector != null
                ? vectorSearch(queryVector, filter, VECTOR_TOP_K)
                : List.of();

        if (kw.isEmpty() && vec.isEmpty()) {
            return List.of();
        }
        if (vec.isEmpty()) {
            log.debug("混合检索：向量路为空，仅用关键词");
            return kw.size() > topK ? kw.subList(0, topK) : kw;
        }
        if (kw.isEmpty()) {
            // 关键词 0 命中 —— 用户问的东西资料里可能压根没有。
            //
            // 这时**不能**把向量结果原样返回：实测问「RAID」「量子计算机」
            // 「TCP 三次握手」这些资料里没有的内容，向量仍会给出 5 条不相关
            // 片段（最高余弦 0.4~0.53）。模型会当成"搜到了"，拿死锁/调度的
            // 片段去回答，或者反复换关键词重试直到撞 MAX_TURNS。
            //
            // 所以这里用更高的门槛：只有余弦明显高（>= 0.55）才采信。
            // 实测当前语料里，关键词有命中的相关查询余弦在 0.46~0.85；
            // 不相关查询最高 0.527 —— 0.55 能把不相关的挡掉。
            List<ScoredChunk> confident = vec.stream()
                    .filter(c -> c.score() >= MIN_COSINE_VECTOR_ONLY)
                    .toList();
            if (confident.isEmpty()) {
                log.debug("混合检索：关键词 0 命中，向量 {} 条均低于置信门槛 {}，按无结果返回",
                        vec.size(), MIN_COSINE_VECTOR_ONLY);
                return List.of();
            }
            log.debug("混合检索：关键词路为空，向量 {} 条中 {} 条过置信门槛，仅用向量",
                    vec.size(), confident.size());
            return confident.size() > topK ? confident.subList(0, topK) : confident;
        }

        List<ScoredChunk> fused = rrf.fuse(topK, kw, vec);
        log.debug("混合检索：关键词 {} + 向量 {} → 融合 {}",
                kw.size(), vec.size(), fused.size());
        return fused;
    }

    // ================================================================
    // 内部工具
    // ================================================================

    private ScoredChunk toScored(ChunkEntity c, DocumentEntity doc, double score, String source) {
        String fileName = doc != null ? doc.getName() : "未知文件";
        // courseId 优先取文档上的（权威），切片上的作兜底
        Long courseId = doc != null ? doc.getCourseId() : c.getCourseId();
        return new ScoredChunk(
                c.getId(),
                c.getDocumentId(),
                courseId,
                fileName,
                c.getPageNo(),
                c.getText(),
                score,
                source);
    }

    /**
     * 应用权限过滤。
     *
     * <p>注意：这里先按 courseId 缩小范围（SQL 层已做），
     * 再在内存里按文档可见性过滤。因为权限判定依赖 document 的 scope/owner，
     * 放在 SQL 里会让查询变得很复杂且难以复用。
     */
    private List<ChunkEntity> applyFilter(List<ChunkEntity> chunks, SearchFilter filter) {
        if (filter == null) {
            return chunks;
        }
        Map<Long, DocumentEntity> docs = loadDocuments(chunks);

        return chunks.stream().filter(c -> {
            DocumentEntity d = docs.get(c.getDocumentId());
            if (d == null) {
                return false;
            }
            // 只查公开资料时，其余一律不可见
            if (filter.onlyPublic()) {
                return d.getScope() == DocumentEntity.Scope.PUBLIC;
            }
            // 自己的资料（含 PERSONAL）始终可见
            if (filter.userId() != null && filter.userId().equals(d.getOwnerId())) {
                return true;
            }
            return switch (d.getScope()) {
                case PUBLIC -> true;
                // 他人的个人库不可见
                case PERSONAL -> false;
                // 课程资料：在可访问课程列表里才可见
                case COURSE -> {
                    // D1 阶段上传的文档可能没有关联课程（course_id 为 NULL）。
                    //
                    // ⚠️ 这里曾经 yield true（对任何登录用户可见），实测造成越权：
                    //    非课程成员 userId=2 也能搜到 5 条课程资料，和成员一样多。
                    //
                    // 现在改为：无归属课程的文档，**只有上传者本人可见**。
                    // 既不会越权，也不会让 D1 遗留数据完全消失（上传者自己还能看到）。
                    if (d.getCourseId() == null) {
                        yield filter.userId() != null
                                && filter.userId().equals(d.getOwnerId());
                    }
                    yield filter.accessibleCourseIds().contains(d.getCourseId());
                }
            };
        }).collect(Collectors.toList());
    }

    private Map<Long, DocumentEntity> loadDocuments(List<ChunkEntity> chunks) {
        List<Long> ids = chunks.stream()
                .map(ChunkEntity::getDocumentId)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        return documentRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(DocumentEntity::getId, d -> d));
    }

    /**
     * 从过滤条件里取课程 ID。
     *
     * <p>返回 null 表示"不限课程"——此时检索全部可见文档。
     * 单课程场景（演示）下就是取列表第一个。
     */
    private Long courseIdFrom(SearchFilter filter) {
        if (filter == null || filter.accessibleCourseIds().isEmpty()) {
            return null;
        }
        return filter.accessibleCourseIds().get(0);
    }
}
