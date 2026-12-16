package com.zhidu.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.zhidu.entity.CourseMemberEntity;

public interface CourseMemberRepository extends JpaRepository<CourseMemberEntity, Long> {

    Optional<CourseMemberEntity> findByCourseIdAndUserId(Long courseId, Long userId);

    boolean existsByCourseIdAndUserId(Long courseId, Long userId);

    List<CourseMemberEntity> findByCourseIdOrderByJoinedAtAsc(Long courseId);

    /** 我加入的全部课程（学生视角）。 */
    List<CourseMemberEntity> findByUserId(Long userId);

    long countByCourseId(Long courseId);

    /**
     * 我可见的课程 ID 列表——权限口径的唯一来源。
     *
     * <p>教师教的课和他作为成员加入的课都在 {@code course_members} 里
     * （建课时同时写一条 TEACHER 成员记录），所以这一个查询就够，
     * 不需要再并上 {@code courses.teacher_id}。
     *
     * <p>如果将来出现"课程建了但成员表没写"的脏数据，这个查询会漏掉那门课，
     * 表现为教师看不到自己刚建的课——所以建课必须<b>在同一事务里</b>
     * 同时写 courses 与 course_members。
     */
    @Query("select m.courseId from CourseMemberEntity m where m.userId = :userId")
    List<Long> findCourseIdsByUserId(@Param("userId") Long userId);
}
