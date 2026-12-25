package com.zhidu.controller;

import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.zhidu.common.ApiResponse;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.upload.ChunkUploadService;

/**
 * 分片上传 / 断点续传接口（所有接口都需要登录，按当前用户隔离）。
 *
 * <pre>
 * POST   /api/v1/uploads/init                     初始化/续传会话 → chunkSize + uploadedChunks
 * GET    /api/v1/uploads/{uploadId}               查询已上传分片（uploadId = 文件 MD5）
 * POST   /api/v1/uploads/{uploadId}/chunks        上传一个分片（multipart: file + index）
 * POST   /api/v1/uploads/{uploadId}/merge         合并 → 校验 MD5 → 复用现有入库链路
 * DELETE /api/v1/uploads/{uploadId}               取消上传并清理临时分片
 * </pre>
 *
 * <p>兼容性：原有整文件上传 {@code POST /api/v1/documents} 保留，脚本/旧客户端不受影响；
 * 网页端切换为分片上传。
 */
@RestController
@RequestMapping("/api/v1/uploads")
public class ChunkUploadController {

    private final ChunkUploadService chunkUploadService;

    public ChunkUploadController(ChunkUploadService chunkUploadService) {
        this.chunkUploadService = chunkUploadService;
    }

    @PostMapping("/init")
    public ApiResponse<Map<String, Object>> init(@RequestBody(required = false) ChunkUploadService.InitRequest req) {
        CurrentUser.Principal me = CurrentUser.require();
        return ApiResponse.ok(chunkUploadService.initUpload(req, me.userId()));
    }

    @GetMapping("/{uploadId}")
    public ApiResponse<Map<String, Object>> status(@PathVariable String uploadId) {
        CurrentUser.Principal me = CurrentUser.require();
        return ApiResponse.ok(chunkUploadService.getStatus(uploadId, me.userId()));
    }

    @PostMapping(value = "/{uploadId}/chunks", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Map<String, Object>> uploadChunk(
            @PathVariable String uploadId,
            @RequestParam("index") int index,
            @RequestParam("file") MultipartFile file) {
        CurrentUser.Principal me = CurrentUser.require();
        return ApiResponse.ok(chunkUploadService.uploadChunk(uploadId, index, file, me.userId()));
    }

    @PostMapping("/{uploadId}/merge")
    public ApiResponse<Map<String, Object>> merge(
            @PathVariable String uploadId,
            @RequestBody(required = false) ChunkUploadService.MergeRequest req) {
        CurrentUser.Principal me = CurrentUser.require();
        return ApiResponse.ok(chunkUploadService.mergeUpload(uploadId, req, me.userId()));
    }

    @DeleteMapping("/{uploadId}")
    public ApiResponse<Map<String, Object>> cancel(@PathVariable String uploadId) {
        CurrentUser.Principal me = CurrentUser.require();
        return ApiResponse.ok(chunkUploadService.cancelUpload(uploadId, me.userId()));
    }
}
