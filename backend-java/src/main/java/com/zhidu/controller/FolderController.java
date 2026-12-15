package com.zhidu.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.zhidu.common.ApiResponse;
import com.zhidu.entity.FolderEntity;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.folder.FolderService;

/**
 * 文件夹接口（docs/08 §3.3）。
 *
 * <pre>
 * GET    /api/v1/folders?courseId=&ownerType=   -> {tree:[...]}
 * POST   /api/v1/folders                        -> {folderId,path}
 * PATCH  /api/v1/folders/{id}                   -> {folderId,path}
 * DELETE /api/v1/folders/{id}                   -> {ok:true}
 * </pre>
 *
 * <h3>为什么用 PATCH 而不是 PUT</h3>
 * 重命名和移动都是<b>部分更新</b>：只想改名字时不该被迫传 parentId。
 * PUT 语义是全量替换，用它意味着"没传的字段置空"，
 * 前端改个名字就会把文件夹挪到根目录——这类 bug 非常难发现。
 */
@RestController
@RequestMapping("/api/v1/folders")
public class FolderController {

    private final FolderService folderService;
    private final DocumentRepository documentRepository;

    public FolderController(FolderService folderService,
                            DocumentRepository documentRepository) {
        this.folderService = folderService;
        this.documentRepository = documentRepository;
    }

    /**
     * 文件夹树。
     *
     * <p>{@code ownerType} 缺省按 COURSE 处理（资料库的主场景是课程资料）。
     * {@code courseId} 为 COURSE 时必填，为 USER 时忽略并使用当前登录用户 id。
     */
    @GetMapping
    public ApiResponse<Map<String, Object>> tree(
            @RequestParam(name = "courseId", required = false) Long courseId,
            @RequestParam(name = "ownerType", defaultValue = "COURSE") String ownerType) {

        CurrentUser.Principal me = CurrentUser.require();
        FolderEntity.OwnerType type = FolderService.ownerTypeOf(ownerType);

        Long ownerId;
        if (type == FolderEntity.OwnerType.COURSE) {
            if (courseId == null) {
                throw new IllegalArgumentException("ownerType=COURSE 时 courseId 必填");
            }
            ownerId = courseId;
        } else {
            ownerId = me.userId();
        }

        // 读权限：课程资料任何成员可读；个人库仅本人
        if (type == FolderEntity.OwnerType.COURSE) {
            folderService.assertCourseTeacher(ownerId, me);
        }

        List<FolderService.TreeNode> tree = folderService.tree(type, ownerId);
        List<Map<String, Object>> treeView = new ArrayList<>(tree.size());
        for (FolderService.TreeNode n : tree) {
            treeView.add(toView(n));
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ownerType", type.name());
        data.put("ownerId", ownerId);
        data.put("tree", treeView);
        return ApiResponse.ok(data);
    }

    /** 新建文件夹。 */
    @PostMapping
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        CurrentUser.Principal me = CurrentUser.require();

        FolderEntity.OwnerType type = FolderService.ownerTypeOf(str(body.get("ownerType")));
        Long parentId = lng(body.get("parentId"));
        String name = str(body.get("name"));

        Long ownerId;
        if (type == FolderEntity.OwnerType.COURSE) {
            Long courseId = lng(body.get("courseId"));
            if (courseId == null) {
                throw new IllegalArgumentException("ownerType=COURSE 时 courseId 必填");
            }
            folderService.assertCourseTeacher(courseId, me);
            ownerId = courseId;
        } else {
            ownerId = me.userId();
        }

        FolderEntity f = folderService.create(type, ownerId, parentId, name);
        return ApiResponse.ok(Map.of("folderId", f.getId(), "path", f.getPath()));
    }

    /** 重命名 / 移动（部分更新）。 */
    @PatchMapping("/{id}")
    public ApiResponse<Map<String, Object>> patch(@PathVariable Long id,
                                                  @RequestBody Map<String, Object> body) {
        CurrentUser.Principal me = CurrentUser.require();
        FolderEntity existing = folderService.get(id);
        folderService.assertWritable(existing, me);

        FolderEntity result = existing;
        String name = str(body.get("name"));
        if (name != null && !name.isBlank()) {
            result = folderService.rename(id, name);
        }
        // parentId 用 containsKey 判断，而不是判断是否为 null：
        // 显式传 null 表示"移到根级"，和"没传这个字段"是两种意图
        if (body.containsKey("parentId")) {
            result = folderService.move(id, lng(body.get("parentId")));
        }

        return ApiResponse.ok(Map.of(
                "folderId", result.getId(),
                "path", result.getPath(),
                "name", result.getName()));
    }

    /**
     * 删除文件夹（级联子目录）。
     *
     * <p><b>不删文档</b>：把受影响的文档 folderId 置空（移到根），
     * 并在响应里告诉调用方有多少个。资料是原始材料，不能因为删了个目录就丢。
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        FolderEntity f = folderService.get(id);
        folderService.assertWritable(f, me);

        // 先记下会被解绑的文档数，再删（删完就查不到了）
        List<Long> subtreeIds = folderService.subtreeIds(id);
        long affectedDocs = 0;
        for (Long fid : subtreeIds) {
            affectedDocs += documentRepository.findByFolderIdOrderByCreatedAtDesc(fid).size();
        }

        // 解绑文档：把 folderId 清空，document 留在课程资料库里
        for (Long fid : subtreeIds) {
            var docs = documentRepository.findByFolderIdOrderByCreatedAtDesc(fid);
            for (var d : docs) {
                d.setFolderId(null);
                documentRepository.save(d);
            }
        }

        FolderService.DeleteResult r = folderService.delete(id);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        data.put("folderCount", r.folderCount());
        data.put("detachedDocuments", affectedDocs);
        return ApiResponse.ok(data);
    }

    private static Map<String, Object> toView(FolderService.TreeNode n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", n.id());
        m.put("name", n.name());
        m.put("path", n.path());
        m.put("depth", n.depth());
        List<Map<String, Object>> kids = new ArrayList<>(n.children().size());
        for (FolderService.TreeNode c : n.children()) {
            kids.add(toView(c));
        }
        m.put("children", kids);
        return m;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long lng(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : Long.parseLong(s);
    }
}
