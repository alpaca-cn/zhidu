package com.zhidu.controller;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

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
 * <p><b>RESTful 设计</b>：问答是"创建一个生成任务"的语义，所以用
 * {@code POST /internal/v1/qa-runs}（集合资源 + POST 创建），
 * 而不是 {@code /rag/stream} 这种动词路径。
 *
 * <p>用 SSE 在同一次响应里流式返回，因为：
 * <ul>
 *   <li>创建与消费是同一次交互，拆成两个请求反而多一次往返</li>
 *   <li>HTTP 响应的 body 本身就是流，符合 REST 的"资源表示"语义</li>
 * </ul>
 *
 * <p><b>严格的 SSE 时序（硬契约）</b>：
 * <pre>
 * event: citation   ← 必须先于第一个 token
 * event: token      ← 逐字流出
 * event: done
 * </pre>
 *
 * <p>D1 下午杨斌替换为真检索 + 真 LLM，<b>URL 与事件时序完全不变</b>。
 */
@RestController
@RequestMapping("/internal/v1")
public class QaRunController {

    private static final Logger log = LoggerFactory.getLogger(QaRunController.class);
    private static final long TOKEN_INTERVAL_MS = 35;

    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "qa-run-sse");
                t.setDaemon(true);
                return t;
            });

    /**
     * 创建一次问答运行，SSE 流式返回。
     *
     * <p>请求体：{@code {"courseId":"1","question":"死锁的四个必要条件","limit":6}}
     */
    @PostMapping(value = "/qa-runs", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter createQaRun(@RequestBody Map<String, Object> body) {
        String question = String.valueOf(body.getOrDefault("question", ""));
        String courseId = String.valueOf(body.getOrDefault("courseId", ""));
        log.info("[qa-run] course={} question={}", courseId, question);

        SseEmitter emitter = new SseEmitter(180_000L);
        emitter.onCompletion(() -> log.debug("[qa-run] 完成"));
        emitter.onTimeout(() -> log.warn("[qa-run] 超时"));
        emitter.onError(e -> log.warn("[qa-run] 错误: {}", e.getMessage()));

        scheduler.execute(() -> {
            try {
                // 1. 先发引用（必须先于 token）
                List<Citation> citations = pickCitations(question);
                emitter.send(SseEmitter.event()
                        .name("citation")
                        .data(Map.of("citations", citations), MediaType.APPLICATION_JSON));
                log.debug("[qa-run] citation {} 条", citations.size());

                // 2. 逐字流式输出
                String answer = buildAnswer(question, citations);
                for (int i = 0; i < answer.length(); i++) {
                    emitter.send(SseEmitter.event()
                            .name("token")
                            .data(Map.of("t", String.valueOf(answer.charAt(i))),
                                    MediaType.APPLICATION_JSON));
                    Thread.sleep(TOKEN_INTERVAL_MS);
                }

                // 3. 收尾
                emitter.send(SseEmitter.event()
                        .name("done")
                        .data(Map.of(
                                "usage", Map.of("in", 1250, "out", answer.length()),
                                "date", LocalDate.now().toString(),
                                "mock", true),
                                MediaType.APPLICATION_JSON));
                emitter.complete();

            } catch (IOException e) {
                log.info("[qa-run] 客户端断开: {}", e.getMessage());
                emitter.completeWithError(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                emitter.completeWithError(e);
            } catch (Exception e) {
                log.error("[qa-run] 异常", e);
                trySendError(emitter, "INTERNAL", e.getMessage());
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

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
            // 客户端已断开
        }
    }
}
