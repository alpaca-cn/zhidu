<script setup lang="ts">
/**
 * 落地页（2026-12-19 改版）。
 *
 * 改动：
 *   1. 文案去「学习通」化——知渡是独立的教学支持系统，不是给别的平台装插件；
 *   2. 去掉「服务正常 / 后端服务正常 · 时间戳」状态条与底部技术脚注；
 *   3. 版心从 1160px 放大到整屏填充（hero 贴边铺满、内容按比例放大），
 *      不再「缩在屏幕中间、两边大片留白」。
 */
import { onMounted, ref } from 'vue'
import { getHealth } from '@/api/health'

const ready = ref(false)

const features = [
  {
    index: '01',
    title: '资料库',
    desc: '建课、传课件、分文件夹。上传完自动解析切片并建立索引，进度可见；公共资料库开箱即用。',
  },
  {
    index: '02',
    title: '带引用的问答',
    desc: '先检索再回答，每个结论都能点回原文页码，还能直接查看课件原文件；资料里没有的，直说没有。',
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
    ready.value = res.ok
  } catch {
    ready.value = false
  }
})
</script>

<template>
  <main class="landing">
    <!-- Hero：铺满整屏宽度 -->
    <section class="hero">
      <div class="hero-glow" aria-hidden="true" />
      <div class="hero-grid" aria-hidden="true" />

      <header class="hero-top">
        <span class="seal" aria-hidden="true">渡</span>
        <div class="hero-brand">
          <span class="hero-name">知渡</span>
          <span class="hero-sub">教学支持系统</span>
        </div>
        <nav class="hero-nav">
          <router-link to="/login" class="hero-cta">教师 / 学生登录 →</router-link>
        </nav>
      </header>

      <div class="hero-body">
        <p class="hero-kicker">AI 课程助教 · 资料到答案，一步到位</p>
        <h1>
          把课件放进来，<br />
          <em>让每一页知识</em><br />
          都能被问到、被记住。
        </h1>
        <p class="hero-tagline">
          知渡读懂你的课程资料：答得出出处、排得出复习计划、找得到薄弱点。
          资料里没有的，它会直接告诉你没有。
        </p>
        <div class="hero-actions">
          <router-link to="/login" class="btn primary">开始使用</router-link>
          <router-link to="/login?tab=register" class="btn ghost">注册账号</router-link>
        </div>
      </div>

      <div class="hero-foot">
        <span class="hero-foot-item"><b>资料库</b> 课程资料统一管理</span>
        <span class="hero-foot-sep" aria-hidden="true">·</span>
        <span class="hero-foot-item"><b>可溯源</b> 引用直达原文页码</span>
        <span class="hero-foot-sep" aria-hidden="true">·</span>
        <span class="hero-foot-item"><b>个性化</b> 按掌握度安排复习</span>
      </div>
    </section>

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
      <p class="foot-note">让每一份课件，都成为可被追问的知识。</p>
    </footer>
  </main>
</template>

<style scoped>
.landing {
  min-height: 100vh;
  background: var(--paper);
  display: flex;
  flex-direction: column;
}

/* ============ Hero：全宽铺满 ============ */
.hero {
  position: relative;
  overflow: hidden;
  width: 100%;
  padding: clamp(22px, 3vw, 40px) clamp(24px, 5vw, 88px) clamp(28px, 3.6vw, 56px);
  border-radius: 0 0 clamp(24px, 2.6vw, 40px) clamp(24px, 2.6vw, 40px);
  border: 0;
  border-bottom: 1px solid var(--glass-edge);
  background:
    linear-gradient(135deg, rgba(255, 255, 255, 0.96) 0%, rgba(245, 244, 255, 0.94) 46%, rgba(238, 240, 255, 0.96) 100%);
  box-shadow: var(--glass-shadow), inset 0 1px 0 rgba(255, 255, 255, 0.95);
  color: var(--text);
  display: flex;
  flex-direction: column;
  min-height: min(82vh, 820px);
}

.hero-glow {
  position: absolute;
  top: -34%;
  right: -4%;
  width: clamp(520px, 56vw, 900px);
  height: clamp(520px, 56vw, 900px);
  z-index: 0;
  background: radial-gradient(
    circle at center,
    rgba(124, 108, 255, 0.28) 0%,
    rgba(124, 108, 255, 0) 64%
  );
  pointer-events: none;
}

.hero-grid {
  position: absolute;
  inset: auto 0 0 0;
  height: 160px;
  background: repeating-linear-gradient(
    to right,
    rgba(100, 108, 255, 0.07) 0 1px,
    transparent 1px 22px
  );
  pointer-events: none;
  z-index: 0;
}

.hero-top,
.hero-body,
.hero-foot {
  position: relative;
  z-index: 1;
}

.hero-top {
  display: flex;
  align-items: center;
  gap: 13px;
}

.seal {
  width: 44px;
  height: 44px;
  flex: 0 0 44px;
  display: grid;
  place-items: center;
  border-radius: 13px;
  background: linear-gradient(140deg, #8b8cff, #646cff 72%);
  color: #fff;
  font-family: var(--font-serif);
  font-size: 24px;
  font-weight: 700;
  line-height: 1;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.45), 0 6px 16px rgba(100, 108, 255, 0.3);
}

.hero-brand {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.hero-name {
  font-family: var(--font-serif);
  font-size: 22px;
  font-weight: 700;
  letter-spacing: 0.1em;
  color: var(--text);
  line-height: 1.2;
}

.hero-sub {
  font-size: 11px;
  letter-spacing: 0.18em;
  color: var(--text-3);
}

.hero-nav {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 10px;
}

.hero-cta {
  padding: 10px 20px;
  border: 1px solid rgba(255, 255, 255, 0.85);
  border-radius: 11px;
  background: rgba(255, 255, 255, 0.7);
  color: var(--accent-700);
  font-size: 13.5px;
  font-weight: 600;
  text-decoration: none;
  box-shadow: 0 2px 10px rgba(37, 30, 78, 0.07);
  transition: background 0.15s, box-shadow 0.15s, transform 0.15s;
}

.hero-cta:hover {
  background: #fff;
  box-shadow: 0 6px 18px rgba(37, 30, 78, 0.12);
  transform: translateY(-1px);
}

/* Hero 正文：按比例放大 */
.hero-body {
  max-width: 1080px;
  padding: clamp(40px, 6vw, 96px) 0 clamp(36px, 5vw, 76px);
}

.hero-kicker {
  margin: 0 0 clamp(14px, 1.6vw, 22px);
  font-size: clamp(12px, 1vw, 15px);
  letter-spacing: 0.2em;
  color: var(--accent-700);
  font-weight: 600;
}

.hero h1 {
  margin: 0 0 clamp(18px, 2vw, 28px);
  font-family: var(--font-serif);
  font-size: clamp(40px, 5.6vw, 82px);
  font-weight: 700;
  line-height: 1.22;
  letter-spacing: 0.01em;
  color: var(--ink-950);
}

.hero h1 em {
  font-style: normal;
  color: var(--accent-600);
  background-image: linear-gradient(
    transparent 66%,
    color-mix(in srgb, var(--accent-400) 38%, transparent) 66%
  );
  background-repeat: no-repeat;
  background-size: 100% 100%;
  padding-bottom: 2px;
}

.hero-tagline {
  margin: 0 0 clamp(24px, 2.6vw, 38px);
  max-width: 62ch;
  font-size: clamp(15px, 1.3vw, 19px);
  line-height: 1.85;
  color: var(--text-2);
}

.hero-actions {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
}

.btn {
  padding: clamp(11px, 1vw, 15px) clamp(22px, 2vw, 34px);
  border-radius: 13px;
  font-size: clamp(14px, 1.05vw, 16px);
  font-weight: 600;
  text-decoration: none;
  transition: background 0.15s, border-color 0.15s, transform 0.15s, box-shadow 0.15s;
}

.btn.primary {
  background: linear-gradient(135deg, #5961f6, #646cff 60%, #8b8cff);
  color: #fff;
  box-shadow: 0 8px 20px rgba(100, 108, 255, 0.28), inset 0 1px 0 rgba(255, 255, 255, 0.28);
}

.btn.primary:hover {
  transform: translateY(-1px);
  box-shadow: 0 12px 26px rgba(100, 108, 255, 0.34), inset 0 1px 0 rgba(255, 255, 255, 0.28);
}

.btn.ghost {
  border: 1px solid var(--line-strong);
  background: rgba(255, 255, 255, 0.8);
  color: var(--text);
}

.btn.ghost:hover {
  background: #fff;
  border-color: var(--accent-400);
  box-shadow: 0 6px 16px rgba(37, 30, 78, 0.08);
}

/* 底部三个小卖点 */
.hero-foot {
  margin-top: auto;
  display: flex;
  align-items: center;
  gap: clamp(10px, 1.4vw, 20px);
  flex-wrap: wrap;
  font-size: clamp(12px, 1vw, 14px);
  color: var(--text-3);
}

.hero-foot-item b {
  color: var(--accent-700);
  font-weight: 700;
  margin-right: 6px;
}

.hero-foot-sep {
  opacity: 0.5;
}

/* ============ 三块能力：放大卡片 ============ */
.features {
  width: 100%;
  max-width: 1680px;
  margin: 0 auto;
  padding: clamp(20px, 2.2vw, 36px) clamp(24px, 5vw, 88px) 8px;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: clamp(14px, 1.6vw, 24px);
}

.feature {
  display: flex;
  gap: 16px;
  padding: clamp(20px, 2vw, 32px);
  border: 1px solid var(--line);
  border-radius: 20px;
  background: var(--surface);
  box-shadow: var(--shadow-1);
  transition: box-shadow 0.18s, transform 0.18s, border-color 0.18s;
}

.feature:hover {
  border-color: color-mix(in srgb, var(--accent-400) 45%, var(--line));
  box-shadow: var(--shadow-2);
  transform: translateY(-2px);
}

.feature-index {
  flex: 0 0 auto;
  padding-top: 4px;
  font-family: var(--font-mono);
  font-size: 12px;
  letter-spacing: 0.06em;
  color: var(--accent-600);
}

.feature-body h2 {
  margin: 0 0 10px;
  font-size: clamp(17px, 1.3vw, 21px);
  font-weight: 650;
  letter-spacing: -0.01em;
  color: var(--text);
}

.feature-body p {
  margin: 0;
  font-size: clamp(13.5px, 1vw, 15.5px);
  line-height: 1.8;
  color: var(--text-2);
}

/* ============ 页脚 ============ */
.foot {
  width: 100%;
  max-width: 1680px;
  margin: clamp(24px, 3vw, 44px) auto 0;
  padding: 22px clamp(24px, 5vw, 88px) 44px;
  border-top: 1px solid var(--line);
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 20px;
  flex-wrap: wrap;
}

.foot p {
  margin: 0;
  font-size: 13px;
  color: var(--text-2);
}

.foot-note {
  color: var(--text-3);
  font-size: 12.5px;
}

/* ============ 窄屏 ============ */
@media (max-width: 900px) {
  .hero {
    min-height: 0;
    padding: 20px 20px 28px;
    border-radius: 0 0 22px 22px;
  }

  .hero-body {
    padding: 36px 0 32px;
  }

  .features {
    grid-template-columns: 1fr;
    padding: 14px 14px 8px;
    gap: 10px;
  }

  .feature {
    padding: 18px;
  }

  .foot {
    padding: 20px 18px 34px;
    margin-top: 24px;
  }
}

@media (max-width: 520px) {
  .hero-cta {
    display: none;
  }

  .hero h1 {
    font-size: 34px;
  }
}
</style>
