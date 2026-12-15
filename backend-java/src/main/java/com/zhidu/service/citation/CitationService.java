package com.zhidu.service.citation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Service;

import com.zhidu.common.ApiResponse.Citation;

/**
 * 引用编号服务：把检索结果映射成前端可点击的 [1] [2] 引用。
 *
 * <p><b>为什么需要独立的服务</b>：模型输出里的 {@code [1]} 必须能对应到
 * "哪个文件第几页的哪段话"，否则"点回原文"就是假的。所以编号→元数据的映射
 * 由服务端维护，随 completion 帧一起下发给前端。
 *
 * <p>编号规则：per-run 从 1 开始，同一 chunk 不重复编号。
 */
@Service
public class CitationService {

    /**
     * 为一个 run 分配引用编号。
     *
     * <p>调用方传入原始检索结果，返回带编号的副本。
     * 编号按传入顺序分配，已出现过的 chunkId 复用原编号。
     */
    public List<Citation> assignNumbers(List<Citation> raw, List<Citation> assigned) {
        List<Citation> out = new ArrayList<>(raw.size());
        for (Citation c : raw) {
            boolean exists = assigned.stream().anyMatch(a -> a.chunkId() != null
                    && a.chunkId().equals(c.chunkId()));
            if (exists) {
                Citation prev = assigned.stream()
                        .filter(a -> a.chunkId() != null && a.chunkId().equals(c.chunkId()))
                        .findFirst()
                        .orElseThrow();
                out.add(prev);
            } else {
                int next = assigned.size() + 1;
                Citation numbered = new Citation(
                        String.valueOf(next),
                        c.title(),
                        c.page(),
                        c.score(),
                        c.snippet(),
                        c.chunkId(),
                        c.documentId());
                assigned.add(numbered);
                out.add(numbered);
            }
        }
        return out;
    }

    /** 新建一个空编号表。 */
    public List<Citation> newTable() {
        return new ArrayList<>();
    }

    /** 生成给前端的状态条文案。 */
    public String describe(List<Citation> citations) {
        if (citations == null || citations.isEmpty()) {
            return "未检索到相关资料";
        }
        return "找到 " + citations.size() + " 条相关资料";
    }

    /** 调试用：下一个可用编号。 */
    public int peekNext(List<Citation> assigned) {
        return assigned.size() + 1;
    }
}
