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
     *
     * <p><b>注意：这里没有按学生过滤。</b>调用方必须自己确认上下文，
     * 否则会把别的学生的掌握度混进来。对外的错题本/掌握度请用下面那个带
     * {@code studentId} 的版本。
     */
    @Query("""
            select i from ReviewItemEntity i
            where i.planId in (
                select p.id from ReviewPlanEntity p where p.courseId = :courseId
            )
            order by i.planId desc, i.seq asc
            """)
    List<ReviewItemEntity> findByCourseId(@Param("courseId") Long courseId);

    /**
     * 按课程 + 学生查复习项。
     *
     * <p>给错题本用：错题本要带上每个知识点的 {@code reviewItemId} 与
     * {@code mastery}，才能让页面直接 PATCH 掌握度。而"这张错题单是谁的"
     * 必须由学生维度限定——同一门课不同学生的复习计划是彼此独立的，
     * 只按 courseId 查会把别人计划里的条目也捞出来。
     */
    @Query("""
            select i from ReviewItemEntity i
            where i.planId in (
                select p.id from ReviewPlanEntity p
                where p.courseId = :courseId and p.studentId = :studentId
            )
            order by i.planId desc, i.seq asc
            """)
    List<ReviewItemEntity> findByCourseIdAndStudentId(
            @Param("courseId") Long courseId,
            @Param("studentId") Long studentId);
}
