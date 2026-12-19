package com.zhidu.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.SubmissionEntity;

public interface SubmissionRepository extends JpaRepository<SubmissionEntity, Long> {

    /** 一个学生对一份作业只有一条（表上有唯一键）。 */
    Optional<SubmissionEntity> findByAssignmentIdAndStudentId(Long assignmentId, Long studentId);

    List<SubmissionEntity> findByAssignmentIdOrderBySubmittedAtAsc(Long assignmentId);

    List<SubmissionEntity> findByStudentIdAndAssignmentIdInOrderBySubmittedAtDesc(
            Long studentId, List<Long> assignmentIds);

    long countByAssignmentId(Long assignmentId);

    /** 待批改：有提交但教师还没确认。 */
    long countByAssignmentIdAndTeacherConfirmedFalse(Long assignmentId);

    void deleteByAssignmentId(Long assignmentId);
}
