package com.zhidu.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.QuizQuestionEntity;

public interface QuizQuestionRepository extends JpaRepository<QuizQuestionEntity, Long> {

    List<QuizQuestionEntity> findByReviewItemIdOrderByDifficultyAscIdAsc(Long reviewItemId);

    List<QuizQuestionEntity> findByCourseId(Long courseId);

    long countByReviewItemId(Long reviewItemId);
}
