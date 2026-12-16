package com.zhidu.repository;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.zhidu.entity.TaskQueueEntity;

public interface TaskQueueRepository extends JpaRepository<TaskQueueEntity, Long> {

    /**
     * 取一批到点的待执行任务。
     *
     * <p>按 {@code nextRunAt} 升序而不是 id：重试任务会被推后到未来的某个时间点，
     * 按 id 取会让它一直排在队头，把后面的新任务饿死。
     *
     * <p>只取 PENDING：RUNNING 表示已被某个 worker 拿走，
     * 不能被第二个 worker 重复执行（那会导致同一文档被向量化两次）。
     *
     * <p>状态用参数传入而不是在 JPQL 里写枚举字面量——Hibernate 6 对嵌套枚举
     * 的 {@code Outer$Inner} 语法支持不稳定，传参最省事也最清晰。
     */
    @Query("""
            select t from TaskQueueEntity t
            where t.status = :status
              and t.nextRunAt <= :now
            order by t.nextRunAt asc, t.id asc
            """)
    List<TaskQueueEntity> findDue(@Param("status") TaskQueueEntity.TaskStatus status,
                                  @Param("now") LocalDateTime now,
                                  Pageable pageable);

    /**
     * 抢占一个任务：{@code PENDING -> RUNNING}。
     *
     * <p><b>必须用带状态条件的 UPDATE 而不是先查后改</b>：
     * 两个 worker 同时查到同一条 PENDING，各自 setStatus(RUNNING) 再 save，
     * 结果是两边都执行了一遍。带 {@code and t.status = :from} 的
     * UPDATE 让数据库来做这个原子判断，返回受影响行数，只有得 1 的那个执行。
     */
    @Modifying
    @Query("""
            update TaskQueueEntity t
            set t.status = :to,
                t.lockedAt = :now,
                t.updatedAt = :now
            where t.id = :id
              and t.status = :from
            """)
    int claim(@Param("id") Long id,
              @Param("from") TaskQueueEntity.TaskStatus from,
              @Param("to") TaskQueueEntity.TaskStatus to,
              @Param("now") LocalDateTime now);

    long countByStatus(TaskQueueEntity.TaskStatus status);

    List<TaskQueueEntity> findByStatusOrderByIdDesc(TaskQueueEntity.TaskStatus status);
}
