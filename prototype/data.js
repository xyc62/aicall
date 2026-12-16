/* 智能语音服务平台 · 全站业务数据结构与状态存储（严格遵循真实生产语境） */
window.AICallData = (function () {
  const ICONS = {
    home: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M3 10.5L12 3l9 7.5"/><path d="M5 9.5V20h14V9.5"/></svg>',
    phone: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M22 16.92v3a2 2 0 0 1-2.18 2 19.79 19.79 0 0 1-8.63-3.07 19.5 19.5 0 0 1-6-6A19.79 19.79 0 0 1 2.12 4.18 2 2 0 0 1 4.11 2h3a2 2 0 0 1 2 1.72c.12.96.36 1.9.7 2.81a2 2 0 0 1-.45 2.11L8.09 9.91a16 16 0 0 0 6 6l1.27-1.27a2 2 0 0 1 2.11-.45c.91.34 1.85.58 2.81.7A2 2 0 0 1 22 16.92z"/></svg>',
    bot: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="3" y="8" width="18" height="12" rx="3"/><path d="M12 2v6"/><circle cx="9" cy="14" r="1.2" fill="currentColor"/><circle cx="15" cy="14" r="1.2" fill="currentColor"/></svg>',
    tag: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M20.59 13.41l-7.17 7.17a2 2 0 0 1-2.83 0L2 12V2h10l8.59 8.59a2 2 0 0 1 0 2.82z"/><circle cx="7" cy="7" r="1.5" fill="currentColor"/></svg>',
    chart: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M3 3v18h18"/><rect x="7" y="12" width="3" height="6"/><rect x="12" y="8" width="3" height="10"/><rect x="17" y="5" width="3" height="13"/></svg>',
    wallet: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><rect x="2" y="6" width="20" height="14" rx="2"/><path d="M16 13h2"/><path d="M2 10h20"/></svg>',
    shield: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 2l8 4v6c0 5-3.5 9.2-8 10-4.5-.8-8-5-8-10V6l8-4z"/></svg>',
    list: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01"/></svg>',
    users: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M17 21v-2a4 4 0 0 0-4-4H5a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M23 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/></svg>',
    bell: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M18 8a6 6 0 0 0-12 0c0 7-3 9-3 9h18s-3-2-3-9"/><path d="M13.73 21a2 2 0 0 1-3.46 0"/></svg>',
    settings: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09a1.65 1.65 0 0 0-1-1.51 1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09a1.65 1.65 0 0 0 1.51-1 1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33h.01a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82v.01a1.65 1.65 0 0 0 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"/></svg>',
    file: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/></svg>',
    menu: '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M3 6h18M3 12h18M3 18h18"/></svg>',
    play: '<svg width="14" height="14" viewBox="0 0 24 24" fill="currentColor"><path d="M8 5v14l11-7z"/></svg>',
    edit: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 1 1 3 3L7 19l-4 1 1-4Z"/></svg>',
    trash: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M3 6h18"/><path d="M8 6V4h8v2"/><path d="M19 6l-1 14H6L5 6"/></svg>',
    folder: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z"/></svg>',
    refresh: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M23 4v6h-6"/><path d="M1 20v-6h6"/><path d="M3.51 9a9 9 0 0 1 14.85-3.36L23 10M1 14l4.64 4.36A9 9 0 0 0 20.49 15"/></svg>',
    download: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>',
    send: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="22" y1="2" x2="11" y2="13"/><polygon points="22 2 15 22 11 13 2 9 22 2"/></svg>',
    plus: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>',
    back: '<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="15 18 9 12 15 6"/></svg>',
    mic: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 1a3 3 0 0 0-3 3v8a3 3 0 0 0 6 0V4a3 3 0 0 0-3-3z"/><path d="M19 10v2a7 7 0 0 1-14 0v-2"/><line x1="12" y1="19" x2="12" y2="23"/></svg>',
    volume: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polygon points="11 5 6 9 2 9 2 15 6 15 11 19 11 5"/><path d="M15.54 8.46a5 5 0 0 1 0 7.07"/><path d="M19.07 4.93a10 10 0 0 1 0 14.14"/></svg>',
    upload: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/></svg>',
    spark: '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M12 2l2.4 7.2L22 12l-7.6 2.8L12 22l-2.4-7.2L2 12l7.6-2.8z"/></svg>',
    close: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg>',
    collapse: '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><polyline points="11 17 6 12 11 7"/><polyline points="18 17 13 12 18 7"/></svg>'
  };

  // 全站 17 个菜单路由（完全对齐现网结构）
  const NAV_MODULES = {
    workbench: {
      label: 'AI工作台',
      groups: [
        {
          label: '总览',
          items: [
            { id: '/mymain/main', title: '我的主页', icon: 'home' }
          ]
        },
        {
          label: 'AI呼叫中心',
          items: [
            { id: '/call/calling', title: '正在呼叫', icon: 'phone', badge: '4' },
            { id: '/dialcenter/multtask', title: '多任务呼叫', icon: 'phone', badge: '3' },
            { id: '/dialcenter/callout', title: '呼出记录', icon: 'list' },
            { id: '/masscall/calllist', title: '名单数据', icon: 'file' },
            { id: '/dialcenter/callin', title: '呼入接待', icon: 'phone' },
            { id: '/dialcenter/dayshieldmanage', title: '天盾拦截', icon: 'shield' },
            { id: '/dialcenter/callblackmanage', title: '通话黑名单', icon: 'shield' }
          ]
        },
        {
          label: 'AI引擎',
          items: [
            { id: '/bot/botview', title: 'BOT管理', icon: 'bot', badge: '5' },
            { id: '/bot/semantemelabel', title: '语义标签', icon: 'tag' }
          ]
        },
        {
          label: '统计分析',
          items: [
            { id: '/statistic/mobilestatistic', title: '通话统计', icon: 'chart' },
            { id: '/statistic/financialOverview', title: '财务状况', icon: 'wallet' },
            { id: '/statistic/expensereport', title: '消费报表', icon: 'file' },
            { id: '/set/apiandpush', title: '对接与推送', icon: 'settings' },
            { id: '/communicate/logsmanage', title: '日志分析', icon: 'list' }
          ]
        }
      ]
    },
    crm: {
      label: '客户中心',
      groups: [
        {
          label: '客户中心',
          items: [
            { id: '/crm/mycustomer', title: '我的客户', icon: 'users', badge: '42' },
            { id: '/crm/sea', title: '客户公海', icon: 'users', badge: '128' },
            { id: '/crm/workremain', title: '工作提醒', icon: 'bell', badge: '6' },
            { id: '/crm/dialrecord', title: '通话记录', icon: 'phone' }
          ]
        }
      ]
    }
  };

  const GRADES = [
    'A类(较强)', 'B类(一般)', 'C类(很少)', 'D类(需筛选)', 'E类(需再次跟进)',
    'F类', 'G类', 'H类', 'I类'
  ];

  const INTERRUPT_MODES = [
    { value: 1, label: '>=1个字打断（客户说话机器人停止说话）' },
    { value: 2, label: '知识库关键字打断（仅判定知识库关键字）' },
    { value: 3, label: '所有关键字打断（知识库和节点关键字打断）' },
    { value: 4, label: '智能打断（客户说话机器人会暂停说话）' }
  ];

  const RESPONSE_SPEEDS = [
    { value: 1001, label: '超急速模式（超快）' },
    { value: 1002, label: '极速模式（超快）' },
    { value: 1003, label: '快速模式（快）' },
    { value: 1004, label: '普通模式（正常）' },
    { value: 1005, label: '慢速模式（慢）' },
    { value: 1006, label: '极慢模式（极慢）' },
    { value: 1007, label: '变态慢模式（变态慢）' },
    { value: 1008, label: '老年人模式一（正常）' },
    { value: 1009, label: '老年人模式二（慢）' },
    { value: 1010, label: '老年人模式三（极慢）' },
    { value: 1099, label: '自定义' }
  ];

  const SMS_TEMPLATES = [
    { id: 101, name: '加微信引导短信-招生顾问' },
    { id: 102, name: '课程资料领取确认短信' },
    { id: 103, name: '高新补贴评估表发送模板' }
  ];

  const INDUSTRIES = {
    '企业服务': ['广告推广', '代理记账', '公司转让', '店铺代运营', '短视频运营', '外贸服务'],
    '教育类': ['本科招生', '职业考证', '考研辅导', '语言培训'],
    '金融类': ['企业信贷', '税票贷', '融资顾问'],
    '健康保健': ['口腔预约', '体检回访', '健康管理'],
    '招商加盟': ['餐饮加盟', '零售招商', '渠道代理'],
    '通知回访': ['满意度回访', '续费提醒', '物流通知'],
    '房产类': ['新房邀约', '商业招商'],
    '保险行业': ['车险续保', '健康险咨询'],
    '汽车行业': ['试驾邀约', '售后保养']
  };

  // 话术列表（5 条真实业务话术）
  const scripts = [
    {
      id: 3815,
      name: 'XYT86100-本科招生-成熟',
      category: 'pro',
      categoryLabel: '专业版',
      status: 'online',
      enabled: true,
      groupId: 1,
      industry: '企业服务',
      subIndustry: '广告推广',
      account: '华东招生主账号',
      size: '28.7 MB',
      updatedAt: '2026-12-14 14:22',
      desc: '面向高二高三家长与应届考生的春季升学规划邀约话术，含微信转化与挽回闭环。',
      needsReload: false
    },
    {
      id: 3812,
      name: 'QY204-财税代理记账-高频版',
      category: 'pro',
      categoryLabel: '专业版',
      status: 'online',
      enabled: false,
      groupId: 2,
      industry: '企业服务',
      subIndustry: '代理记账',
      account: '企服增长二组',
      size: '19.4 MB',
      updatedAt: '2026-12-13 18:05',
      desc: '针对小微企业主年报与代理记账需求筛查，支持税筹问答打断与转人工。',
      needsReload: false
    },
    {
      id: 3809,
      name: 'JY518-职业考证回访-专业版',
      category: 'pro',
      categoryLabel: '专业版',
      status: 'online',
      enabled: false,
      groupId: 1,
      industry: '教育类',
      subIndustry: '职业考证',
      account: '华东招生主账号',
      size: '22.1 MB',
      updatedAt: '2026-12-11 10:40',
      desc: '老学员报名截止提醒与备考资料加微领取流程。',
      needsReload: false
    },
    {
      id: 3798,
      name: 'DS902-短视频代运营邀约',
      category: 'pro',
      categoryLabel: '专业版',
      status: 'draft',
      enabled: false,
      groupId: 2,
      industry: '企业服务',
      subIndustry: '短视频运营',
      account: '企服增长二组',
      size: '15.8 MB',
      updatedAt: '2026-12-09 16:18',
      desc: '本地生活商家矩阵获客方案推介与到店诊断预约。',
      needsReload: true
    },
    {
      id: 3741,
      name: 'TZ105-常规续费通知话术',
      category: 'normal',
      categoryLabel: '普通版',
      status: 'online',
      enabled: false,
      groupId: 0,
      industry: '通知回访',
      subIndustry: '续费提醒',
      account: '华东招生主账号',
      size: '6.3 MB',
      updatedAt: '2026-12-04 09:12',
      desc: '标准单轮流程节点通知，无多轮会话与专业版高级打断。',
      needsReload: false
    }
  ];

  const botGroups = [
    { id: 1, name: '教育招生话术' },
    { id: 2, name: '企业服务拓客' }
  ];

  // 主流程 (flowType=10) 与 多轮会话 (flowType=20) 数据
  const flows = {
    10: [
      {
        id: 25778,
        name: '开场白',
        nodes: [
          {
            id: 97640,
            name: '普通话术',
            tag: '开场触达',
            nodeType: 101,
            x: 360,
            y: 24,
            aiword: '喂您好！这边是新远通升学规划中心，看到您之前关注过本科升学政策，请问家里孩子今年是高三还是高二呀？',
            extraWords: ['您好，这里是新远通升学指导老师，打扰您一分钟，想确认下孩子目前的年级情况。'],
            isRecord: 1,
            enabledLlm: false,
            allBranchSwitch: false,
            unknowPriority: 'node',
            repeatEnable: true,
            repeatCount: 1,
            isBreak: true,
            breakMode: 3,
            breakPercent: 25,
            setGrade: false,
            grade: 'C类(很少)',
            speedEnable: true,
            responseSpeed: 1004,
            sendSms: false,
            smsTemplateId: 101,
            branches: [
              { id: 1, title: '拒绝', sysName: 'SYS_REFUSE', attr: '拒绝', checked: true, keys: '不需要,不用了,挂了,忙着呢,别打,没兴趣,骗子,不需要谢谢', ask: '不需要谢谢\n别再打了\n现在很忙', score: 0, targetNodeId: 97641 },
              { id: 2, title: '否定', sysName: 'SYS_DENY', attr: '否定', checked: true, keys: '不是,没有,没孩子,搞错了,不是高三,还没上高中', ask: '没有孩子\n打错了吧', score: 0, targetNodeId: 97641 },
              { id: 3, title: '肯定', sysName: 'SYS_ACCEPT', attr: '肯定', checked: true, keys: '是的,高三,高二,对,嗯,好,可以,想了解,怎么报', ask: '对，今年高三\n是的想了解一下政策', score: 10, targetNodeId: 97642 },
              { id: 4, title: '未识别', sysName: 'SYS_UNKNOW', attr: '默认', checked: true, locked: true, keys: '未匹配兜底', ask: '', score: 0, targetNodeId: 97643 },
              { id: 5, title: '不是微信', sysName: null, attr: '默认', checked: true, custom: true, keys: '不是微信,没绑定微信,换个号加,这个号加不了', ask: '这个手机号不是微信\n我换个微信号给你', score: 5, targetNodeId: 97644 },
              { id: 6, title: '高一', sysName: null, attr: '肯定', checked: false, custom: true, keys: '高一,刚上高中,明年高二', ask: '孩子刚上高一', score: 6, targetNodeId: null }
            ]
          },
          {
            id: 97641,
            name: '挽回话术',
            tag: '首次挽回',
            nodeType: 101,
            x: 36,
            y: 252,
            aiword: '理解您现在可能不太方便，要不这边先加您微信把今年的最新本科录取分数线发您参考，不耽误您时间，您看可以吗？',
            extraWords: [],
            isRecord: 1,
            enabledLlm: false,
            allBranchSwitch: false,
            unknowPriority: 'kb',
            repeatEnable: false,
            repeatCount: 0,
            isBreak: true,
            breakMode: 2,
            breakPercent: 30,
            setGrade: false,
            grade: 'D类(需筛选)',
            speedEnable: false,
            responseSpeed: 1004,
            sendSms: false,
            smsTemplateId: 101,
            branches: [
              { id: 11, title: '拒绝', sysName: 'SYS_REFUSE', attr: '拒绝', checked: true, keys: '不用,不要加,不需要,挂了', ask: '不用加了', score: 0, targetNodeId: 97645 },
              { id: 12, title: '否定', sysName: 'SYS_DENY', attr: '否定', checked: true, keys: '不行,不方便,算了', ask: '不方便加微信', score: 0, targetNodeId: 97645 },
              { id: 13, title: '肯定', sysName: 'SYS_ACCEPT', attr: '肯定', checked: true, keys: '行,可以,发吧,加吧,好的', ask: '那你发我微信吧', score: 8, targetNodeId: 97646 },
              { id: 14, title: '未识别', sysName: 'SYS_UNKNOW', attr: '默认', checked: true, locked: true, keys: '未匹配兜底', ask: '', score: 0, targetNodeId: 97645 }
            ]
          },
          {
            id: 97642,
            name: '跳转至加微信',
            tag: '高意向转入',
            nodeType: 301,
            x: 336,
            y: 264,
            aiword: '太好了，咱们针对今年考生整理了一份免费志愿指南。',
            isRecord: 1,
            enabledLlm: false,
            jumpType: 'specified',
            jumpTargetFlowId: 25779,
            jumpTargetFlowName: '加微信',
            isBreak: false,
            jumpBreakMode: 'default',
            setGrade: true,
            grade: 'B类(一般)',
            sendSms: false,
            smsTemplateId: 101
          },
          {
            id: 97643,
            name: '继续主流程',
            tag: '未识别过渡',
            nodeType: 301,
            x: 620,
            y: 264,
            aiword: '没关系，我简单给您发一份资料您有空看就行。',
            isRecord: 0,
            enabledLlm: false,
            jumpType: 'next',
            jumpTargetFlowId: null,
            jumpTargetFlowName: '执行下一步',
            isBreak: false,
            jumpBreakMode: 'default',
            setGrade: false,
            grade: 'C类(很少)',
            sendSms: false,
            smsTemplateId: 101
          },
          {
            id: 97644,
            name: '采集微信号',
            tag: '微信号收集',
            nodeType: 101,
            x: 904,
            y: 252,
            aiword: '好，那您说一下您的微信号或者常用手机号，我记下来马上让顾问老师通过企业微信联系您。',
            extraWords: [],
            isRecord: 1,
            enabledLlm: true,
            allBranchSwitch: true,
            unknowPriority: 'node',
            repeatEnable: false,
            repeatCount: 0,
            isBreak: false,
            breakMode: 4,
            breakPercent: 0,
            setGrade: true,
            grade: 'A类(较强)',
            speedEnable: true,
            responseSpeed: 1005,
            sendSms: true,
            smsTemplateId: 101,
            branches: [
              { id: 41, title: '全部', sysName: 'SYS_ALL', attr: '默认', checked: true, locked: true, keys: '全量流转', ask: '', score: 10, targetNodeId: 97647 }
            ]
          },
          {
            id: 97645,
            name: '挽回失败跳转',
            tag: '礼貌告别',
            nodeType: 301,
            x: 36,
            y: 492,
            aiword: '好的，打扰您了，祝您生活愉快，再见！',
            isRecord: 1,
            enabledLlm: false,
            jumpType: 'specified',
            jumpTargetFlowId: 25781,
            jumpTargetFlowName: '结束失败',
            isBreak: false,
            jumpBreakMode: 'after_ai',
            setGrade: true,
            grade: 'D类(需筛选)',
            sendSms: false,
            smsTemplateId: 101
          },
          {
            id: 97646,
            name: '挽回成功跳转',
            tag: '转入加微',
            nodeType: 301,
            x: 320,
            y: 492,
            aiword: '好的，那我确认一下您的微信联系方式。',
            isRecord: 1,
            enabledLlm: false,
            jumpType: 'specified',
            jumpTargetFlowId: 25779,
            jumpTargetFlowName: '加微信',
            isBreak: false,
            jumpBreakMode: 'default',
            setGrade: true,
            grade: 'B类(一般)',
            sendSms: false,
            smsTemplateId: 101
          },
          {
            id: 97647,
            name: '采集完成跳转',
            tag: '成功转化',
            nodeType: 301,
            x: 904,
            y: 492,
            aiword: '已经记录好了，稍后老师会添加您，请注意查看好友申请，再见！',
            isRecord: 1,
            enabledLlm: false,
            jumpType: 'specified',
            jumpTargetFlowId: 25780,
            jumpTargetFlowName: '结束成功',
            isBreak: false,
            jumpBreakMode: 'after_ai',
            setGrade: true,
            grade: 'A类(较强)',
            sendSms: true,
            smsTemplateId: 102
          }
        ]
      },
      {
        id: 25779,
        name: '加微信',
        nodes: [
          {
            id: 98101,
            name: '确认手机号微信',
            tag: '加微确认',
            nodeType: 101,
            x: 340,
            y: 42,
            aiword: '那我直接加您现在接电话的这个手机号微信，可以吗？',
            extraWords: [],
            isRecord: 1,
            enabledLlm: false,
            allBranchSwitch: false,
            unknowPriority: 'node',
            repeatEnable: true,
            repeatCount: 1,
            isBreak: true,
            breakMode: 3,
            breakPercent: 20,
            setGrade: false,
            grade: 'B类(一般)',
            speedEnable: false,
            responseSpeed: 1004,
            sendSms: false,
            smsTemplateId: 101,
            branches: [
              { id: 201, title: '否定', sysName: 'SYS_DENY', attr: '否定', checked: true, keys: '不行,不要加,没微信', ask: '不加了', score: 0, targetNodeId: 98102 },
              { id: 202, title: '肯定', sysName: 'SYS_ACCEPT', attr: '肯定', checked: true, keys: '可以,行,加吧,是微信,好的', ask: '可以的，这个就是微信', score: 15, targetNodeId: 98103 },
              { id: 203, title: '未识别', sysName: 'SYS_UNKNOW', attr: '默认', checked: true, locked: true, keys: '未匹配兜底', ask: '', score: 0, targetNodeId: 98103 },
              { id: 204, title: '不是微信', sysName: null, attr: '默认', checked: true, custom: true, keys: '不是微信,换个号,另一个号', ask: '这个手机号不是微信', score: 10, targetNodeId: 98104 }
            ]
          },
          {
            id: 98102,
            name: '拒绝加微结束',
            tag: '未转化',
            nodeType: 301,
            x: 70,
            y: 280,
            aiword: '好的没关系，有需要随时联系我们，再见！',
            isRecord: 1,
            enabledLlm: false,
            jumpType: 'specified',
            jumpTargetFlowId: 25781,
            jumpTargetFlowName: '结束失败',
            isBreak: false,
            jumpBreakMode: 'default',
            setGrade: true,
            grade: 'D类(需筛选)',
            sendSms: false,
            smsTemplateId: 101
          },
          {
            id: 98103,
            name: '确认加微成功',
            tag: '加微成功',
            nodeType: 301,
            x: 360,
            y: 280,
            aiword: '好的，五分钟内顾问老师会加您微信并发出资料，麻烦通过一下，祝您顺心！',
            isRecord: 1,
            enabledLlm: false,
            jumpType: 'next',
            jumpTargetFlowId: null,
            jumpTargetFlowName: '执行下一步',
            isBreak: false,
            jumpBreakMode: 'default',
            setGrade: true,
            grade: 'A类(较强)',
            sendSms: true,
            smsTemplateId: 101
          },
          {
            id: 98104,
            name: '收集备用微信号',
            tag: '备用微信',
            nodeType: 101,
            x: 680,
            y: 270,
            aiword: '好，那您直接报一下常用的微信号，我帮您登记下来。',
            extraWords: [],
            isRecord: 1,
            enabledLlm: false,
            allBranchSwitch: true,
            unknowPriority: 'node',
            repeatEnable: false,
            repeatCount: 0,
            isBreak: false,
            breakMode: 1,
            breakPercent: 0,
            setGrade: true,
            grade: 'A类(较强)',
            speedEnable: false,
            responseSpeed: 1005,
            sendSms: false,
            smsTemplateId: 101,
            branches: [
              { id: 241, title: '全部', sysName: 'SYS_ALL', attr: '默认', checked: true, locked: true, keys: '全量流转', ask: '', score: 10, targetNodeId: 98103 }
            ]
          }
        ]
      },
      {
        id: 25780,
        name: '结束成功',
        nodes: [
          {
            id: 98201,
            name: '成功挂机节点',
            tag: '成功挂机',
            nodeType: 301,
            x: 360,
            y: 120,
            aiword: '感谢您的接听，顾问老师马上添加您，再见！',
            isRecord: 1,
            enabledLlm: false,
            jumpType: 'hangup',
            jumpTargetFlowId: null,
            jumpTargetFlowName: '挂机',
            isBreak: false,
            jumpBreakMode: 'after_ai',
            setGrade: true,
            grade: 'A类(较强)',
            sendSms: false,
            smsTemplateId: 101
          }
        ]
      },
      {
        id: 25781,
        name: '结束失败',
        nodes: [
          {
            id: 98301,
            name: '礼貌挂机节点',
            tag: '失败挂机',
            nodeType: 301,
            x: 360,
            y: 120,
            aiword: '打扰您了，祝您生活愉快，再见！',
            isRecord: 1,
            enabledLlm: false,
            jumpType: 'hangup',
            jumpTargetFlowId: null,
            jumpTargetFlowName: '挂机',
            isBreak: false,
            jumpBreakMode: 'after_ai',
            setGrade: false,
            grade: 'D类(需筛选)',
            sendSms: false,
            smsTemplateId: 101
          }
        ]
      }
    ],
    20: [
      {
        id: 26101,
        name: '费用与奖学金多轮解答',
        nodes: [
          {
            id: 99101,
            name: '费用分层说明',
            tag: '多轮费用',
            nodeType: 101,
            x: 320,
            y: 50,
            aiword: '公办与民办本科收费标准不同，咱们根据孩子平时模考分数匹配对应院校，孩子目前大概多少分呀？',
            extraWords: [],
            isRecord: 1,
            enabledLlm: false,
            allBranchSwitch: false,
            unknowPriority: 'node',
            repeatEnable: false,
            repeatCount: 0,
            isBreak: true,
            breakMode: 3,
            breakPercent: 20,
            setGrade: false,
            grade: 'B类(一般)',
            speedEnable: false,
            responseSpeed: 1004,
            sendSms: false,
            smsTemplateId: 101,
            branches: [
              { id: 901, title: '肯定', sysName: 'SYS_ACCEPT', attr: '肯定', checked: true, keys: '四百,五百,本科线,差不多,高分', ask: '大概四百五左右', score: 10, targetNodeId: 99102 },
              { id: 902, title: '未识别', sysName: 'SYS_UNKNOW', attr: '默认', checked: true, locked: true, keys: '未匹配兜底', ask: '', score: 0, targetNodeId: 99102 }
            ]
          },
          {
            id: 99102,
            name: '返回主流程加微',
            tag: '多轮回归',
            nodeType: 301,
            x: 320,
            y: 280,
            aiword: '这个分数段选择空间很大，我让老师把历年同分录取名单发到您微信上。',
            isRecord: 1,
            enabledLlm: false,
            jumpType: 'specified',
            jumpTargetFlowId: 25779,
            jumpTargetFlowName: '加微信',
            isBreak: false,
            jumpBreakMode: 'default',
            setGrade: true,
            grade: 'A类(较强)',
            sendSms: false,
            smsTemplateId: 101
          }
        ]
      }
    ]
  };

  // 知识库数据
  const kbGroups = [
    { id: 0, name: '默认分组', count: 55 },
    { id: 1, name: '费用与政策', count: 14 },
    { id: 2, name: '机构资质', count: 9 }
  ];

  const kbItems = [
    {
      id: 5001, groupId: 0, title: '重复回答', type: '一般问题', tag: '', highPriority: false, isRecord: 1, multiTurn: false,
      keys: '再说一遍,没听清,你说啥,信号不好,喂喂',
      ask: '刚才没听清你再说一遍\n信号不好你说什么',
      answerType: 'single', jumpType: 'wait', jumpTarget: '',
      ignoreSilence: false, followMain: true, setGrade: false, grade: 'C类(很少)', sendSms: false, joinBlack: false, continuousPlayNum: 2,
      voices: [{ text: '不好意思刚才可能信号有点波动，这边是新远通升学指导中心，想把今年本科志愿指南发您微信参考。', desc: '信号波动重播版', recorded: true }],
      updatedAt: '2026-12-14 09:30'
    },
    {
      id: 5002, groupId: 0, title: '号码来源', type: '一般问题', tag: '', highPriority: true, isRecord: 1, multiTurn: false,
      keys: '怎么有我电话,哪来的号码,隐私,谁给你的号,哪里知道',
      ask: '你们怎么知道我电话的\n谁把我手机号给你们的',
      answerType: 'single', jumpType: 'wait', jumpTarget: '',
      ignoreSilence: false, followMain: false, setGrade: false, grade: 'D类(需筛选)', sendSms: false, joinBlack: false, continuousPlayNum: 1,
      voices: [{ text: '您好，号码是您之前在教育升学平台填写过资料领取表单，系统自动分配回访的，如不需要我马上帮您备注不再打扰。', desc: '合规解释话术', recorded: true }],
      updatedAt: '2026-12-14 09:28'
    },
    {
      id: 5003, groupId: 1, title: '学费多少钱', type: '业务问题', tag: '核心咨询', highPriority: true, isRecord: 1, multiTurn: true,
      keys: '多少钱,学费,收费,贵不贵,怎么收费,费用',
      ask: '你们这个辅导班怎么收费\n学费大概多少钱一年',
      answerType: 'multi', multiFlowId: 26101, jumpType: 'specified', jumpTarget: '加微信',
      ignoreSilence: false, followMain: false, setGrade: true, grade: 'A类(较强)', sendSms: false, joinBlack: false, continuousPlayNum: 1,
      voices: [
        { text: '费用是根据孩子目前成绩和报考目标定制的，基础规划免费提供，具体院校方案加微信发您明细表。', desc: '标准报价引导', recorded: true },
        { text: '咱们线上公开资料不收费，后续一对一志愿填报有不同档位，我先让老师把价格清单发您微信。', desc: '轮播备选句', recorded: true }
      ],
      updatedAt: '2026-12-13 17:15'
    },
    {
      id: 5004, groupId: 2, title: '机构地址与校区', type: '业务问题', tag: '校区询问', highPriority: false, isRecord: 1, multiTurn: false,
      keys: '在哪,地址,校区,哪个城市,本地有没有,上门',
      ask: '你们校区在哪里\n我在外地可以参加吗',
      answerType: 'single', jumpType: 'next', jumpTarget: '',
      ignoreSilence: false, followMain: true, setGrade: true, grade: 'B类(一般)', sendSms: true, joinBlack: false, continuousPlayNum: 1,
      voices: [{ text: '我们总部在市中心教研大厦，线上线下同步服务，加微信后可以把就近校区定位和预约方式发给您。', desc: '校区定位说明', recorded: true }],
      updatedAt: '2026-12-12 15:40'
    },
    {
      id: 5005, groupId: 0, title: '要求转接人工顾问', type: '业务问题', tag: '转人工', highPriority: true, isRecord: 0, multiTurn: false,
      keys: '转人工,真人,人工客服,让老师接,你是机器人吗',
      ask: '转人工吧\n让你们真人老师给我讲',
      answerType: 'single', jumpType: 'transfer', transferExt: '8006', transferGroup: '本科资深顾问组',
      ignoreSilence: true, followMain: false, setGrade: true, grade: 'A类(较强)', sendSms: false, joinBlack: false, continuousPlayNum: 1,
      voices: [{ text: '好的，我马上为您转接资深升学顾问老师，请稍候不要挂断。', desc: '转人工提示音', recorded: false }],
      updatedAt: '2026-12-12 11:02'
    },
    {
      id: 5006, groupId: 0, title: '强烈投诉与退订', type: '一般问题', tag: '风控加黑', highPriority: true, isRecord: 1, multiTurn: false,
      keys: '投诉,工信部,报警,拉黑,别再打,骚扰',
      ask: '再打我就投诉工信部\n把我的号码删掉',
      answerType: 'single', jumpType: 'hangup', jumpTarget: '',
      ignoreSilence: false, followMain: false, setGrade: true, grade: 'F类', sendSms: false, joinBlack: true, continuousPlayNum: 1,
      voices: [{ text: '非常抱歉打扰到您，我已为您登记免打扰名单，后续不会再致电，祝您生活愉快。', desc: '合规道歉并加黑', recorded: true }],
      updatedAt: '2026-12-10 19:20'
    }
  ];

  // 话后处理规则（优先级短路匹配）
  const afterCallRules = [
    { id: 1, grade: 'F类', hits: 142, conditions: [{ field: '通话状态', op: '=', value: '天盾' }] },
    { id: 2, grade: 'A类(较强)', hits: 318, conditions: [{ field: '肯定次数', op: '>=', value: '2' }, { field: '通话时长', op: '>=', value: '35' }] },
    { id: 3, grade: 'A类(较强)', hits: 186, conditions: [{ field: '客户通话内容', op: '包含1个以上', value: '加微信,发我吧,学费多少,报名' }, { field: '对话轮次', op: '>=', value: '3' }] },
    { id: 4, grade: 'B类(一般)', hits: 429, conditions: [{ field: '命中业务问题', op: '>=', value: '1' }, { field: '通话时长', op: '>=', value: '20' }] },
    { id: 5, grade: 'B类(一般)', hits: 204, conditions: [{ field: '走完主流程', op: '=', value: '是' }] },
    { id: 6, grade: 'C类(很少)', hits: 512, conditions: [{ field: '客户讲话次数', op: '>=', value: '2' }, { field: '通话时长', op: '>=', value: '15' }] },
    { id: 7, grade: 'D类(需筛选)', hits: 673, conditions: [{ field: '拒绝次数', op: '>=', value: '1' }] }
  ];

  // 音色市场（6 分类）
  const voiceMarket = {
    '推荐': [
      { id: 'v1', name: '晓悦 · 亲和女声', style: '自然外呼', lang: '普通话', tag: '高频转化' },
      { id: 'v2', name: '云澈 · 沉稳顾问', style: '专业咨询', lang: '普通话', tag: '教育推荐' },
      { id: 'v3', name: '知夏 · 甜美客服', style: '轻快热情', lang: '普通话', tag: '回访推荐' }
    ],
    '普通': [
      { id: 'v4', name: '思琪 · 标准播音', style: '清晰稳重', lang: '普通话', tag: '通用' },
      { id: 'v5', name: '子墨 · 青年男声', style: '干练直接', lang: '普通话', tag: '企服' }
    ],
    '方言': [
      { id: 'v6', name: '嘉敏 · 粤语女声', style: '广府自然', lang: '粤语', tag: '华南' },
      { id: 'v7', name: '晓蓉 · 四川女声', style: '亲切随和', lang: '川渝', tag: '西南' }
    ],
    '外语': [
      { id: 'v8', name: 'Aria · English US', style: 'Conversational', lang: '英语', tag: '跨境' }
    ],
    '自定义': [
      { id: 'v9', name: '金牌顾问-林老师复刻音', style: '专属声音克隆', lang: '普通话', tag: '企业私有' }
    ],
    '音色组': [
      { id: 'v10', name: '华东招生多音色轮播组（3声线）', style: '防疲劳轮换', lang: '普通话', tag: '组合策略' }
    ]
  };

  // 语义标签（全局双向）
  const semanticLabels = [
    { id: 1, name: '明确加微意向', keys: '加微信,加个微信,这个号是微信,发我微信,通过好友', hits: 842, updatedAt: '2026-12-14 11:20' },
    { id: 2, name: '价格敏感', keys: '太贵了,多少钱,优惠,打折,预算不够,免费吗', hits: 519, updatedAt: '2026-12-13 16:45' },
    { id: 3, name: '竞品对比', keys: '新东方,学而思,已经报了,别的机构', hits: 164, updatedAt: '2026-12-11 09:10' },
    { id: 4, name: '投诉风险预警', keys: '投诉,工信部,骚扰,拉黑,举报', hits: 37, updatedAt: '2026-12-09 14:30' }
  ];

  // 其余业务页面数据（真实商业外呼场景）
  const tasks = [
    { id: 'T-20261214-01', name: '华东高三春季升学邀约-第一批', script: 'XYT86100-本科招生-成熟', status: 'running', concurrency: 12, total: 2400, done: 1684, connected: 912, intentAB: 146, line: '联通Sip-华东03' },
    { id: 'T-20261214-02', name: '长三角小微企服年报外呼', script: 'QY204-财税代理记账-高频版', status: 'running', concurrency: 8, total: 1500, done: 820, connected: 438, intentAB: 71, line: '电信Sip-上海01' },
    { id: 'T-20261214-03', name: '职业考证老学员续报提醒', script: 'JY518-职业考证回访-专业版', status: 'paused', concurrency: 0, total: 800, done: 540, connected: 356, intentAB: 94, line: '移动Sip-江苏02' }
  ];

  const callRecords = [
    { id: 'C998412', phone: '138****6421', customer: '周先生', script: 'XYT86100-本科招生-成熟', duration: '01:14', rounds: 5, grade: 'A类(较强)', tags: ['明确加微意向', '价格敏感'], status: '已接通', time: '2026-12-14 18:12:04', transcript: [
      { role: 'bot', text: '喂您好！这边是新远通升学规划中心，请问家里孩子今年是高三还是高二呀？' },
      { role: 'user', text: '高三，你们这个规划怎么收费？' },
      { role: 'bot', text: '基础志愿指南免费提供，我先加您现在这个手机号微信发您参考可以吗？' },
      { role: 'user', text: '行，这个就是我微信，你加吧。' }
    ]},
    { id: 'C998411', phone: '159****3108', customer: '林女士', script: 'XYT86100-本科招生-成熟', duration: '00:46', rounds: 3, grade: 'B类(一般)', tags: ['明确加微意向'], status: '已接通', time: '2026-12-14 18:09:31', transcript: [
      { role: 'bot', text: '喂您好！这边是新远通升学规划中心，请问家里孩子今年是高三还是高二呀？' },
      { role: 'user', text: '高二，现在在忙先发微信吧。' },
      { role: 'bot', text: '好的，五分钟内顾问老师会加您微信并发出资料，麻烦通过一下！' }
    ]},
    { id: 'C998410', phone: '186****9072', customer: '陈先生', script: 'QY204-财税代理记账-高频版', duration: '00:18', rounds: 1, grade: 'D类(需筛选)', tags: [], status: '已接通', time: '2026-12-14 18:05:19', transcript: [
      { role: 'bot', text: '您好，这边是企服财税顾问，请问贵司今年代理记账需要对比报价吗？' },
      { role: 'user', text: '不需要谢谢，我们自己有会计。' }
    ]},
    { id: 'C998409', phone: '136****1184', customer: '未知客户', script: 'XYT86100-本科招生-成熟', duration: '00:00', rounds: 0, grade: 'F类', tags: [], status: '天盾拦截', time: '2026-12-14 18:02:47', transcript: [] }
  ];

  const customers = [
    { id: 'CUS-1082', name: '周建国', phone: '138****6421', grade: 'A类(较强)', owner: '张顾问', source: 'XYT86100-本科招生-成熟', nextFollow: '2026-12-15 10:00', tags: ['高三家长', '已约加微'], status: '跟进中' },
    { id: 'CUS-1081', name: '林雅雯', phone: '159****3108', grade: 'B类(一般)', owner: '李顾问', source: 'XYT86100-本科招生-成熟', nextFollow: '2026-12-15 14:30', tags: ['高二家长', '需发资料'], status: '待加微' },
    { id: 'CUS-1079', name: '吴志强', phone: '139****5520', grade: 'A类(较强)', owner: '张顾问', source: 'QY204-财税代理记账-高频版', nextFollow: '2026-12-14 19:30', tags: ['一般纳税人', '转人工'], status: '方案报价' },
    { id: 'CUS-1076', name: '赵敏', phone: '177****8341', grade: 'B类(一般)', owner: '王顾问', source: 'JY518-职业考证回访-专业版', nextFollow: '2026-12-16 09:00', tags: ['老学员'], status: '待确认' }
  ];

  const seaCustomers = [
    { id: 'SEA-902', name: '孙明远', phone: '150****2198', grade: 'A类(较强)', source: 'XYT86100-本科招生-成熟', reason: '24小时未认领', callTime: '2026-12-13 15:10' },
    { id: 'SEA-901', name: '郑晓燕', phone: '135****8821', grade: 'B类(一般)', source: 'QY204-财税代理记账-高频版', reason: 'AI外呼自动入池', callTime: '2026-12-14 11:42' },
    { id: 'SEA-899', name: '许浩然', phone: '188****4410', grade: 'A类(较强)', source: 'XYT86100-本科招生-成熟', reason: 'AI外呼自动入池', callTime: '2026-12-14 16:08' }
  ];

  return {
    ICONS,
    NAV_MODULES,
    GRADES,
    INTERRUPT_MODES,
    RESPONSE_SPEEDS,
    SMS_TEMPLATES,
    INDUSTRIES,
    botGroups,
    scripts,
    flows,
    kbGroups,
    kbItems,
    afterCallRules,
    voiceMarket,
    semanticLabels,
    tasks,
    callRecords,
    customers,
    seaCustomers,
    // 当前话术配置运行态参数
    scriptSettings: {
      callTimeout: 60,
      silenceInterval: 7,
      maxCallMin: 5,
      transferTimeout: 1,
      cacheAccel: 'on',
      assistantHangup: true,
      enhancedDetect: false,
      hangupTime: 10,
      backVoice: '办公室轻度环境音（FreeSWITCH）',
      backVolume: 0,
      denoiseLevel: 2,
      neuralDenoise: true,
      globalSpeed: 1004,
      keywordMode: 'zh',
      asrStartSentence: 1,
      tvHangup: 'off',
      hotwords: ['新远通', '本科线', '志愿指南', '企业微信', '奖学金'],
      waitUserFirst: false,
      acceptInterrupt: 'allow',
      defaultGrade: 'E类(需再次跟进)',
      audioMode: 'record',
      selectedVoice: '晓悦 · 亲和女声',
      voiceSpeed: 1.0,
      voiceVolume: 50,
      llmEnabled: true,
      llmProvider: '混合模型 · 系统默认大模型',
      llmMap: '高德POI标准配置',
      llmPrompt: '你是新远通资深升学规划顾问，语气亲切自然、每次回复控制在45字以内。优先了解学生年级（高一/高二/高三）与估分，引导添加企业微信领取免费志愿指南。遇到明确拒绝时礼貌结束通话。',
      analysisEnabled: true,
      analysisMinDuration: 20,
      analysisMinRounds: 2,
      analysisPrompt: '请根据通话全文判断客户对本科升学规划的真实意向程度、关键顾虑及下一步跟进动作。',
      analysisOutput: '{\n  "客户需求程度": "高/中/低",\n  "孩子年级与分数": "",\n  "判断依据": "",\n  "下一步行动建议": ""\n}',
      hangupKeywords: '祝您生活愉快,再见,不打扰您了,拜拜'
    },
    trainHistory: [
      { id: 'TR-8821', time: '2026-12-14 15:10', type: '大模型对练', status: '已完成', rounds: 6, concurrency: 5, sessions: 20, totalRounds: 114 },
      { id: 'TR-8819', time: '2026-12-13 19:42', type: '文本训练', status: '已完成', rounds: 4, concurrency: 1, sessions: 1, totalRounds: 4 }
    ],
    // 正在呼叫实时通话数据（/call/calling 仿微信实时监看与接管）
    callingOverview: {
      waitCount: 1032,
      callingCount: 14,
      chatingCount: 4,
      connectRate: 58.3,
      aiNum: 2,
      taskNum: 3,
      sipOnline: true,
      sipExt: '8006'
    },
    // 天盾拦截数据（/dialcenter/dayshieldmanage 关键字拦截 + 声纹拦截）
    dayShield: {
      superAdminView: false,
      sysCategories: [
        {
          id: '0',
          name: '系统默认',
          summary: '平台通用拦截词',
          enabled: true,
          expanded: false,
          editing: false,
          joinGlobalPool: true,
          matchValidDays: 90,
          words: [
            '语音助手', '来电秘书', '小爱同学', '小艺通话', 'Bixby通话', '联通助理', '移动和留言', '电信天翼助理',
            '正在通话中', '暂时无法接通', '请留言', '滴声后留言', '帮您转告', '稍后回电', '机主正在忙', '已开启防骚扰',
            '防骚扰拦截', '号码为空号', '已停机', '已关机', '呼叫转移', '自动应答', '录音留言', '人工智能助理',
            '智能代接', '秘书代接', '不在服务区', '线路忙', '请核对后再拨', '欠费停机', '彩铃提示', '语音提示',
            '暂不方便接听', '您可以留言', '机主设置了', '防打扰模式', '代接服务', '助理为您服务', '请说明来意', '转达给机主',
            '无法接听您的电话', '请稍后再拨', '您拨打的电话', '正在开会请留言', '驾驶模式自动回复', '智能接听', '通话助理', '电话秘书',
            '来电代接', '留言信箱', '请按井号键', '语音信箱服务', '智能应答服务'
          ]
        },
        {
          id: '1',
          name: '语音信箱/秘书',
          summary: '智能助理、语音信箱、帮你转告',
          enabled: true,
          expanded: false,
          editing: false,
          joinGlobalPool: true,
          matchValidDays: 30,
          words: ['智能助理', '语音信箱', '帮你转告', '滴滴声后留言', '机主不方便接听', '留言转文字', 'AI秘书', '代接电话', '挂机后发短信']
        },
        {
          id: '2',
          name: '明确拒绝/勿扰',
          summary: '投诉、辱骂，或明确不要再打',
          enabled: true,
          expanded: false,
          editing: false,
          joinGlobalPool: true,
          matchValidDays: -1,
          words: ['投诉工信部', '我要投诉', '别再打了', '不要再给我打电话', '拉黑你', '骚扰电话', '报警了', '骗子滚', '永久免打扰']
        }
      ],
      customWords: ['不需要推销', '同行勿扰', '不要加我微信'],
      customEditing: false,
      joinBlacklist: false,
      blacklistDays: -1,
      validDayOptions: [
        { value: -1, label: '永久' },
        { value: 7, label: '7天有效' },
        { value: 15, label: '15天有效' },
        { value: 30, label: '30天有效' },
        { value: 60, label: '60天有效' },
        { value: 90, label: '90天有效' },
        { value: 180, label: '180天有效' },
        { value: 360, label: '360天有效' },
        { value: 720, label: '720天有效' }
      ],
      voiceprintEnabled: true,
      voiceprintAccounts: [
        { id: 'acc-1', label: 'hz_admin（张顾问）' },
        { id: 'acc-2', label: 'sh_ops（李顾问）' }
      ],
      voiceprints: [
        {
          id: 'VP-2026121401',
          createTime: '2026-12-14 14:18:22',
          markUsername: 'hz_admin',
          markRealName: '张顾问',
          accountId: 'acc-1',
          phone: '136****1184',
          callUuid: '9f4a21c8-7b12',
          segmentCount: 3,
          hitCount: 18,
          lastHitTime: '2026-12-14 19:52:10',
          canDelete: true,
          segments: [
            { sortNo: 1, durationLabel: '3.2 秒', text: '您好，我是机主的智能通话助理，请说明来意。' },
            { sortNo: 2, durationLabel: '2.8 秒', text: '机主现在不方便接听，我会帮您转告。' },
            { sortNo: 3, durationLabel: '1.9 秒', text: '请在滴声后留言，感谢来电。' }
          ]
        },
        {
          id: 'VP-2026121208',
          createTime: '2026-12-12 10:05:47',
          markUsername: 'sh_ops',
          markRealName: '李顾问',
          accountId: 'acc-2',
          phone: '158****4392',
          callUuid: '3c8b90e1-4d05',
          segmentCount: 2,
          hitCount: 7,
          lastHitTime: '2026-12-14 16:28:04',
          canDelete: true,
          segments: [
            { sortNo: 1, durationLabel: '2.6 秒', text: '您好，您拨打的机主已开启防骚扰来电秘书。' },
            { sortNo: 2, durationLabel: '2.1 秒', text: '请问您是哪位，有什么事情需要转达？' }
          ]
        },
        {
          id: 'VP-2026120915',
          createTime: '2026-12-09 17:41:09',
          markUsername: 'hz_admin',
          markRealName: '张顾问',
          accountId: 'acc-1',
          phone: '189****7021',
          callUuid: '7e1d55a4-9a21',
          segmentCount: 2,
          hitCount: 0,
          lastHitTime: '',
          canDelete: true,
          segments: [
            { sortNo: 1, durationLabel: '3.5 秒', text: '机主正在驾车，当前由语音助手为您自动应答。' },
            { sortNo: 2, durationLabel: '1.6 秒', text: '重要事项请直接留言。' }
          ]
        }
      ]
    },
    activeCalls: [
      {
        uuid: 'call-9001',
        phone: '138****6421',
        username: '周建国',
        companyName: '高三家长 · 杭州西湖区',
        taskName: '华东高三春季升学邀约-第一批',
        scriptName: 'XYT86100-本科招生-成熟',
        intention: 2, // 2=已接通, 0=拨号中, 9=已挂机
        talkCount: 4,
        durationSec: 68,
        monitoring: true,
        handover: false,
        markedValid: false,
        remark: '孩子高三理科估分540，询问志愿指南与学费',
        chatList: [
          { type: 'divider', text: '20:10:12 · 接通进入主流程「开场白」' },
          { role: 'ai', text: '喂您好！这边是新远通升学规划中心，看到您之前关注过本科升学政策，请问家里孩子今年是高三还是高二呀？', time: '20:10:14', node: '开场白 · 普通话术', hasAudio: true, isLlm: false },
          { role: 'customer', text: '哦喂，孩子今年高三，怎么了？', time: '20:10:21', hasAudio: true, tag: '命中：肯定' },
          { type: 'divider', text: '20:10:22 · 触发意图「肯定」→ 跳转「加微信」' },
          { role: 'ai', text: '太好了，咱们针对今年高三考生整理了一份免费本科志愿指南，那我直接加您现在这个手机号微信发您参考可以吗？', time: '20:10:24', node: '加微信 · 确认手机号微信', hasAudio: true, isLlm: false },
          { role: 'customer', text: '稍等一下我关下电视…', time: '20:10:31', hasAudio: false, loseFlag: true },
          { role: 'customer', text: '可以的，不过你们这个志愿指导后面怎么收费啊？', time: '20:10:36', hasAudio: true, tag: '命中知识库：学费多少钱' },
          { role: 'ai', text: '基础志愿指南和分数线对照表都是免费发您看的，后面如需一对一院校规划会按报考目标分级报价，我先让顾问老师把明细发您微信好吗？', time: '20:10:38', node: '大模型融合回答', hasAudio: true, isLlm: true, llmMeta: '大模型：0.428秒 | 语音合成：0.185秒 | 输入tokens：412 | 输出tokens：48 | 合成字符：62' },
          { role: 'customer', text: '行，这个手机号就是我微信号，你加吧。', time: '20:10:49', hasAudio: true, tag: '命中：肯定 · 语义标签：明确加微意向' }
        ],
        nextScriptedTurn: [
          { role: 'ai', text: '好的，五分钟内顾问老师会通过企业微信添加您并发出指南，麻烦留意通过一下！', node: '加微信 · 确认加微成功', hasAudio: true, isLlm: false },
          { role: 'customer', text: '没问题，通过了我看一下资料。', hasAudio: true, tag: '意向确认 · A类(较强)' }
        ]
      },
      {
        uuid: 'call-9002',
        phone: '159****3108',
        username: '林雅雯',
        companyName: '高二家长 · 苏州工业园区',
        taskName: '华东高三春季升学邀约-第一批',
        scriptName: 'XYT86100-本科招生-成熟',
        intention: 2,
        talkCount: 2,
        durationSec: 39,
        monitoring: false,
        handover: false,
        markedValid: true,
        remark: '高二选科阶段，已同意先加微信了解',
        chatList: [
          { type: 'divider', text: '20:11:02 · 接通进入主流程「开场白」' },
          { role: 'ai', text: '喂您好！这边是新远通升学规划中心，请问家里孩子今年是高三还是高二呀？', time: '20:11:04', node: '开场白 · 普通话术', hasAudio: true, isLlm: false },
          { role: 'customer', text: '今年高二，现在开会不太方便接电话。', time: '20:11:13', hasAudio: true, tag: '命中：肯定' },
          { role: 'ai', text: '理解您正在忙，那我先加您现在这个手机号的微信，把今年最新录取分数线发您，您方便时看一眼就行，可以吗？', time: '20:11:15', node: '开场白 · 挽回话术', hasAudio: true, isLlm: false },
          { role: 'customer', text: '好的，你加微信吧。', time: '20:11:24', hasAudio: true, tag: '命中：肯定 · 已标记有效' }
        ],
        nextScriptedTurn: [
          { role: 'ai', text: '好的不打扰您开会了，资料稍后发到您微信，祝您工作顺利！', node: '结束成功 · 礼貌结束', hasAudio: true, isLlm: false }
        ]
      },
      {
        uuid: 'call-9003',
        phone: '139****5520',
        username: '吴志强',
        companyName: '盛宏机械科技（上海）有限公司',
        taskName: '长三角小微企服年报外呼',
        scriptName: 'QY204-财税代理记账-高频版',
        intention: 2,
        talkCount: 3,
        durationSec: 52,
        monitoring: false,
        handover: false,
        markedValid: false,
        remark: '',
        chatList: [
          { type: 'divider', text: '20:10:45 · 接通进入主流程「开场白」' },
          { role: 'ai', text: '您好，这边是华东企服财税中心，请问贵司今年一般纳税人代理记账和汇算清缴有对比报价的打算吗？', time: '20:10:47', node: '开场白 · 企服首句', hasAudio: true, isLlm: false },
          { role: 'customer', text: '我们现在有合作代账，你们一般纳税人一个月多少钱？', time: '20:10:58', hasAudio: true, tag: '命中知识库：代账报价' },
          { role: 'ai', text: '一般纳税人全托管含报税与风险体检每月四百起，老客户续签还送工商年报，请问贵司每月开票量大概在多少份左右？', time: '20:11:01', node: '大模型融合回答', hasAudio: true, isLlm: true, llmMeta: '大模型：0.386秒 | 语音合成：0.162秒 | 输入tokens：365 | 输出tokens：45 | 合成字符：54' },
          { role: 'customer', text: '每个月大概二十来张票，能不能让你们真人会计给我详细算一下？', time: '20:11:16', hasAudio: true, tag: '高意向 · 建议人工接管' }
        ],
        nextScriptedTurn: [
          { role: 'ai', text: '好的吴总，我现在立刻为您转接资深财税顾问，请稍候不要挂断。', node: '知识库 · 转人工触发', hasAudio: true, isLlm: false }
        ]
      },
      {
        uuid: 'call-9004',
        phone: '186****9072',
        username: '陈明浩',
        companyName: '高三家长 · 南京鼓楼区',
        taskName: '华东高三春季升学邀约-第一批',
        scriptName: 'XYT86100-本科招生-成熟',
        intention: 2,
        talkCount: 1,
        durationSec: 19,
        monitoring: false,
        handover: false,
        markedValid: false,
        remark: '',
        chatList: [
          { type: 'divider', text: '20:11:28 · 接通进入主流程「开场白」' },
          { role: 'ai', text: '喂您好！这边是新远通升学规划中心，请问家里孩子今年是高三还是高二呀？', time: '20:11:30', node: '开场白 · 普通话术', hasAudio: true, isLlm: false },
          { role: 'customer', text: '这个手机号不是我微信，要加的话换另一个号吧。', time: '20:11:41', hasAudio: true, tag: '命中自定义分支：不是微信' },
          { role: 'ai', text: '好，那您说一下您的微信号或者常用手机号，我记下来马上让顾问老师联系您。', time: '20:11:43', node: '开场白 · 采集微信号', hasAudio: true, isLlm: false }
        ],
        nextScriptedTurn: [
          { role: 'customer', text: '微信号是 cmh880912。', hasAudio: true, tag: '槽位采集成功' }
        ]
      },
      {
        uuid: 'call-9005',
        phone: '177****8341',
        username: '赵敏',
        companyName: '老学员回访 · 无锡',
        taskName: '职业考证老学员续报提醒',
        scriptName: 'JY518-职业考证回访-专业版',
        intention: 0,
        talkCount: 0,
        durationSec: 6,
        monitoring: false,
        handover: false,
        markedValid: false,
        remark: '',
        chatList: [
          { type: 'divider', text: '20:11:46 · 正在振铃呼叫中，等待客户接听...' }
        ],
        nextScriptedTurn: []
      }
    ]
  };
})();
