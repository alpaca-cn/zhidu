package com.zhidu.service.auth;

import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zhidu.entity.UserEntity;
import com.zhidu.repository.UserRepository;

import io.jsonwebtoken.Claims;

/**
 * 账号业务：注册、登录、当前用户。
 *
 * <p>三条产品规则，都体现在代码里：
 * <ul>
 *   <li><b>角色由注册时自选，但 ADMIN 不能自选</b>——学生能在注册页点出管理员
 *       是权限漏洞，不是便利</li>
 *   <li><b>用户名重复返回 CONFLICT</b>，不是"静默登录成功"。
 *       后者会让用户以为自己注册成功了，其实是进了别人的账号（如果密码恰好对上）</li>
 *   <li><b>登录失败不区分"用户不存在"和"密码错"</b>，统一"用户名或密码错误"，
 *       避免把用户名是否注册泄露出去</li>
 * </ul>
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /**
     * 计时对齐用的固定 BCrypt 哈希。
     *
     * <p>明文是 {@code zhidu-timing-dummy}，没有任何账号用它。
     * 它的唯一作用是让"用户不存在"这条分支也真的跑一遍 BCrypt，
     * 使响应耗时与"密码错误"分支接近。
     *
     * <p>写死一个合法哈希而不是随机生成：生成本身要花 30–60ms，
     * 那会让这条分支反而更慢，起不到对齐作用。
     */
    private static final String TIMING_DUMMY_HASH =
            "$2a$10$7EqJtq98hPqEX7fNZaFWoO1dxfL4YtLqWQr0VZBqXKxzzzzzzzzzz";

    /** 密码最短长度。注册与改密共用同一个口径，避免两处不一致。 */
    private static final int MIN_PASSWORD_LENGTH = 6;

      private final UserRepository userRepository;
      private final PasswordService passwordService;
      private final JwtService jwtService;

      /** 注册后自动加入公共资料库 + 开钱包（可选注入，避免影响单测）。 */
      private com.zhidu.service.course.PublicLibraryService publicLibrary;
      private com.zhidu.service.wallet.WalletService wallet;

      @org.springframework.beans.factory.annotation.Autowired(required = false)
      public void setPublicLibrary(com.zhidu.service.course.PublicLibraryService publicLibrary) {
          this.publicLibrary = publicLibrary;
      }

      @org.springframework.beans.factory.annotation.Autowired(required = false)
      public void setWallet(com.zhidu.service.wallet.WalletService wallet) {
          this.wallet = wallet;
      }

    public AuthService(UserRepository userRepository,
                       PasswordService passwordService,
                       JwtService jwtService) {
        this.userRepository = userRepository;
        this.passwordService = passwordService;
        this.jwtService = jwtService;
    }

    /** 登录结果。 */
    public record LoginResult(String token, long expiresIn, UserView user) {
    }

    /** 对外暴露的用户信息，<b>不含密码哈希</b>。 */
    public record UserView(Long id, String name, String role, String username) {
        public static UserView of(UserEntity u) {
            return new UserView(
                    u.getId(),
                    u.getRealName() == null ? u.getUsername() : u.getRealName(),
                    u.getRole().name(),
                    u.getUsername());
        }
    }

    /**
     * 注册。
     *
     * @throws ConflictException 用户名已存在
     */
    @Transactional
    public Long register(String username, String rawPassword, String role, String realName) {
        String name = username == null ? "" : username.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("用户名不能为空");
        }
        if (rawPassword == null || rawPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("密码至少 " + MIN_PASSWORD_LENGTH + " 位");
        }
        if (userRepository.existsByUsername(name)) {
            throw new ConflictException("用户名已被占用: " + name);
        }

        UserEntity u = new UserEntity();
        u.setUsername(name);
        u.setPassword(passwordService.hash(rawPassword));
        u.setRole(parseRole(role));
          u.setRealName(realName == null || realName.isBlank() ? name : realName.trim());
          userRepository.save(u);

          // 新用户默认加入公共资料库（有预置 docx/pdf 资料可直接问答），并开钱包送新手额度
          try {
              if (publicLibrary != null) {
                  publicLibrary.joinPublicCourse(u.getId());
              }
              if (wallet != null) {
                  wallet.ensureAccount(u.getId());
              }
          } catch (Exception e) {
              log.warn("注册后初始化公共资料库/钱包失败: {}", e.getMessage());
          }

          log.info("注册成功 id={} username={} role={}", u.getId(), name, u.getRole());
          return u.getId();
      }

    /**
     * 角色解析。
     *
     * <p>只接受 TEACHER / STUDENT；其它一律按 STUDENT 处理。
     * <b>拒绝 ADMIN</b> 是硬规则——注册接口对外开放，
     * 允许自选管理员等于把后台交给互联网。
     */
    private static UserEntity.Role parseRole(String role) {
        if (role == null) {
            return UserEntity.Role.STUDENT;
        }
        return switch (role.trim().toUpperCase()) {
            case "TEACHER" -> UserEntity.Role.TEACHER;
            default -> UserEntity.Role.STUDENT;
        };
    }

    /** 登录。失败统一抛 {@link InvalidCredentialException}。 */
    @Transactional(readOnly = true)
    public LoginResult login(String username, String rawPassword) {
        String name = username == null ? "" : username.trim();
        Optional<UserEntity> found = userRepository.findByUsername(name);

        // 用户不存在时也走一次哈希校验，让响应时间接近，
        // 避免"用户名存在时明显更慢"被用来枚举账号。
        // 这里必须是一个格式合法的 BCrypt 哈希，否则 matches 会立刻返回 false，
        // 那点时间差反而暴露了"用户不存在"。
        if (found.isEmpty()) {
            passwordService.matches(rawPassword, TIMING_DUMMY_HASH);
            throw new InvalidCredentialException("用户名或密码错误");
        }

        UserEntity u = found.get();
        if (!passwordService.matches(rawPassword, u.getPassword())) {
            throw new InvalidCredentialException("用户名或密码错误");
        }

        String token = jwtService.issue(
                u.getId(), u.getUsername(), u.getRole().name(), u.getRealName());
        log.info("登录成功 id={} username={} role={}", u.getId(), u.getUsername(), u.getRole());
        return new LoginResult(token, jwtService.ttlSeconds(), UserView.of(u));
    }

    /**
     * 修改自己的密码（2026-12-19 补）。
     *
     * <p><b>为什么必须验旧密码</b>：token 被复制走后，攻击者能调这个接口。
     * 只验 token 就改密等于把账号永久交出去；验旧密码后，
     * 攻击者还得先知道原密码，攻击价值大幅下降。
     *
     * <p><b>为什么新密码不能与原密码相同</b>：不是为了"更安全"这种空话，
     * 而是防止用户把改密页当成"确认密码"页反复提交，
     * 结果以为自己改了、实际没改。
     *
     * <p>改密不吊销已有 token（这里的返回值不回传新 token）：
     * 用户可能还有别的设备在线，强制全部下线体验很差。
     * 想让旧 token 立刻失效的话，前端在改密成功后主动调
     * {@code POST /auth/logout} 即可——那是另一个明确动作。
     *
     * @throws InvalidCredentialException 旧密码不对
     * @throws IllegalArgumentException   新密码太短 / 与原密码相同
     */
    @Transactional
    public void changePassword(Long userId, String oldPassword, String newPassword) {
        UserEntity u = userRepository.findById(userId)
                .orElseThrow(() -> new InvalidCredentialException("用户不存在"));

        if (!passwordService.matches(oldPassword, u.getPassword())) {
            throw new InvalidCredentialException("当前密码不正确");
        }
        if (newPassword == null || newPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException(
                    "新密码至少 " + MIN_PASSWORD_LENGTH + " 位");
        }
        if (passwordService.matches(newPassword, u.getPassword())) {
            throw new IllegalArgumentException("新密码不能与当前密码相同");
        }

        u.setPassword(passwordService.hash(newPassword));
        u.setUpdatedAt(java.time.LocalDateTime.now());
        userRepository.save(u);
        log.info("修改密码 user={} username={}", userId, u.getUsername());
    }

    /** 从已校验的 claims 恢复用户视图（{@code GET /auth/me}）。 */
    @Transactional(readOnly = true)
    public UserView me(Claims claims) {
        Long claimed = claims.get("uid", Long.class);
        if (claimed == null) {
            // 兼容 subject 存的是字符串的情况
            String sub = claims.getSubject();
            if (sub == null) {
                throw new InvalidCredentialException("token 缺少用户标识");
            }
            claimed = Long.parseLong(sub);
        }
        // 用 final 局部变量进 lambda：uid 在上面被重新赋值过，不是 effectively final
        final Long uid = claimed;
        UserEntity u = userRepository.findById(uid)
                .orElseThrow(() -> new InvalidCredentialException("用户不存在: " + uid));
        return UserView.of(u);
    }

    /** 用户名冲突 -> 409 CONFLICT。 */
    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }

    /** 凭证无效 -> 401 UNAUTHENTICATED。 */
    public static class InvalidCredentialException extends RuntimeException {
        public InvalidCredentialException(String message) {
            super(message);
        }
    }
}
