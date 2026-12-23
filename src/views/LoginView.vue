<template>
  <div class="login-page">
    <div class="login-hero">
      <div class="hero-brand">
        <span class="hero-logo">AI</span>
        <span>智能语音企业平台</span>
      </div>
      <div class="hero-main">
        <h1>让每一次智能语音沟通<br />精准可控、高效转化</h1>
        <div class="hero-metrics">
          <div class="metric-box"><strong class="tabular">99.2%</strong><span>线路并发可用率</span></div>
          <div class="metric-box"><strong class="tabular">&lt;320ms</strong><span>智能打断响应</span></div>
          <div class="metric-box"><strong>双引擎</strong><span>流程树 + 大模型</span></div>
        </div>
      </div>
      <div class="hero-foot">智能语音服务平台 · 专业版 v20.0</div>
    </div>

    <div class="login-form-wrap">
      <div class="app-card login-card">
        <div class="login-head">
          <h2>{{ mode === 'password' ? '账号登录' : '微信扫码登录' }}</h2>
          <el-button size="small" type="primary" plain @click="mode = mode === 'password' ? 'qr' : 'password'">
            {{ mode === 'password' ? '微信扫码' : '账号密码' }}
          </el-button>
        </div>

        <el-form v-if="mode === 'password'" label-position="top" @submit.prevent="handleLogin">
          <el-form-item label="登录账号">
            <el-input v-model="account" placeholder="请输入账号" />
          </el-form-item>
          <el-form-item label="登录密码">
            <el-input v-model="password" type="password" show-password placeholder="请输入密码" @keyup.enter="handleLogin" />
          </el-form-item>
          <el-form-item>
            <el-checkbox v-model="agreed">已阅读并同意《平台服务协议》与《隐私政策》</el-checkbox>
          </el-form-item>
          <el-button type="primary" :loading="submitting" style="width: 100%; height: 40px" @click="handleLogin">登录工作台</el-button>
          <div v-if="isDev" class="quick-roles">
            <el-button size="small" text type="primary" @click="fillRole('admin')">填充管理员</el-button>
            <el-button size="small" text @click="fillRole('zhangsan')">填充普通坐席</el-button>
          </div>
        </el-form>

        <div v-else class="qr-box">
          <div class="qr-frame">
            <svg width="132" height="132" viewBox="0 0 100 100" fill="currentColor">
              <rect x="6" y="6" width="28" height="28" rx="4" fill="none" stroke="currentColor" stroke-width="6" />
              <rect x="14" y="14" width="12" height="12" rx="2" />
              <rect x="66" y="6" width="28" height="28" rx="4" fill="none" stroke="currentColor" stroke-width="6" />
              <rect x="74" y="14" width="12" height="12" rx="2" />
              <rect x="6" y="66" width="28" height="28" rx="4" fill="none" stroke="currentColor" stroke-width="6" />
              <rect x="14" y="74" width="12" height="12" rx="2" />
              <rect x="44" y="14" width="8" height="8" />
              <rect x="44" y="30" width="8" height="16" />
              <rect x="14" y="46" width="18" height="8" />
              <rect x="44" y="54" width="14" height="14" />
              <rect x="66" y="46" width="24" height="8" />
              <rect x="66" y="66" width="10" height="24" />
              <rect x="82" y="76" width="10" height="14" />
            </svg>
          </div>
          <el-tag type="info" size="small">需在系统管理配置微信开放平台后启用</el-tag>
          <el-button type="primary" plain @click="mode = 'password'">返回账号密码登录</el-button>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAppStore } from '@/stores/app'

const route = useRoute()
const router = useRouter()
const appStore = useAppStore()
const isDev = import.meta.env.DEV
const mode = ref<'password' | 'qr'>('password')
const account = ref(isDev ? 'admin' : '')
const password = ref(isDev ? 'admin123456' : '')
const agreed = ref(true)
const submitting = ref(false)

function fillRole(u: 'admin' | 'zhangsan') {
  if (!isDev) return
  account.value = u
  password.value = u === 'admin' ? 'admin123456' : '123456'
}

function resolveSafeRedirect(profile: { isAdmin: boolean; isSuperAdmin?: boolean; role?: string }): string {
  const isSuper = Boolean(profile.isSuperAdmin || profile.role === 'SUPER_ADMIN')
  const raw = typeof route.query.redirect === 'string' ? route.query.redirect : ''
  if (raw.startsWith('/') && !raw.startsWith('//') && !raw.startsWith('/login')) {
    if (raw.startsWith('/admin') && !profile.isAdmin) {
      return '/bot/botview'
    }
    return raw
  }
  if (isSuper) return '/admin/monitor'
  if (profile.isAdmin) return '/admin/users'
  return '/bot/botview'
}

async function handleLogin() {
  if (!agreed.value) {
    ElMessage.warning('请先同意平台服务协议')
    return
  }
  if (!account.value.trim() || !password.value) {
    ElMessage.warning('请输入账号与密码')
    return
  }
  submitting.value = true
  try {
    const profile = await appStore.login(account.value.trim(), password.value)
    ElMessage.success(`欢迎回来，${profile.displayName}`)
    router.push(resolveSafeRedirect(profile))
  } catch (e) {
    ElMessage.error((e as Error).message || '登录失败')
  } finally {
    submitting.value = false
  }
}
</script>

<style scoped>
.login-page {
  height: 100%;
  display: grid;
  grid-template-columns: 1.1fr 0.9fr;
  background: var(--app-bg);
}
.login-hero {
  background: linear-gradient(145deg, #0f172a 0%, #1e3a8a 58%, #0284c7 100%);
  color: #fff;
  padding: 48px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
}
.hero-brand {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 18px;
  font-weight: 700;
}
.hero-logo {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.18);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.hero-main h1 {
  font-size: 32px;
  line-height: 1.3;
  margin: 0 0 20px;
}
.hero-metrics {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 12px;
  max-width: 460px;
}
.metric-box {
  padding: 12px;
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.1);
  border: 1px solid rgba(255, 255, 255, 0.16);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.metric-box strong { font-size: 20px; }
.metric-box span { font-size: 12px; opacity: 0.85; }
.hero-foot { font-size: 12px; opacity: 0.75; }
.login-form-wrap {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
}
.login-card {
  width: min(400px, 100%);
  padding: 28px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.login-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.quick-roles {
  margin-top: 10px;
  display: flex;
  justify-content: center;
  gap: 12px;
}
.login-head h2 { margin: 0; font-size: 18px; }
.qr-box {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 14px;
  padding: 12px 0;
}
.qr-frame {
  width: 176px;
  height: 176px;
  border-radius: 12px;
  border: 1px solid var(--app-border);
  background: var(--app-surface-subtle);
  display: flex;
  align-items: center;
  justify-content: center;
}
@media (max-width: 767px) {
  .login-page { grid-template-columns: 1fr; }
  .login-hero { display: none; }
}
</style>
