package com.zhidu.service.storage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 原始文件存储。
 *
 * <p>D1/D2 一直只落解析后的切片（chunks），原始二进制没有保存，导致「预览」
 * 只能看解析文本、看不到文件原本的样子。2026-12-19 补：上传时把原文件
 * 存到本地目录（容器里挂一个数据卷），供预览与下载使用。
 *
 * <p>路径：{@code {root}/{documentId}/{fileName}}。按文档 id 分目录，
 * 删除文档时整目录删掉即可，不会误伤别的文档。
 *
 * <p>为什么不用 MinIO：slim compose 不跑 MinIO（省 256MB），
 * 单机演示用本地目录足够，且不引入额外服务。
 */
@Service
public class FileStorageService {

    private static final Logger log = LoggerFactory.getLogger(FileStorageService.class);

    private final Path root;

    public FileStorageService(@Value("${zhidu.storage.dir:./data/files}") String dir) {
        this.root = Paths.get(dir).toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            log.warn("创建文件存储目录失败 {}: {}", root, e.getMessage());
        }
        log.info("原文件存储目录: {}", root);
    }

    /** 保存文档原文件，返回相对 key（{@code {docId}/{fileName}}）。 */
    public String save(Long documentId, String fileName, InputStream in) throws IOException {
        String safeName = sanitize(fileName);
        Path dir = root.resolve(String.valueOf(documentId)).normalize();
        if (!dir.startsWith(root)) {
            throw new IOException("非法路径");
        }
        Files.createDirectories(dir);
        Path target = dir.resolve(safeName).normalize();
        if (!target.startsWith(dir)) {
            throw new IOException("非法文件名");
        }
        Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        String key = documentId + "/" + safeName;
        log.info("原文件已保存: {} ({} 字节)", key, Files.size(target));
        return key;
    }

    /** 取文档原文件路径；不存在返回 null。 */
    public Path pathOf(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return null;
        }
        Path p = root.resolve(objectKey).normalize();
        if (!p.startsWith(root) || !Files.isRegularFile(p)) {
            return null;
        }
        return p;
    }

    /** 删除文档目录。 */
    public void deleteByDocument(Long documentId) {
        Path dir = root.resolve(String.valueOf(documentId)).normalize();
        if (!dir.startsWith(root) || !Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 清理失败不影响主流程
                }
            });
        } catch (IOException e) {
            log.warn("清理文档原文件失败 docId={}: {}", documentId, e.getMessage());
        }
    }

    private static String sanitize(String fileName) {
        String name = fileName == null ? "file" : fileName.replace('\\', '/');
        int idx = name.lastIndexOf('/');
        if (idx >= 0) {
            name = name.substring(idx + 1);
        }
        // 去掉控制字符和路径分隔符；保留中文与点号
        name = name.replaceAll("[\\p{Cntrl}]", "").replace("..", "_").trim();
        return name.isEmpty() ? "file" : name;
    }
}
