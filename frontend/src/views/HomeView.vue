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

onMounted(() => {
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
      <!-- 背景插图：透明底的线描风插画（自绘 SVG，无外部资源、无版权问题） -->
      <div class="hero-art" aria-hidden="true">
        <svg class="art-main" viewBox="0 0 620 620" fill="none" xmlns="http://www.w3.org/2000/svg">
          <defs>
            <linearGradient id="art-lav" x1="0" y1="0" x2="1" y2="1">
              <stop offset="0" stop-color="#8b8cff" />
              <stop offset="1" stop-color="#646cff" />
            </linearGradient>
            <linearGradient id="art-cyan" x1="0" y1="0" x2="1" y2="1">
              <stop offset="0" stop-color="#7ddcff" />
              <stop offset="1" stop-color="#56c8f0" />
            </linearGradient>
            <linearGradient id="art-rose" x1="0" y1="0" x2="1" y2="1">
              <stop offset="0" stop-color="#ffa8cf" />
              <stop offset="1" stop-color="#ff7fb6" />
            </linearGradient>
            <linearGradient id="art-paper" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0" stop-color="#ffffff" />
              <stop offset="1" stop-color="#f3f1ff" />
            </linearGradient>
          </defs>

          <!-- 底部的柔和光晕 -->
          <circle cx="330" cy="320" r="232" fill="#8b8cff" opacity="0.07" />
          <circle cx="330" cy="320" r="176" fill="#7ddcff" opacity="0.07" />
          <!-- 虚线轨道 -->
          <circle cx="330" cy="320" r="252" stroke="#8b8cff" stroke-width="1.6" stroke-dasharray="3 11" opacity="0.45" />
          <circle cx="330" cy="320" r="292" stroke="#c86bff" stroke-width="1.2" stroke-dasharray="2 16" opacity="0.28" />

          <!-- 主文档卡片 -->
          <g transform="rotate(-8 300 300)">
            <rect x="196" y="168" width="224" height="282" rx="22" fill="url(#art-paper)" stroke="#d9d6ff" stroke-width="1.6" />
            <rect x="222" y="198" width="50" height="34" rx="9" fill="url(#art-lav)" opacity="0.9" />
            <text x="247" y="221" text-anchor="middle" font-size="14" font-weight="700" fill="#ffffff" font-family="system-ui, sans-serif">PDF</text>
            <rect x="286" y="206" width="104" height="10" rx="5" fill="#c9c6f5" />
            <rect x="286" y="224" width="72" height="8" rx="4" fill="#dedcf8" />

            <rect x="222" y="262" width="172" height="9" rx="4.5" fill="#c9c6f5" />
            <rect x="222" y="284" width="150" height="9" rx="4.5" fill="#dedcf8" />
            <rect x="222" y="306" width="166" height="9" rx="4.5" fill="#dedcf8" />
            <rect x="222" y="328" width="118" height="9" rx="4.5" fill="#e9e7fc" />

            <!-- 高亮的一行（被引用的原文） -->
            <rect x="214" y="348" width="186" height="26" rx="8" fill="#646cff" opacity="0.12" />
            <rect x="222" y="357" width="162" height="8" rx="4" fill="url(#art-lav)" opacity="0.55" />

            <rect x="222" y="392" width="140" height="9" rx="4.5" fill="#e9e7fc" />
            <rect x="222" y="414" width="90" height="9" rx="4.5" fill="#e9e7fc" />
          </g>

          <!-- 放大镜 -->
          <g transform="rotate(14 392 356)">
            <circle cx="392" cy="356" r="56" fill="#ffffff" fill-opacity="0.55" stroke="url(#art-lav)" stroke-width="7" />
            <circle cx="392" cy="356" r="44" fill="#646cff" opacity="0.06" />
            <rect x="380" y="334" width="52" height="6" rx="3" fill="#a5abff" />
            <rect x="380" y="348" width="44" height="6" rx="3" fill="#c3c7ff" />
            <rect x="380" y="362" width="50" height="6" rx="3" fill="#c3c7ff" />
            <rect x="380" y="376" width="30" height="6" rx="3" fill="#d9dbff" />
            <line x1="432" y1="398" x2="476" y2="446" stroke="url(#art-lav)" stroke-width="13" stroke-linecap="round" />
            <line x1="432" y1="398" x2="476" y2="446" stroke="#ffffff" stroke-width="3" stroke-linecap="round" opacity="0.5" />
          </g>

          <!-- 对话气泡：答案 -->
          <g transform="rotate(-4 166 400)">
            <rect x="62" y="334" width="196" height="104" rx="24" fill="url(#art-lav)" />
            <path d="M92 436 Q94 460 72 470 Q108 464 120 438 Z" fill="url(#art-lav)" />
            <rect x="88" y="358" width="132" height="10" rx="5" fill="#ffffff" opacity="0.92" />
            <rect x="88" y="380" width="150" height="10" rx="5" fill="#ffffff" opacity="0.72" />
            <rect x="88" y="402" width="96" height="10" rx="5" fill="#ffffff" opacity="0.55" />
            <circle cx="224" cy="407" r="8" fill="#ffd66b" />
            <path d="M220 407 l3 3 5 -6" stroke="#7a5c00" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" />
          </g>

          <!-- 引用出处小标签 -->
          <g transform="rotate(5 420 196)">
            <rect x="330" y="162" width="182" height="48" rx="24" fill="#ffffff" fill-opacity="0.92" stroke="#d9d6ff" stroke-width="1.6" />
            <circle cx="358" cy="186" r="13" fill="url(#art-cyan)" opacity="0.9" />
            <text x="358" y="191" text-anchor="middle" font-size="14" font-weight="700" fill="#ffffff" font-family="system-ui, sans-serif">1</text>
            <text x="380" y="192" font-size="15" font-weight="600" fill="#4a4680" font-family="system-ui, 'Microsoft YaHei', sans-serif">出处 · 第 93 页</text>
          </g>

          <!-- 右上角：毕业帽 -->
          <g transform="rotate(10 470 128)" opacity="0.95">
            <path d="M470 88 L552 118 L470 148 L388 118 Z" fill="url(#art-rose)" opacity="0.9" />
            <path d="M418 132 v30 q52 26 104 0 v-30" stroke="#e46a9f" stroke-width="4" fill="none" stroke-linecap="round" opacity="0.6" />
            <line x1="552" y1="118" x2="552" y2="162" stroke="#e46a9f" stroke-width="4" stroke-linecap="round" opacity="0.75" />
            <circle cx="552" cy="168" r="7" fill="#ffd66b" />
          </g>

          <!-- 左下角：学习进度气泡 -->
          <g transform="rotate(-10 132 170)" opacity="0.95">
            <rect x="88" y="150" width="86" height="62" rx="18" fill="#ffffff" fill-opacity="0.85" stroke="#d9d6ff" stroke-width="1.6" />
            <rect x="102" y="168" width="58" height="8" rx="4" fill="#c9c6f5" />
            <rect x="102" y="186" width="40" height="8" rx="4" fill="#7ddcff" opacity="0.9" />
          </g>

          <!-- 星光 -->
          <g fill="#8b8cff">
            <path d="M118 92 l4 12 12 4 -12 4 -4 12 -4 -12 -12 -4 12 -4 Z" opacity="0.65" />
            <path d="M520 300 l3 9 9 3 -9 3 -3 9 -3 -9 -9 -3 9 -3 Z" opacity="0.5" fill="#ff8abe" />
            <path d="M200 528 l3 9 9 3 -9 3 -3 9 -3 -9 -9 -3 9 -3 Z" opacity="0.45" fill="#56c8f0" />
            <path d="M476 494 l2.5 7 7 2.5 -7 2.5 -2.5 7 -2.5 -7 -7 -2.5 7 -2.5 Z" opacity="0.6" fill="#ffb84d" />
          </g>
          <!-- 散点 -->
          <circle cx="86" cy="268" r="5" fill="#a5abff" opacity="0.6" />
          <circle cx="568" cy="238" r="4" fill="#7ddcff" opacity="0.7" />
          <circle cx="300" cy="548" r="4" fill="#ffa8cf" opacity="0.7" />
          <circle cx="556" cy="430" r="3" fill="#8b8cff" opacity="0.5" />
        </svg>
      </div>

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
  position: relative;
  z-index: 2;
  display: flex;
  align-items: center;
  gap: 14px;
  animation: fade-down 620ms var(--ease-out) both;
}

.brand {
  display: flex;
  align-items: center;
  gap: 15px;
}

.seal {
  width: 58px;
  height: 58px;
  display: grid;
  place-items: center;
  border-radius: 17px;
  background: linear-gradient(140deg, #9b9cff, #5d66ff 66%, #4c54e8);
  color: #fff;
  font-family: var(--font-serif);
  font-size: 32px;
  font-weight: 700;
  line-height: 1;
  box-shadow:
    inset 0 1.5px 0 rgba(255, 255, 255, 0.55),
    0 10px 26px -4px rgba(100, 108, 255, 0.45),
    0 0 0 5px rgba(100, 108, 255, 0.1);
}

.brand-name {
  font-family: var(--font-serif);
  font-size: 30px;
  font-weight: 700;
  letter-spacing: 0.14em;
  color: var(--ink-950);
}

/* ---------- 背景插图 ---------- */
.hero-art {
  position: absolute;
  right: clamp(-20px, 1vw, 40px);
  top: 50%;
  width: clamp(360px, 34vw, 600px);
  transform: translateY(-44%);
  z-index: 0;
  pointer-events: none;
  opacity: 0.92;
  /* 注意：不能用 fade-up 收尾到 transform:none——那会把 translateY(-44%)
     覆盖掉，插图会从垂直居中落到首屏下半截被裁掉。用专属 keyframes 保留位移。 */
  animation: art-in 1100ms var(--ease-out) 240ms both;
}

@keyframes art-in {
  from { opacity: 0; transform: translateY(calc(-44% + 22px)); }
  to { opacity: 0.92; transform: translateY(-44%); }
}

.art-main {
  width: 100%;
  height: auto;
  display: block;
  filter: drop-shadow(0 26px 46px rgba(80, 70, 180, 0.16));
}

.hero-body,
.scroll-hint {
  position: relative;
  z-index: 1;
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

  .hero-art {
    display: none;
  }

  .seal {
    width: 48px;
    height: 48px;
    border-radius: 14px;
    font-size: 27px;
  }

  .brand-name {
    font-size: 25px;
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

  .sub,
  .actions,
  .hero-foot,
  .topbar,
  .scroll-hint {
    animation: fade-up 300ms ease both;
  }

  .hero-art {
    animation: none;
  }

  .section-head,
  .feature {
    transform: none;
    transition: opacity 300ms ease;
  }
}
</style>
