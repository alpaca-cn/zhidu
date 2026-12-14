package com.zhidu;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 知渡 · Java 主服务（知识层）
 *
 * 端口 8081，仅内网暴露。
 * 职责：RAG 核心、复习生成、课程/文件夹/权限、作业。
 */
@SpringBootApplication
public class ZhiduApplication {

    public static void main(String[] args) {
        SpringApplication.run(ZhiduApplication.class, args);
    }
}
