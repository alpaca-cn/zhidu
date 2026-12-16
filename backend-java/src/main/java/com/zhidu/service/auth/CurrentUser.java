package com.zhidu.service.auth;

/**
 * 当前登录用户（请求级上下文）。
 *
 * <p>由 {@code JwtAuthInterceptor} 在校验 token 后写入 {@link ThreadLocal}，
 * 请求结束时必须清除。Controller 通过 {@link #get()} 取，
 * 不必每个方法都加一个 {@code @RequestAttribute} 参数。
 *
 * <h3>为什么用 ThreadLocal 而不是给方法加参数</h3>
 * 权限判断在很多层都要用到（Controller 判角色、Service 判课程成员）。
 * 一路传参数会污染所有方法签名；ThreadLocal 让它"隐式可得"。
 *
 * <p><b>风险与规避</b>：ThreadLocal 在复用线程的容器里不清就是内存泄漏 +
 * 串号（A 的请求读到 B 的身份，比崩溃更糟）。所以写入和清除必须成对出现，
 * 放在拦截器的 {@code preHandle} / {@code afterCompletion} 里，
 * 且 {@code afterCompletion} 在异常时也会被调用。
 *
 * <p>{@code Async} 线程不继承 ThreadLocal，异步任务里取不到用户身份——
 * 这是有意的，异步任务不应代表某个用户做权限判断，需要身份时在入队时写进 payload。
 */
public final class CurrentUser {

    private static final ThreadLocal<Principal> HOLDER = new ThreadLocal<>();

    private CurrentUser() {
    }

    /**
     * 已认证用户。
     *
     * @param userId   用户 ID
     * @param username 登录名
     * @param role     TEACHER / STUDENT / ADMIN
     * @param name     显示名（real_name，缺失时回落为 username）
     */
    public record Principal(Long userId, String username, String role, String name) {

        public boolean isTeacher() {
            return "TEACHER".equals(role) || "ADMIN".equals(role);
        }

        public boolean isAdmin() {
            return "ADMIN".equals(role);
        }
    }

    public static void set(Principal principal) {
        HOLDER.set(principal);
    }

    /** 取当前用户；未登录返回 null（公开接口会走到这里）。 */
    public static Principal get() {
        return HOLDER.get();
    }

    /**
     * 取当前用户，未登录直接抛。
     *
     * <p>用于"这个接口一定需要登录"的场景。抛 {@link UnauthorizedException}
     * 由全局异常处理器转成 401，比返回 null 让调用方各自判空更不容易漏。
     */
    public static Principal require() {
        Principal p = HOLDER.get();
        if (p == null) {
            throw new UnauthorizedException("未登录");
        }
        return p;
    }

    public static Long requireUserId() {
        return require().userId();
    }

    public static void clear() {
        HOLDER.remove();
    }

    /** 未认证。由全局异常处理器映射为 401 + {@code UNAUTHENTICATED}。 */
    public static class UnauthorizedException extends RuntimeException {
        public UnauthorizedException(String message) {
            super(message);
        }
    }

    /** 无权访问。由全局异常处理器映射为 403 + {@code FORBIDDEN}。 */
    public static class ForbiddenException extends RuntimeException {
        public ForbiddenException(String message) {
            super(message);
        }
    }
}
