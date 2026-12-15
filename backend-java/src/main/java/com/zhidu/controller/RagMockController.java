package com.zhidu.controller;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.zhidu.common.ApiResponse.Citation;

/**
 * RAG 流式问答（D1 mock 版）。
 *
 * <p><b>这个端点的作用</b>：何家劲的 WebSocket 需要一条"会流式吐数据"的源头才能验证
 * 帧转发、seq 编号、断线重放。真链路（解析→向量化→检索→LLM）要到今天下午才能通。
 *
 * <p>所以这里先用固定数据模拟完整的 SSE 时序，<b>严格遵循线上契约</b>：
 * <pre>
 * event: citation   ← 必须先于第一个 token
 * event: token      ← 逐字流出
 * event: done
 * </pre>
 *
 * <p>D1 下午杨斌把实现换成：真检索（MysqlMemorySearchBackend）+ 真 LLM
 * （走 AI STORE），<b>SSE 事件时序和字段完全不变</b>。
 */
@RestController
@RequestMapping("/internal/v1/rag")
public class RagMockController {

    private static final Logger log = LoggerFactory.getLogger(RagMockController.class);

    /** 模拟逐字输出的间隔（毫秒）。太快看不出流式效果，太慢演示难受。 */
    private static final long TOKEN_INTERVAL_MS = 35;

    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "rag-mock-sse");
                t.setDaemon(true);
                return t;
            });

    /**
     * 流式问答。
     *
     * <p>请求体：{@code {"courseId":"1","question":"死锁的四个必要条件是什么","topK":6}}
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody Map<String, Object> body) {
        String question = String.valueOf(body.getOrDefault("question", ""));
        log.info("[mock-rag] 收到提问: {}", question);

        // 超时设长一点，避免演示时被断
        SseEmitter emitter = new SseEmitter(180_000L);

        emitter.onCompletion(() -> log.debug("[mock-rag] 完成"));
        emitter.onTimeout(() -> log.warn("[mock-rag] 超时"));
        emitter.onError(e -> log.warn("[mock-rag] 错误: {}", e.getMessage()));

        scheduler.execute(() -> {
            try {
                // ---------- 1. 先发引用 ----------
                List<Citation> citations = pickCitations(question);
                emitter.send(SseEmitter.event()
                        .name("citation")
                        .data(Map.of("citations", citations), MediaType.APPLICATION_JSON));
                log.debug("[mock-rag] 已发 citation，{} 条", citations.size());

                // ---------- 2. 逐字流式输出 ----------
                String answer = buildAnswer(question, citations);
                for (int i = 0; i < answer.length(); i++) {
                    String piece = String.valueOf(answer.charAt(i));
                    emitter.send(SseEmitter.event()
                            .name("token")
                            .data(Map.of("t", piece), MediaType.APPLICATION_JSON));
                    Thread.sleep(TOKEN_INTERVAL_MS);
                }

                // ---------- 3. 收尾 ----------
                emitter.send(SseEmitter.event()
                        .name("done")
                        .data(Map.of(
                                "usage", Map.of("in", 1250, "out", answer.length()),
                                "date", LocalDate.now().toString(),
                                "mock", true),
                                MediaType.APPLICATION_JSON));
                emitter.complete();

            } catch (IOException e) {
                log.info("[mock-rag] 客户端断开: {}", e.getMessage());
                emitter.completeWithError(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                emitter.completeWithError(e);
            } catch (Exception e) {
                log.error("[mock-rag] 异常", e);
                trySendError(emitter, "INTERNAL", e.getMessage());
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    /**
     * 根据提问挑引用。
     *
     * <p>故意做了关键词分流，这样演示时不同提问能出不同引用，
     * 看起来像真的在检索；固定返回同一批反而假。
     */
    private List<Citation> pickCitations(String question) {
        List<Citation> all = List.of(
                new Citation("1", "第3章 处理机调度与死锁.pptx", 93, 0.881,
                        "产生死锁的四个必要条件：互斥、请求和保持、不剥夺、环路等待。",
                        "c_001", "d_001"),
                new Citation("2", "第3章 处理机调度与死锁.pptx", 118, 0.854,
                        "银行家算法在资源分配前判断系统是否处于安全状态。",
                        "c_002", "d_001"),
                new Citation("3", "第3章 处理机调度与死锁.pptx", 45, 0.576,
                        "进程调度方式：FCFS、SJF、时间片轮转、优先级、多级反馈队列。",
                        "c_004", "d_001"),
                new Citation("4", "第4章 存储器管理1.pptx", 22, 0.488,
                        "分页存储通过页表实现逻辑地址到物理地址的转换。",
                        "c_005", "d_002"));

        if (question.contains("银行家") || question.contains("避免")) {
            return List.of(all.get(1), all.get(0));
        }
        if (question.contains("调度") || question.contains("时间片")) {
            return List.of(all.get(2));
        }
        if (question.contains("分页") || question.contains("地址")) {
            return List.of(all.get(3));
        }
        return List.of(all.get(0), all.get(1));
    }

    /** 生成一段看起来像真回答的文本。 */
    private String buildAnswer(String question, List<Citation> citations) {
        StringBuilder sb = new StringBuilder();
        if (question.contains("四个必要条件") || question.contains("死锁")) {
            sb.append("死锁的产生需要同时满足四个必要条件，缺一不可：\n\n")
              .append("1. **互斥条件**——资源在一段时间内只能被一个进程占用 [1]\n")
              .append("2. **请求和保持条件**——进程已持有至少一个资源，又请求新资源而被阻塞 [1]\n")
              .append("3. **不剥夺条件**——已获得的资源未使用完前不能被强行剥夺 [1]\n")
              .append("4. **环路等待条件**——存在进程与资源的环形等待链 [1]\n\n")
              .append("只要破坏其中任意一个条件，死锁就不会发生。实际系统中常用的是")
              .append("破坏环路等待（资源有序分配）和破坏请求保持（一次性申请全部资源）。");
        } else if (question.contains("银行家") || question.contains("避免")) {
            sb.append("银行家算法是一种**避免死锁**的算法，核心思想是资源分配前先做安全性检查 [2]。\n\n")
              .append("判断过程：找到一个安全序列，使得按此序列分配资源时所有进程都能顺利完成。")
              .append("若存在这样的序列，则本次分配是安全的；否则让请求进程等待。");
        } else if (question.contains("调度") || question.contains("时间片")) {
            sb.append("进程调度的基本方式包括 FCFS、短作业优先、时间片轮转、优先级调度和多级反馈队列 [3]。\n\n")
              .append("时间片轮转适合分时系统，时间片过大会退化为 FCFS，过小则上下文切换开销过大。");
        } else {
            sb.append("根据课程资料，相关内容如下：\n\n");
            for (Citation c : citations) {
                sb.append("- ").append(c.snippet())
                  .append(" [").append(c.id()).append("]\n");
            }
        }
        return sb.toString();
    }

    private void trySendError(SseEmitter emitter, String code, String message) {
        try {
            emitter.send(SseEmitter.event()
                    .name("error")
                    .data(Map.of("code", code, "message", message == null ? "" : message),
                            MediaType.APPLICATION_JSON));
        } catch (IOException ignored) {
            // 客户端已断开，忽略
        }
    }
}
