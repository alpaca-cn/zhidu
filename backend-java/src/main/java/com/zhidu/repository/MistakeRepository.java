package com.zhidu.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.MistakeEntity;

public interface MistakeRepository extends JpaRepository<MistakeEntity, Long> {

    Optional<MistakeEntity> findByStudentIdAndCourseIdAndKnowledgePoint(
            Long studentId, Long courseId, String knowledgePoint);

    List<MistakeEntity> findByStudentIdAndCourseIdOrderByWrongCountDesc(
            Long studentId, Long courseId);

    List<MistakeEntity> findByStudentIdOrderByLastWrongAtDesc(Long studentId);
}
