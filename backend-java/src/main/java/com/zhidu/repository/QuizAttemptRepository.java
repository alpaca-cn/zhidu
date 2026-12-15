package com.zhidu.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.QuizAttemptEntity;

public interface QuizAttemptRepository extends JpaRepository<QuizAttemptEntity, Long> {

    List<QuizAttemptEntity> findByStudentIdOrderByCreatedAtDesc(Long studentId);

    long countByStudentIdAndCorrect(Long studentId, Boolean correct);
}
