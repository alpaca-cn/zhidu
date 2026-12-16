package com.zhidu.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.ReviewDayEntity;

public interface ReviewDayRepository extends JpaRepository<ReviewDayEntity, Long> {

    List<ReviewDayEntity> findByPlanIdOrderByDayIndexAsc(Long planId);

    long countByPlanId(Long planId);
}
