package com.zhidu.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 异步与定时任务开关。
 *
 * <p>如果不加 {@code @EnableScheduling}，{@code VectorizeJob} 上的
 * {@code @Scheduled} 不会生效——定时器压根不启动，表现为"文档永远停在 PENDING"，
 * 且没有任何报错，很难排查。
 */
@Configuration
@EnableScheduling
@EnableAsync
public class SchedulingConfig {
}
