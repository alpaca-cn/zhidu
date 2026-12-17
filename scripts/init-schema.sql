-- ============================================================
-- 知渡 ZhiDu · 建库脚本
-- 依据 docs/04-执行计划-知渡.md §3
-- 特性：中文全文检索用 MySQL ngram 分词（无 Elasticsearch）
-- ============================================================

-- 必须放在最前面：告诉 MySQL 这个脚本是 UTF-8 的。
--
-- 没有这行时，客户端（尤其 Windows 下的 mysql.exe 或 docker exec 的默认连接）
-- 会按 latin1 解析脚本内容，中文种子数据（张老师、操作系统）被存成
-- "å¼ è€ å¸ˆ" 这种双重编码。文件本身是对的，坏在传输环节。
--
-- 踩过：页面显示用户名乱码、课程名乱码，但接口返回的 JSON 里
-- HEX() 查出来是 C3A5C2BC... 而不是 E5BCA0...，才定位到是双重编码。
SET NAMES utf8mb4;

CREATE DATABASE IF NOT EXISTS zhidu
  DEFAULT CHARACTER SET utf8mb4
  DEFAULT COLLATE utf8mb4_unicode_ci;

USE zhidu;

-- ------------------------------------------------------------
-- 1. 账号与组织
-- ------------------------------------------------------------

CREATE TABLE IF NOT EXISTS users (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  username      VARCHAR(64)  NOT NULL,
  password      VARCHAR(128) NOT NULL COMMENT 'BCrypt',
  role          ENUM('TEACHER','STUDENT','ADMIN') NOT NULL DEFAULT 'STUDENT',
  real_name     VARCHAR(64)  NULL,
  student_no    VARCHAR(32)  NULL COMMENT '脱敏存储，如 2024***1288',
  avatar        VARCHAR(255) NULL,
  created_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户';

CREATE TABLE IF NOT EXISTS org_tags (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  name        VARCHAR(64) NOT NULL,
  parent_id   BIGINT NULL,
  type        ENUM('COLLEGE','CLASS','COURSE') NOT NULL DEFAULT 'CLASS',
  created_by  BIGINT NULL,
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_parent (parent_id),
  CONSTRAINT fk_org_parent FOREIGN KEY (parent_id) REFERENCES org_tags(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='组织标签树（学院/班级/课程）';

CREATE TABLE IF NOT EXISTS user_org_tags (
  user_id     BIGINT NOT NULL,
  org_tag_id  BIGINT NOT NULL,
  role_in_tag VARCHAR(32) NULL,
  PRIMARY KEY (user_id, org_tag_id),
  KEY idx_org (org_tag_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户-组织标签';

-- ------------------------------------------------------------
-- 2. 课程与资料
-- ------------------------------------------------------------

CREATE TABLE IF NOT EXISTS courses (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  name        VARCHAR(128) NOT NULL,
  code        VARCHAR(64)  NULL,
  term        VARCHAR(32)  NULL COMMENT '如 2026-2027-1',
  teacher_id  BIGINT NOT NULL,
  org_tag_id  BIGINT NULL,
  invite_code VARCHAR(16) NOT NULL,
  description TEXT NULL,
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_invite (invite_code),
  KEY idx_teacher (teacher_id),
  CONSTRAINT fk_course_teacher FOREIGN KEY (teacher_id) REFERENCES users(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='课程';

CREATE TABLE IF NOT EXISTS course_members (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  course_id  BIGINT NOT NULL,
  user_id    BIGINT NOT NULL,
  role       ENUM('TEACHER','STUDENT') NOT NULL DEFAULT 'STUDENT',
  joined_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_course_user (course_id, user_id),
  KEY idx_user (user_id),
  CONSTRAINT fk_member_course FOREIGN KEY (course_id) REFERENCES courses(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='课程成员';

-- 文件夹：物化路径，path 形如 /1/5/12/
CREATE TABLE IF NOT EXISTS folders (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  owner_type  ENUM('COURSE','USER') NOT NULL,
  owner_id    BIGINT NOT NULL COMMENT 'COURSE->courses.id, USER->users.id',
  parent_id   BIGINT NULL,
  name        VARCHAR(128) NOT NULL,
  path        VARCHAR(512) NOT NULL,
  depth       INT NOT NULL DEFAULT 0,
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_owner (owner_type, owner_id),
  KEY idx_parent (parent_id),
  KEY idx_path (path(64))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='文件夹树（物化路径）';

CREATE TABLE IF NOT EXISTS documents (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  file_md5      CHAR(32) NOT NULL,
  name          VARCHAR(255) NOT NULL,
  ext           VARCHAR(16)  NULL,
  size_bytes    BIGINT NOT NULL DEFAULT 0,
  folder_id     BIGINT NULL,
  course_id     BIGINT NULL,
  owner_id      BIGINT NOT NULL,
  scope         ENUM('PERSONAL','COURSE','PUBLIC') NOT NULL DEFAULT 'COURSE',
  status        ENUM('UPLOADING','MERGING','PARSING','COMPLETED','FAILED') NOT NULL DEFAULT 'UPLOADING',
  vector_status ENUM('PENDING','PROCESSING','COMPLETED','FAILED') NOT NULL DEFAULT 'PENDING',
  chunk_count   INT NOT NULL DEFAULT 0,
  object_key    VARCHAR(512) NULL COMMENT 'MinIO 对象路径',
  error_msg     VARCHAR(1024) NULL,
  created_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_md5_owner (file_md5, owner_id),
  KEY idx_folder (folder_id),
  KEY idx_course (course_id),
  KEY idx_vector_status (vector_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='文档';

-- 切片：向量直接存 BLOB（4 字节/维浮点），启动时加载进内存做暴力检索
CREATE TABLE IF NOT EXISTS chunks (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  document_id  BIGINT NOT NULL,
  folder_id    BIGINT NULL,
  course_id    BIGINT NULL,
  chunk_index  INT NOT NULL,
  text         MEDIUMTEXT NOT NULL,
  page_no      INT NULL,
  vector       BLOB NULL COMMENT 'float[1024]，1024*4=4096 字节',
  vector_dim   INT NULL,
  created_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_document (document_id),
  KEY idx_course (course_id),
  KEY idx_folder (folder_id),
  -- 中文全文索引：必须 WITH PARSER ngram，否则中文按单字切分检索效果极差
  FULLTEXT KEY ft_text (text) WITH PARSER ngram
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='文档切片';

-- ------------------------------------------------------------
-- 3. 复习（核心模块）
-- ------------------------------------------------------------

CREATE TABLE IF NOT EXISTS review_plans (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  course_id    BIGINT NOT NULL,
  student_id   BIGINT NOT NULL,
  title        VARCHAR(255) NOT NULL,
  scope_json   TEXT NULL COMMENT '用户选的章节/文件夹范围',
  start_date   DATE NOT NULL,
  days         INT NOT NULL,
  daily_minutes INT NOT NULL DEFAULT 60,
  status       ENUM('PENDING','GENERATING','READY','FAILED') NOT NULL DEFAULT 'PENDING',
  error_msg    VARCHAR(1024) NULL,
  created_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_student (student_id),
  KEY idx_course (course_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='复习计划';

CREATE TABLE IF NOT EXISTS review_days (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  plan_id      BIGINT NOT NULL,
  day_index    INT NOT NULL COMMENT '第几天，从 1 开始',
  study_date   DATE NOT NULL,
  goal         VARCHAR(512) NULL,
  total_minutes INT NOT NULL DEFAULT 0,
  is_review_day TINYINT(1) NOT NULL DEFAULT 0 COMMENT '回顾日：只做错题',
  UNIQUE KEY uk_plan_day (plan_id, day_index),
  CONSTRAINT fk_day_plan FOREIGN KEY (plan_id) REFERENCES review_plans(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='复习计划的每一天';

CREATE TABLE IF NOT EXISTS review_items (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  day_id         BIGINT NOT NULL,
  plan_id        BIGINT NOT NULL,
  knowledge_point VARCHAR(128) NOT NULL,
  summary        TEXT NULL COMMENT 'AI 生成的摘要，≤300 字',
  source_chunks_json TEXT NULL COMMENT '引用的 chunk id 列表',
  evidence       TEXT NULL COMMENT '原文逐字摘抄，用于校验',
  est_minutes    INT NOT NULL DEFAULT 8,
  status         ENUM('TODO','DONE','SKIPPED') NOT NULL DEFAULT 'TODO',
  mastery        TINYINT NOT NULL DEFAULT 0 COMMENT '0未学 1模糊 2基本懂 3熟练',
  seq            INT NOT NULL DEFAULT 0,
  KEY idx_day (day_id),
  KEY idx_plan (plan_id),
  CONSTRAINT fk_item_day FOREIGN KEY (day_id) REFERENCES review_days(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='复习项（一个知识点）';

CREATE TABLE IF NOT EXISTS quiz_questions (
  id              BIGINT AUTO_INCREMENT PRIMARY KEY,
  review_item_id  BIGINT NULL,
  course_id       BIGINT NOT NULL,
  knowledge_point VARCHAR(128) NULL,
  stem            TEXT NOT NULL,
  options_json    TEXT NOT NULL COMMENT '["A...","B...","C...","D..."]',
  answer          TINYINT NOT NULL COMMENT '正确选项下标 0-3',
  explanation     TEXT NULL,
  source_chunk_id BIGINT NULL,
  difficulty      ENUM('EASY','MID','HARD') NOT NULL DEFAULT 'MID',
  created_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_item (review_item_id),
  KEY idx_course (course_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='自测题';

CREATE TABLE IF NOT EXISTS quiz_attempts (
  id          BIGINT AUTO_INCREMENT PRIMARY KEY,
  question_id BIGINT NOT NULL,
  student_id  BIGINT NOT NULL,
  chosen      TINYINT NOT NULL,
  correct     TINYINT(1) NOT NULL,
  created_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_student (student_id),
  KEY idx_question (question_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='答题记录';

CREATE TABLE IF NOT EXISTS mistakes (
  id              BIGINT AUTO_INCREMENT PRIMARY KEY,
  student_id      BIGINT NOT NULL,
  course_id       BIGINT NOT NULL,
  knowledge_point VARCHAR(128) NOT NULL,
  wrong_count     INT NOT NULL DEFAULT 1,
  last_wrong_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_mistake (student_id, course_id, knowledge_point),
  KEY idx_student (student_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='错题本（按知识点聚合）';

-- ------------------------------------------------------------
-- 4. 作业（P1，有时间就做）
-- ------------------------------------------------------------

CREATE TABLE IF NOT EXISTS assignments (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  course_id  BIGINT NOT NULL,
  title      VARCHAR(255) NOT NULL,
  content    TEXT NULL,
  due_at     DATETIME NULL,
  created_by BIGINT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_course (course_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='作业';

CREATE TABLE IF NOT EXISTS submissions (
  id                BIGINT AUTO_INCREMENT PRIMARY KEY,
  assignment_id     BIGINT NOT NULL,
  student_id        BIGINT NOT NULL,
  content           TEXT NULL,
  file_id           BIGINT NULL,
  submitted_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  -- AI 草稿分与最终分**必须分列**：AI 输出不得直接作为成绩
  draft_score       DECIMAL(5,2) NULL COMMENT 'AI 草稿分，仅供参考',
  draft_comment     TEXT NULL COMMENT 'AI 分项意见',
  final_score       DECIMAL(5,2) NULL COMMENT '教师确认后的最终分',
  teacher_confirmed TINYINT(1) NOT NULL DEFAULT 0,
  confirmed_at      DATETIME NULL,
  UNIQUE KEY uk_assign_student (assignment_id, student_id),
  KEY idx_student (student_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='作业提交';

-- ------------------------------------------------------------
-- 5. 异步任务 / Agent / 额度
-- ------------------------------------------------------------

CREATE TABLE IF NOT EXISTS task_queue (
  id           BIGINT AUTO_INCREMENT PRIMARY KEY,
  type         VARCHAR(64) NOT NULL COMMENT 'PARSE / VECTORIZE / EXAM_POINTS / QUIZ',
  payload_json TEXT NOT NULL,
  status       ENUM('PENDING','RUNNING','DONE','FAILED','DEAD') NOT NULL DEFAULT 'PENDING',
  retry_count  INT NOT NULL DEFAULT 0,
  max_retry    INT NOT NULL DEFAULT 3,
  next_run_at  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  locked_at    DATETIME NULL,
  error_msg    VARCHAR(1024) NULL,
  created_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at   DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_status_next (status, next_run_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='异步任务队列（替代 Kafka）';

CREATE TABLE IF NOT EXISTS agent_runs (
  id         BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id     VARCHAR(64) NOT NULL,
  user_id    BIGINT NOT NULL,
  course_id  BIGINT NULL,
  skill_id   VARCHAR(64) NULL,
  status     ENUM('RUNNING','DONE','FAILED','CANCELLED') NOT NULL DEFAULT 'RUNNING',
  tokens_in  INT NOT NULL DEFAULT 0,
  tokens_out INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_run (run_id),
  KEY idx_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Agent 运行记录';

CREATE TABLE IF NOT EXISTS token_ledger (
  id            BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id       BIGINT NOT NULL,
  delta         BIGINT NOT NULL COMMENT '正数充值，负数消费',
  reason        VARCHAR(64) NOT NULL,
  balance_after BIGINT NOT NULL,
  created_at    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_user_time (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='额度流水';

-- ------------------------------------------------------------
-- 6. 种子数据（合成数据，供本地开发与演示）
-- ------------------------------------------------------------

INSERT IGNORE INTO users (id, username, password, role, real_name) VALUES
  (1, 'teacher01', '$2a$10$N.zmdr9k7uOCQb376NoUnuTJ8iAt6Z5EHsM8lE9lBOsl7iKTVKIUi', 'TEACHER', '张老师'),
  (2, 'student01', '$2a$10$N.zmdr9k7uOCQb376NoUnuTJ8iAt6Z5EHsM8lE9lBOsl7iKTVKIUi', 'STUDENT', '同学A'),
  (3, 'student02', '$2a$10$N.zmdr9k7uOCQb376NoUnuTJ8iAt6Z5EHsM8lE9lBOsl7iKTVKIUi', 'STUDENT', '同学B');
-- 上面三个账号的明文密码都是 123456（BCrypt），仅供本地开发，上线前必须改

INSERT IGNORE INTO courses (id, name, code, term, teacher_id, invite_code, description) VALUES
  (1, '操作系统', 'CS301', '2026-2027-1', 1, 'OS2026', '进程、死锁、内存管理、文件系统');

INSERT IGNORE INTO course_members (course_id, user_id, role) VALUES
  (1, 1, 'TEACHER'),
  (1, 2, 'STUDENT'),
  (1, 3, 'STUDENT');
