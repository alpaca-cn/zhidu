package com.zhidu.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.ReviewItemEntity;

public interface ReviewItemRepository extends JpaRepository<ReviewItemEntity, Long> {

    List<ReviewItemEntity> findByDayIdOrderBySeqAsc(Long dayId);

    List<ReviewItemEntity> findByPlanIdOrderBySeqAsc(Long planId);

    /** 一个计划里出现过的全部知识点，用于"是否已排过"的去重。 */
    List<ReviewItemEntity> findByPlanIdAndKnowledgePoint(Long planId, String knowledgePoint);
}
