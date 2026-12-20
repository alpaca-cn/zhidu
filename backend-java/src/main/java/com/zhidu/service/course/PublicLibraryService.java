package com.zhidu.service.course;

import java.io.InputStream;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.zhidu.entity.CourseEntity;
import com.zhidu.entity.CourseMemberEntity;
import com.zhidu.entity.DocumentEntity;
import com.zhidu.entity.UserEntity;
import com.zhidu.repository.CourseMemberRepository;
import com.zhidu.repository.CourseRepository;
import com.zhidu.repository.DocumentRepository;
import com.zhidu.repository.UserRepository;
import com.zhidu.service.parse.DocumentIngestService;

/**
 * 公共资料库（2026-12-19 补）。
 *
 * <p>用户反馈：新注册的账号（无论学生还是老师）知识库是空的，应该预先有一些
 * 公共资料（docx / pdf）。这里在应用启动时做两件事：
 * <ol>
 *   <li>确保存在一门「公共资料库」课程（邀请码 PUBLIC，所有登录用户可见）；</li>
 *   <li>把 classpath:public-library/ 下的预置资料（docx / pdf）逐份入库
 *       （解析 + 切片 + 向量化），已入库的不重复。</li>
 * </ol>
 *
 * <p>新用户注册后（以及服务启动时给存量用户）自动加入这门课，这样任何账号
 * 一进来就能看到公共资料并直接问答 / 复习。公共资料课程对所有人只读：
 * 学生不能删、不能改（删除权限要求上传者或课程教师，而课程教师是系统账号）。
 */
@Service
public class PublicLibraryService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PublicLibraryService.class);

    public static final String PUBLIC_COURSE_CODE = "PUBLIC";
    public static final String PUBLIC_INVITE = "PUBLIC";
    /** 预置资料清单（classpath:public-library/ 下）。 */
    private static final List<String> SEED_FILES = List.of(
            "01-操作系统学习指南.docx",
            "02-进程与线程知识速览.pdf",
            "03-死锁与银行家算法经典题解.pdf",
            "04-期末复习自测题.docx"
    );

    private final CourseRepository courseRepository;
    private final CourseMemberRepository courseMemberRepository;
    private final UserRepository userRepository;
      private final DocumentRepository documentRepository;
      private final DocumentIngestService ingestService;
      private final com.zhidu.service.task.VectorizeJob vectorizeJob;
      private final com.zhidu.service.storage.FileStorageService fileStorage;

      public PublicLibraryService(CourseRepository courseRepository,
                                  CourseMemberRepository courseMemberRepository,
                                  UserRepository userRepository,
                                  DocumentRepository documentRepository,
                                  DocumentIngestService ingestService,
                                  com.zhidu.service.task.VectorizeJob vectorizeJob,
                                  com.zhidu.service.storage.FileStorageService fileStorage) {
          this.courseRepository = courseRepository;
          this.courseMemberRepository = courseMemberRepository;
          this.userRepository = userRepository;
          this.documentRepository = documentRepository;
          this.ingestService = ingestService;
          this.vectorizeJob = vectorizeJob;
          this.fileStorage = fileStorage;
      }

    /** 取（或建）公共课程。 */
    @Transactional
    public CourseEntity ensurePublicCourse() {
        return courseRepository.findByInviteCode(PUBLIC_INVITE).orElseGet(() -> {
            // 教师用系统账号：取一个已有的教师，没有就建一个
            UserEntity teacher = userRepository.findAll().stream()
                    .filter(u -> u.getRole() == UserEntity.Role.TEACHER)
                    .findFirst()
                    .orElseGet(() -> {
                        UserEntity u = new UserEntity();
                        u.setUsername("system");
                        u.setPassword("$2a$10$N.zmdr9k7uOCQb376NoUnuTJ8iAt6Z5EHsM8lE9lBOsl7iKTVKIUi");
                        u.setRole(UserEntity.Role.TEACHER);
                        u.setRealName("公共资料库");
                        return userRepository.save(u);
                    });
            CourseEntity c = new CourseEntity();
            c.setName("公共资料库");
            c.setCode("PUBLIC");
            c.setTerm("常设");
            c.setTeacherId(teacher.getId());
            c.setInviteCode(PUBLIC_INVITE);
            c.setDescription("系统预置的公共学习资料，所有用户默认可见，可直接问答与复习。");
            c = courseRepository.save(c);
            CourseMemberEntity m = new CourseMemberEntity();
            m.setCourseId(c.getId());
            m.setUserId(teacher.getId());
            m.setRole(CourseMemberEntity.MemberRole.TEACHER);
            courseMemberRepository.save(m);
            log.info("已创建公共资料库课程 id={}", c.getId());
            return c;
        });
    }

    /** 把用户加入公共课程（幂等）。 */
    @Transactional
    public void joinPublicCourse(Long userId) {
        CourseEntity c = ensurePublicCourse();
        if (courseMemberRepository.existsByCourseIdAndUserId(c.getId(), userId)) {
            return;
        }
        CourseMemberEntity m = new CourseMemberEntity();
        m.setCourseId(c.getId());
        m.setUserId(userId);
        m.setRole(CourseMemberEntity.MemberRole.STUDENT);
        courseMemberRepository.save(m);
        log.info("用户 {} 自动加入公共资料库", userId);
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            CourseEntity c = ensurePublicCourse();
            // 1. 存量用户全部加入公共课程
            for (UserEntity u : userRepository.findAll()) {
                joinPublicCourse(u.getId());
            }
            // 2. 预置资料入库（已存在则跳过）
            for (String fileName : SEED_FILES) {
                try {
                    seedOne(c, fileName);
                } catch (Exception e) {
                    log.warn("预置资料 {} 入库失败: {}", fileName, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("公共资料库初始化失败: {}", e.getMessage());
        }
    }

    private void seedOne(CourseEntity c, String fileName) throws Exception {
        ClassPathResource res = new ClassPathResource("public-library/" + fileName);
        if (!res.exists()) {
            log.warn("预置资料不存在: {}", fileName);
            return;
        }
        // 已入库？按「课程 + 文件名」判断
        var existing = documentRepository.findByCourseIdOrderByCreatedAtDesc(c.getId()).stream()
                .filter(d -> fileName.equals(d.getName())).findFirst();
          if (existing.isPresent()) {
              DocumentEntity d = existing.get();
              // 上次启动时可能在「原文件目录权限不足 / 旧版本未保存原文件」情况下入库的，
              // 这里补存一次原文件，供「查看原文件」预览使用。
              boolean dirty = false;
              if (d.getObjectKey() == null || d.getObjectKey().isBlank()) {
                  try {
                      ClassPathResource r = new ClassPathResource("public-library/" + fileName);
                      if (r.exists()) {
                          try (InputStream in = r.getInputStream()) {
                              String key = fileStorage.save(d.getId(), fileName, in);
                              d.setObjectKey(key);
                              dirty = true;
                          }
                      }
                  } catch (Exception e) {
                      log.warn("补存预置资料原文件失败 {}: {}", fileName, e.getMessage());
                  }
              }
              // 文件大小与是否存了原文件无关：老版本 doIngest 从不写 size_bytes，
              // 所以这里必须独立判一次，否则知识库列表里预置资料的大小永远是 0。
              if (d.getSizeBytes() == null || d.getSizeBytes() == 0) {
                  try {
                      long len = res.contentLength();
                      if (len > 0) {
                          d.setSizeBytes(len);
                          dirty = true;
                      }
                  } catch (Exception e) {
                      log.warn("回填预置资料大小失败 {}: {}", fileName, e.getMessage());
                  }
              }
              if (dirty) {
                  d.setUpdatedAt(java.time.LocalDateTime.now());
                  documentRepository.save(d);
                  log.info("预置资料补正: {} → docId={} size={}", fileName, d.getId(), d.getSizeBytes());
              }
              // 上次启动时向量化可能没完成（比如外部 embedding 暂时不可用），补触发一次
              if (d.getVectorStatus() != DocumentEntity.VectorStatus.COMPLETED) {
                  vectorizeJob.vectorizeAsync(d.getId());
              }
              return;
          }
        String ext = fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase();
        String md5;
        byte[] bytes;
        try (InputStream in = res.getInputStream()) {
            bytes = in.readAllBytes();
        }
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
        md5 = java.util.HexFormat.of().formatHex(md.digest(bytes));
        var result = ingestService.ingest(new java.io.ByteArrayInputStream(bytes), fileName,
                c.getTeacherId(), c.getId(), null, DocumentEntity.Scope.PUBLIC, md5);
        vectorizeJob.vectorizeAsync(result.documentId());
        // 入库时把真实文件大小回填（上传接口传的是 MultipartFile 的元数据，种子入库没有）
        documentRepository.findById(result.documentId()).ifPresent(dd -> {
            dd.setSizeBytes((long) bytes.length);
            documentRepository.save(dd);
        });
        log.info("预置资料入库完成: {} → docId={} {} 页 {} 切片",
                fileName, result.documentId(), result.pageCount(), result.chunkCount());
    }
}
