package com.zhidu.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import com.zhidu.service.auth.AuthService;
import com.zhidu.service.auth.CurrentUser;
import com.zhidu.service.auth.LoginThrottleService;

/**
 * 全局异常映射。
 *
 * <h3>为什么需要它</h3>
 * 没有它，Controller 抛异常时 Spring 返回的是自带的
 * {@code {"timestamp":...,"status":500,"error":"Internal Server Error","path":...}}，
 * 和我们的 {@link ApiResponse} 信封不一致——前端得写两套解析逻辑。
 *
 * <p>更实际的问题是<b>错误码对不上</b>：docs/08 §七 定了一套
 * {@code UNAUTHENTICATED / FORBIDDEN / CONFLICT ...}，前端按这些码做跳转
 * （401 去登录页、403 提示无权）。Spring 默认只给 HTTP status，
 * 前端还得自己映射一遍。这里一次性对齐。
 *
 * <h3>顺序问题</h3>
 * 具体的异常类型写在前面，{@link Exception} 兜底放最后。
 * Spring 按最具体的匹配选 handler，与声明顺序无关，但读起来更清楚。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 未登录 / token 无效。 */
    @ExceptionHandler({CurrentUser.UnauthorizedException.class,
            AuthService.InvalidCredentialException.class})
    public ResponseEntity<ApiResponse<Void>> handleUnauthenticated(RuntimeException e) {
        return build(HttpStatus.UNAUTHORIZED, ApiResponse.ErrorCode.UNAUTHENTICATED, e.getMessage());
    }

    /** 无权访问（越权、学生查班级数据）。 */
    @ExceptionHandler(CurrentUser.ForbiddenException.class)
    public ResponseEntity<ApiResponse<Void>> handleForbidden(CurrentUser.ForbiddenException e) {
        return build(HttpStatus.FORBIDDEN, ApiResponse.ErrorCode.FORBIDDEN, e.getMessage());
    }

    /** 用户名重复、重复加入课程。 */
    @ExceptionHandler(AuthService.ConflictException.class)
    public ResponseEntity<ApiResponse<Void>> handleConflict(AuthService.ConflictException e) {
        return build(HttpStatus.CONFLICT, ApiResponse.ErrorCode.CONFLICT, e.getMessage());
    }

    /** 资源不存在。 */
    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotFound(NotFoundException e) {
        return build(HttpStatus.NOT_FOUND, ApiResponse.ErrorCode.NOT_FOUND, e.getMessage());
    }

    /**
     * 被限流（登录失败次数过多 / 注册过于频繁）。
     *
     * <p>用 <b>429</b> 而不是 400：前端据此区分"你填错了"和"你先别填了"，
     * 后者不该清空输入框，也不该让用户以为自己密码错了。
     * 同时带上 {@code Retry-After} 头，浏览器和 curl 都能直接读到要等多久。
     */
    @ExceptionHandler(LoginThrottleService.ThrottledException.class)
    public ResponseEntity<ApiResponse<Void>> handleThrottled(
            LoginThrottleService.ThrottledException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(e.retryAfterSeconds()))
                .body(ApiResponse.fail(
                        ApiResponse.ErrorCode.RATE_LIMITED, e.getMessage()));
    }

    /** 参数错误：缺参数、类型不匹配、@Valid 校验失败、手工校验失败。 */
    @ExceptionHandler({
            IllegalArgumentException.class,
            IllegalStateException.class,
            MethodArgumentNotValidException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception e) {
        String msg = e instanceof MethodArgumentNotValidException manve
                ? manve.getBindingResult().getFieldErrors().stream()
                        .map(f -> f.getField() + " " + f.getDefaultMessage())
                        .findFirst()
                        .orElse("参数校验失败")
                : e.getMessage();
        return build(HttpStatus.BAD_REQUEST, ApiResponse.ErrorCode.INVALID_ARGUMENT, msg);
    }

    /** 上传超限。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleTooLarge(MaxUploadSizeExceededException e) {
        return build(HttpStatus.BAD_REQUEST, ApiResponse.ErrorCode.INVALID_ARGUMENT,
                "文件超过大小上限");
    }

    /** 兜底。绝不把堆栈返回给前端。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception e) {
        log.error("未预期的异常", e);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, ApiResponse.ErrorCode.INTERNAL,
                "服务内部错误，请查看服务端日志");
    }

    private static ResponseEntity<ApiResponse<Void>> build(
            HttpStatus status, ApiResponse.ErrorCode code, String message) {
        return ResponseEntity.status(status)
                .body(ApiResponse.fail(code, message == null ? code.name() : message));
    }

    /** 资源不存在 -> 404 NOT_FOUND。 */
    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }
}
