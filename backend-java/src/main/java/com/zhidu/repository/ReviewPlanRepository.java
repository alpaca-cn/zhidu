package com.zhidu.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.ReviewPlanEntity;

public interface ReviewPlanRepository extends JpaRepository<ReviewPlanEntity, Long> {

    /** 我的计划（按课程过滤，courseId 为 null 时取全部）。 */
    List<ReviewPlanEntity> findByStudentIdOrderByCreatedAtDesc(Long studentId);

    List<ReviewPlanEntity> findByStudentIdAndCourseIdOrderByCreatedAtDesc(
            Long studentId, Long courseId);

    Optional<ReviewPlanEntity> findByIdAndStudentId(Long id, Long studentId);

    /** 待生成/生成中的计划，供后台任务扫。 */
    List<ReviewPlanEntity> findByStatusOrderByIdAsc(ReviewPlanEntity.PlanStatus status);

    long countByCourseIdAndStatus(Long courseId, ReviewPlanEntity.PlanStatus status);
}
