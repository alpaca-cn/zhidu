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
import com.zhidu.entity.CourseEntity;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.course.AuthzService;
import com.zhidu.service.course.CourseService;

/**
 * 课程与成员接口（docs/08 §3.2）。
 *
 * <pre>
 * GET  /api/v1/courses                 我的课程
 * POST /api/v1/courses                 建课（教师）
 * GET  /api/v1/courses/{id}            课程详情
 * POST /api/v1/courses/{id}/members    加入 / 添加成员
 * GET  /api/v1/courses/{id}/members    成员列表
 * GET  /api/v1/courses/{id}/access     权限自检
 * GET  /api/v1/courses/{id}/stats      班级学情（教师）
 * PATCH /api/v1/courses/{id}           改名 / 改学期 / 改描述
 * DELETE /api/v1/courses/{id}?force=   删课
 * DELETE /api/v1/courses/{id}/members/{userId|me}  移除成员 / 自己退课
 * </pre>
 *
 * <p>"加入课程"是向成员集合添加一个成员，所以是
 * {@code POST /courses/{id}/members}，不是 {@code /courses/{id}/join}
 * ——后者是动词，且把"资源"藏在路径名里。
 */
@RestController
@RequestMapping("/api/v1/courses")
public class CourseController {

    private final CourseService courseService;
    private final AuthzService authzService;
    private final com.zhidu.service.stats.LearningStatsService statsService;

    public CourseController(CourseService courseService,
                            AuthzService authzService,
                            com.zhidu.service.stats.LearningStatsService statsService) {
        this.courseService = courseService;
        this.authzService = authzService;
        this.statsService = statsService;
    }

    /** 我的课程。教师=我教的，学生=我加入的。 */
    @GetMapping
    public ApiResponse<Map<String, Object>> list() {
        CurrentUser.Principal me = CurrentUser.require();
        List<CourseService.CourseBrief> items = courseService.myCourses(me);

        List<Map<String, Object>> view = new ArrayList<>(items.size());
        for (CourseService.CourseBrief c : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.id());
            m.put("name", c.name());
            m.put("code", c.code());
            m.put("term", c.term());
            m.put("role", c.role());
            m.put("teacherName", c.teacherName());
            m.put("memberCount", c.memberCount());
            view.add(m);
        }
        return ApiResponse.ok(Map.of("items", view, "total", view.size()));
    }

    /** 建课（仅教师）。 */
    @PostMapping
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        CurrentUser.Principal me = CurrentUser.require();
        CourseEntity c = courseService.create(
                str(body.get("name")),
                str(body.get("code")),
                str(body.get("term")),
                str(body.get("description")),
                me);
        return ApiResponse.ok(Map.of("courseId", c.getId(), "inviteCode", c.getInviteCode()));
    }

    /** 课程详情。 */
    @GetMapping("/{id}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        CourseService.CourseDetail d = courseService.detail(id, me);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.id());
        m.put("name", d.name());
        m.put("code", d.code());
        m.put("term", d.term());
        m.put("teacherName", d.teacherName());
        m.put("memberCount", d.memberCount());
        m.put("documentCount", d.documentCount());
        // 只有教师能看到邀请码（null 时前端不渲染该区块）
        m.put("inviteCode", d.inviteCode());
        m.put("description", d.description());
        return ApiResponse.ok(m);
    }

    /**
     * 加入课程 / 添加成员。
     *
     * <p>同一个路径承担两种语义，靠请求体区分：
     * <ul>
     *   <li>{@code {inviteCode}} —— 学生自助加入（任何登录用户）</li>
     *   <li>{@code {username, role}} —— 教师添加指定用户</li>
     * </ul>
     * 这样契约里只保留一个"向成员集合添加"的入口，不必开两条路径。
     */
    @PostMapping("/{id}/members")
    public ApiResponse<Map<String, Object>> addMember(@PathVariable Long id,
                                                      @RequestBody Map<String, Object> body) {
        CurrentUser.Principal me = CurrentUser.require();

        String username = str(body.get("username"));
        if (username != null && !username.isBlank()) {
            // 教师添加模式
            Long userId = courseService.addMember(id, username, str(body.get("role")), me);
            return ApiResponse.ok(Map.of("ok", true, "userId", userId, "mode", "teacher-add"));
        }

        // 自助加入模式
        courseService.join(id, str(body.get("inviteCode")), me);
        return ApiResponse.ok(Map.of("ok", true, "mode", "self-join"));
    }

    /**
     * 用邀请码加入课程（<b>学生自助</b>）。
     *
     * <pre>POST /api/v1/courses/join  {"inviteCode":"AB12CD"}</pre>
     *
     * <p><b>为什么需要这条独立接口</b>（2026-12-19 补）：
     * {@code POST /courses/{id}/members} 也能自助加入，但它要求调用方
     * 知道 courseId。而<b>学生恰恰不知道</b>——他就是靠邀请码进来的，
     * 手里只有一串 6 位码。原来前端因此无法实现"输入邀请码加入"，
     * 学生空态写着"请老师把邀请码发给你"却没有输入框。
     *
     * <p>路径用 {@code /join} 而不是 {@code /members}：
     * 这是一次"凭码入课"的动作，语义上不属于某个已知课程的成员集合。
     * 字面量路径在 Spring 里优先于 {@code /{id}}，不会与课程详情混淆。
     */
    @PostMapping("/join")
    public ApiResponse<Map<String, Object>> joinByCode(@RequestBody Map<String, Object> body) {
        CurrentUser.Principal me = CurrentUser.require();

        String code = str(body.get("inviteCode"));
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("邀请码不能为空");
        }

        CourseEntity joined = courseService.joinByCode(code, me);
        return ApiResponse.ok(Map.of(
                "ok", true,
                "courseId", joined.getId(),
                "name", joined.getName()));
    }

    /**
     * 修改课程元信息（教师 / 管理员）。
     *
     * <pre>PATCH /api/v1/courses/{id}  {"name":"...","description":"...","term":"..."}</pre>
     *
     * <p>用 PATCH 而不是 PUT：只改传上来的字段，没传的保持原样。
     * 用 PUT 的话语义上要求传全量，前端漏传一个字段就会被当成"清空"。
     */
    @PatchMapping("/{id}")
    public ApiResponse<Map<String, Object>> update(@PathVariable Long id,
                                                   @RequestBody Map<String, Object> body) {
        CurrentUser.Principal me = CurrentUser.require();
        CourseEntity c = courseService.update(
                id, str(body.get("name")), str(body.get("description")), str(body.get("term")), me);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("name", c.getName());
        m.put("code", c.getCode());
        m.put("term", c.getTerm());
        m.put("description", c.getDescription());
        return ApiResponse.ok(m);
    }

    /**
     * 删除课程（教师 / 管理员）。
     *
     * <pre>DELETE /api/v1/courses/{id}?force=false</pre>
     *
     * <p>课程下还有资料时默认拒绝（{@code force=false}）。
     * 这是有意的摩擦：删课不可逆，而"课程里还有 12 份资料"
     * 这种提示能拦住大部分误操作。
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable Long id,
                                                   @RequestParam(defaultValue = "false") boolean force) {
        CurrentUser.Principal me = CurrentUser.require();
        String name = courseService.delete(id, force, me);
        return ApiResponse.ok(Map.of("ok", true, "name", name));
    }

    /**
     * 移除成员 / 退课。
     *
     * <pre>
     * DELETE /api/v1/courses/{id}/members/{userId}   教师踢人
     * DELETE /api/v1/courses/{id}/members/me         自己退课
     * </pre>
     *
     * <p>{@code me} 是字面量路径，Spring 会优先匹配它而不是
     * {@code /{userId}}；但它没法直接转成 Long，所以这里单独收一个
     * 字符串参数再自己判。
     */
    @DeleteMapping("/{id}/members/{target}")
    public ApiResponse<Map<String, Object>> removeMember(@PathVariable Long id,
                                                         @PathVariable String target) {
        CurrentUser.Principal me = CurrentUser.require();
        Long targetUserId = "me".equalsIgnoreCase(target) ? me.userId() : parseId(target);
        String name = courseService.removeMember(id, targetUserId, me);
        return ApiResponse.ok(Map.of("ok", true, "name", name));
    }

    /** 成员列表。 */
    @GetMapping("/{id}/members")
    public ApiResponse<Map<String, Object>> members(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        List<CourseService.MemberView> list = courseService.members(id, me);

        List<Map<String, Object>> view = new ArrayList<>(list.size());
        for (CourseService.MemberView m : list) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("userId", m.userId());
            item.put("name", m.name());
            item.put("role", m.role());
            view.add(item);
        }
        return ApiResponse.ok(Map.of("items", view, "total", view.size()));
    }

    /**
     * 权限自检：当前用户能否读这门课的资料。
     *
     * <p>前端路由守卫用。比让前端自己推导"我是成员吗"更可靠——
     * 权限的唯一口径在后端。
     */
    @GetMapping("/{id}/access")
    public ApiResponse<Map<String, Object>> access(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        boolean member = authzService.isCourseMember(id, me.userId());
        boolean teacher = authzService.isCourseTeacher(id, me.userId());
        return ApiResponse.ok(Map.of(
                "courseId", id,
                "member", member,
                "teacher", teacher || me.isAdmin(),
                "canManageMaterials", teacher || me.isAdmin()));
    }

    /**
     * 班级学情（教师端页面用）。
     *
     * <p><b>与 {@code /internal/v1/.../stats} 的区别</b>：那个是给 Python Agent
     * 用的内网接口，走 {@code X-Internal-Token}；这个是给<b>浏览器</b>用的，
     * 走 JWT，所以必须校验"你是不是这门课的老师"——学情是别人的学习数据，
     * 普通学生不能看全班的。
     *
     * <p>老师看自己教的课、ADMIN 看任何课。
     */
    @GetMapping("/{id}/stats")
    public ApiResponse<Map<String, Object>> stats(@PathVariable Long id) {
        CurrentUser.Principal me = CurrentUser.require();
        // ADMIN 放行；其余必须是这门课的教师
        if (!me.isAdmin()) {
            authzService.requireCourseTeacher(id, me);
        }

        var cs = statsService.forCourse(id);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("courseId", id);
        out.put("studentCount", cs.studentCount());
        out.put("avgScore", cs.avgScore());
        out.put("weakPoints", cs.weakPoints());
        out.put("note", cs.note());

        List<Map<String, Object>> rows = new ArrayList<>(cs.students().size());
        for (var s : cs.students()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("studentId", s.studentId());
            row.put("name", s.studentName());
            row.put("score", s.score());
            row.put("knowledgePoints", s.knowledgePoints());
            row.put("reviewedPoints", s.reviewedPoints());
            row.put("quizAccuracy", s.quizAccuracy());
            row.put("quizTotal", s.quizTotal());
            row.put("wrongTotal", s.wrongTotal());
            row.put("weakPoints", s.weakPoints());
            row.put("note", s.note());
            rows.add(row);
        }
        out.put("students", rows);
        return ApiResponse.ok(out);
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /** 路径参数里的用户 id：非数字时给 400 而不是 500。 */
    private static Long parseId(String raw) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("用户 ID 格式不正确: " + raw);
        }
    }
}
