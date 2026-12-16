package com.zhidu.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.zhidu.entity.ReviewItemEntity;

public interface ReviewItemRepository extends JpaRepository<ReviewItemEntity, Long> {

    List<ReviewItemEntity> findByDayIdOrderBySeqAsc(Long dayId);

    List<ReviewItemEntity> findByPlanIdOrderBySeqAsc(Long planId);

    /** 一个计划里出现过的全部知识点，用于"是否已排过"的去重。 */
    List<ReviewItemEntity> findByPlanIdAndKnowledgePoint(Long planId, String knowledgePoint);

    /**
     * 按课程查所有复习项（跨该课程下所有计划）。
     *
     * <p>给内网 /mastery 用：Agent 需要"这门课所有知识点的掌握度"，
     * 不限定某一个 plan。
     */
    @Query("""
            select i from ReviewItemEntity i
            where i.planId in (
                select p.id from ReviewPlanEntity p where p.courseId = :courseId
            )
            order by i.planId desc, i.seq asc
            """)
    List<ReviewItemEntity> findByCourseId(@Param("courseId") Long courseId);
}
