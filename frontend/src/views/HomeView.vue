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
    title: '资料库',
    desc: '课程文件夹树、分片上传、自动解析与向量化，进度可见。',
  },
  {
    title: '针对性复习',
    desc: '从老师上传的资料自动抽考点，排成逐日计划，答错的知识点第二天再练。',
  },
  {
    title: '带引用的问答',
    desc: '先检索再回答，每句结论都能点回原文页码，工具调用过程全程可见。',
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
    <header class="hero">
      <p class="eyebrow">浙理 AI 校园黑客大赛 · 赛题一</p>
      <h1>知渡</h1>
      <p class="tagline">给学习通装一个会查资料、会调工具、会说清楚出处、还会帮你排复习计划的助教。</p>
    </header>

    <section class="status">
      <span class="dot" :class="health" />
      <span v-if="health === 'checking'">正在检查服务连通性…</span>
      <span v-else-if="health === 'up'">服务正常</span>
      <span v-else>服务异常</span>
      <small v-if="detail">{{ detail }}</small>
    </section>

    <section class="cards">
      <article v-for="f in features" :key="f.title" class="card">
        <h2>{{ f.title }}</h2>
        <p>{{ f.desc }}</p>
      </article>
    </section>

    <footer>
      <p>知渡 · 教学支持系统 · <router-link to="/login">教师 / 学生登录</router-link></p>
    </footer>
  </main>
</template>

<style scoped>
.landing {
  max-width: 880px;
  margin: 0 auto;
  padding: 64px 24px 48px;
}

.eyebrow {
  font-size: 12.5px;
  letter-spacing: 0.08em;
  color: var(--muted);
  margin: 0 0 12px;
}

h1 {
  font-size: 56px;
  letter-spacing: -0.022em;
  margin: 0 0 16px;
  line-height: 1.05;
}

.tagline {
  font-size: 17px;
  line-height: 1.7;
  color: var(--muted);
  max-width: 62ch;
  margin: 0;
}

.status {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin: 40px 0 32px;
  padding: 14px 18px;
  border: 1px solid var(--border);
  border-radius: 10px;
  font-size: 14px;
}

.status small {
  color: var(--muted);
  font-size: 12.5px;
}

.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--muted);
  flex-shrink: 0;
}

.dot.up {
  background: #22c55e;
}

.dot.down {
  background: #ef4444;
}

.dot.checking {
  background: #f59e0b;
}

.cards {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
  gap: 16px;
}

.card {
  padding: 20px;
  border: 1px solid var(--border);
  border-radius: 10px;
}

.card h2 {
  font-size: 16px;
  font-weight: 650;
  margin: 0 0 8px;
}

.card p {
  font-size: 14px;
  line-height: 1.7;
  color: var(--muted);
  margin: 0;
}

footer {
  margin-top: 48px;
  padding-top: 20px;
  border-top: 1px solid var(--border);
}

footer p {
  font-size: 12.5px;
  color: var(--muted);
  margin: 0;
}

@media (max-width: 640px) {
  h1 {
    font-size: 40px;
  }
  .landing {
    padding: 40px 18px 32px;
  }
}
</style>
