<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">{{ config.title }}</h1>
        <InfoTip :text="config.tip" />
      </div>
      <el-button type="primary" @click="ElMessage.success(`已执行「${config.action}」`)">+ {{ config.action }}</el-button>
    </div>

    <div class="app-card">
      <el-table :data="tableRows" stripe style="width: 100%">
        <el-table-column
          v-for="(col, idx) in config.headers"
          :key="col"
          :prop="`c${idx}`"
          :label="col"
          :min-width="idx === 0 ? 180 : 120"
        />
      </el-table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import InfoTip from '@/components/InfoTip.vue'

interface PageConfig {
  title: string
  tip: string
  action: string
  headers: string[]
  rows: string[][]
}

const route = useRoute()

const CONFIGS: Record<string, PageConfig> = {
  '/masscall/calllist': {
    title: '名单数据',
    tip: '集中管理待呼叫号码批次，支持 Excel/CSV 去重导入并一键绑定多任务呼叫。',
    action: '导入名单批次',
    headers: ['批次名称', '导入总数', '有效号码', '去重拦截', '绑定任务', '创建时间'],
    rows: [
      ['华东高三春季家长名单_1214', '2,520', '2,400', '120', '华东高三春季升学邀约', '2026-12-14 08:40'],
      ['长三角小微企服名录_1213', '1,580', '1,500', '80', '长三角小微企服年报外呼', '2026-12-13 14:15'],
      ['职业考证续报名单_1211', '812', '800', '12', '职业考证老学员续报提醒', '2026-12-11 09:30']
    ]
  },
  '/dialcenter/callin': {
    title: '呼入接待',
    tip: '配置 400/固话呼入接入号码与自动应答话术路由，支持工作时段分流至人工坐席。',
    action: '新增呼入路由',
    headers: ['接入号码', '接待话术', '工作时段策略', '溢出转人工班组', '今日呼入', '状态'],
    rows: [
      ['0571-88902410', 'XYT86100-本科招生-成熟', '08:30-21:00 AI首接', '本科资深顾问组', '64', '已启用'],
      ['400-820-6192', 'QY204-财税代理记账-高频版', '全天 24 小时 AI 接待', '企服咨询班组', '39', '已启用']
    ]
  },
  '/dialcenter/callblackmanage': {
    title: '通话黑名单',
    tip: '加入黑名单的号码在全平台外呼任务中永久禁止呼叫；支持天盾拦截与知识库自动加黑。',
    action: '添加黑名单',
    headers: ['号码', '加黑来源', '触发原因', '添加时间'],
    rows: [
      ['136****1184', '知识库自动加黑', '命中风控退订词', '2026-12-14 14:02'],
      ['158****7720', '人工录入', '客户要求免打扰', '2026-12-12 17:45']
    ]
  },
  '/statistic/mobilestatistic': {
    title: '通话统计',
    tip: '按日期、话术、线路维度统计外呼量、接通率、平均通话时长与意向转化漏斗。',
    action: '导出统计报表',
    headers: ['统计日期', '外呼总量', '接通量', '接通率', '平均时长', 'A/B 类意向'],
    rows: [
      ['2026-12-14', '3,044', '1,706', '56.0%', '48秒', '311'],
      ['2026-12-13', '2,890', '1,589', '55.0%', '46秒', '284'],
      ['2026-12-12', '2,615', '1,412', '54.0%', '44秒', '249']
    ]
  },
  '/statistic/financialOverview': {
    title: '财务状况',
    tip: '查看账户可用余额、并发坐席到期时间与本月通讯及大模型消耗概况。',
    action: '在线充值',
    headers: ['资源项目', '当前规格 / 余额', '本月消耗', '到期时间', '状态'],
    rows: [
      ['企业主账户余额', '¥ 12,480.50', '¥ 3,620.40', '长期有效', '正常'],
      ['AI 语音并发坐席', '40 路专业版', '峰值 28 路', '2027-06-30', '服务中'],
      ['大模型对话资源包', '剩余 184 万 Token', '已用 16 万', '2027-03-31', '充足']
    ]
  },
  '/statistic/expensereport': {
    title: '消费报表',
    tip: '按日/月拆分通信线路费、ASR/TTS 调用费与大模型推理账单明细。',
    action: '下载对账单',
    headers: ['账期', '通信线路费', 'ASR/TTS 语音费', '大模型调用费', '日合计'],
    rows: [
      ['2026-12-14', '¥ 248.60', '¥ 62.40', '¥ 18.90', '¥ 329.90'],
      ['2026-12-13', '¥ 231.20', '¥ 58.10', '¥ 15.20', '¥ 304.50'],
      ['2026-12-12', '¥ 210.80', '¥ 51.00', '¥ 12.60', '¥ 274.40']
    ]
  },
  '/set/apiandpush': {
    title: '对接与推送',
    tip: '配置通话结束 Webhook 回调、CRM 意向推送地址与 OpenAPI 鉴权密钥。',
    action: '新增推送配置',
    headers: ['推送名称', '回调地址', '触发事件', '最近状态'],
    rows: [
      ['企业微信意向通知', 'https://crm.xinyuantong.cn/hooks/ai-intent', '命中 A/B 类意向', '200 正常'],
      ['通话记录归档同步', 'https://crm.xinyuantong.cn/hooks/call-log', '通话挂机完成', '200 正常']
    ]
  },
  '/communicate/logsmanage': {
    title: '日志分析',
    tip: '记录话术重载发布、节点修改、任务启停及接口调用审计日志。',
    action: '导出审计日志',
    headers: ['操作时间', '操作人', '模块', '动作摘要', '结果'],
    rows: [
      ['2026-12-14 14:22:11', '张顾问', 'BOT管理', '重载话术 XYT86100-本科招生-成熟', '成功'],
      ['2026-12-14 11:05:40', '张顾问', '多任务呼叫', '启动任务 华东高三春季升学邀约', '成功'],
      ['2026-12-13 18:05:19', '李顾问', '话术配置', '更新知识库条目 学费多少钱', '成功']
    ]
  },
  '/crm/workremain': {
    title: '工作提醒',
    tip: '汇总待回访意向客户日程与超时未跟进预警，支持一键标记完成。',
    action: '新建提醒',
    headers: ['提醒时间', '关联客户', '意向等级', '提醒事项', '状态'],
    rows: [
      ['2026-12-14 19:30', '吴志强 (139****5520)', 'A类(较强)', '发送一般纳税人报价方案并回电确认', '待处理'],
      ['2026-12-15 10:00', '周建国 (138****6421)', 'A类(较强)', '确认企业微信好友通过并发放志愿指南', '待处理'],
      ['2026-12-15 14:30', '林雅雯 (159****3108)', 'B类(一般)', '跟进高二选科评估资料反馈', '待处理']
    ]
  }
}

const config = computed(() => {
  const key = (route.meta.pageKey as string) || route.path
  return CONFIGS[key] || CONFIGS['/masscall/calllist']
})

const tableRows = computed(() =>
  config.value.rows.map(r => {
    const obj: Record<string, string> = {}
    r.forEach((cell, i) => {
      obj[`c${i}`] = cell
    })
    return obj
  })
)
</script>
