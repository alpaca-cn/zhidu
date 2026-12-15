package com.zhidu.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 复习项——计划里最小的执行单元，一个知识点一条。
 *
 * <p>与 {@code scripts/init-schema.sql} 的 {@code review_items} 表对应。
 *
 * <h3>evidence 字段的作用</h3>
 * 它存<b>原文逐字摘抄</b>，不是 AI 的概括。这是对"AI 有没有编造"的可校验凭据：
 * 判分脚本（和评委）可以拿 {@code evidence} 去 {@code chunks.text} 里做
 * 子串匹配，匹配不上就说明模型幻想了。{@code sourceChunksJson} 记着
 * chunk id 列表，所以这个校验是完全自动化的。
 *
 * <p>这也是抽取 prompt 里写"evidence 必须能在上文中逐字找到，找不到的条目
 * 直接丢弃"的原因——不是为了好看。
 *
 * <p><b>mastery 的 0–3 是自评，不是分数</b>：0 未学 / 1 模糊 / 2 基本懂 / 3 熟练。
 * 用它调整后续计划的权重，不做成绩单。
 */
@Entity
@Table(name = "review_items")
public class ReviewItemEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "day_id", nullable = false)
    private Long dayId;

    @Column(name = "plan_id", nullable = false)
    private Long planId;

    @Column(name = "knowledge_point", nullable = false, length = 128)
    private String knowledgePoint;

    /** AI 生成的摘要，≤300 字。 */
    @Column(columnDefinition = "TEXT")
    private String summary;

    /** 引用的 chunk id 列表（JSON 数组字符串）。 */
    @Column(name = "source_chunks_json", columnDefinition = "TEXT")
    private String sourceChunksJson;

    /** 原文逐字摘抄，用于校验 AI 没有编造。 */
    @Column(columnDefinition = "TEXT")
    private String evidence;

    @Column(name = "est_minutes", nullable = false)
    private Integer estMinutes = 8;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ItemStatus status = ItemStatus.TODO;

    /** 0 未学 / 1 模糊 / 2 基本懂 / 3 熟练。自评，不是分数。 */
    @Column(nullable = false)
    private Integer mastery = 0;

    @Column(nullable = false)
    private Integer seq = 0;

    public enum ItemStatus {
        TODO, DONE, SKIPPED
    }

    // ---- getters / setters ----

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getDayId() {
        return dayId;
    }

    public void setDayId(Long dayId) {
        this.dayId = dayId;
    }

    public Long getPlanId() {
        return planId;
    }

    public void setPlanId(Long planId) {
        this.planId = planId;
    }

    public String getKnowledgePoint() {
        return knowledgePoint;
    }

    public void setKnowledgePoint(String knowledgePoint) {
        this.knowledgePoint = knowledgePoint;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public String getSourceChunksJson() {
        return sourceChunksJson;
    }

    public void setSourceChunksJson(String sourceChunksJson) {
        this.sourceChunksJson = sourceChunksJson;
    }

    public String getEvidence() {
        return evidence;
    }

    public void setEvidence(String evidence) {
        this.evidence = evidence;
    }

    public Integer getEstMinutes() {
        return estMinutes;
    }

    public void setEstMinutes(Integer estMinutes) {
        this.estMinutes = estMinutes;
    }

    public ItemStatus getStatus() {
        return status;
    }

    public void setStatus(ItemStatus status) {
        this.status = status;
    }

    public Integer getMastery() {
        return mastery;
    }

    public void setMastery(Integer mastery) {
        this.mastery = mastery;
    }

    public Integer getSeq() {
        return seq;
    }

    public void setSeq(Integer seq) {
        this.seq = seq;
    }
}
