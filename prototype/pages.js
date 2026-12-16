/* 智能语音服务平台 · 全站 17 页面、登录页及话术配置 9 大模块渲染与交互 */
window.AICallPages = (function () {
  const ui = {
    loginMode: 'password',
    // BOT管理状态
    botViewMode: 'card', // card | split
    botGroupId: 'all',
    botCat: 'all',
    botSearch: '',
    botIndustry: '',
    // 话术配置工作台状态
    openScriptId: null,
    wbTab: 'flow', // flow | kb | multi | aftercall | audio | sync | settings | llm | train
    // 知识库状态
    kbGroupId: 'all',
    kbSearch: '',
    editingKbId: null,
    kbDrawerTab: 'base',
    // 话后处理
    editingRuleId: null,
    // 录音与合成
    audioSubTab: 'flow',
    waitRecordOnly: false,
    voiceMarketOpen: false,
    voiceMarketCat: '推荐',
    // 设置
    settingsSub: 'general', // general | asr | learn
    // 大模型设置
    llmSub: 'dialog', // dialog | analysis | hangup | guide
    // 训练仿真
    trainSub: 'live', // live | history
    trainRunning: false,
    trainMode: 'text',
    trainNodeId: 97640,
    trainMessages: [],
    trainHitNode: '普通话术',
    trainGrade: 'C类(很少)',
    trainSemanticTags: [],
    trainScriptTags: ['开场触达'],
    trainRounds: 0,
    trainDuration: 0,
    trainAnalysis: '',
    // 语义标签弹窗
    semanticModalOpen: false,
    // 呼出记录抽屉
    inspectCallId: null,
    // 正在呼叫 (/call/calling) 状态
    callingFilterRounds: 0,
    callingSearch: '',
    callingViewMode: 'wechat', // wechat | lanes
    activeCallUuid: 'call-9001',
    callingMobileInChat: true,
    agentDraft: '',
    // 天盾拦截 (/dialcenter/dayshieldmanage) 状态
    shieldTab: 'keyword', // keyword | voiceprint
    vpAccountFilter: '',
    vpSearch: '',
    vpAudioModalId: null,
    vpDeleteModalId: null
  };

  function infoTip(text) {
    return `<span class="info-tip" tabindex="0">i<span class="tip-pop">${text}</span></span>`;
  }

  function gradeBadge(grade) {
    if (!grade) return '<span class="badge badge-neutral">—</span>';
    if (grade.startsWith('A')) return `<span class="badge badge-success">${grade}</span>`;
    if (grade.startsWith('B')) return `<span class="badge badge-primary">${grade}</span>`;
    if (grade.startsWith('D') || grade.startsWith('F')) return `<span class="badge badge-danger">${grade}</span>`;
    return `<span class="badge badge-warning">${grade}</span>`;
  }

  /* ==================== 登录页 ==================== */
  function renderLogin() {
    return `
      <div class="login-page">
        <div class="login-hero">
          <div style="display:flex;align-items:center;gap:10px;">
            <span class="brand-logo" style="width:36px;height:36px;font-size:15px;">AI</span>
            <span style="font-size:18px;font-weight:700;">智能语音企业平台</span>
          </div>
          <div style="max-width:440px;display:flex;flex-direction:column;gap:16px;">
            <h1 style="font-size:32px;line-height:1.25;font-weight:700;">让每一次智能语音沟通<br/>精准可控、高效转化</h1>
            <div style="display:grid;grid-template-columns:repeat(3,1fr);gap:12px;padding-top:12px;">
              <div style="background:rgba(255,255,255,0.1);border:1px solid rgba(255,255,255,0.16);border-radius:10px;padding:12px;">
                <div class="tabular" style="font-size:20px;font-weight:700;">99.2%</div>
                <div style="font-size:12px;opacity:0.85;">线路并发可用率</div>
              </div>
              <div style="background:rgba(255,255,255,0.1);border:1px solid rgba(255,255,255,0.16);border-radius:10px;padding:12px;">
                <div class="tabular" style="font-size:20px;font-weight:700;">&lt;320ms</div>
                <div style="font-size:12px;opacity:0.85;">智能打断响应</div>
              </div>
              <div style="background:rgba(255,255,255,0.1);border:1px solid rgba(255,255,255,0.16);border-radius:10px;padding:12px;">
                <div class="tabular" style="font-size:20px;font-weight:700;">双引擎</div>
                <div style="font-size:12px;opacity:0.85;">流程树 + 大模型</div>
              </div>
            </div>
          </div>
          <div style="font-size:12px;opacity:0.75;">智能语音服务平台 · 专业版 v20.0</div>
        </div>

        <div class="login-form-wrap">
          <div class="card login-card">
            <div style="display:flex;align-items:center;justify-content:space-between;">
              <h2 style="font-size:18px;font-weight:700;">${ui.loginMode === 'password' ? '账号登录' : '微信扫码登录'}</h2>
              <button type="button" id="switch-login-mode" class="btn btn-sm btn-soft">
                ${ui.loginMode === 'password' ? '微信扫码' : '账号密码'}
              </button>
            </div>
            ${ui.loginMode === 'password' ? `
              <div style="display:flex;flex-direction:column;gap:12px;">
                <div>
                  <label class="field-label">账号或邮箱地址</label>
                  <input id="login-user" class="input" value="admin@xinyuantong.cn" />
                </div>
                <div>
                  <label class="field-label">登录密码</label>
                  <input id="login-pass" type="password" class="input" value="••••••••••••" />
                </div>
                <label style="display:inline-flex;align-items:center;gap:6px;font-size:12px;color:var(--text-secondary);">
                  <input type="checkbox" checked /> 已阅读并同意《平台服务协议》与《隐私政策》
                </label>
                <button type="button" id="do-login-btn" class="btn btn-primary" style="min-height:40px;font-size:14px;">登录工作台</button>
              </div>
            ` : `
              <div style="display:flex;flex-direction:column;align-items:center;gap:14px;padding:16px 0;">
                <div style="width:176px;height:176px;border-radius:12px;border:1px solid var(--border);background:var(--surface-subtle);display:flex;align-items:center;justify-content:center;">
                  <svg width="132" height="132" viewBox="0 0 100 100" fill="var(--text)">
                    <rect x="6" y="6" width="28" height="28" rx="4" fill="none" stroke="currentColor" stroke-width="6"/>
                    <rect x="14" y="14" width="12" height="12" rx="2"/>
                    <rect x="66" y="6" width="28" height="28" rx="4" fill="none" stroke="currentColor" stroke-width="6"/>
                    <rect x="74" y="14" width="12" height="12" rx="2"/>
                    <rect x="6" y="66" width="28" height="28" rx="4" fill="none" stroke="currentColor" stroke-width="6"/>
                    <rect x="14" y="74" width="12" height="12" rx="2"/>
                    <rect x="44" y="14" width="8" height="8"/><rect x="44" y="30" width="8" height="16"/>
                    <rect x="14" y="46" width="18" height="8"/><rect x="44" y="54" width="14" height="14"/>
                    <rect x="66" y="46" width="24" height="8"/><rect x="66" y="66" width="10" height="24"/>
                    <rect x="82" y="76" width="10" height="14"/>
                  </svg>
                </div>
                <button type="button" id="do-login-btn" class="btn btn-primary">确认扫码登录</button>
              </div>
            `}
          </div>
        </div>
      </div>
    `;
  }

  /* ==================== 我的主页 ==================== */
  function renderDashboard() {
    const D = window.AICallData;
    return `
      <div class="page-container">
        <div class="page-header">
          <div class="page-title-row">
            <h1 class="page-title">我的主页</h1>
            ${infoTip('实时汇总当日外呼吞吐、接通质量、意向转化与在线并发坐席状态，每 30 秒自动刷新。')}
          </div>
          <div style="display:flex;gap:8px;flex-wrap:wrap;">
            <button type="button" class="btn" data-nav="/bot/botview">${D.ICONS.bot} 进入BOT管理</button>
            <button type="button" class="btn btn-primary" data-nav="/dialcenter/multtask">${D.ICONS.plus} 新建外呼任务</button>
          </div>
        </div>

        <div class="kpi-grid">
          <div class="card kpi-card">
            <div class="kpi-label"><span>今日外呼总量</span><span class="badge badge-primary">进行中 3 任务</span></div>
            <div class="kpi-val tabular">3,044</div>
            <div class="kpi-sub">较昨日同期 <strong style="color:var(--success)">+14.6%</strong></div>
          </div>
          <div class="card kpi-card">
            <div class="kpi-label"><span>平均接通率</span><span class="badge badge-success">优质</span></div>
            <div class="kpi-val tabular">56.0%</div>
            <div class="kpi-sub">已接通 <span class="tabular">1,706</span> 通</div>
          </div>
          <div class="card kpi-card">
            <div class="kpi-label"><span>A/B 类高意向</span><span class="badge badge-success">转化率 18.2%</span></div>
            <div class="kpi-val tabular">311</div>
            <div class="kpi-sub">已同步客户中心跟进</div>
          </div>
          <div class="card kpi-card">
            <div class="kpi-label"><span>当前并发占用</span><span class="badge badge-warning">可用 40 路</span></div>
            <div class="kpi-val tabular">20 / 40</div>
            <div class="kpi-sub">账户余额 <strong class="tabular">¥ 12,480.50</strong></div>
          </div>
        </div>

        <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(300px,1fr));gap:16px;">
          <!-- 外呼趋势图（纯语义化 SVG） -->
          <div class="card" style="padding:16px;display:flex;flex-direction:column;gap:12px;">
            <div style="display:flex;align-items:center;justify-content:space-between;">
              <h2 style="font-size:15px;font-weight:600;">近 7 日外呼与接通趋势</h2>
              <span class="badge badge-neutral">单位：通</span>
            </div>
            <svg viewBox="0 0 460 185" style="width:100%;height:auto;">
              <g stroke="var(--border)" stroke-dasharray="3 3">
                <line x1="36" y1="25" x2="444" y2="25"/><line x1="36" y1="70" x2="444" y2="70"/>
                <line x1="36" y1="115" x2="444" y2="115"/><line x1="36" y1="158" x2="444" y2="158"/>
              </g>
              <g font-size="11" fill="var(--text-muted)">
                <text x="6" y="29">3.5k</text><text x="6" y="74">2.4k</text><text x="6" y="119">1.2k</text><text x="16" y="162">0</text>
              </g>
              <polyline fill="none" stroke="var(--primary)" stroke-width="2.5" points="65,92 125,74 185,84 245,58 305,65 365,44 425,36"/>
              <polyline fill="none" stroke="var(--success)" stroke-width="2.5" points="65,124 125,112 185,118 245,98 305,104 365,90 425,82"/>
              <g font-size="11" fill="var(--text-muted)" text-anchor="middle">
                <text x="65" y="176">12-08</text><text x="125" y="176">12-09</text><text x="185" y="176">12-10</text>
                <text x="245" y="176">12-11</text><text x="305" y="176">12-12</text><text x="365" y="176">12-13</text><text x="425" y="176">12-14</text>
              </g>
            </svg>
            <div style="display:flex;gap:16px;font-size:12px;color:var(--text-secondary);">
              <span style="display:inline-flex;align-items:center;gap:6px;"><i style="width:10px;height:3px;background:var(--primary);display:inline-block;"></i>呼出总量</span>
              <span style="display:inline-flex;align-items:center;gap:6px;"><i style="width:10px;height:3px;background:var(--success);display:inline-block;"></i>接通总量</span>
            </div>
          </div>

          <!-- 意向等级分布 -->
          <div class="card" style="padding:16px;display:flex;flex-direction:column;gap:12px;">
            <div style="display:flex;align-items:center;justify-content:space-between;">
              <h2 style="font-size:15px;font-weight:600;">客户意向分布</h2>
              <button type="button" class="btn btn-sm" data-nav="/dialcenter/callout">查看明细</button>
            </div>
            <div style="display:flex;flex-direction:column;gap:10px;font-size:13px;">
              ${[
                { name: 'A类(较强)', count: 146, pct: 24, color: 'var(--success)' },
                { name: 'B类(一般)', count: 165, pct: 28, color: 'var(--primary)' },
                { name: 'C类(很少)', count: 412, pct: 46, color: 'var(--warning)' },
                { name: 'D类(需筛选)', count: 673, pct: 68, color: 'var(--danger)' },
                { name: 'E类(需再次跟进)', count: 310, pct: 35, color: 'var(--text-muted)' }
              ].map(row => `
                <div style="display:flex;flex-direction:column;gap:4px;">
                  <div style="display:flex;justify-content:space-between;">
                    <span>${row.name}</span>
                    <strong class="tabular">${row.count}</strong>
                  </div>
                  <div style="height:7px;border-radius:999px;background:var(--surface-hover);overflow:hidden;">
                    <div style="width:${row.pct}%;height:100%;background:${row.color};border-radius:999px;"></div>
                  </div>
                </div>
              `).join('')}
            </div>
          </div>
        </div>

        <!-- 在线启用话术快捷入口 -->
        <div class="card" style="padding:16px;display:flex;flex-direction:column;gap:12px;">
          <div style="display:flex;align-items:center;justify-content:space-between;">
            <h2 style="font-size:15px;font-weight:600;">运行中话术与任务</h2>
            <button type="button" class="btn btn-sm btn-soft" data-open-script="3815">打开主力话术配置</button>
          </div>
          <div class="table-wrap">
            <table class="data-table">
              <thead><tr><th>任务名称</th><th>关联话术</th><th>并发</th><th>外呼进度</th><th>A/B意向</th><th>状态</th></tr></thead>
              <tbody>
                ${D.tasks.map(t => `
                  <tr>
                    <td style="font-weight:600;">${t.name}</td>
                    <td><button type="button" style="color:var(--primary);font-weight:500;" data-open-script="3815">${t.script}</button></td>
                    <td class="tabular">${t.concurrency} 路</td>
                    <td class="tabular">${t.done} / ${t.total}</td>
                    <td class="tabular" style="color:var(--success);font-weight:600;">${t.intentAB}</td>
                    <td>${t.status === 'running' ? '<span class="badge badge-success">外呼中</span>' : '<span class="badge badge-warning">已暂停</span>'}</td>
                  </tr>
                `).join('')}
              </tbody>
            </table>
          </div>
        </div>
      </div>
    `;
  }

  /* ==================== BOT管理（卡片视图 + 列表分栏双视图） ==================== */
  function getFilteredScripts() {
    return window.AICallData.scripts.filter(s => {
      if (ui.botGroupId !== 'all' && s.groupId !== Number(ui.botGroupId)) return false;
      if (ui.botCat !== 'all' && s.category !== ui.botCat) return false;
      if (ui.botIndustry && s.industry !== ui.botIndustry) return false;
      if (ui.botSearch && !s.name.toLowerCase().includes(ui.botSearch.toLowerCase())) return false;
      return true;
    });
  }

  function renderBotManagement() {
    const D = window.AICallData;
    const I = D.ICONS;
    const list = getFilteredScripts();
    const activeEnabled = D.scripts.find(s => s.enabled) || D.scripts[0];

    // 列表分栏视图（左侧话术列表 + 右侧直嵌话术配置工作台）
    if (ui.botViewMode === 'split') {
      const targetId = ui.openScriptId || activeEnabled.id;
      return `
        <div class="page-container" style="padding:12px 14px;gap:12px;">
          <div class="page-header">
            <div class="page-title-row">
              <h1 class="page-title">BOT管理</h1>
              ${infoTip('列表分栏视图适合在多套话术之间高频切换对比；点击左侧“卡片”可切回卡片网格视图。')}
            </div>
            <div style="display:flex;align-items:center;gap:8px;">
              <div class="view-toggle" style="width:128px;">
                <button type="button" data-bot-view="card">卡片</button>
                <button type="button" data-bot-view="split" class="active">列表分栏</button>
              </div>
              <button type="button" id="new-bot-btn" class="btn btn-primary btn-sm">${I.plus} 新建话术</button>
            </div>
          </div>

          <div class="bot-split-layout">
            <div class="card bot-split-list">
              <div style="padding:10px;border-bottom:1px solid var(--border);display:flex;flex-direction:column;gap:8px;">
                <input id="bot-search-input" class="input" placeholder="搜索话术名称..." value="${ui.botSearch}" />
              </div>
              <div style="overflow-y:auto;flex:1;">
                ${list.map(s => `
                  <div class="bot-split-row ${targetId === s.id ? 'active' : ''}" data-split-select="${s.id}">
                    <div style="display:flex;align-items:center;justify-content:space-between;gap:6px;">
                      <strong class="truncate" style="font-size:13px;">${s.name}</strong>
                      ${s.enabled ? '<span class="badge badge-success" style="font-size:11px;">启用</span>' : ''}
                    </div>
                    <div style="display:flex;align-items:center;justify-content:space-between;font-size:12px;color:var(--text-muted);">
                      <span>ID ${s.id} · ${s.categoryLabel}</span>
                      <span>${s.size}</span>
                    </div>
                  </div>
                `).join('')}
              </div>
            </div>
            <div class="card" style="overflow:hidden;display:flex;flex-direction:column;min-height:640px;">
              ${renderWorkbench(targetId, true)}
            </div>
          </div>
        </div>
      `;
    }

    // 卡片视图（默认）
    const totalCount = D.scripts.length;
    const normalCount = D.scripts.filter(s => s.category === 'normal').length;
    const proCount = D.scripts.filter(s => s.category === 'pro').length;

    return `
      <div class="page-container">
        <div class="page-header">
          <div class="page-title-row">
            <h1 class="page-title">BOT管理</h1>
            ${infoTip('双击任意话术卡片（或点击“进入配置”）即可在当前页签打开「话术配置」工作台；已启用话术开关默认锁定防误关。')}
          </div>
          <div style="display:flex;gap:8px;flex-wrap:wrap;">
            <button type="button" id="upload-bot-btn" class="btn">${I.upload} 上传话术</button>
            <button type="button" id="new-bot-btn" class="btn btn-primary">${I.plus} 新建话术</button>
          </div>
        </div>

        <div class="bot-layout">
          <!-- 左侧分组与视图切换 -->
          <aside class="card bot-group-panel">
            <div class="view-toggle">
              <button type="button" data-bot-view="card" class="active">卡片</button>
              <button type="button" data-bot-view="split">列表分栏</button>
            </div>
            <button type="button" id="add-bot-group-btn" class="btn btn-soft btn-sm">${I.plus} 新建分组</button>
            <div style="display:flex;flex-direction:column;gap:4px;">
              <button type="button" class="group-item ${ui.botGroupId === 'all' ? 'active' : ''}" data-bot-group="all">
                <span>全部话术</span><span class="tabular">${totalCount}</span>
              </button>
              ${D.botGroups.map(g => {
                const cnt = D.scripts.filter(s => s.groupId === g.id).length;
                return `
                  <button type="button" class="group-item ${Number(ui.botGroupId) === g.id ? 'active' : ''}" data-bot-group="${g.id}">
                    <span class="truncate">${g.name}</span><span class="tabular">${cnt}</span>
                  </button>
                `;
              }).join('')}
            </div>
          </aside>

          <!-- 右侧筛选 + 分类 + 卡片网格 -->
          <div style="display:flex;flex-direction:column;gap:14px;min-width:0;">
            <div class="filter-bar">
              <input id="bot-search-input" class="input" style="min-width:220px;" placeholder="搜索话术名称..." value="${ui.botSearch}" />
              <select id="bot-industry-select" class="select">
                <option value="">全部行业</option>
                ${Object.keys(D.INDUSTRIES).map(ind => `<option value="${ind}" ${ui.botIndustry === ind ? 'selected' : ''}>${ind}</option>`).join('')}
              </select>
            </div>

            <div class="bot-cat-tabs">
              <button type="button" class="bot-cat-pill ${ui.botCat === 'all' ? 'active' : ''}" data-bot-cat="all">全部话术 <span class="tabular">${totalCount}</span></button>
              <button type="button" class="bot-cat-pill ${ui.botCat === 'pro' ? 'active' : ''}" data-bot-cat="pro">专业版话术 <span class="tabular">${proCount}</span></button>
              <button type="button" class="bot-cat-pill ${ui.botCat === 'normal' ? 'active' : ''}" data-bot-cat="normal">普通话术 <span class="tabular">${normalCount}</span></button>
              <button type="button" class="bot-cat-pill ${ui.botCat === 'llm' ? 'active' : ''}" data-bot-cat="llm">大模型话术 <span class="tabular">0</span></button>
            </div>

            ${activeEnabled ? `
              <div class="active-bot-banner">
                <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
                  <span class="badge badge-success"><span class="pulse-dot"></span> 启用中</span>
                  <strong>${activeEnabled.name}</strong>
                  <span style="color:var(--text-secondary);">ID ${activeEnabled.id} · ${activeEnabled.categoryLabel}</span>
                </div>
                <button type="button" class="btn btn-sm btn-primary" data-open-script="${activeEnabled.id}">进入话术配置</button>
              </div>
            ` : ''}

            <div class="bot-card-grid">
              ${list.map(s => `
                <article class="card bot-card ${s.enabled ? 'enabled' : ''}" data-card-script="${s.id}">
                  <div class="bot-card-top-bar"></div>
                  <div class="bot-card-body">
                    <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;">
                      <div style="display:flex;gap:6px;flex-wrap:wrap;">
                        <span class="badge ${s.category === 'pro' ? 'badge-primary' : 'badge-neutral'}">${s.categoryLabel}</span>
                        <span class="badge ${s.status === 'online' ? 'badge-success' : 'badge-warning'}">${s.status === 'online' ? '已上线' : '草稿'}</span>
                        ${s.needsReload ? '<span class="badge badge-warning">待重载</span>' : ''}
                      </div>
                      <button type="button" class="el-switch ${s.enabled ? 'on locked' : ''}" data-toggle-enable="${s.id}" title="${s.enabled ? '当前启用话术已锁定防误关' : '启用该话术'}"></button>
                    </div>
                    <div style="font-size:15px;font-weight:700;color:var(--text);">${s.name}</div>
                    <div style="font-size:12px;color:var(--text-secondary);min-height:36px;">${s.desc}</div>
                    <div class="bot-card-meta tabular">
                      <div>ID：${s.id}</div>
                      <div>体积：${s.size}</div>
                      <div class="truncate">行业：${s.industry}/${s.subIndustry}</div>
                      <div class="truncate">更新：${s.updatedAt.slice(5)}</div>
                    </div>
                  </div>
                  <div class="bot-card-actions">
                    <button type="button" class="btn btn-sm btn-soft" data-open-script="${s.id}">配置话术</button>
                    <div class="bot-card-icon-row">
                      <button type="button" class="btn-icon" data-bot-act="group" data-id="${s.id}" title="分组">${I.folder}</button>
                      <button type="button" class="btn-icon" data-bot-act="reload" data-id="${s.id}" title="重载生效">${I.refresh}</button>
                      <button type="button" class="btn-icon" data-bot-act="download" data-id="${s.id}" title="下载导出">${I.download}</button>
                      <button type="button" class="btn-icon" data-bot-act="publish" data-id="${s.id}" title="发布">${I.send}</button>
                      <button type="button" class="btn-icon" style="color:var(--danger);" data-bot-act="delete" data-id="${s.id}" title="删除">${I.trash}</button>
                    </div>
                  </div>
                </article>
              `).join('')}
            </div>
          </div>
        </div>
      </div>
    `;
  }

  /* ==================== 话术配置工作台（9 大 Tab） ==================== */
  function renderWorkbench(scriptId, embedded) {
    const D = window.AICallData;
    const I = D.ICONS;
    const script = D.scripts.find(s => s.id === scriptId) || D.scripts[0];

    const tabs = [
      { id: 'flow', label: '主流程' },
      { id: 'kb', label: '知识库' },
      { id: 'multi', label: '多轮会话' },
      { id: 'aftercall', label: '话后处理' },
      { id: 'audio', label: '录音与合成' },
      { id: 'sync', label: '同步', disabled: true },
      { id: 'settings', label: '设置' },
      { id: 'llm', label: '大模型设置' },
      { id: 'train', label: '训练' }
    ];

    let tabBody = '';
    if (ui.wbTab === 'flow') tabBody = window.AICallFlowEditor.render(10);
    else if (ui.wbTab === 'multi') tabBody = window.AICallFlowEditor.render(20);
    else if (ui.wbTab === 'kb') tabBody = renderKbTab();
    else if (ui.wbTab === 'aftercall') tabBody = renderAfterCallTab();
    else if (ui.wbTab === 'audio') tabBody = renderAudioTab();
    else if (ui.wbTab === 'settings') tabBody = renderSettingsTab(script);
    else if (ui.wbTab === 'llm') tabBody = renderLlmTab();
    else if (ui.wbTab === 'train') tabBody = renderTrainTab();

    return `
      <div class="workbench-shell">
        <div class="workbench-topbar">
          <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;min-width:0;">
            ${embedded ? '' : `<button type="button" id="wb-back-btn" class="btn btn-sm">${I.back} 返回</button>`}
            <strong style="font-size:15px;" class="truncate">${script.name}</strong>
            <span class="badge badge-neutral tabular">ID ${script.id}</span>
            <button type="button" id="wb-reload-btn" class="btn btn-sm ${script.needsReload ? 'btn-warning' : ''}">
              ${I.refresh} ${script.needsReload ? '有变更 · 立即重载生效' : '修改后必须重载才能生效'}
            </button>
          </div>
          <div style="display:flex;align-items:center;gap:6px;">
            <button type="button" class="btn-icon" data-wb-act="download" title="下载导出">${I.download}</button>
            <button type="button" class="btn-icon" data-wb-act="publish" title="发布" ${script.status === 'online' ? 'disabled' : ''}>${I.send}</button>
            <button type="button" class="btn-icon" style="color:var(--danger);" data-wb-act="delete" title="删除话术">${I.trash}</button>
            <span class="badge badge-primary desktop-only">${script.categoryLabel}</span>
          </div>
        </div>

        <div class="workbench-tabs" role="tablist">
          ${tabs.map(t => `
            <button type="button" class="wb-tab ${ui.wbTab === t.id ? 'active' : ''}"
                    data-wb-tab="${t.id}" ${t.disabled ? 'disabled title="当前话术未开启跨账户同步"' : ''}>
              ${t.label}
            </button>
          `).join('')}
        </div>

        <div class="workbench-content">
          ${tabBody}
        </div>
      </div>
    `;
  }

  /* ---------- Tab 2: 知识库 ---------- */
  function renderKbTab() {
    const D = window.AICallData;
    const I = D.ICONS;
    const filtered = D.kbItems.filter(item => {
      if (ui.kbGroupId !== 'all' && item.groupId !== Number(ui.kbGroupId)) return false;
      if (ui.kbSearch && !(item.title + item.keys).includes(ui.kbSearch)) return false;
      return true;
    });

    const editItem = ui.editingKbId ? D.kbItems.find(k => k.id === ui.editingKbId) : null;

    return `
      <div class="inner-split">
        <aside class="card" style="padding:12px;display:flex;flex-direction:column;gap:8px;align-self:start;">
          <button type="button" id="kb-add-group-btn" class="btn btn-soft btn-sm">${I.plus} 新建知识分组</button>
          <button type="button" class="group-item ${ui.kbGroupId === 'all' ? 'active' : ''}" data-kb-group="all">
            <span>全部分组</span><span class="tabular">${D.kbItems.length}</span>
          </button>
          ${D.kbGroups.map(g => `
            <button type="button" class="group-item ${Number(ui.kbGroupId) === g.id ? 'active' : ''}" data-kb-group="${g.id}">
              <span>${g.name}</span><span class="tabular">${g.count}</span>
            </button>
          `).join('')}
        </aside>

        <div style="display:flex;flex-direction:column;gap:12px;min-width:0;">
          <div class="filter-bar" style="justify-content:space-between;">
            <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
              <input id="kb-search-input" class="input" style="min-width:220px;" placeholder="搜索标准问题或关键词..." value="${ui.kbSearch}" />
              ${infoTip('匹配顺序遵循：关键字优先级 > 知识节点高优；支持单句回答、轮播多语音及切入多轮会话。')}
            </div>
            <button type="button" id="kb-add-btn" class="btn btn-primary btn-sm">${I.plus} 新建问题</button>
          </div>

          <div class="card table-wrap">
            <table class="data-table">
              <thead><tr><th>标准问题</th><th>类型</th><th>关键词</th><th>流转策略</th><th>操作</th></tr></thead>
              <tbody>
                ${filtered.map(k => `
                  <tr>
                    <td style="min-width:150px;">
                      <div style="font-weight:600;">${k.title}</div>
                      <div style="display:flex;gap:4px;margin-top:3px;flex-wrap:wrap;">
                        ${k.highPriority ? '<span class="badge badge-warning" style="font-size:11px;padding:0 6px;">高优</span>' : ''}
                        ${k.multiTurn ? '<span class="badge badge-primary" style="font-size:11px;padding:0 6px;">多轮</span>' : ''}
                        ${!k.isRecord ? '<span class="badge badge-danger" style="font-size:11px;padding:0 6px;">待录</span>' : ''}
                      </div>
                    </td>
                    <td><span class="badge ${k.type === '业务问题' ? 'badge-success' : 'badge-neutral'}">${k.type}</span></td>
                    <td style="max-width:170px;" class="truncate" title="${k.keys}">${k.keys}</td>
                    <td style="font-size:12px;color:var(--text-secondary);white-space:nowrap;">
                      ${k.jumpType === 'transfer' ? '转人工(' + (k.transferExt || '默认') + ')' : k.jumpType === 'hangup' ? '挂机' : k.jumpType === 'specified' ? '跳转:' + k.jumpTarget : '等待应答'}
                    </td>
                    <td style="white-space:nowrap;">
                      <div style="display:flex;gap:6px;">
                        <button type="button" class="btn btn-sm btn-soft" data-edit-kb="${k.id}">编辑</button>
                        <button type="button" class="btn btn-sm" data-toggle-kb-high="${k.id}">${k.highPriority ? '取消高优' : '高优'}</button>
                      </div>
                    </td>
                  </tr>
                `).join('')}
              </tbody>
            </table>
          </div>
        </div>
      </div>

      ${editItem ? `
        <div class="overlay-backdrop" id="kb-drawer-backdrop">
          <div class="drawer-panel">
            <div class="drawer-head">
              <h3 style="font-size:15px;font-weight:700;">编辑知识节点</h3>
              <button type="button" id="close-kb-drawer" class="btn-icon">${I.close}</button>
            </div>
            <div style="display:flex;gap:4px;padding:0 18px;border-bottom:1px solid var(--border);">
              <button type="button" class="wb-tab ${ui.kbDrawerTab === 'base' ? 'active' : ''}" data-kb-dtab="base">基础信息</button>
              <button type="button" class="wb-tab ${ui.kbDrawerTab === 'voice' ? 'active' : ''}" data-kb-dtab="voice">回答语音 (${editItem.voices.length})</button>
            </div>
            <div class="drawer-body">
              ${ui.kbDrawerTab === 'base' ? `
                <div class="form-grid-2">
                  <div><label class="field-label"><span class="req">*</span>标题</label><input id="kb-title" class="input" value="${editItem.title}" /></div>
                  <div>
                    <label class="field-label">问题类型</label>
                    <select id="kb-type" class="select">
                      <option value="业务问题" ${editItem.type === '业务问题' ? 'selected' : ''}>业务问题</option>
                      <option value="一般问题" ${editItem.type === '一般问题' ? 'selected' : ''}>一般问题</option>
                    </select>
                  </div>
                </div>
                <div>
                  <label class="field-label"><span class="req">*</span>关键词（英文逗号分隔，支持正则）</label>
                  <textarea id="kb-keys" class="textarea" style="min-height:60px;">${editItem.keys}</textarea>
                </div>
                <div>
                  <label class="field-label">客户问法（回车分隔，上限 5000 字）</label>
                  <textarea id="kb-ask" class="textarea">${editItem.ask}</textarea>
                </div>
                <div class="form-grid-2">
                  <div>
                    <label class="field-label">回答方式</label>
                    <select id="kb-answertype" class="select">
                      <option value="single" ${editItem.answerType === 'single' ? 'selected' : ''}>单句回答</option>
                      <option value="multi" ${editItem.answerType === 'multi' ? 'selected' : ''}>进入多轮会话</option>
                    </select>
                  </div>
                  <div>
                    <label class="field-label">命中后跳转到</label>
                    <select id="kb-jumptype" class="select">
                      <option value="wait" ${editItem.jumpType === 'wait' ? 'selected' : ''}>等待用户应答</option>
                      <option value="next" ${editItem.jumpType === 'next' ? 'selected' : ''}>下一主动流程</option>
                      <option value="specified" ${editItem.jumpType === 'specified' ? 'selected' : ''}>指定主动流程</option>
                      <option value="transfer" ${editItem.jumpType === 'transfer' ? 'selected' : ''}>转人工</option>
                      <option value="hangup" ${editItem.jumpType === 'hangup' ? 'selected' : ''}>挂机</option>
                    </select>
                  </div>
                </div>
                <div class="form-section">
                  <div class="form-section-title">控制与风控设置</div>
                  <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;font-size:13px;">
                    <label style="display:flex;align-items:center;gap:6px;"><input type="checkbox" id="kb-ignore" ${editItem.ignoreSilence ? 'checked' : ''} /> 忽略无声</label>
                    <label style="display:flex;align-items:center;gap:6px;"><input type="checkbox" id="kb-follow" ${editItem.followMain ? 'checked' : ''} /> 跟随主流程播放</label>
                    <label style="display:flex;align-items:center;gap:6px;"><input type="checkbox" id="kb-black" ${editItem.joinBlack ? 'checked' : ''} /> 命中后加入黑名单</label>
                    <label style="display:flex;align-items:center;gap:6px;"><input type="checkbox" id="kb-grade-en" ${editItem.setGrade ? 'checked' : ''} /> 设置客户等级</label>
                  </div>
                </div>
              ` : `
                <div style="display:flex;flex-direction:column;gap:12px;">
                  ${editItem.voices.map((v, i) => `
                    <div class="form-section">
                      <div class="form-section-title">
                        <span>轮播语音 #${i + 1}</span>
                        <span class="badge ${v.recorded ? 'badge-success' : 'badge-danger'}">${v.recorded ? '已录音' : '待录音'}</span>
                      </div>
                      <textarea class="textarea" data-kb-voice-idx="${i}">${v.text}</textarea>
                      <div style="display:flex;gap:8px;">
                        <button type="button" class="btn btn-sm" data-toast-msg="正在试听知识库语音 #${i + 1}">${I.volume} 试听</button>
                        <button type="button" class="btn btn-sm" data-toast-msg="音频文件已关联">${I.upload} 上传录音</button>
                      </div>
                    </div>
                  `).join('')}
                  <button type="button" id="kb-add-voice-btn" class="btn btn-soft btn-sm">${I.plus} 添加轮播回答语音</button>
                </div>
              `}
            </div>
            <div class="drawer-foot">
              <button type="button" id="cancel-kb-drawer" class="btn">取消</button>
              <button type="button" id="save-kb-drawer" class="btn btn-primary">确认</button>
            </div>
          </div>
        </div>
      ` : ''}
    `;
  }

  /* ---------- Tab 4: 话后处理 ---------- */
  function renderAfterCallTab() {
    const D = window.AICallData;
    const I = D.ICONS;
    const S = D.scriptSettings;
    const editingRule = ui.editingRuleId ? D.afterCallRules.find(r => r.id === ui.editingRuleId) : null;

    return `
      <div class="page-container" style="max-width:980px;">
        <div class="page-header">
          <div class="page-title-row">
            <h2 style="font-size:16px;font-weight:700;">意向等级判定规则</h2>
            ${infoTip('按从上到下顺序短路匹配，命中第一条规则即停止；所有规则均不满足时使用下方默认兜底等级。')}
          </div>
          <div style="display:flex;gap:8px;flex-wrap:wrap;">
            <button type="button" id="restore-rules-btn" class="btn btn-sm">恢复默认规则</button>
            <button type="button" id="add-rule-btn" class="btn btn-primary btn-sm">${I.plus} 添加规则</button>
          </div>
        </div>

        <div class="card" style="padding:12px 16px;display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:10px;">
          <span style="font-size:13px;font-weight:500;">兜底意向等级（全部规则未命中时生效）</span>
          <select id="default-grade-sel" class="select" style="width:200px;">
            ${D.GRADES.map(g => `<option value="${g}" ${S.defaultGrade === g ? 'selected' : ''}>${g}</option>`).join('')}
          </select>
        </div>

        <div style="display:flex;flex-direction:column;gap:10px;">
          ${D.afterCallRules.map((r, idx) => `
            <div class="card" style="padding:14px 16px;display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:12px;">
              <div style="display:flex;align-items:center;gap:12px;flex-wrap:wrap;min-width:0;">
                <span class="badge badge-neutral tabular">#${idx + 1}</span>
                ${gradeBadge(r.grade)}
                <div style="display:flex;flex-wrap:wrap;gap:6px;font-size:13px;">
                  ${r.conditions.map((c, ci) => `
                    ${ci > 0 ? '<span style="color:var(--primary);font-weight:700;">且</span>' : ''}
                    <span class="badge badge-neutral">${c.field} ${c.op} ${c.value}</span>
                  `).join('')}
                </div>
              </div>
              <div style="display:flex;align-items:center;gap:6px;">
                <span class="tabular" style="font-size:12px;color:var(--text-muted);margin-right:6px;">命中 ${r.hits} 次</span>
                <button type="button" class="btn btn-sm" data-move-rule="${idx}" data-dir="-1" ${idx === 0 ? 'disabled' : ''}>↑</button>
                <button type="button" class="btn btn-sm" data-move-rule="${idx}" data-dir="1" ${idx === D.afterCallRules.length - 1 ? 'disabled' : ''}>↓</button>
                <button type="button" class="btn btn-sm btn-soft" data-edit-rule="${r.id}">编辑</button>
                <button type="button" class="btn btn-sm btn-danger" data-del-rule="${r.id}">删除</button>
              </div>
            </div>
          `).join('')}
        </div>
      </div>

      ${editingRule ? `
        <div class="modal-backdrop">
          <div class="modal-card">
            <div class="drawer-head">
              <h3 style="font-size:15px;font-weight:700;">配置意向判定规则</h3>
              <button type="button" id="close-rule-modal" class="btn-icon">${I.close}</button>
            </div>
            <div class="drawer-body" style="gap:12px;">
              <div>
                <label class="field-label">命中后设置意向等级</label>
                <select id="rm-grade" class="select">
                  ${D.GRADES.map(g => `<option value="${g}" ${editingRule.grade === g ? 'selected' : ''}>${g}</option>`).join('')}
                </select>
              </div>
              <div class="form-section">
                <div class="form-section-title">同时满足下列条件（AND）</div>
                ${editingRule.conditions.map((c, i) => `
                  <div style="display:grid;grid-template-columns:1.2fr 0.8fr 1.2fr;gap:6px;">
                    <select class="select" data-rc-field="${i}">
                      ${['命中所有问题','命中业务问题','肯定次数','拒绝次数','客户讲话次数','通话时长','客户通话内容','走完主流程','通话状态','客户说最后一句','对话轮次'].map(f => `<option value="${f}" ${c.field === f ? 'selected' : ''}>${f}</option>`).join('')}
                    </select>
                    <select class="select" data-rc-op="${i}">
                      ${['>=','<=','=','包含1个以上','包含2个以上','包含全部'].map(op => `<option value="${op}" ${c.op === op ? 'selected' : ''}>${op}</option>`).join('')}
                    </select>
                    <input class="input" data-rc-val="${i}" value="${c.value}" />
                  </div>
                `).join('')}
                <button type="button" id="rm-add-cond" class="btn btn-sm btn-soft" style="align-self:flex-start;">${I.plus} 添加条件</button>
              </div>
            </div>
            <div class="drawer-foot">
              <button type="button" id="cancel-rule-modal" class="btn">取消</button>
              <button type="button" id="save-rule-modal" class="btn btn-primary">确认</button>
            </div>
          </div>
        </div>
      ` : ''}
    `;
  }

  /* ---------- Tab 5: 录音与合成 ---------- */
  function renderAudioTab() {
    const D = window.AICallData;
    const I = D.ICONS;
    const S = D.scriptSettings;

    const flowNodes = [];
    D.flows[10].forEach(f => f.nodes.forEach(n => flowNodes.push({ id: n.id, flow: f.name, name: n.name, text: n.aiword, recorded: !!n.isRecord })));
    const kbRows = D.kbItems.map(k => ({ id: k.id, flow: k.type, name: k.title, text: k.voices[0]?.text || '', recorded: !!k.isRecord }));
    const rawRows = ui.audioSubTab === 'flow' ? flowNodes : kbRows;
    const rows = ui.waitRecordOnly ? rawRows.filter(r => !r.recorded) : rawRows;
    const totalAll = flowNodes.length + kbRows.length;
    const recordedAll = flowNodes.filter(r => r.recorded).length + kbRows.filter(r => r.recorded).length;
    const pct = Math.round((recordedAll / Math.max(1, totalAll)) * 100);

    return `
      <div class="page-container">
        <div class="card" style="padding:16px;display:flex;flex-direction:column;gap:14px;">
          <div style="display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:12px;">
            <div style="display:flex;align-items:center;gap:12px;flex-wrap:wrap;">
              <strong style="font-size:14px;">录音模式</strong>
              <label style="display:inline-flex;align-items:center;gap:5px;font-size:13px;"><input type="radio" name="audio-mode" value="record" ${S.audioMode === 'record' ? 'checked' : ''} /> 录制音</label>
              <label style="display:inline-flex;align-items:center;gap:5px;font-size:13px;"><input type="radio" name="audio-mode" value="tts" ${S.audioMode === 'tts' ? 'checked' : ''} /> 常用音(TTS)</label>
              <label style="display:inline-flex;align-items:center;gap:5px;font-size:13px;"><input type="radio" name="audio-mode" value="hybrid" ${S.audioMode === 'hybrid' ? 'checked' : ''} /> 录制音+变量音</label>
            </div>
            <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
              <span class="badge badge-primary">当前音色：${S.selectedVoice}</span>
              <button type="button" id="open-voicemarket-btn" class="btn btn-sm btn-soft">音色市场</button>
              <button type="button" class="btn btn-sm" data-toast-msg="已复制小程序录音员登录凭证">复制录音员账号</button>
            </div>
          </div>

          <div style="display:flex;align-items:center;gap:14px;flex-wrap:wrap;">
            <div style="flex:1;min-width:200px;display:flex;align-items:center;gap:10px;">
              <div style="flex:1;height:8px;border-radius:999px;background:var(--surface-hover);overflow:hidden;">
                <div style="width:${pct}%;height:100%;background:var(--success);border-radius:999px;"></div>
              </div>
              <span class="tabular" style="font-size:12px;font-weight:600;">${pct}%（剩余 ${totalAll - recordedAll} 句待录）</span>
            </div>
            <label style="display:inline-flex;align-items:center;gap:6px;font-size:13px;">
              <input type="checkbox" id="wait-record-only" ${ui.waitRecordOnly ? 'checked' : ''} /> 仅看待录音话术
            </label>
          </div>
        </div>

        <div class="card" style="overflow:hidden;">
          <div style="padding:10px 14px;border-bottom:1px solid var(--border);display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:10px;">
            <div style="display:flex;gap:6px;">
              <button type="button" class="btn btn-sm ${ui.audioSubTab === 'flow' ? 'btn-primary' : ''}" data-audio-sub="flow">流程节点 (${flowNodes.length})</button>
              <button type="button" class="btn btn-sm ${ui.audioSubTab === 'kb' ? 'btn-primary' : ''}" data-audio-sub="kb">知识节点 (${kbRows.length})</button>
            </div>
            <div style="display:flex;gap:8px;flex-wrap:wrap;">
              <button type="button" class="btn btn-sm btn-soft" data-toast-msg="已提交批量 TTS 合成任务，预计 15 秒完成">批量合成音</button>
              <button type="button" class="btn btn-sm" data-toast-msg="已对全部录音执行神经降噪处理">消除背景噪音</button>
            </div>
          </div>
          <div class="table-wrap">
            <table class="data-table">
              <thead><tr><th>归属</th><th>节点 / 知识点</th><th>话术内容</th><th>状态</th><th>操作</th></tr></thead>
              <tbody>
                ${rows.map(r => `
                  <tr>
                    <td><span class="badge badge-neutral">${r.flow}</span></td>
                    <td style="font-weight:600;">${r.name}</td>
                    <td style="max-width:340px;" class="truncate">${r.text}</td>
                    <td>${r.recorded ? '<span class="badge badge-success">已录音</span>' : '<span class="badge badge-danger">待录音</span>'}</td>
                    <td>
                      <div style="display:flex;gap:6px;">
                        <button type="button" class="btn btn-sm" data-toast-msg="正在播放「${r.name}」音频...">${I.play} 试听</button>
                        <button type="button" class="btn btn-sm btn-soft" data-toast-msg="已使用 ${S.selectedVoice} 重新合成">${I.spark} 合成</button>
                      </div>
                    </td>
                  </tr>
                `).join('')}
              </tbody>
            </table>
          </div>
        </div>
      </div>

      ${ui.voiceMarketOpen ? `
        <div class="modal-backdrop">
          <div class="modal-card" style="width:min(680px,100%);">
            <div class="drawer-head">
              <h3 style="font-size:15px;font-weight:700;">音色市场</h3>
              <button type="button" id="close-voicemarket-btn" class="btn-icon">${I.close}</button>
            </div>
            <div class="drawer-body" style="gap:14px;">
              <div style="display:flex;gap:6px;flex-wrap:wrap;">
                ${Object.keys(D.voiceMarket).map(cat => `
                  <button type="button" class="btn btn-sm ${ui.voiceMarketCat === cat ? 'btn-primary' : ''}" data-vm-cat="${cat}">${cat}</button>
                `).join('')}
              </div>
              <div style="display:grid;grid-template-columns:repeat(auto-fill,minmax(190px,1fr));gap:10px;">
                ${(D.voiceMarket[ui.voiceMarketCat] || []).map(v => `
                  <div class="card" style="padding:12px;border-color:${S.selectedVoice === v.name ? 'var(--primary)' : 'var(--border)'};display:flex;flex-direction:column;gap:8px;">
                    <div style="font-weight:600;font-size:13px;">${v.name}</div>
                    <div style="font-size:12px;color:var(--text-muted);">${v.lang} · ${v.style}</div>
                    <div style="display:flex;justify-content:space-between;align-items:center;">
                      <span class="badge badge-neutral" style="font-size:11px;">${v.tag}</span>
                      <button type="button" class="btn btn-sm btn-soft" data-pick-voice="${v.name}">选用</button>
                    </div>
                  </div>
                `).join('')}
              </div>
            </div>
          </div>
        </div>
      ` : ''}
    `;
  }

  /* ---------- Tab 7: 设置（通用设置 / 语音识别 / 问题学习） ---------- */
  function renderSettingsTab(script) {
    const D = window.AICallData;
    const S = D.scriptSettings;
    return `
      <div class="inner-split">
        <aside class="card" style="padding:10px;display:flex;flex-direction:column;gap:4px;align-self:start;">
          <button type="button" class="group-item ${ui.settingsSub === 'general' ? 'active' : ''}" data-set-sub="general">通用设置</button>
          <button type="button" class="group-item ${ui.settingsSub === 'asr' ? 'active' : ''}" data-set-sub="asr">语音识别</button>
          <button type="button" class="group-item ${ui.settingsSub === 'learn' ? 'active' : ''}" data-set-sub="learn">问题学习</button>
        </aside>

        <div class="card" style="padding:18px;display:flex;flex-direction:column;gap:16px;">
          ${ui.settingsSub === 'general' ? `
            <div class="form-section">
              <div class="form-section-title">1 · Bot 基础信息</div>
              <div class="form-grid-2">
                <div><label class="field-label">话术名称</label><input class="input" value="${script.name}" /></div>
                <div>
                  <label class="field-label">所属行业</label>
                  <select class="select">${Object.keys(D.INDUSTRIES).map(i => `<option ${script.industry === i ? 'selected' : ''}>${i}</option>`).join('')}</select>
                </div>
              </div>
              <div><label class="field-label">话术描述</label><textarea class="textarea" style="min-height:60px;">${script.desc}</textarea></div>
            </div>

            <div class="form-section">
              <div class="form-section-title">2 · Bot 对话时序策略</div>
              <div class="form-grid-2">
                <div><label class="field-label">发起呼叫超时（秒）</label><input type="number" class="input tabular" value="${S.callTimeout}" /></div>
                <div><label class="field-label">客户不回答间隔（秒）</label><input type="number" class="input tabular" value="${S.silenceInterval}" /></div>
                <div><label class="field-label">外呼最大通话时长（分钟）</label><input type="number" class="input tabular" value="${S.maxCallMin}" /></div>
                <div><label class="field-label">转人工超时等待（秒）</label><input type="number" class="input tabular" value="${S.transferTimeout}" /></div>
              </div>
              <div style="display:flex;flex-wrap:wrap;gap:16px;font-size:13px;padding-top:4px;">
                <label style="display:inline-flex;align-items:center;gap:6px;"><input type="checkbox" ${S.cacheAccel === 'on' ? 'checked' : ''} /> 话术缓存加速</label>
                <label style="display:inline-flex;align-items:center;gap:6px;"><input type="checkbox" ${S.assistantHangup ? 'checked' : ''} /> 助手检测后挂机</label>
                <label style="display:inline-flex;align-items:center;gap:6px;"><input type="checkbox" ${S.enhancedDetect ? 'checked' : ''} /> 增强检测</label>
              </div>
            </div>

            <div class="form-section">
              <div class="form-section-title">3 · 通话背景音（FreeSWITCH）</div>
              <div class="form-grid-2">
                <div>
                  <label class="field-label">背景音色</label>
                  <select class="select">
                    <option selected>办公室轻度环境音（FreeSWITCH）</option>
                    <option>呼叫中心标准底噪</option>
                    <option>无背景音</option>
                  </select>
                </div>
                <div>
                  <label class="field-label">背景音音量</label>
                  <div style="display:flex;gap:6px;">
                    ${[-2,-1,0,1,2].map(v => `<button type="button" class="btn btn-sm ${S.backVolume === v ? 'btn-primary' : ''}" data-back-vol="${v}">${v > 0 ? '+' + v : v}</button>`).join('')}
                  </div>
                </div>
              </div>
            </div>
            <div><button type="button" class="btn btn-primary" data-toast-msg="通用设置已保存">保存设置</button></div>
          ` : ui.settingsSub === 'asr' ? `
            <div class="form-section">
              <div class="form-section-title">1 · ASR 语音识别配置</div>
              <div class="form-grid-2">
                <div>
                  <label class="field-label">全局 Bot 反应速度</label>
                  <select class="select">${D.RESPONSE_SPEEDS.map(s => `<option ${S.globalSpeed === s.value ? 'selected' : ''}>${s.label}</option>`).join('')}</select>
                </div>
                <div>
                  <label class="field-label">机器人说第几句开启 ASR</label>
                  <select class="select">${['第一句','第二句','第三句','第四句','永不'].map((t, i) => `<option ${i === 0 ? 'selected' : ''}>${t}</option>`).join('')}</select>
                </div>
                <div>
                  <label class="field-label">关键字匹配模式</label>
                  <select class="select"><option selected>中文模式</option><option>英文模式</option></select>
                </div>
                <div>
                  <label class="field-label">噪音降噪等级（0-5）</label>
                  <input type="number" class="input tabular" min="0" max="5" value="${S.denoiseLevel}" />
                </div>
              </div>
              <div style="display:flex;flex-wrap:wrap;gap:16px;font-size:13px;">
                <label style="display:inline-flex;align-items:center;gap:6px;"><input type="checkbox" ${S.neuralDenoise ? 'checked' : ''} /> 高级神经网络降噪</label>
                <label style="display:inline-flex;align-items:center;gap:6px;"><input type="checkbox" /> 检测背景电视音直接挂机</label>
              </div>
              <div>
                <div class="field-label" style="justify-content:space-between;">
                  <span>专属热词库（${S.hotwords.length} / 256）</span>
                </div>
                <div class="kw-chips">${S.hotwords.map(w => `<span class="kw-chip">${w}</span>`).join('')}</div>
              </div>
            </div>
            <div class="form-section">
              <div class="form-section-title">2 · 专业版打断策略</div>
              <div style="display:flex;flex-direction:column;gap:10px;font-size:13px;">
                <label style="display:inline-flex;align-items:center;gap:6px;"><input type="checkbox" ${S.waitUserFirst ? 'checked' : ''} /> 接通后等待用户先说话后再开场</label>
                <div style="display:flex;align-items:center;gap:10px;">
                  <span>肯定分支打断</span>
                  <select class="select" style="width:160px;"><option selected>可打断</option><option>不可打断</option></select>
                </div>
              </div>
            </div>
            <div><button type="button" class="btn btn-primary" data-toast-msg="语音识别与打断策略已保存">保存设置</button></div>
          ` : `
            <div style="display:flex;align-items:center;justify-content:space-between;">
              <h3 style="font-size:15px;font-weight:700;">待学习客户问句</h3>
              ${infoTip('自动沉淀通话中未命中主流程及知识库的高频客户问法，可一键归类至知识库。')}
            </div>
            <div class="table-wrap">
              <table class="data-table">
                <thead><tr><th>待学习问句</th><th>来源任务</th><th>记录时间</th><th>状态</th><th>操作</th></tr></thead>
                <tbody>
                  <tr>
                    <td style="font-weight:500;">你们这个强基计划和综合评价有什么区别</td>
                    <td>华东高三春季升学邀约</td>
                    <td class="tabular">2026-12-14 16:40</td>
                    <td><span class="badge badge-warning">待学习</span></td>
                    <td><button type="button" class="btn btn-sm btn-soft" data-toast-msg="已转入知识库标准问题草稿">加入知识库</button></td>
                  </tr>
                  <tr>
                    <td style="font-weight:500;">艺考生文化课冲刺班什么时候开课</td>
                    <td>华东高三春季升学邀约</td>
                    <td class="tabular">2026-12-14 15:18</td>
                    <td><span class="badge badge-warning">待学习</span></td>
                    <td><button type="button" class="btn btn-sm btn-soft" data-toast-msg="已转入知识库标准问题草稿">加入知识库</button></td>
                  </tr>
                </tbody>
              </table>
            </div>
          `}
        </div>
      </div>
    `;
  }

  /* ---------- Tab 8: 大模型设置 ---------- */
  function renderLlmTab() {
    const S = window.AICallData.scriptSettings;
    return `
      <div class="inner-split">
        <aside class="card" style="padding:10px;display:flex;flex-direction:column;gap:4px;align-self:start;">
          <button type="button" class="group-item ${ui.llmSub === 'dialog' ? 'active' : ''}" data-llm-sub="dialog">对话大模型</button>
          <button type="button" class="group-item ${ui.llmSub === 'analysis' ? 'active' : ''}" data-llm-sub="analysis">结果分析助手</button>
          <button type="button" class="group-item ${ui.llmSub === 'hangup' ? 'active' : ''}" data-llm-sub="hangup">挂机关键字</button>
          <button type="button" class="group-item ${ui.llmSub === 'guide' ? 'active' : ''}" data-llm-sub="guide">范本与参考</button>
        </aside>

        <div class="card" style="padding:18px;display:flex;flex-direction:column;gap:14px;">
          ${ui.llmSub === 'dialog' ? `
            <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:10px;">
              <div class="form-section" style="padding:10px 12px;">
                <span style="font-size:12px;color:var(--text-muted);">对话模型引擎</span>
                <strong style="font-size:13px;">${S.llmProvider}</strong>
              </div>
              <div class="form-section" style="padding:10px 12px;">
                <span style="font-size:12px;color:var(--text-muted);">绑定合成音色</span>
                <strong style="font-size:13px;">${S.selectedVoice}</strong>
              </div>
              <div class="form-section" style="padding:10px 12px;">
                <span style="font-size:12px;color:var(--text-muted);">地图位置服务</span>
                <strong style="font-size:13px;">${S.llmMap}</strong>
              </div>
            </div>
            <label style="display:inline-flex;align-items:center;gap:8px;font-weight:600;font-size:13px;">
              <input type="checkbox" ${S.llmEnabled ? 'checked' : ''} /> 激活大模型能力
            </label>
            <div>
              <div class="field-label" style="justify-content:space-between;">
                <span>系统指令描述（Prompt）</span>
                <div style="display:flex;gap:6px;">
                  <button type="button" class="btn btn-sm" id="llm-insert-var">+ 插入变量</button>
                  <button type="button" class="btn btn-sm btn-soft" data-toast-msg="已完成提示词精简与防幻觉优化">AI 优化</button>
                </div>
              </div>
              <textarea id="llm-prompt-input" class="textarea" style="min-height:160px;">${S.llmPrompt}</textarea>
            </div>
            <div><button type="button" class="btn btn-primary" data-toast-msg="对话大模型配置已保存">保存配置</button></div>
          ` : ui.llmSub === 'analysis' ? `
            <label style="display:inline-flex;align-items:center;gap:8px;font-weight:600;font-size:13px;">
              <input type="checkbox" ${S.analysisEnabled ? 'checked' : ''} /> 激活话后结果分析助手
            </label>
            <div class="form-grid-2">
              <div><label class="field-label">触发门控 · 通话时长 ≥（秒）</label><input type="number" class="input tabular" value="${S.analysisMinDuration}" /></div>
              <div><label class="field-label">触发门控 · 对话轮次 ≥（轮）</label><input type="number" class="input tabular" value="${S.analysisMinRounds}" /></div>
            </div>
            <div>
              <label class="field-label">结果分析助手提示词</label>
              <textarea class="textarea">${S.analysisPrompt}</textarea>
            </div>
            <div>
              <label class="field-label">结构化 JSON 输出格式</label>
              <textarea class="textarea" style="font-family:monospace;min-height:110px;">${S.analysisOutput}</textarea>
            </div>
            <div><button type="button" class="btn btn-primary" data-toast-msg="结果分析助手配置已保存">保存配置</button></div>
          ` : ui.llmSub === 'hangup' ? `
            <div style="display:flex;align-items:center;gap:8px;">
              <h3 style="font-size:15px;font-weight:700;">大模型自动挂机关键字</h3>
              ${infoTip('当大模型生成的话术包含以下任意关键字（英文逗号分隔，支持正则）时，整句播报完成后自动挂机。')}
            </div>
            <textarea class="textarea" style="min-height:110px;">${S.hangupKeywords}</textarea>
            <div><button type="button" class="btn btn-primary" data-toast-msg="挂机关键字已保存">保存关键字</button></div>
          ` : `
            <h3 style="font-size:15px;font-weight:700;">高转化对话指令范本</h3>
            <pre style="background:var(--surface-subtle);border:1px solid var(--border);border-radius:8px;padding:12px;font-size:12px;overflow-x:auto;white-space:pre-wrap;">角色：资深升学规划顾问
核心目标：确认学生年级 -> 解答费用/政策顾虑 -> 引导加企业微信发资料
表达约束：单次回复不超过 45 字，口语自然，避免连续反问，遇到明确拒绝立即礼貌结束。</pre>
          `}
        </div>
      </div>
    `;
  }

  /* ---------- Tab 9: 训练（真实可对话状态机仿真） ---------- */
  function renderTrainTab() {
    const D = window.AICallData;
    const I = D.ICONS;

    if (ui.trainSub === 'history') {
      return `
        <div class="inner-split">
          <aside class="card" style="padding:10px;display:flex;flex-direction:column;gap:4px;align-self:start;">
            <button type="button" class="group-item" data-train-sub="live">在线训练</button>
            <button type="button" class="group-item active" data-train-sub="history">历史训练</button>
          </aside>
          <div class="card table-wrap">
            <table class="data-table">
              <thead><tr><th>批次ID</th><th>训练时间</th><th>训练类型</th><th>状态</th><th>轮次</th><th>并发</th><th>会话数</th><th>总轮次</th></tr></thead>
              <tbody>
                ${D.trainHistory.map(h => `
                  <tr>
                    <td class="tabular" style="font-weight:600;">${h.id}</td>
                    <td class="tabular">${h.time}</td>
                    <td><span class="badge badge-primary">${h.type}</span></td>
                    <td><span class="badge badge-success">${h.status}</span></td>
                    <td class="tabular">${h.rounds}</td>
                    <td class="tabular">${h.concurrency}</td>
                    <td class="tabular">${h.sessions}</td>
                    <td class="tabular">${h.totalRounds}</td>
                  </tr>
                `).join('')}
              </tbody>
            </table>
          </div>
        </div>
      `;
    }

    return `
      <div class="train-layout">
        <aside class="card" style="padding:10px;display:flex;flex-direction:column;gap:4px;align-self:start;">
          <button type="button" class="group-item active" data-train-sub="live">在线训练</button>
          <button type="button" class="group-item" data-train-sub="history">历史训练</button>
        </aside>

        <!-- 中间实时对话窗 -->
        <div class="card chat-box">
          <div style="padding:12px 14px;border-bottom:1px solid var(--border);display:flex;align-items:center;justify-content:space-between;gap:8px;">
            <div style="display:flex;align-items:center;gap:8px;">
              <strong style="font-size:14px;">实时话术对练窗口</strong>
              ${ui.trainRunning ? '<span class="badge badge-success"><span class="pulse-dot"></span> 通话中</span>' : '<span class="badge badge-neutral">未开始</span>'}
            </div>
            ${ui.trainRunning ? '<button type="button" id="train-reset-btn" class="btn btn-sm btn-danger">结束重置</button>' : ''}
          </div>
          <div class="chat-messages" id="train-chat-scroll">
            ${ui.trainMessages.length ? ui.trainMessages.map(m => `
              <div class="chat-bubble ${m.role}">
                <div style="font-size:11px;opacity:0.72;margin-bottom:2px;">${m.role === 'bot' ? 'AI 语音助手 · ' + (m.nodeName || '') : '客户回复'}</div>
                <div>${m.text}</div>
              </div>
            `).join('') : `
              <div style="margin:auto;text-align:center;color:var(--text-muted);font-size:13px;">
                点击右侧「文本训练」或「大模型对练」发起即时话术验证
              </div>
            `}
          </div>
          <div style="padding:10px 12px;border-top:1px solid var(--border);display:flex;flex-direction:column;gap:8px;">
            <div style="display:flex;gap:6px;flex-wrap:wrap;">
              ${['今年高三，可以加微信', '你们学费多少钱', '这个号不是微信', '不需要谢谢'].map(q => `
                <button type="button" class="btn btn-sm" data-quick-reply="${q}">${q}</button>
              `).join('')}
            </div>
            <div style="display:flex;gap:8px;">
              <input id="train-user-input" class="input" placeholder="输入客户语句按回车发送..." />
              <button type="button" id="train-send-btn" class="btn btn-primary">发送</button>
            </div>
          </div>
        </div>

        <!-- 右侧训练入口 + 实时命中调试面板 -->
        <div style="display:flex;flex-direction:column;gap:12px;">
          <div class="card" style="padding:14px;display:flex;flex-direction:column;gap:10px;">
            <div style="display:flex;align-items:center;justify-content:space-between;">
              <strong style="font-size:13px;">训练入口</strong>
              <button type="button" class="btn btn-sm" data-toast-msg="已加载默认客户变量：姓名=周先生，城市=杭州">变量设置</button>
            </div>
            <div style="display:grid;grid-template-columns:1fr 1fr 1fr;gap:6px;">
              <button type="button" class="btn btn-sm btn-primary" id="start-text-train">文本训练</button>
              <button type="button" class="btn btn-sm btn-soft" id="start-llm-train">大模型对练</button>
              <button type="button" class="btn btn-sm" data-toast-msg="语音训练已就绪，请授权麦克风后开始">${I.mic} 语音</button>
            </div>
          </div>

          <div class="card" style="padding:14px;display:flex;flex-direction:column;gap:10px;font-size:12px;">
            <strong style="font-size:13px;">实时诊断详情</strong>
            <div style="display:flex;justify-content:space-between;">
              <span style="color:var(--text-muted);">当前命中节点</span>
              <strong>${ui.trainHitNode}</strong>
            </div>
            <div style="display:flex;justify-content:space-between;align-items:center;">
              <span style="color:var(--text-muted);">实时意向等级</span>
              ${gradeBadge(ui.trainGrade)}
            </div>
            <div>
              <div style="color:var(--text-muted);margin-bottom:4px;">命中语义标签</div>
              <div style="display:flex;flex-wrap:wrap;gap:4px;">
                ${ui.trainSemanticTags.length ? ui.trainSemanticTags.map(t => `<span class="badge badge-primary">${t}</span>`).join('') : '<span style="color:var(--text-muted);">暂无命中</span>'}
              </div>
            </div>
            <div>
              <div style="color:var(--text-muted);margin-bottom:4px;">话术节点标签</div>
              <div style="display:flex;flex-wrap:wrap;gap:4px;">
                ${ui.trainScriptTags.map(t => `<span class="badge badge-neutral">${t}</span>`).join('')}
              </div>
            </div>
            <div style="border-top:1px solid var(--border);padding-top:8px;display:flex;justify-content:space-between;" class="tabular">
              <span style="color:var(--text-muted);">对话轮次：${ui.trainRounds} 轮</span>
              <span style="color:var(--text-muted);">模拟时长：${ui.trainDuration}s</span>
            </div>
            ${ui.trainAnalysis ? `
              <div style="background:var(--surface-subtle);border:1px solid var(--border);border-radius:8px;padding:8px;color:var(--text-secondary);">
                <div style="font-weight:600;color:var(--text);margin-bottom:3px;">大模型分析助手结论</div>
                ${ui.trainAnalysis}
              </div>
            ` : ''}
          </div>
        </div>
      </div>
    `;
  }

  /* ==================== 正在呼叫（/call/calling · 仿微信实时监看与接管） ==================== */
  function formatSec(sec) {
    const m = String(Math.floor(sec / 60)).padStart(2, '0');
    const s = String(sec % 60).padStart(2, '0');
    return `${m}:${s}`;
  }

  function renderCallingPage() {
    const D = window.AICallData;
    const I = D.ICONS;
    const ov = D.callingOverview;

    const filteredCalls = D.activeCalls.filter(c => {
      if (ui.callingFilterRounds > 0 && c.talkCount < ui.callingFilterRounds) return false;
      if (ui.callingSearch && !(c.username + c.phone + c.companyName + c.taskName).includes(ui.callingSearch)) return false;
      return true;
    });

    let activeCall = filteredCalls.find(c => c.uuid === ui.activeCallUuid) || filteredCalls[0] || D.activeCalls[0];
    if (activeCall) ui.activeCallUuid = activeCall.uuid;

    // 按任务分组
    const groups = {};
    filteredCalls.forEach(c => {
      if (!groups[c.taskName]) groups[c.taskName] = [];
      groups[c.taskName].push(c);
    });

    const isMobile = document.body.classList.contains('mobile-sim') || window.innerWidth <= 767;

    const renderBubble = (m) => {
      if (m.type === 'divider') {
        return `<div class="wx-divider"><span>${m.text}</span></div>`;
      }
      const isCustomer = m.role === 'customer';
      const isAgent = m.role === 'agent';
      const side = isCustomer ? 'left' : 'right';
      const avatarCls = isCustomer ? 'customer' : (isAgent ? 'agent' : 'ai');
      const avatarText = isCustomer ? (activeCall.username.charAt(0) || '客') : (isAgent ? '坐' : 'AI');
      const bubbleCls = isCustomer
        ? (m.loseFlag ? 'wx-bubble lost-utterance' : 'wx-bubble')
        : (isAgent ? 'wx-bubble agent-bubble' : 'wx-bubble ai-bubble');
      const senderLabel = isCustomer ? activeCall.username : (isAgent ? '人工坐席接管' : (m.node || 'AI 语音助手'));

      return `
        <div class="wx-msg-row ${side}">
          <div class="wx-avatar ${avatarCls}">${avatarText}</div>
          <div class="wx-msg-content">
            <div class="wx-msg-sender">
              <span>${senderLabel}</span>
              ${m.isLlm ? '<span class="badge badge-primary" style="font-size:10px;padding:0 5px;">大模型</span>' : ''}
            </div>
            <div class="${bubbleCls}">${m.text}</div>
            <div class="wx-msg-meta">
              <span class="tabular">${m.time || ''}</span>
              ${m.hasAudio ? `<button type="button" class="btn btn-sm" style="min-height:22px;padding:0 7px;font-size:11px;" data-toast-msg="正在播放该句通话录音">${I.play} 语音</button>` : ''}
              ${m.tag ? `<span class="badge badge-neutral" style="font-size:11px;padding:0 6px;">${m.tag}</span>` : ''}
            </div>
            ${m.llmMeta ? `<div class="wx-llm-meta">${m.llmMeta}</div>` : ''}
          </div>
        </div>
      `;
    };

    const statusBadge = (c) => {
      if (c.intention === 9) return '<span class="badge badge-danger" style="font-size:11px;">已挂机</span>';
      if (c.handover) return '<span class="badge badge-primary" style="font-size:11px;">人工接管</span>';
      if (c.monitoring) return '<span class="badge badge-success" style="font-size:11px;">监听中</span>';
      if (c.intention === 2) return `<span class="badge badge-success" style="font-size:11px;">已接通 · ${c.talkCount}轮</span>`;
      return '<span class="badge badge-warning" style="font-size:11px;">拨号中</span>';
    };

    const bodyHtml = ui.callingViewMode === 'lanes' ? `
      <div class="wx-lanes-grid">
        ${filteredCalls.filter(c => c.intention === 2).slice(0, 4).map(c => `
          <div class="card wx-lane-card">
            <div style="padding:10px 12px;border-bottom:1px solid var(--border);display:flex;justify-content:space-between;align-items:center;gap:6px;background:var(--surface-subtle);">
              <div style="min-width:0;">
                <div style="font-weight:700;font-size:13px;" class="truncate">${c.username} · <span class="tabular">${c.phone}</span></div>
                <div style="font-size:11px;color:var(--text-muted);" class="truncate">${c.taskName}</div>
              </div>
              ${statusBadge(c)}
            </div>
            <div style="flex:1;overflow-y:auto;padding:10px;display:flex;flex-direction:column;gap:8px;background:var(--bg);">
              ${c.chatList.filter(m => m.type !== 'divider').slice(-4).map(m => `
                <div style="align-self:${m.role === 'customer' ? 'flex-start' : 'flex-end'};max-width:86%;padding:7px 10px;border-radius:8px;font-size:12px;background:${m.role === 'customer' ? 'var(--surface)' : '#dcfce7'};color:${m.role === 'customer' ? 'var(--text)' : '#052e16'};border:1px solid ${m.role === 'customer' ? 'var(--border)' : '#86efac'};">
                  ${m.text}
                </div>
              `).join('')}
            </div>
            <div style="padding:8px 10px;border-top:1px solid var(--border);display:flex;justify-content:space-between;gap:6px;background:var(--surface);">
              <button type="button" class="btn btn-sm" data-lane-act="monitor" data-uuid="${c.uuid}">${I.volume} 监听</button>
              <button type="button" class="btn btn-sm btn-primary" data-lane-act="handover" data-uuid="${c.uuid}">接管</button>
              <button type="button" class="btn btn-sm btn-soft" data-lane-act="valid" data-uuid="${c.uuid}">有效</button>
            </div>
          </div>
        `).join('')}
      </div>
    ` : `
      <div class="wx-layout ${ui.callingMobileInChat ? 'mobile-in-chat' : ''}">
        <!-- 左侧仿微信实时通话会话列表 -->
        <aside class="wx-sidebar">
          <div class="wx-sidebar-head">
            <input id="calling-search-input" class="input" placeholder="搜索号码、客户或任务..." value="${ui.callingSearch}" />
          </div>
          <div class="wx-session-list">
            ${Object.keys(groups).map(tName => `
              <div class="wx-task-group-title truncate">${tName}</div>
              ${groups[tName].map(c => {
                const lastMsg = [...c.chatList].reverse().find(m => m.type !== 'divider');
                return `
                  <div class="wx-session-item ${activeCall && activeCall.uuid === c.uuid ? 'active' : ''}" data-pick-call="${c.uuid}">
                    <div class="wx-avatar customer">${c.username.charAt(0)}</div>
                    <div style="flex:1;min-width:0;display:flex;flex-direction:column;gap:4px;">
                      <div style="display:flex;align-items:center;justify-content:space-between;gap:6px;">
                        <strong style="font-size:13px;" class="truncate">${c.username} <span class="tabular" style="font-weight:500;color:var(--text-secondary);">${c.phone}</span></strong>
                        <span class="tabular" style="font-size:11px;color:var(--text-muted);flex-shrink:0;">${formatSec(c.durationSec)}</span>
                      </div>
                      <div style="font-size:12px;color:var(--text-muted);" class="truncate">${lastMsg ? lastMsg.text : '正在振铃等待接通...'}</div>
                      <div style="display:flex;align-items:center;gap:5px;flex-wrap:wrap;">
                        ${statusBadge(c)}
                        ${c.markedValid ? '<span class="badge badge-success" style="font-size:11px;">有效</span>' : ''}
                      </div>
                    </div>
                  </div>
                `;
              }).join('')}
            `).join('') || '<div style="padding:24px;text-align:center;color:var(--text-muted);font-size:13px;">无符合筛选条件的正在呼叫会话</div>'}
          </div>
        </aside>

        <!-- 右侧仿微信实时对话监看与接管主窗 -->
        ${activeCall ? `
          <section class="wx-chat-pane">
            <div class="wx-chat-head">
              <div style="display:flex;align-items:center;gap:10px;min-width:0;">
                ${isMobile ? `<button type="button" id="wx-mobile-back" class="btn btn-sm">${I.back} 会话</button>` : ''}
                <div style="min-width:0;">
                  <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
                    <strong style="font-size:15px;">${activeCall.username}</strong>
                    <span class="tabular" style="font-size:13px;color:var(--text-secondary);">${activeCall.phone}</span>
                    ${statusBadge(activeCall)}
                    ${activeCall.markedValid ? '<span class="badge badge-success">有效客户</span>' : ''}
                  </div>
                  <div style="font-size:12px;color:var(--text-muted);" class="truncate">${activeCall.companyName} · ${activeCall.scriptName}</div>
                </div>
              </div>
              <div style="display:flex;align-items:center;gap:8px;">
                <span class="tabular badge badge-neutral">通话时长 ${formatSec(activeCall.durationSec)}</span>
                ${activeCall.intention === 2 ? `<button type="button" id="sim-next-turn-btn" class="btn btn-sm btn-soft">${I.spark} 推进下一轮对话</button>` : ''}
              </div>
            </div>

            ${activeCall.handover ? `
              <div class="wx-status-strip handover">
                <span><span class="pulse-dot" style="display:inline-block;margin-right:6px;"></span>已切换为人工坐席接管（分机 ${ov.sipExt}），AI 已静音让出通话</span>
                <button type="button" id="resume-ai-btn" class="btn btn-sm">交还 AI 继续</button>
              </div>
            ` : activeCall.monitoring ? `
              <div class="wx-status-strip monitoring">
                <span><span class="pulse-dot" style="display:inline-block;margin-right:6px;"></span>当前正在被监听（SIP 分机 ${ov.sipExt} 单向静默监听中）</span>
                <button type="button" id="stop-monitor-btn" class="btn btn-sm">关闭监听</button>
              </div>
            ` : ''}

            <!-- 仿微信消息流（左侧客户回复，右侧 AI / 人工坐席回复） -->
            <div class="wx-messages-scroll" id="wx-messages-scroll">
              ${activeCall.chatList.map(renderBubble).join('')}
            </div>

            <!-- 底部操作区（严格对齐现网前端源码：描述备注+保存 + 监听/接管/有效/挂断） -->
            <div class="wx-bottom-panel">
              ${activeCall.handover && activeCall.intention === 2 ? `
                <div class="wx-remark-row">
                  <input id="wx-agent-reply-input" class="input" placeholder="输入人工坐席语音/快捷话术立即回复客户..." value="${ui.agentDraft}" />
                  <button type="button" id="wx-agent-send-btn" class="btn btn-primary btn-sm">发送人工回复</button>
                </div>
              ` : ''}

              <div class="wx-remark-row">
                <input id="wx-remark-input" class="input" placeholder="请输入客户描述备注..." value="${activeCall.remark || ''}" />
                <button type="button" id="wx-save-remark-btn" class="btn btn-sm btn-soft">保存备注</button>
              </div>

              <div class="wx-action-bar">
                <div class="wx-action-btns">
                  <button type="button" id="wx-act-monitor" class="btn btn-sm ${activeCall.monitoring ? 'btn-soft' : ''}" ${activeCall.intention !== 2 ? 'disabled' : ''}>
                    ${I.volume} ${activeCall.monitoring ? '取消监听' : '监听'}
                  </button>
                  <button type="button" id="wx-act-handover" class="btn btn-sm btn-primary" ${activeCall.intention !== 2 ? 'disabled' : ''}>
                    ${I.mic} ${activeCall.handover ? '已人工接管' : '接管'}
                  </button>
                  <button type="button" id="wx-act-valid" class="btn btn-sm ${activeCall.markedValid ? 'btn-soft' : ''}" style="${activeCall.markedValid ? 'color:var(--success);border-color:rgba(22,163,74,0.35);background:var(--success-soft);' : ''}">
                    ✓ ${activeCall.markedValid ? '已标有效' : '有效'}
                  </button>
                  <button type="button" id="wx-act-hangup" class="btn btn-sm btn-danger" ${activeCall.intention === 9 ? 'disabled' : ''}>
                    ${I.phone} 挂断
                  </button>
                </div>
                <span style="font-size:12px;color:var(--text-muted);" class="desktop-only">左侧为客户回复 · 右侧为 AI 回复</span>
              </div>
            </div>
          </section>
        ` : ''}
      </div>
    `;

    return `
      <div class="calling-shell">
        <div class="calling-kpi-bar">
          <div class="calling-kpi-metrics tabular">
            <span class="calling-metric-item">待拨打 <strong>${ov.waitCount}</strong></span>
            <span class="calling-metric-item">正在呼叫 <strong>${ov.callingCount}</strong></span>
            <span class="calling-metric-item">正在通话 <strong style="color:var(--success)">${D.activeCalls.filter(c => c.intention === 2).length}</strong></span>
            <span class="calling-metric-item">实时接通率 <strong>${ov.connectRate}%</strong></span>
            <span class="calling-metric-item desktop-only">AI 坐席 <strong>${ov.aiNum}</strong></span>
            <span class="calling-metric-item desktop-only">运行任务 <strong>${ov.taskNum}</strong></span>
            ${infoTip('数据与现网 /ai/calling/getcallingdata 对齐：底部提供描述备注保存，以及监听、接管、有效、挂断 4 项实时坐席干预动作（监听/接管前校验 SIP 分机在线状态）。')}
          </div>
          <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
            <button type="button" id="toggle-sip-status" class="btn btn-sm ${ov.sipOnline ? 'btn-soft' : 'btn-warning'}" title="切换 SIP 分机在线/离线以验证校验提示">
              ${ov.sipOnline ? 'SIP已上线 ' + ov.sipExt : 'SIP未上线'}
            </button>
            <select id="calling-round-filter" class="select" style="width:142px;padding:4px 8px;font-size:12px;">
              <option value="0" ${ui.callingFilterRounds === 0 ? 'selected' : ''}>默认所有轮次</option>
              <option value="1" ${ui.callingFilterRounds === 1 ? 'selected' : ''}>≥ 1 轮对话</option>
              <option value="2" ${ui.callingFilterRounds === 2 ? 'selected' : ''}>≥ 2 轮对话</option>
              <option value="3" ${ui.callingFilterRounds === 3 ? 'selected' : ''}>≥ 3 轮对话</option>
            </select>
            <div class="view-toggle desktop-only" style="width:136px;">
              <button type="button" data-calling-view="wechat" class="${ui.callingViewMode === 'wechat' ? 'active' : ''}">微信主窗</button>
              <button type="button" data-calling-view="lanes" class="${ui.callingViewMode === 'lanes' ? 'active' : ''}">4路同屏</button>
            </div>
          </div>
        </div>
        ${bodyHtml}
      </div>
    `;
  }

  /* ==================== 天盾拦截（/dialcenter/dayshieldmanage · 关键字拦截 + 声纹拦截） ==================== */
  function renderDayShieldPage() {
    const D = window.AICallData;
    const I = D.ICONS;
    const DS = D.dayShield;
    const enabledCatCount = DS.sysCategories.filter(c => c.enabled).length;

    const audioTarget = ui.vpAudioModalId ? DS.voiceprints.find(v => v.id === ui.vpAudioModalId) : null;
    const deleteTarget = ui.vpDeleteModalId ? DS.voiceprints.find(v => v.id === ui.vpDeleteModalId) : null;

    const filteredVp = DS.voiceprints.filter(v => {
      if (ui.vpAccountFilter && v.accountId !== ui.vpAccountFilter) return false;
      if (ui.vpSearch && !(v.id + v.phone + v.callUuid).toLowerCase().includes(ui.vpSearch.toLowerCase())) return false;
      return true;
    });

    const keywordBody = `
      <div style="display:flex;flex-direction:column;gap:14px;min-width:0;">
        <!-- 步骤 1：启用系统词库 -->
        <section class="card shield-step-card">
          <div class="shield-step-head">
            <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;">
              <span class="shield-step-num">1</span>
              <h2 style="font-size:15px;font-weight:700;">启用系统词库</h2>
              ${infoTip('勾选后，对应分类词库参与本账号全部话术通话检测，命中关键词后立即挂机。未勾选仍可展开查看词条，但不会拦截。')}
            </div>
            ${enabledCatCount > 0
              ? `<span class="badge badge-success tabular">已启用 ${enabledCatCount} 类系统词库</span>`
              : `<span class="badge badge-warning">未启用系统词库，仅检测专属关键词</span>`
            }
          </div>

          <div style="display:flex;flex-direction:column;gap:10px;">
            ${DS.sysCategories.map(cat => `
              <div class="shield-cat-card ${cat.enabled ? 'active' : ''}">
                <div class="shield-cat-head" data-shield-expand="${cat.id}">
                  <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;min-width:0;">
                    <input type="checkbox" data-shield-cat-toggle="${cat.id}" ${cat.enabled ? 'checked' : ''} style="width:16px;height:16px;cursor:pointer;" />
                    <strong style="font-size:14px;">${cat.name}</strong>
                    <span class="badge badge-neutral tabular">${cat.words.length} 个词</span>
                    <span class="badge ${cat.enabled ? 'badge-success' : 'badge-neutral'}">${cat.enabled ? '拦截中' : '未启用'}</span>
                    <span style="font-size:12px;color:var(--text-muted);" class="desktop-only">${cat.summary}</span>
                  </div>
                  <div style="display:flex;align-items:center;gap:8px;">
                    ${!cat.expanded ? `
                      <div class="desktop-only" style="display:flex;align-items:center;gap:5px;">
                        ${cat.words.slice(0, 3).map(w => `<span class="shield-word-chip" data-copy-word="${w}">${w}</span>`).join('')}
                        ${cat.words.length > 3 ? `<span style="font-size:12px;color:var(--text-muted);">还有 ${cat.words.length - 3} 个</span>` : ''}
                      </div>
                    ` : ''}
                    <button type="button" class="btn btn-sm btn-soft" data-shield-expand="${cat.id}">${cat.expanded ? '收起' : '查看'}</button>
                  </div>
                </div>

                ${cat.expanded ? `
                  <div class="shield-cat-body">
                    ${DS.superAdminView ? `
                      <div class="shield-admin-strip">
                        <span class="badge badge-warning">超管 · 全平台策略</span>
                        <label style="display:inline-flex;align-items:center;gap:6px;cursor:pointer;">
                          <input type="checkbox" data-cat-global-pool="${cat.id}" ${cat.joinGlobalPool ? 'checked' : ''} /> 命中后写入全局黑名单
                        </label>
                        <div style="display:inline-flex;align-items:center;gap:6px;">
                          <span>匹配有效天数</span>
                          <select class="select" style="width:116px;padding:3px 7px;font-size:12px;" data-cat-valid-days="${cat.id}">
                            ${DS.validDayOptions.map(opt => `<option value="${opt.value}" ${cat.matchValidDays === opt.value ? 'selected' : ''}>${opt.label}</option>`).join('')}
                          </select>
                        </div>
                      </div>
                    ` : ''}

                    ${cat.editing ? `
                      <textarea id="sys-cat-edit-${cat.id}" class="textarea" style="min-height:140px;">${cat.words.join(',')}</textarea>
                      <div style="display:flex;justify-content:flex-end;gap:8px;">
                        <button type="button" class="btn btn-sm" data-cat-edit-cancel="${cat.id}">取消</button>
                        <button type="button" class="btn btn-sm btn-primary" data-cat-edit-save="${cat.id}">保存并生效</button>
                      </div>
                    ` : `
                      <div style="display:flex;flex-wrap:wrap;gap:6px;">
                        ${cat.words.map(w => `<span class="shield-word-chip" data-copy-word="${w}" title="点击复制词条">${w}</span>`).join('')}
                      </div>
                      <div style="display:flex;align-items:center;justify-content:space-between;padding-top:6px;border-top:1px dashed var(--border);">
                        <button type="button" class="btn btn-sm" data-copy-all-cat="${cat.id}">复制全部 (${cat.words.length})</button>
                        ${DS.superAdminView ? `<button type="button" class="btn btn-sm btn-soft" data-cat-edit-open="${cat.id}">${I.edit} 编辑词库</button>` : ''}
                      </div>
                    `}
                  </div>
                ` : ''}
              </div>
            `).join('')}
          </div>
        </section>

        <!-- 步骤 2：本账号专属关键词 -->
        <section class="card shield-step-card">
          <div class="shield-step-head">
            <div style="display:flex;align-items:center;gap:8px;">
              <span class="shield-step-num">2</span>
              <h2 style="font-size:15px;font-weight:700;">本账号专属关键词</h2>
              ${infoTip('系统词库未命中时继续匹配本账号专属词，支持英文逗号分隔及正则表达式；命中后同样立即挂机，且不会写入全平台全局库。')}
              <span class="badge badge-neutral tabular">${DS.customWords.length} 个词</span>
            </div>
            ${!DS.customEditing ? `<button type="button" id="shield-custom-edit-btn" class="btn btn-sm btn-primary">${I.edit} 编辑</button>` : ''}
          </div>

          ${DS.customEditing ? `
            <textarea id="shield-custom-textarea" class="textarea" style="min-height:112px;" placeholder="多个关键词用英文逗号分隔，支持正则。例如：别再打了,不要再给我打电话">${DS.customWords.join(',')}</textarea>
            <div style="display:flex;justify-content:flex-end;gap:8px;">
              <button type="button" id="shield-custom-cancel" class="btn btn-sm">取消</button>
              <button type="button" id="shield-custom-save" class="btn btn-sm btn-primary">保存并生效</button>
            </div>
          ` : `
            ${DS.customWords.length ? `
              <div style="display:flex;flex-wrap:wrap;gap:6px;">
                ${DS.customWords.map(w => `<span class="shield-word-chip" data-copy-word="${w}" title="点击复制">${w}</span>`).join('')}
              </div>
            ` : `
              <div style="padding:18px;text-align:center;color:var(--text-muted);font-size:13px;background:var(--surface-subtle);border-radius:8px;border:1px dashed var(--border);">
                还没有专属关键词
              </div>
            `}
          `}
        </section>

        <!-- 步骤 3：命中后加入本账号黑名单 -->
        <section class="card shield-step-card">
          <div class="shield-step-head">
            <div style="display:flex;align-items:center;gap:8px;">
              <span class="shield-step-num">3</span>
              <h2 style="font-size:15px;font-weight:700;">命中后加入本账号黑名单</h2>
              ${infoTip('命中关键词时本次通话都会立即挂机；开启后同步将该号码写入本账号黑名单，有效期内不再拨打。')}
            </div>
            <span class="badge ${DS.joinBlacklist ? 'badge-success' : 'badge-neutral'}">${DS.joinBlacklist ? '已开启自动加黑' : '仅挂机不加黑'}</span>
          </div>

          <div style="display:flex;flex-wrap:wrap;align-items:center;gap:14px;">
            <label style="display:inline-flex;align-items:center;gap:8px;font-size:13px;font-weight:500;cursor:pointer;">
              <input type="checkbox" id="shield-join-black-chk" ${DS.joinBlacklist ? 'checked' : ''} style="width:16px;height:16px;" />
              命中后把号码加入本账号黑名单
            </label>
            <div style="display:inline-flex;align-items:center;gap:8px;">
              <span style="font-size:12px;color:var(--text-secondary);">有效期</span>
              <select id="shield-black-days-sel" class="select" style="width:130px;" ${DS.joinBlacklist ? '' : 'disabled'}>
                ${DS.validDayOptions.map(opt => `<option value="${opt.value}" ${DS.blacklistDays === opt.value ? 'selected' : ''}>${opt.label}</option>`).join('')}
              </select>
            </div>
          </div>
        </section>
      </div>
    `;

    const voiceprintBody = `
      <div style="display:flex;flex-direction:column;gap:14px;min-width:0;">
        <!-- 声纹拦截总开关 -->
        <section class="card" style="padding:16px 18px;display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:12px;">
          <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap;">
            <h2 style="font-size:15px;font-weight:700;">开启声纹拦截</h2>
            <span class="badge ${DS.voiceprintEnabled ? 'badge-success' : 'badge-neutral'}">${DS.voiceprintEnabled ? '拦截中' : '已关闭'}</span>
            ${infoTip('分析通话中对方音色，若匹配声纹库中已知的 AI 通话助理则立即挂断（需提前由人工对 AI 通话录音进行标注入库）。')}
          </div>
          <button type="button" id="vp-master-switch" class="el-switch ${DS.voiceprintEnabled ? 'on' : ''}" aria-label="开启声纹拦截"></button>
        </section>

        <!-- 筛选栏（超管视角开放生成账号+号码筛选） -->
        ${DS.superAdminView ? `
          <div class="filter-bar">
            <select id="vp-account-sel" class="select">
              <option value="">全部生成账号</option>
              ${DS.voiceprintAccounts.map(a => `<option value="${a.id}" ${ui.vpAccountFilter === a.id ? 'selected' : ''}>${a.label}</option>`).join('')}
            </select>
            <input id="vp-search-input" class="input" style="min-width:210px;" placeholder="编号或对方号码..." value="${ui.vpSearch}" />
            <button type="button" id="vp-query-btn" class="btn btn-primary btn-sm">查询</button>
          </div>
        ` : ''}

        <!-- 声纹库数据表 -->
        <div class="card table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>编号</th>
                <th>入库时间</th>
                ${DS.superAdminView ? '<th>生成账号</th><th>对方号码</th>' : ''}
                <th>通话编号</th>
                <th>录音段数</th>
                <th>命中次数</th>
                <th>最近命中</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              ${filteredVp.length ? filteredVp.map(v => `
                <tr>
                  <td class="tabular" style="font-weight:600;">${v.id}</td>
                  <td class="tabular" style="font-size:12px;white-space:nowrap;">${v.createTime.slice(5, 16)}</td>
                  ${DS.superAdminView ? `
                    <td><div style="font-weight:500;">${v.markUsername}</div><div style="font-size:11px;color:var(--text-muted);">${v.markRealName}</div></td>
                    <td class="tabular">${v.phone}</td>
                  ` : ''}
                  <td class="tabular" style="font-size:12px;color:var(--text-secondary);">${v.callUuid}</td>
                  <td><span class="badge badge-success tabular">${v.segmentCount} 段</span></td>
                  <td><span class="badge ${v.hitCount > 0 ? 'badge-warning' : 'badge-neutral'} tabular">${v.hitCount}</span></td>
                  <td class="tabular" style="font-size:12px;white-space:nowrap;color:var(--text-muted);">${v.lastHitTime ? v.lastHitTime.slice(5, 16) : '--'}</td>
                  <td style="white-space:nowrap;">
                    <div style="display:flex;gap:6px;">
                      <button type="button" class="btn btn-sm btn-soft" data-vp-play="${v.id}">${I.play} 试听</button>
                      ${v.canDelete ? `<button type="button" class="btn btn-sm btn-danger" data-vp-del="${v.id}">删除</button>` : ''}
                    </div>
                  </td>
                </tr>
              `).join('') : `
                <tr><td colspan="${DS.superAdminView ? 9 : 7}" style="text-align:center;padding:32px;color:var(--text-muted);">暂无声纹</td></tr>
              `}
            </tbody>
          </table>
        </div>
      </div>

      ${audioTarget ? `
        <div class="modal-backdrop" id="vp-audio-backdrop">
          <div class="modal-card" style="width:min(440px,100%);">
            <div class="drawer-head">
              <div style="display:flex;align-items:center;gap:8px;">
                <h3 style="font-size:15px;font-weight:700;">原始录音</h3>
                <span class="badge badge-neutral tabular">${audioTarget.phone} · ${audioTarget.segments.length} 段</span>
              </div>
              <button type="button" id="close-vp-audio" class="btn-icon">${I.close}</button>
            </div>
            <div class="drawer-body" style="gap:10px;">
              ${audioTarget.segments.map(seg => `
                <div class="form-section" style="padding:10px 12px;gap:6px;">
                  <div style="display:flex;align-items:center;justify-content:space-between;">
                    <strong style="font-size:13px;">第 ${seg.sortNo} 段</strong>
                    <span class="badge badge-neutral tabular">${seg.durationLabel}</span>
                  </div>
                  <div style="font-size:12px;color:var(--text-secondary);">${seg.text}</div>
                  <div>
                    <button type="button" class="btn btn-sm btn-soft" data-toast-msg="正在播放 ${audioTarget.id} 第 ${seg.sortNo} 段原始声纹录音">${I.play} 播放音频</button>
                  </div>
                </div>
              `).join('')}
            </div>
          </div>
        </div>
      ` : ''}

      ${deleteTarget ? `
        <div class="modal-backdrop" id="vp-del-backdrop">
          <div class="modal-card" style="width:min(400px,100%);">
            <div class="drawer-head">
              <h3 style="font-size:15px;font-weight:700;color:var(--danger);">删除声纹</h3>
              <button type="button" id="close-vp-del" class="btn-icon">${I.close}</button>
            </div>
            <div class="drawer-body" style="gap:8px;">
              <div style="font-size:14px;font-weight:600;">确认删除声纹 ${deleteTarget.id}？</div>
              <div style="font-size:13px;color:var(--danger);">删除后全系统不再使用这条声纹，且不可恢复。</div>
            </div>
            <div class="drawer-foot">
              <button type="button" id="cancel-vp-del" class="btn">取消</button>
              <button type="button" id="confirm-vp-del" class="btn btn-danger">确认删除</button>
            </div>
          </div>
        </div>
      ` : ''}
    `;

    return `
      <div class="page-container">
        <div class="page-header">
          <div class="page-title-row">
            <h1 class="page-title">天盾拦截</h1>
            ${infoTip('包含关键字拦截（系统词库 + 本账号专属词 + 自动加黑）与声纹拦截（识别已知 AI 助理音色并秒挂），全部设置对本账号所有话术生效。')}
          </div>
          <label style="display:inline-flex;align-items:center;gap:8px;font-size:12px;color:var(--text-secondary);cursor:pointer;">
            <span>视角：</span>
            <div class="view-toggle" style="width:146px;">
              <button type="button" data-shield-role="normal" class="${!DS.superAdminView ? 'active' : ''}">企业账号</button>
              <button type="button" data-shield-role="admin" class="${DS.superAdminView ? 'active' : ''}">超管视角</button>
            </div>
          </label>
        </div>

        <div class="shield-layout">
          <aside class="card shield-nav" role="navigation" aria-label="天盾拦截分类">
            <button type="button" class="shield-nav-item ${ui.shieldTab === 'keyword' ? 'active' : ''}" data-shield-tab="keyword">
              <span class="shield-nav-badge">词</span>
              <span>关键字拦截</span>
            </button>
            <button type="button" class="shield-nav-item ${ui.shieldTab === 'voiceprint' ? 'active' : ''}" data-shield-tab="voiceprint">
              <span class="shield-nav-badge">纹</span>
              <span>声纹拦截</span>
            </button>
          </aside>

          <div style="min-width:0;">
            ${ui.shieldTab === 'keyword' ? keywordBody : voiceprintBody}
          </div>
        </div>
      </div>
    `;
  }

  /* ==================== 语义标签（/bot/semantemelabel） ==================== */
  function renderSemanticLabels() {
    const D = window.AICallData;
    const I = D.ICONS;
    return `
      <div class="page-container">
        <div class="page-header">
          <div class="page-title-row">
            <h1 class="page-title">语义标签</h1>
            ${infoTip('全局生效、双向识别（同时扫描客户与机器人文本），命中后自动写入通话记录供呼出记录、CRM 和训练面板联动筛选。')}
          </div>
          <button type="button" id="open-sem-modal" class="btn btn-primary">${I.plus} 新增标签</button>
        </div>

        <div class="card table-wrap">
          <table class="data-table">
            <thead><tr><th>索引名称</th><th>关键字集合</th><th>近 7 日命中</th><th>更新时间</th><th>操作</th></tr></thead>
            <tbody>
              ${D.semanticLabels.map(l => `
                <tr>
                  <td style="font-weight:600;"><span class="badge badge-primary">${l.name}</span></td>
                  <td style="max-width:380px;">${l.keys}</td>
                  <td class="tabular">${l.hits}</td>
                  <td class="tabular" style="color:var(--text-muted);">${l.updatedAt}</td>
                  <td><button type="button" class="btn btn-sm btn-danger" data-del-sem="${l.id}">删除</button></td>
                </tr>
              `).join('')}
            </tbody>
          </table>
        </div>
      </div>

      ${ui.semanticModalOpen ? `
        <div class="modal-backdrop">
          <div class="modal-card">
            <div class="drawer-head">
              <h3 style="font-size:15px;font-weight:700;">新建语义标签</h3>
              <button type="button" id="close-sem-modal" class="btn-icon">${I.close}</button>
            </div>
            <div class="drawer-body" style="gap:12px;">
              <div><label class="field-label"><span class="req">*</span>索引名称</label><input id="sem-name" class="input" placeholder="例如：明确预约意向" /></div>
              <div><label class="field-label"><span class="req">*</span>关键字集合（英文逗号分隔）</label><textarea id="sem-keys" class="textarea" placeholder="明天来,约一下,发定位"></textarea></div>
            </div>
            <div class="drawer-foot">
              <button type="button" id="cancel-sem-modal" class="btn">取消</button>
              <button type="button" id="save-sem-modal" class="btn btn-primary">确定</button>
            </div>
          </div>
        </div>
      ` : ''}
    `;
  }

  /* ==================== 其余 14 个完整业务路由页面 ==================== */
  function renderSimpleModulePage(route) {
    const D = window.AICallData;
    const I = D.ICONS;

    if (route === '/dialcenter/multtask') {
      return `
        <div class="page-container">
          <div class="page-header">
            <div class="page-title-row"><h1 class="page-title">多任务呼叫</h1>${infoTip('支持按时段、线路并发配额与重试策略并行调度多个外呼队列。')}</div>
            <button type="button" class="btn btn-primary" data-toast-msg="已新建外呼任务并进入待启动队列">${I.plus} 新建外呼任务</button>
          </div>
          <div class="card table-wrap">
            <table class="data-table">
              <thead><tr><th>任务ID / 名称</th><th>话术方案</th><th>线路</th><th>并发</th><th>进度</th><th>接通 / A-B意向</th><th>状态</th><th>操作</th></tr></thead>
              <tbody>
                ${D.tasks.map((t, i) => `
                  <tr>
                    <td><div style="font-weight:600;">${t.name}</div><div class="tabular" style="font-size:12px;color:var(--text-muted);">${t.id}</div></td>
                    <td><button type="button" style="color:var(--primary);" data-open-script="3815">${t.script}</button></td>
                    <td>${t.line}</td>
                    <td class="tabular">${t.concurrency}</td>
                    <td class="tabular">${t.done} / ${t.total}</td>
                    <td class="tabular">${t.connected} / <strong style="color:var(--success)">${t.intentAB}</strong></td>
                    <td>${t.status === 'running' ? '<span class="badge badge-success">运行中</span>' : '<span class="badge badge-warning">已暂停</span>'}</td>
                    <td><button type="button" class="btn btn-sm" data-toggle-task="${i}">${t.status === 'running' ? '暂停' : '启动'}</button></td>
                  </tr>
                `).join('')}
              </tbody>
            </table>
          </div>
        </div>
      `;
    }

    if (route === '/dialcenter/callout' || route === '/crm/dialrecord') {
      const inspect = ui.inspectCallId ? D.callRecords.find(c => c.id === ui.inspectCallId) : null;
      return `
        <div class="page-container">
          <div class="page-header">
            <div class="page-title-row"><h1 class="page-title">${route === '/crm/dialrecord' ? '客户通话记录' : '呼出记录'}</h1>${infoTip('点击任意记录的“详情”可回听全程录音、查看人机转录文本与语义标签命中情况。')}</div>
            <button type="button" class="btn" data-toast-msg="已导出当前筛选条件下的通话明细报表">${I.download} 导出记录</button>
          </div>
          <div class="card table-wrap">
            <table class="data-table">
              <thead><tr><th>号码 / 客户</th><th>话术名称</th><th>时长/轮次</th><th>意向等级</th><th>语义标签</th><th>状态</th><th>时间</th><th>操作</th></tr></thead>
              <tbody>
                ${D.callRecords.map(c => `
                  <tr>
                    <td><div class="tabular" style="font-weight:600;">${c.phone}</div><div style="font-size:12px;color:var(--text-muted);">${c.customer} · ${c.id}</div></td>
                    <td style="max-width:170px;" class="truncate" title="${c.script}">${c.script}</td>
                    <td class="tabular" style="white-space:nowrap;">${c.duration} · ${c.rounds}轮</td>
                    <td>${gradeBadge(c.grade)}</td>
                    <td>${c.tags.map(t => `<span class="badge badge-primary" style="margin-right:4px;">${t}</span>`).join('') || '—'}</td>
                    <td><span class="badge ${c.status === '已接通' ? 'badge-success' : 'badge-danger'}">${c.status}</span></td>
                    <td class="tabular" style="font-size:12px;white-space:nowrap;">${c.time.slice(5, 16)}</td>
                    <td style="white-space:nowrap;"><button type="button" class="btn btn-sm btn-soft" data-inspect-call="${c.id}">详情</button></td>
                  </tr>
                `).join('')}
              </tbody>
            </table>
          </div>
        </div>
        ${inspect ? `
          <div class="overlay-backdrop" id="call-drawer-backdrop">
            <div class="drawer-panel">
              <div class="drawer-head">
                <div><h3 style="font-size:15px;font-weight:700;">通话详情 · ${inspect.phone}</h3><div style="font-size:12px;color:var(--text-muted);">${inspect.script}</div></div>
                <button type="button" id="close-call-drawer" class="btn-icon">${I.close}</button>
              </div>
              <div class="drawer-body">
                <div style="display:flex;align-items:center;justify-content:space-between;padding:10px 12px;border-radius:8px;background:var(--surface-subtle);border:1px solid var(--border);">
                  <button type="button" class="btn btn-sm btn-primary" data-toast-msg="正在播放全程双轨通话录音">${I.play} 播放录音 (${inspect.duration})</button>
                  ${gradeBadge(inspect.grade)}
                </div>
                <div style="display:flex;flex-direction:column;gap:8px;">
                  ${inspect.transcript.length ? inspect.transcript.map(t => `
                    <div class="chat-bubble ${t.role}">${t.text}</div>
                  `).join('') : '<div style="color:var(--text-muted);font-size:13px;">本次呼叫未接通，无对话转录内容。</div>'}
                </div>
              </div>
            </div>
          </div>
        ` : ''}
      `;
    }

    if (route === '/crm/mycustomer') {
      return `
        <div class="page-container">
          <div class="page-header">
            <div class="page-title-row"><h1 class="page-title">我的客户</h1>${infoTip('展示由 AI 外呼自动转化分配或手动认领的意向客户，支持快捷跟进与标签筛选。')}</div>
            <button type="button" class="btn btn-primary" data-toast-msg="已新建客户跟进档案">${I.plus} 新增客户</button>
          </div>
          <div class="card table-wrap">
            <table class="data-table">
              <thead><tr><th>客户姓名</th><th>联系方式</th><th>意向等级</th><th>来源话术</th><th>标签</th><th>下次跟进</th><th>状态</th><th>操作</th></tr></thead>
              <tbody>
                ${D.customers.map(c => `
                  <tr>
                    <td style="font-weight:600;">${c.name}</td>
                    <td class="tabular">${c.phone}</td>
                    <td>${gradeBadge(c.grade)}</td>
                    <td>${c.source}</td>
                    <td>${c.tags.map(t => `<span class="badge badge-neutral" style="margin-right:4px;">${t}</span>`).join('')}</td>
                    <td class="tabular">${c.nextFollow}</td>
                    <td><span class="badge badge-primary">${c.status}</span></td>
                    <td><button type="button" class="btn btn-sm btn-soft" data-toast-msg="已记录跟进状态并同步回访日程">写跟进</button></td>
                  </tr>
                `).join('')}
              </tbody>
            </table>
          </div>
        </div>
      `;
    }

    if (route === '/crm/sea') {
      return `
        <div class="page-container">
          <div class="page-header">
            <div class="page-title-row"><h1 class="page-title">客户公海</h1>${infoTip('超时未跟进或 AI 外呼新产出的高意向客户自动入池，顾问可一键领取至“我的客户”。')}</div>
          </div>
          <div class="card table-wrap">
            <table class="data-table">
              <thead><tr><th>客户姓名</th><th>联系方式</th><th>意向等级</th><th>来源话术</th><th>入池原因</th><th>外呼时间</th><th>操作</th></tr></thead>
              <tbody>
                ${D.seaCustomers.map((c, idx) => `
                  <tr>
                    <td style="font-weight:600;">${c.name}</td>
                    <td class="tabular">${c.phone}</td>
                    <td>${gradeBadge(c.grade)}</td>
                    <td>${c.source}</td>
                    <td><span class="badge badge-warning">${c.reason}</span></td>
                    <td class="tabular">${c.callTime}</td>
                    <td><button type="button" class="btn btn-sm btn-primary" data-claim-sea="${idx}">领取客户</button></td>
                  </tr>
                `).join('')}
              </tbody>
            </table>
          </div>
        </div>
      `;
    }

    // 其余标准管理页（名单数据、呼入接待、天盾拦截、通话黑名单、通话统计、财务状况、消费报表、对接与推送、日志分析、工作提醒）
    const metaMap = {
      '/masscall/calllist': {
        title: '名单数据', tip: '集中管理待呼叫号码批次，支持 Excel/CSV 去重导入并一键绑定多任务呼叫。', action: '导入名单批次',
        headers: ['批次名称', '导入总数', '有效号码', '去重拦截', '绑定任务', '创建时间'],
        rows: [
          ['华东高三春季家长名单_1214', '2,520', '2,400', '120', '华东高三春季升学邀约', '2026-12-14 08:40'],
          ['长三角小微企服名录_1213', '1,580', '1,500', '80', '长三角小微企服年报外呼', '2026-12-13 14:15'],
          ['职业考证续报名单_1211', '812', '800', '12', '职业考证老学员续报提醒', '2026-12-11 09:30']
        ]
      },
      '/dialcenter/callin': {
        title: '呼入接待', tip: '配置 400/固话呼入接入号码与自动应答话术路由，支持工作时段分流至人工坐席。', action: '新增呼入路由',
        headers: ['接入号码', '接待话术', '工作时段策略', '溢出转人工班组', '今日呼入', '状态'],
        rows: [
          ['0571-88902410', 'XYT86100-本科招生-成熟', '08:30-21:00 AI首接', '本科资深顾问组', '64', '已启用'],
          ['400-820-6192', 'QY204-财税代理记账-高频版', '全天 24 小时 AI 接待', '企服咨询班组', '39', '已启用']
        ]
      },
      '/dialcenter/dayshieldmanage': {
        title: '天盾拦截', tip: '自动拦截高投诉风险号、空停机号与高频防骚扰号段，保护外呼线路健康度。', action: '更新拦截规则',
        headers: ['拦截策略', '风险等级', '今日拦截量', '拦截率', '状态'],
        rows: [
          ['高频投诉风险号库', '高风险', '142', '4.6%', '已开启'],
          ['运营商空号/关停机预筛', '中风险', '218', '7.1%', '已开启'],
          ['同号码 7 天内防重复触达', '常规保护', '96', '3.1%', '已开启']
        ]
      },
      '/dialcenter/callblackmanage': {
        title: '通话黑名单', tip: '加入黑名单的号码在全平台外呼任务中永久禁止呼叫；支持知识库命中投诉词自动加黑。', action: '添加黑名单',
        headers: ['号码', '加黑来源', '触发原因', '添加时间'],
        rows: [
          ['136****1184', '知识库自动加黑', '命中风控退订词', '2026-12-14 14:02'],
          ['158****7720', '人工录入', '客户要求免打扰', '2026-12-12 17:45']
        ]
      },
      '/statistic/mobilestatistic': {
        title: '通话统计', tip: '按日期、话术、线路维度统计外呼量、接通率、平均通话时长与意向转化漏斗。', action: '导出统计报表',
        headers: ['统计日期', '外呼总量', '接通量', '接通率', '平均时长', 'A/B 类意向'],
        rows: [
          ['2026-12-14', '3,044', '1,706', '56.0%', '48秒', '311'],
          ['2026-12-13', '2,890', '1,589', '55.0%', '46秒', '284'],
          ['2026-12-12', '2,615', '1,412', '54.0%', '44秒', '249']
        ]
      },
      '/statistic/financialOverview': {
        title: '财务状况', tip: '查看账户可用余额、并发坐席到期时间与本月通讯及大模型消耗概况。', action: '在线充值',
        headers: ['资源项目', '当前规格 / 余额', '本月消耗', '到期时间', '状态'],
        rows: [
          ['企业主账户余额', '¥ 12,480.50', '¥ 3,620.40', '长期有效', '正常'],
          ['AI 语音并发坐席', '40 路专业版', '峰值 28 路', '2027-06-30', '服务中'],
          ['大模型对话资源包', '剩余 184 万 Token', '已用 16 万', '2027-03-31', '充足']
        ]
      },
      '/statistic/expensereport': {
        title: '消费报表', tip: '按日/月拆分通信线路费、ASR/TTS 调用费与大模型推理账单明细。', action: '下载对账单',
        headers: ['账期', '通信线路费', 'ASR/TTS 语音费', '大模型调用费', '日合计'],
        rows: [
          ['2026-12-14', '¥ 248.60', '¥ 62.40', '¥ 18.90', '¥ 329.90'],
          ['2026-12-13', '¥ 231.20', '¥ 58.10', '¥ 15.20', '¥ 304.50'],
          ['2026-12-12', '¥ 210.80', '¥ 51.00', '¥ 12.60', '¥ 274.40']
        ]
      },
      '/set/apiandpush': {
        title: '对接与推送', tip: '配置通话结束 Webhook 回调、CRM 意向推送地址与 OpenAPI 鉴权密钥。', action: '新增推送配置',
        headers: ['推送名称', '回调地址', '触发事件', '最近状态'],
        rows: [
          ['企业微信意向通知', 'https://crm.xinyuantong.cn/hooks/ai-intent', '命中 A/B 类意向', '200 正常'],
          ['通话记录归档同步', 'https://crm.xinyuantong.cn/hooks/call-log', '通话挂机完成', '200 正常']
        ]
      },
      '/communicate/logsmanage': {
        title: '日志分析', tip: '记录话术重载发布、节点修改、任务启停及接口调用审计日志。', action: '导出审计日志',
        headers: ['操作时间', '操作人', '模块', '动作摘要', '结果'],
        rows: [
          ['2026-12-14 14:22:11', '张顾问', 'BOT管理', '重载话术 XYT86100-本科招生-成熟', '成功'],
          ['2026-12-14 11:05:40', '张顾问', '多任务呼叫', '启动任务 华东高三春季升学邀约', '成功'],
          ['2026-12-13 18:05:19', '李顾问', '话术配置', '更新知识库条目 学费多少钱', '成功']
        ]
      },
      '/crm/workremain': {
        title: '工作提醒', tip: '汇总待回访意向客户日程与超时未跟进预警，支持一键标记完成。', action: '新建提醒',
        headers: ['提醒时间', '关联客户', '意向等级', '提醒事项', '状态'],
        rows: [
          ['2026-12-14 19:30', '吴志强 (139****5520)', 'A类(较强)', '发送一般纳税人报价方案并回电确认', '待处理'],
          ['2026-12-15 10:00', '周建国 (138****6421)', 'A类(较强)', '确认企业微信好友通过并发放志愿指南', '待处理'],
          ['2026-12-15 14:30', '林雅雯 (159****3108)', 'B类(一般)', '跟进高二选科评估资料反馈', '待处理']
        ]
      }
    };

    const m = metaMap[route] || metaMap['/masscall/calllist'];
    return `
      <div class="page-container">
        <div class="page-header">
          <div class="page-title-row"><h1 class="page-title">${m.title}</h1>${infoTip(m.tip)}</div>
          <button type="button" class="btn btn-primary" data-toast-msg="已执行「${m.action}」">${I.plus} ${m.action}</button>
        </div>
        <div class="card table-wrap">
          <table class="data-table">
            <thead><tr>${m.headers.map(h => `<th>${h}</th>`).join('')}</tr></thead>
            <tbody>
              ${m.rows.map(r => `<tr>${r.map((cell, ci) => `<td class="${ci > 0 ? 'tabular' : ''}" style="${ci === 0 ? 'font-weight:600;' : ''}">${cell}</td>`).join('')}</tr>`).join('')}
            </tbody>
          </table>
        </div>
      </div>
    `;
  }

  /* ==================== 训练仿真引擎逻辑 ==================== */
  function startTrain(mode) {
    const rootNode = window.AICallData.flows[10][0].nodes[0];
    ui.trainRunning = true;
    ui.trainMode = mode;
    ui.trainNodeId = rootNode.id;
    ui.trainHitNode = rootNode.name;
    ui.trainGrade = 'C类(很少)';
    ui.trainSemanticTags = [];
    ui.trainScriptTags = [rootNode.tag || '开场触达'];
    ui.trainRounds = 1;
    ui.trainDuration = 8;
    ui.trainAnalysis = '';
    ui.trainMessages = [{ role: 'bot', nodeName: rootNode.name, text: rootNode.aiword }];
    if (mode === 'llm') {
      ui.trainMessages.push({ role: 'user', text: '孩子今年高三，你们志愿指南免费吗？' });
      processTrainReply('孩子今年高三，你们志愿指南免费吗？', true);
    }
  }

  function processTrainReply(text, skipPushUser) {
    const D = window.AICallData;
    if (!ui.trainRunning) startTrain('text');
    if (!skipPushUser) ui.trainMessages.push({ role: 'user', text });
    ui.trainRounds += 1;
    ui.trainDuration += 11;

    // 双向扫描语义标签
    D.semanticLabels.forEach(lbl => {
      const hit = lbl.keys.split(',').some(k => k.trim() && text.includes(k.trim()));
      if (hit && !ui.trainSemanticTags.includes(lbl.name)) ui.trainSemanticTags.push(lbl.name);
    });

    // 优先匹配知识库
    const kbHit = D.kbItems.find(k => k.keys.split(',').some(kw => kw.trim() && text.includes(kw.trim())));
    if (kbHit) {
      ui.trainHitNode = '知识库 · ' + kbHit.title;
      if (kbHit.setGrade) ui.trainGrade = kbHit.grade;
      if (kbHit.tag && !ui.trainScriptTags.includes(kbHit.tag)) ui.trainScriptTags.push(kbHit.tag);
      ui.trainMessages.push({ role: 'bot', nodeName: ui.trainHitNode, text: kbHit.voices[0].text });
      ui.trainAnalysis = '客户主动询问业务核心问题「' + kbHit.title + '」，意向度显著提升，建议立即推送企业微信好友申请。';
      return;
    }

    // 匹配当前主流程节点分支
    const mainNodes = D.flows[10].flatMap(f => f.nodes);
    const cur = mainNodes.find(n => n.id === ui.trainNodeId) || mainNodes[0];
    let matchedBranch = null;
    if (cur && cur.branches) {
      matchedBranch = cur.branches.find(b => b.checked && b.sysName !== 'SYS_UNKNOW' && b.keys.split(',').some(k => k.trim() && text.includes(k.trim())));
      if (!matchedBranch) matchedBranch = cur.branches.find(b => b.sysName === 'SYS_UNKNOW');
    }
    const nextNode = matchedBranch && matchedBranch.targetNodeId ? mainNodes.find(n => n.id === matchedBranch.targetNodeId) : null;
    if (nextNode) {
      ui.trainNodeId = nextNode.id;
      ui.trainHitNode = nextNode.name + '（命中：' + matchedBranch.title + '）';
      if (nextNode.setGrade) ui.trainGrade = nextNode.grade;
      if (nextNode.tag && !ui.trainScriptTags.includes(nextNode.tag)) ui.trainScriptTags.push(nextNode.tag);
      ui.trainMessages.push({ role: 'bot', nodeName: nextNode.name, text: nextNode.aiword });
      if (ui.trainRounds >= 2) {
        ui.trainAnalysis = `综合 ${ui.trainRounds} 轮对话与分支命中情况，判定客户意向为「${ui.trainGrade}」，下一步建议：${nextNode.jumpTargetFlowName === '结束失败' ? '归档低意向池' : '顾问 5 分钟内加微跟进'}。`;
      }
    } else {
      ui.trainMessages.push({ role: 'bot', nodeName: '大模型兜底回复', text: '明白您的情况，这边先把最新升学资料发到您微信上，您方便的时候看一眼就行。' });
    }
  }

  return {
    ui,
    renderLogin,
    renderDashboard,
    renderBotManagement,
    renderWorkbench,
    renderCallingPage,
    renderDayShieldPage,
    renderSemanticLabels,
    renderSimpleModulePage,
    startTrain,
    processTrainReply
  };
})();
