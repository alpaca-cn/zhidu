package com.zhidu.entity;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 自测题。
 *
 * <p>与 {@code scripts/init-schema.sql} 的 {@code quiz_questions} 表对应。
 *
 * <p>{@code answer} 存正确选项<b>下标（0–3）</b>而不是字母。
 * 下标可以直接当数组索引用来判分，不必做 {@code 'A' -> 0} 的映射；
 * {@code optionsJson} 是 {@code ["A选项","B选项",...]} 这样的纯字符串数组，
 * 没有 "A." 前缀——前缀由前端渲染时加，避免后端存两套编号。
 *
 * <p>{@code sourceChunkId} 指向出题所依据的原文切片。出题质量抽查时
 * 可以顺着它回到原文，判断"这道题是不是真的从资料里出的"。
 */
@Entity
@Table(name = "quiz_questions")
public class QuizQuestionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "review_item_id")
    private Long reviewItemId;

    @Column(name = "course_id", nullable = false)
    private Long courseId;

    @Column(name = "knowledge_point", length = 128)
    private String knowledgePoint;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String stem;

    /** JSON 数组字符串，如 {@code ["互斥","请求保持","不剥夺","环路等待"]}。 */
    @Column(name = "options_json", nullable = false, columnDefinition = "TEXT")
    private String optionsJson;

    /** 正确选项下标 0–3。 */
    @Column(nullable = false)
    private Integer answer;

    @Column(columnDefinition = "TEXT")
    private String explanation;

    @Column(name = "source_chunk_id")
    private Long sourceChunkId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 8)
    private Difficulty difficulty = Difficulty.MID;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    public enum Difficulty {
        EASY, MID, HARD
    }

    // ---- getters / setters ----

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getReviewItemId() {
        return reviewItemId;
    }

    public void setReviewItemId(Long reviewItemId) {
        this.reviewItemId = reviewItemId;
    }

    public Long getCourseId() {
        return courseId;
    }

    public void setCourseId(Long courseId) {
        this.courseId = courseId;
    }

    public String getKnowledgePoint() {
        return knowledgePoint;
    }

    public void setKnowledgePoint(String knowledgePoint) {
        this.knowledgePoint = knowledgePoint;
    }

    public String getStem() {
        return stem;
    }

    public void setStem(String stem) {
        this.stem = stem;
    }

    public String getOptionsJson() {
        return optionsJson;
    }

    public void setOptionsJson(String optionsJson) {
        this.optionsJson = optionsJson;
    }

    public Integer getAnswer() {
        return answer;
    }

    public void setAnswer(Integer answer) {
        this.answer = answer;
    }

    public String getExplanation() {
        return explanation;
    }

    public void setExplanation(String explanation) {
        this.explanation = explanation;
    }

    public Long getSourceChunkId() {
        return sourceChunkId;
    }

    public void setSourceChunkId(Long sourceChunkId) {
        this.sourceChunkId = sourceChunkId;
    }

    public Difficulty getDifficulty() {
        return difficulty;
    }

    public void setDifficulty(Difficulty difficulty) {
        this.difficulty = difficulty;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
