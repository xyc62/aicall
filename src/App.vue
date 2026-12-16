<template>
  <el-config-provider :locale="zhCn">
    <router-view />
  </el-config-provider>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted } from 'vue'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import { useAppStore } from '@/stores/app'

const appStore = useAppStore()

onMounted(() => {
  appStore.applyTheme(appStore.isDark)
  appStore.syncViewport()
  window.addEventListener('resize', appStore.syncViewport)
})

onUnmounted(() => {
  window.removeEventListener('resize', appStore.syncViewport)
})
</script>
