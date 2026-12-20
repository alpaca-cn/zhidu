<script setup lang="ts">
/**
 * 落地页（2026-12-20 重构）。
 *
 * 设计目标是「大公司官网首页」的质感，参考 Apple 产品页的叙事节奏：
 *
 *   1. 首屏只做一件事：一句足够大的话 + 两个按钮。不堆信息。
 *   2. 大标题用 clamp 撑到 88px，负字距、紧行高——大字号必须收紧，
 *      否则中文字距会散，失去「整块」的力量感。
 *   3. 进场是编排过的，不是所有元素一起淡入：
 *      标签 → 标题（逐行）→ 说明 → 按钮，每段间隔 90ms。
 *   4. 往下滚动时内容逐个「升起」，用 IntersectionObserver 触发，
 *      而不是一路 CSS 动画渲到底——滚到哪、哪才动。
 *   5. 背景用缓慢漂移的极光色斑 + 极细网格，
 *      让大面积留白不显得空洞。
 *
 * 动效为什么这么做（不是随便加的）：
 *   - 首屏进场是「首次访问」级别的事件，可以给足仪式感；
 *   - 滚动揭示是「解释性」动效，帮人理解区块之间的先后；
 *   - 全部只动 transform / opacity，走合成层，滚动时不掉帧。
 */
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { getHealth } from '@/api/health'

const ready = ref(false)
const revealed = ref<Set<number>>(new Set())
let observer: IntersectionObserver | null = null

const features = [
  {
    index: '01',
    title: '资料库',
    desc: '建课、传课件、分文件夹。上传完自动解析切片并建立索引，进度可见；公共资料库开箱即用。',
    accent: 'violet',
  },
  {
    index: '02',
    title: '带引用的问答',
    desc: '先检索再回答，每个结论都能点回原文页码，还能直接查看课件原文件；资料里没有的，直说没有。',
    accent: 'cyan',
  },
  {
    index: '03',
    title: '针对性复习',
    desc: '从课件里抽考点，按天排成计划；答错的知识点次日再练，掌握度越高出现越少。',
    accent: 'rose',
  },
]

function markIn(index: number): void {
  const next = new Set(revealed.value)
  next.add(index)
  revealed.value = next
}

onMounted(async () => {
  try {
    const res = await getHealth()
    ready.value = res.ok
  } catch {
    ready.value = false
  }

  // 滚动揭示：滚到视口 85% 处才触发，元素不会在屏幕外先把动画演完
  observer = new IntersectionObserver(
    (entries) => {
      for (const e of entries) {
        if (!e.isIntersecting) continue
        const idx = Number((e.target as HTMLElement).dataset.reveal)
        if (!Number.isNaN(idx)) markIn(idx)
        observer?.unobserve(e.target)
      }
    },
    { rootMargin: '0px 0px -15% 0px', threshold: 0.15 },
  )
  document.querySelectorAll('[data-reveal]').forEach((el) => observer?.observe(el))
})

onBeforeUnmount(() => {
  observer?.disconnect()
  observer = null
})
</script>

<template>
  <main class="landing">
    <!-- ============ Hero ============ -->
    <section class="hero">
      <!-- 极光：三团缓慢漂移的色斑，给大面积留白一点温度 -->
      <div class="aurora" aria-hidden="true">
        <span class="orb orb-a" />
        <span class="orb orb-b" />
        <span class="orb orb-c" />
      </div>
      <div class="grain" aria-hidden="true" />

      <header class="topbar">
        <div class="brand">
          <span class="seal" aria-hidden="true">渡</span>
          <span class="brand-name">知渡</span>
        </div>
        <nav class="topnav">
          <router-link to="/login" class="nav-login">教师 / 学生登录</router-link>
          <router-link to="/login?tab=register" class="nav-cta">
            免费开始
            <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M5 12h13M13 6l6 6-6 6" />
            </svg>
          </router-link>
        </nav>
      </header>

      <div class="hero-body">
        <p class="eyebrow">
          <span class="eyebrow-dot" aria-hidden="true" />
          {{ ready ? '服务正常' : '教学支持系统' }}
        </p>

        <h1 class="headline">
          <span class="line"><span class="line-inner">把课件放进来，</span></span>
          <span class="line"><span class="line-inner accent">让每一页知识</span></span>
          <span class="line"><span class="line-inner">都能被问到、被记住。</span></span>
        </h1>

        <p class="sub">
          一个只认你老师资料的 AI 助教。答案带原文页码，资料里没有的，它会直说没有。
        </p>

        <div class="actions">
          <router-link to="/login" class="btn-primary">
            <span>开始使用</span>
            <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M5 12h13M13 6l6 6-6 6" />
            </svg>
          </router-link>
          <router-link to="/login?tab=register" class="btn-secondary">注册账号</router-link>
        </div>

        <p class="hero-foot">无需安装 · 浏览器直接使用 · 支持 PPTX / PDF / DOCX</p>
      </div>

      <!-- 首屏底部的滚动提示：告诉人下面还有内容 -->
      <div class="scroll-hint" aria-hidden="true">
        <span class="scroll-rail"><span class="scroll-dot" /></span>
      </div>
    </section>

    <!-- ============ 能力 ============ -->
    <section class="features">
      <header class="section-head" data-reveal="0" :class="{ in: revealed.has(0) }">
        <p class="section-kicker">三项能力</p>
        <h2>从一堆课件，到一条能走完的复习路线</h2>
      </header>

      <div class="feature-grid">
        <article
          v-for="(f, i) in features"
          :key="f.title"
          class="feature"
          :class="[f.accent, { in: revealed.has(i + 1) }]"
          :data-reveal="i + 1"
        >
          <div class="feature-glow" aria-hidden="true" />
          <span class="feature-index">{{ f.index }}</span>
          <h3>{{ f.title }}</h3>
          <p>{{ f.desc }}</p>
        </article>
      </div>
    </section>

    <footer class="foot">
      <p>知渡 · 教学支持系统</p>
    </footer>
  </main>
</template>

<style scoped>
.landing {
  min-height: 100vh;
  background: var(--paper);
  display: flex;
  flex-direction: column;
  overflow-x: hidden;
}

/* ============ Hero ============ */
.hero {
  position: relative;
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  padding: clamp(20px, 2.4vw, 34px) clamp(22px, 5vw, 88px);
  background: linear-gradient(180deg, #fbfaff 0%, #f6f4fd 62%, #f7f6fb 100%);
  overflow: hidden;
  isolation: isolate;
}

/* 极光色斑 */
.aurora {
  position: absolute;
  inset: -20% -10% 0;
  z-index: -2;
  pointer-events: none;
  filter: blur(60px);
}

.orb {
  position: absolute;
  border-radius: 50%;
  opacity: 0.75;
  will-change: transform;
}

.orb-a {
  width: 46vw;
  height: 46vw;
  left: -8vw;
  top: -12vw;
  background: var(--aurora-1);
  animation: drift-a 22s var(--ease-in-out) infinite alternate;
}

.orb-b {
  width: 40vw;
  height: 40vw;
  right: -6vw;
  top: 4vw;
  background: var(--aurora-2);
  animation: drift-b 26s var(--ease-in-out) infinite alternate;
}

.orb-c {
  width: 36vw;
  height: 36vw;
  left: 34vw;
  bottom: -14vw;
  background: var(--aurora-3);
  animation: drift-c 30s var(--ease-in-out) infinite alternate;
}

@keyframes drift-a {
  to { transform: translate3d(6vw, 4vw, 0) scale(1.12); }
}
@keyframes drift-b {
  to { transform: translate3d(-7vw, 6vw, 0) scale(1.08); }
}
@keyframes drift-c {
  to { transform: translate3d(4vw, -5vw, 0) scale(1.15); }
}

/* 极细网格：让大片留白有"材质"，但不抢注意力 */
.grain {
  position: absolute;
  inset: 0;
  z-index: -1;
  pointer-events: none;
  background-image:
    linear-gradient(rgba(120, 110, 230, 0.045) 1px, transparent 1px),
    linear-gradient(90deg, rgba(120, 110, 230, 0.045) 1px, transparent 1px);
  background-size: 56px 56px;
  mask-image: radial-gradient(ellipse 80% 60% at 50% 40%, #000 30%, transparent 78%);
  -webkit-mask-image: radial-gradient(ellipse 80% 60% at 50% 40%, #000 30%, transparent 78%);
}

/* ---------- 顶栏 ---------- */
.topbar {
  display: flex;
  align-items: center;
  gap: 14px;
  animation: fade-down 620ms var(--ease-out) both;
}

.brand {
  display: flex;
  align-items: center;
  gap: 11px;
}

.seal {
  width: 40px;
  height: 40px;
  display: grid;
  place-items: center;
  border-radius: 12px;
  background: linear-gradient(140deg, #8b8cff, #646cff 70%);
  color: #fff;
  font-family: var(--font-serif);
  font-size: 21px;
  font-weight: 700;
  line-height: 1;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.5), 0 6px 16px rgba(100, 108, 255, 0.34);
}

.brand-name {
  font-family: var(--font-serif);
  font-size: 21px;
  font-weight: 700;
  letter-spacing: 0.12em;
  color: var(--ink-950);
}

.topnav {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 10px;
}

.nav-login {
  padding: 10px 16px;
  border-radius: 11px;
  color: var(--text-2);
  font-size: var(--fs-sm);
  font-weight: 550;
  text-decoration: none;
  transition: color var(--dur-fast) var(--ease-out), background-color var(--dur-fast) var(--ease-out);
}

.nav-cta {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 11px 20px;
  border-radius: 11px;
  background: var(--ink-950);
  color: #fff;
  font-size: var(--fs-sm);
  font-weight: 600;
  text-decoration: none;
  box-shadow: 0 6px 18px rgba(31, 28, 51, 0.22);
  transition: background-color var(--dur-fast) var(--ease-out),
    transform var(--dur-press) var(--ease-out),
    box-shadow var(--dur-fast) var(--ease-out);
}

.nav-cta:active {
  transform: scale(var(--press-scale));
}

.nav-cta svg {
  transition: transform var(--dur-base) var(--ease-out);
}

@media (hover: hover) and (pointer: fine) {
  .nav-login:hover {
    color: var(--accent-700);
    background: rgba(255, 255, 255, 0.7);
  }

  .nav-cta:hover {
    background: #2e2a45;
    box-shadow: 0 10px 26px rgba(31, 28, 51, 0.28);
  }

  .nav-cta:hover svg {
    transform: translateX(3px);
  }
}

/* ---------- Hero 正文 ---------- */
.hero-body {
  flex: 1;
  display: flex;
  flex-direction: column;
  justify-content: center;
  max-width: 1180px;
  padding: clamp(40px, 7vh, 90px) 0 clamp(30px, 5vh, 60px);
}

.eyebrow {
  display: inline-flex;
  align-items: center;
  gap: 9px;
  align-self: flex-start;
  margin: 0 0 clamp(20px, 2.4vw, 32px);
  padding: 7px 15px 7px 12px;
  border: 1px solid rgba(120, 110, 230, 0.2);
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.72);
  backdrop-filter: blur(12px);
  font-size: var(--fs-xs);
  font-weight: 550;
  letter-spacing: 0.02em;
  color: var(--accent-700);
  animation: fade-up 700ms var(--ease-out) 60ms both;
}

.eyebrow-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #34c759;
  box-shadow: 0 0 0 4px rgba(52, 199, 89, 0.16);
}

.headline {
  margin: 0 0 clamp(22px, 2.6vw, 34px);
  font-family: var(--font-serif);
  font-size: var(--fs-display);
  font-weight: 700;
  line-height: var(--lh-tight);
  letter-spacing: -0.035em;
  color: var(--ink-950);
}

/* 逐行揭示：每行一个 mask，文字从下方升起。
   用 overflow hidden + translateY 而不是淡入，
   因为「升起」有方向感，读起来像句子在被写出来。 */
.line {
  display: block;
  overflow: hidden;
  padding-bottom: 0.06em;
}

.line-inner {
  display: block;
  transform: translateY(105%);
  animation: line-rise 900ms var(--ease-out) both;
}

.line:nth-child(1) .line-inner { animation-delay: 120ms; }
.line:nth-child(2) .line-inner { animation-delay: 220ms; }
.line:nth-child(3) .line-inner { animation-delay: 320ms; }

.line-inner.accent {
  background: linear-gradient(100deg, #646cff 0%, #8b8cff 42%, #c86bff 100%);
  -webkit-background-clip: text;
  background-clip: text;
  color: transparent;
}

@keyframes line-rise {
  to { transform: translateY(0); }
}

.sub {
  margin: 0 0 clamp(26px, 3vw, 40px);
  max-width: 34em;
  font-size: clamp(15px, 1.35vw, 18px);
  line-height: var(--lh-normal);
  color: var(--text-2);
  animation: fade-up 800ms var(--ease-out) 430ms both;
}

.actions {
  display: flex;
  gap: 13px;
  flex-wrap: wrap;
  animation: fade-up 800ms var(--ease-out) 520ms both;
}

.btn-primary {
  display: inline-flex;
  align-items: center;
  gap: 9px;
  padding: clamp(13px, 1.2vw, 16px) clamp(26px, 2.4vw, 36px);
  border-radius: 14px;
  background: linear-gradient(135deg, #5961f6, #646cff 62%, #8b8cff);
  color: #fff;
  font-size: clamp(15px, 1.1vw, 17px);
  font-weight: 600;
  text-decoration: none;
  box-shadow:
    0 10px 26px -6px rgba(100, 108, 255, 0.5),
    inset 0 1px 0 rgba(255, 255, 255, 0.32);
  transition: transform var(--dur-press) var(--ease-out),
    box-shadow var(--dur-fast) var(--ease-out);
}

.btn-primary:active {
  transform: scale(var(--press-scale));
}

.btn-primary svg {
  transition: transform var(--dur-base) var(--ease-out);
}

.btn-secondary {
  display: inline-flex;
  align-items: center;
  padding: clamp(13px, 1.2vw, 16px) clamp(26px, 2.4vw, 36px);
  border: 1px solid var(--line-strong);
  border-radius: 14px;
  background: rgba(255, 255, 255, 0.82);
  color: var(--text);
  font-size: clamp(15px, 1.1vw, 17px);
  font-weight: 600;
  text-decoration: none;
  backdrop-filter: blur(10px);
  transition: transform var(--dur-press) var(--ease-out),
    border-color var(--dur-fast) var(--ease-out),
    background-color var(--dur-fast) var(--ease-out);
}

.btn-secondary:active {
  transform: scale(var(--press-scale));
}

@media (hover: hover) and (pointer: fine) {
  .btn-primary:hover {
    box-shadow:
      0 16px 38px -8px rgba(100, 108, 255, 0.58),
      inset 0 1px 0 rgba(255, 255, 255, 0.32);
  }

  .btn-primary:hover svg {
    transform: translateX(4px);
  }

  .btn-secondary:hover {
    border-color: var(--accent-400);
    background: #fff;
  }
}

.hero-foot {
  margin: clamp(18px, 2vw, 26px) 0 0;
  font-size: var(--fs-xs);
  color: var(--text-3);
  animation: fade-up 800ms var(--ease-out) 600ms both;
}

/* 滚动提示 */
.scroll-hint {
  display: flex;
  justify-content: center;
  padding-bottom: 8px;
  animation: fade-up 800ms var(--ease-out) 900ms both;
}

.scroll-rail {
  position: relative;
  display: block;
  width: 22px;
  height: 36px;
  border: 1.5px solid rgba(120, 110, 230, 0.34);
  border-radius: 999px;
}

.scroll-dot {
  position: absolute;
  left: 50%;
  top: 7px;
  width: 4px;
  height: 8px;
  margin-left: -2px;
  border-radius: 999px;
  background: var(--accent-600);
  animation: scroll-travel 1.9s var(--ease-in-out) infinite;
}

@keyframes scroll-travel {
  0%, 100% { transform: translateY(0); opacity: 1; }
  55% { transform: translateY(13px); opacity: 0.25; }
}

@keyframes fade-up {
  from { opacity: 0; transform: translateY(18px); }
  to { opacity: 1; transform: none; }
}

@keyframes fade-down {
  from { opacity: 0; transform: translateY(-12px); }
  to { opacity: 1; transform: none; }
}

/* ============ 能力区 ============ */
.features {
  max-width: 1680px;
  width: 100%;
  margin: 0 auto;
  padding: clamp(56px, 8vw, 110px) clamp(24px, 5vw, 88px) clamp(40px, 5vw, 70px);
}

.section-head {
  max-width: 760px;
  margin: 0 0 clamp(32px, 4vw, 54px);
  opacity: 0;
  transform: translateY(24px);
  transition: opacity 700ms var(--ease-out), transform 700ms var(--ease-out);
}

.section-head.in {
  opacity: 1;
  transform: none;
}

.section-kicker {
  margin: 0 0 12px;
  font-size: var(--fs-sm);
  font-weight: 650;
  letter-spacing: 0.14em;
  text-transform: uppercase;
  color: var(--accent-600);
}

.section-head h2 {
  margin: 0;
  font-family: var(--font-serif);
  font-size: clamp(26px, 3vw, 40px);
  font-weight: 700;
  line-height: 1.22;
  letter-spacing: -0.025em;
  color: var(--ink-950);
}

.feature-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: clamp(16px, 1.8vw, 26px);
}

.feature {
  position: relative;
  padding: clamp(26px, 2.6vw, 38px);
  border-radius: 22px;
  background: var(--surface);
  overflow: hidden;
  opacity: 0;
  transform: translateY(28px);
  transition: opacity 700ms var(--ease-out), transform 700ms var(--ease-out),
    box-shadow 400ms var(--ease-out);
  box-shadow: var(--shadow-lift);
}

/*
 * 渐变描边：用两层背景叠出来。
 * padding-box 是卡片本身的白底，border-box 是渐变边，
 * background-clip 让白底只铺到内容区，露出 1px 的渐变边。
 */
.feature::before {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
  padding: 1px;
  background: var(--edge-line);
  -webkit-mask: linear-gradient(#000 0 0) content-box, linear-gradient(#000 0 0);
  -webkit-mask-composite: xor;
  mask-composite: exclude;
  pointer-events: none;
}

.feature.in {
  opacity: 1;
  transform: none;
}

/* 每张卡有色相差异，避免三张一模一样的白卡 */
.feature-glow {
  position: absolute;
  top: -60px;
  right: -50px;
  width: 220px;
  height: 220px;
  border-radius: 50%;
  filter: blur(42px);
  opacity: 0.55;
  pointer-events: none;
  transition: opacity 400ms var(--ease-out);
}

.feature.violet .feature-glow { background: rgba(140, 120, 255, 0.42); }
.feature.cyan .feature-glow { background: rgba(86, 200, 240, 0.36); }
.feature.rose .feature-glow { background: rgba(255, 132, 180, 0.34); }

@media (hover: hover) and (pointer: fine) {
  .feature:hover {
    box-shadow: var(--shadow-hover);
  }

  .feature:hover .feature-glow {
    opacity: 0.85;
  }
}

.feature-index {
  display: block;
  margin-bottom: 16px;
  font-family: var(--font-mono);
  font-size: var(--fs-sm);
  font-weight: 600;
  letter-spacing: 0.1em;
  color: var(--accent-500);
}

.feature h3 {
  margin: 0 0 10px;
  font-size: var(--fs-xl);
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--ink-900);
}

.feature p {
  margin: 0;
  font-size: var(--fs-base);
  line-height: var(--lh-normal);
  color: var(--text-2);
}

/* ============ 页脚 ============ */
.foot {
  padding: 28px;
  text-align: center;
  font-size: var(--fs-xs);
  color: var(--text-3);
}

/* ============ 窄屏 ============ */
@media (max-width: 900px) {
  .hero {
    min-height: auto;
    padding: 22px 22px 40px;
  }

  .hero-body {
    padding: 48px 0 40px;
  }

  .feature-grid {
    grid-template-columns: 1fr;
  }

  .nav-login {
    display: none;
  }

  .scroll-hint {
    display: none;
  }
}

/* ============ 减少动效 ============ */
@media (prefers-reduced-motion: reduce) {
  .orb,
  .scroll-dot {
    animation: none;
  }

  .line-inner {
    transform: none;
    animation: none;
  }

  .eyebrow,
  .sub,
  .actions,
  .hero-foot,
  .topbar,
  .scroll-hint {
    animation: fade-up 300ms ease both;
  }

  .section-head,
  .feature {
    transform: none;
    transition: opacity 300ms ease;
  }
}
</style>
