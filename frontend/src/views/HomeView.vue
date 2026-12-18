<script setup lang="ts">
/**
 * 落地页：项目说明 + 服务连通检查。
 *
 * 作用：验证「前端能起来 + 能连上后端」。
 * 登录后由各功能页接管；这个页面是未登录访问时的门面。
 */
import { onMounted, ref } from 'vue'
import { getHealth } from '@/api/health'

type HealthState = 'checking' | 'up' | 'down'

const health = ref<HealthState>('checking')
const detail = ref<string>('')

const features = [
  {
    index: '01',
    title: '资料库',
    desc: '建课、传课件、分文件夹。上传完自动解析切片并建立索引，进度可见。',
  },
  {
    index: '02',
    title: '带引用的问答',
    desc: '先检索再回答，每句结论都能点回原文页码；资料里没有的，直说没有。',
  },
  {
    index: '03',
    title: '针对性复习',
    desc: '从课件里抽考点，按天排成计划；答错的知识点次日再练，掌握度越高出现越少。',
  },
]

onMounted(async () => {
  try {
    const res = await getHealth()
    health.value = res.ok ? 'up' : 'down'
    detail.value = `后端服务正常 · ${res.time}`
  } catch (e) {
    health.value = 'down'
    detail.value = '后端服务未连通，请确认服务已启动'
  }
})
</script>

<template>
  <main class="landing">
    <div class="hero">
      <div class="hero-glow" aria-hidden="true" />

      <header class="hero-top">
        <span class="seal" aria-hidden="true">渡</span>
        <div class="hero-brand">
          <span class="hero-name">知渡</span>
          <span class="hero-sub">教学支持系统</span>
        </div>
        <router-link to="/login" class="hero-cta">教师 / 学生登录 →</router-link>
      </header>

      <div class="hero-body">
        <p class="hero-kicker">浙理 AI 校园黑客大赛 · 赛题一</p>
        <h1>
          给学习通装一个<br />
          <em>会查资料、会讲出处</em><br />
          还会排复习的助教。
        </h1>
        <p class="hero-tagline">
          课件传上来，它就只认你这份资料：答得出页码，排得出计划，
          找不到就告诉你找不到。
        </p>
        <div class="hero-actions">
          <router-link to="/login" class="btn primary">开始使用</router-link>
          <router-link to="/login?tab=register" class="btn ghost">注册账号</router-link>
        </div>
      </div>

      <section class="status" aria-live="polite">
        <span class="dot" :class="health" />
        <span class="status-text">
          <span v-if="health === 'checking'">正在检查服务连通性…</span>
          <span v-else-if="health === 'up'">服务正常</span>
          <span v-else>服务异常</span>
        </span>
        <small v-if="detail">{{ detail }}</small>
      </section>
    </div>

    <section class="features">
      <article v-for="f in features" :key="f.title" class="feature">
        <span class="feature-index">{{ f.index }}</span>
        <div class="feature-body">
          <h2>{{ f.title }}</h2>
          <p>{{ f.desc }}</p>
        </div>
      </article>
    </section>

    <footer class="foot">
      <p>知渡 · 教学支持系统</p>
      <p class="foot-note">搜索走本地 BM25 + 向量召回，措辞交给大模型；引用可溯源到具体页码。</p>
    </footer>
  </main>
</template>

<style scoped>
.landing {
  min-height: 100vh;
  background: var(--paper);
}

/* ============ Hero（墨青） ============ */
.hero {
  position: relative;
  overflow: hidden;
  padding: 34px 56px 46px;
  background: var(--ink-900);
  color: #dbe9e6;
}

.hero-glow {
  position: absolute;
  top: -30%;
  right: -8%;
  width: 640px;
  height: 640px;
  z-index: 0;
  background: radial-gradient(
    circle at center,
    color-mix(in srgb, var(--accent-400) 28%, transparent) 0%,
    transparent 62%
  );
  pointer-events: none;
}

/* 底部细纹，收一下边缘 */
.hero::after {
  content: '';
  position: absolute;
  inset: auto 0 0 0;
  height: 120px;
  background: repeating-linear-gradient(
    to right,
    rgba(255, 255, 255, 0.04) 0 1px,
    transparent 1px 14px
  );
  pointer-events: none;
}

.hero-top,
.hero-body,
.status {
  position: relative;
  z-index: 1;
}

.hero-top {
  display: flex;
  align-items: center;
  gap: 12px;
}

.seal {
  width: 40px;
  height: 40px;
  flex: 0 0 40px;
  display: grid;
  place-items: center;
  border-radius: 11px;
  background: var(--accent-400);
  color: var(--ink-950);
  font-family: var(--font-serif);
  font-size: 22px;
  font-weight: 700;
  line-height: 1;
  box-shadow: inset 0 0 0 1px rgba(255, 255, 255, 0.35), 0 3px 12px rgba(0, 0, 0, 0.3);
}

.hero-brand {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.hero-name {
  font-family: var(--font-serif);
  font-size: 20px;
  font-weight: 700;
  letter-spacing: 0.1em;
  color: #f3fbf9;
  line-height: 1.2;
}

.hero-sub {
  font-size: 10.5px;
  letter-spacing: 0.18em;
  color: #7f9c96;
}

.hero-cta {
  margin-left: auto;
  padding: 8px 14px;
  border: 1px solid rgba(255, 255, 255, 0.2);
  border-radius: 8px;
  color: #dbe9e6;
  font-size: 12.5px;
  text-decoration: none;
  transition: background 0.15s, border-color 0.15s;
}

.hero-cta:hover {
  background: rgba(255, 255, 255, 0.09);
  border-color: rgba(255, 255, 255, 0.36);
}

.hero-body {
  max-width: 760px;
  padding: 62px 0 54px;
}

.hero-kicker {
  margin: 0 0 18px;
  font-size: 11.5px;
  letter-spacing: 0.2em;
  color: var(--accent-400);
}

.hero h1 {
  margin: 0 0 22px;
  font-family: var(--font-serif);
  font-size: clamp(34px, 4.4vw, 54px);
  font-weight: 700;
  line-height: 1.28;
  letter-spacing: 0.01em;
  color: #f6fcfa;
}

.hero h1 em {
  font-style: normal;
  color: var(--accent-400);
  /* 用一道下划线标注，像批注 */
  background-image: linear-gradient(
    transparent 66%,
    color-mix(in srgb, var(--accent-400) 32%, transparent) 66%
  );
  background-repeat: no-repeat;
  background-size: 100% 100%;
  padding-bottom: 2px;
}

.hero-tagline {
  margin: 0 0 30px;
  max-width: 54ch;
  font-size: 15px;
  line-height: 1.8;
  color: #a9c0bb;
}

.hero-actions {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.btn {
  padding: 10px 20px;
  border-radius: 9px;
  font-size: 13.5px;
  font-weight: 600;
  text-decoration: none;
  transition: background 0.15s, border-color 0.15s, transform 0.15s, box-shadow 0.15s;
}

.btn.primary {
  background: var(--accent-400);
  color: var(--ink-950);
  box-shadow: 0 3px 14px rgba(60, 196, 177, 0.26);
}

.btn.primary:hover {
  background: #57d2c1;
  transform: translateY(-1px);
  box-shadow: 0 5px 18px rgba(60, 196, 177, 0.32);
}

.btn.ghost {
  border: 1px solid rgba(255, 255, 255, 0.24);
  color: #dbe9e6;
}

.btn.ghost:hover {
  background: rgba(255, 255, 255, 0.08);
  border-color: rgba(255, 255, 255, 0.4);
}

/* 状态条：贴在 hero 底部，像一条安静的指示灯 */
.status {
  display: flex;
  align-items: center;
  gap: 9px;
  flex-wrap: wrap;
  padding-top: 22px;
  border-top: 1px solid rgba(255, 255, 255, 0.1);
  font-size: 12.5px;
  color: #9db6b1;
}

.status-text {
  color: #cfe2de;
  font-weight: 550;
}

.status small {
  margin-left: 6px;
  font-size: 11.5px;
  color: #718d87;
  font-variant-numeric: tabular-nums;
}

.dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--text-3);
  flex-shrink: 0;
}

.dot.up {
  background: #3fd08a;
  box-shadow: 0 0 0 3px rgba(63, 208, 138, 0.18);
}

.dot.down {
  background: #f0705f;
  box-shadow: 0 0 0 3px rgba(240, 112, 95, 0.18);
}

.dot.checking {
  background: #e6b450;
  animation: breathe 1.4s ease-in-out infinite;
}

@keyframes breathe {
  50% {
    opacity: 0.35;
  }
}

/* ============ 三块能力 ============ */
.features {
  max-width: 1040px;
  margin: 0 auto;
  padding: 52px 40px 8px;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0;
}

.feature {
  display: flex;
  gap: 16px;
  padding: 8px 30px;
  border-left: 1px solid var(--line);
}

.feature:first-child {
  padding-left: 0;
  border-left: 0;
}

.feature:last-child {
  padding-right: 0;
}

.feature-index {
  flex: 0 0 auto;
  padding-top: 3px;
  font-family: var(--font-mono);
  font-size: 11px;
  letter-spacing: 0.06em;
  color: var(--accent-600);
}

.feature-body h2 {
  margin: 0 0 8px;
  font-size: 16px;
  font-weight: 650;
  letter-spacing: -0.01em;
  color: var(--text);
}

.feature-body p {
  margin: 0;
  font-size: 13.5px;
  line-height: 1.75;
  color: var(--text-2);
}

/* ============ 页脚 ============ */
.foot {
  max-width: 1040px;
  margin: 44px auto 0;
  padding: 22px 40px 40px;
  border-top: 1px solid var(--line);
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 20px;
  flex-wrap: wrap;
}

.foot p {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-2);
}

.foot-note {
  color: var(--text-3);
  font-size: 12px;
}

/* ============ 窄屏 ============ */
@media (max-width: 900px) {
  .hero {
    padding: 22px 22px 30px;
  }

  .hero-body {
    padding: 40px 0 36px;
  }

  .hero-tagline {
    font-size: 14px;
  }

  .features {
    grid-template-columns: 1fr;
    padding: 32px 22px 8px;
    gap: 0;
  }

  .feature,
  .feature:first-child,
  .feature:last-child {
    padding: 20px 0;
    border-left: 0;
    border-top: 1px solid var(--line);
  }

  .feature:first-child {
    border-top: 0;
    padding-top: 0;
  }

  .foot {
    padding: 20px 22px 34px;
    margin-top: 28px;
  }
}

@media (max-width: 520px) {
  .hero-cta {
    display: none;
  }

  .hero h1 {
    font-size: 30px;
  }
}
</style>
