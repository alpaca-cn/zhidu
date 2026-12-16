package com.zhidu.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.QuizQuestionEntity;

public interface QuizQuestionRepository extends JpaRepository<QuizQuestionEntity, Long> {

    List<QuizQuestionEntity> findByReviewItemIdOrderByDifficultyAscIdAsc(Long reviewItemId);

    List<QuizQuestionEntity> findByCourseId(Long courseId);

    long countByReviewItemId(Long reviewItemId);

    /** 按课程 + 知识点查题（内网 /quiz-questions 用）。 */
    List<QuizQuestionEntity> findByCourseIdAndKnowledgePointOrderByIdDesc(
            Long courseId, String knowledgePoint);

    /** 按课程查题，最新在前。 */
    List<QuizQuestionEntity> findByCourseIdOrderByIdDesc(Long courseId);
}
