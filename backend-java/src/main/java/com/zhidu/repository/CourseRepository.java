package com.zhidu.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.zhidu.entity.CourseEntity;

public interface CourseRepository extends JpaRepository<CourseEntity, Long> {

    Optional<CourseEntity> findByInviteCode(String inviteCode);

    boolean existsByInviteCode(String inviteCode);
}
