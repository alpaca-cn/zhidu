package com.zhidu.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.AssignmentEntity;

public interface AssignmentRepository extends JpaRepository<AssignmentEntity, Long> {

    List<AssignmentEntity> findByCourseIdOrderByDueAtAscIdDesc(Long courseId);

    /**
     * 未截止的作业。
     *
     * <p>{@code dueAt is null} 的也要算"未截止"——不限时的作业永远开着。
     * 只写 {@code dueAt > now} 会把它们全漏掉，而"不限时"恰恰是最需要
     * 被提醒"还有活没干"的那一类。
     */
    List<AssignmentEntity> findByCourseIdAndDueAtIsNullOrDueAtAfterOrderByDueAtAscIdDesc(
            Long courseId, LocalDateTime now);

    Optional<AssignmentEntity> findByIdAndCourseId(Long id, Long courseId);

    long countByCourseId(Long courseId);
}
