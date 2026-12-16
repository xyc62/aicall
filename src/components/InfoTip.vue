<template>
  <el-popover placement="bottom" :width="260" trigger="click">
    <template #reference>
      <button type="button" class="info-icon-btn" aria-label="规则说明">i</button>
    </template>
    <div class="info-tip-body">{{ text }}</div>
  </el-popover>
</template>

<script setup lang="ts">
defineProps<{ text: string }>()
</script>

<style scoped>
.info-icon-btn {
  position: relative;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  border: 1px solid var(--app-border-strong);
  background: transparent;
  color: var(--app-text-muted);
  font-size: 11px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  padding: 0;
  flex-shrink: 0;
  transition: all 0.15s;
}
.info-icon-btn::after {
  content: '';
  position: absolute;
  inset: -8px;
}
.info-icon-btn:hover {
  border-color: var(--app-primary);
  color: var(--app-primary);
  background: var(--app-primary-soft);
}
.info-tip-body {
  font-size: 12px;
  line-height: 1.55;
  color: var(--app-text-secondary);
}
</style>
