/* 智能语音服务平台 · 主壳层路由与全局交互调度 */
(function () {
  const D = window.AICallData;
  const P = window.AICallPages;
  const F = window.AICallFlowEditor;

  const app = {
    auth: true, // true=已登录 | false=未登录
    viewState: 'normal', // normal | empty | loading | error
    theme: 'light',
    device: 'pc', // pc | mobile
    topModule: 'workbench', // workbench | crm
    route: '/bot/botview', // 默认停留在核心页面 BOT管理，支持 URL Hash 直达任意路由与话术配置
    sidebarCollapsed: false,
    mobileDrawerOpen: false
  };

  function parseHash() {
    const raw = window.location.hash.replace(/^#/, '');
    if (!raw) return;
    const [path, query] = raw.split('?');
    if (path === '/login') {
      app.auth = false;
      return;
    }
    if (path) {
      app.route = path;
      if (path.startsWith('/crm/')) app.topModule = 'crm';
      else app.topModule = 'workbench';
    }
    if (query) {
      const params = new URLSearchParams(query);
      if (params.has('openWordsId')) {
        P.ui.openScriptId = Number(params.get('openWordsId')) || 3815;
        P.ui.botViewMode = 'card';
      } else {
        P.ui.openScriptId = null;
      }
      if (params.has('tab')) P.ui.wbTab = params.get('tab');
      if (params.has('view')) P.ui.botViewMode = params.get('view');
    } else {
      P.ui.openScriptId = null;
    }
  }

  function syncHash() {
    if (!app.auth) {
      history.replaceState(null, '', '#/login');
      return;
    }
    let h = '#' + app.route;
    if (app.route === '/bot/botview' && P.ui.openScriptId && P.ui.botViewMode !== 'split') {
      h += `?openWordsId=${P.ui.openScriptId}&tab=${P.ui.wbTab}`;
    } else if (app.route === '/bot/botview' && P.ui.botViewMode === 'split') {
      h += '?view=split';
    }
    history.replaceState(null, '', h);
  }

  function showToast(msg) {
    const root = document.getElementById('toast-root');
    if (!root) return;
    const el = document.createElement('div');
    el.className = 'toast';
    el.innerHTML = `<span style="width:7px;height:7px;border-radius:50%;background:var(--primary);display:inline-block;"></span><span>${msg}</span>`;
    root.appendChild(el);
    setTimeout(() => el.remove(), 2600);
  }

  function markNeedsReload() {
    const id = P.ui.openScriptId || D.scripts[0].id;
    const s = D.scripts.find(x => x.id === id);
    if (s) s.needsReload = true;
  }

  function renderStatePlaceholder() {
    if (app.viewState === 'loading') {
      return `
        <div class="page-container">
          <div class="card" style="padding:20px;display:flex;flex-direction:column;gap:14px;">
            <div class="skeleton-block" style="width:28%;height:22px;"></div>
            <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:12px;">
              <div class="skeleton-block" style="height:82px;"></div>
              <div class="skeleton-block" style="height:82px;"></div>
              <div class="skeleton-block" style="height:82px;"></div>
              <div class="skeleton-block" style="height:82px;"></div>
            </div>
            <div class="skeleton-block" style="height:260px;"></div>
          </div>
        </div>
      `;
    }
    if (app.viewState === 'empty') {
      return `
        <div class="state-panel">
          <div style="width:52px;height:52px;border-radius:14px;background:var(--surface);border:1px solid var(--border);display:flex;align-items:center;justify-content:center;color:var(--text-muted);">
            ${D.ICONS.folder}
          </div>
          <div style="font-size:16px;font-weight:700;">当前暂无相关数据</div>
          <div style="display:flex;gap:8px;">
            <button type="button" id="recover-normal-btn" class="btn btn-primary">新建或加载数据</button>
          </div>
        </div>
      `;
    }
    if (app.viewState === 'error') {
      return `
        <div class="state-panel">
          <div style="width:52px;height:52px;border-radius:14px;background:var(--danger-soft);color:var(--danger);display:flex;align-items:center;justify-content:center;font-weight:800;font-size:20px;">!</div>
          <div style="font-size:16px;font-weight:700;color:var(--danger);">接口服务响应超时（HTTP 504）</div>
          <div style="font-size:13px;color:var(--text-secondary);max-width:360px;">未能同步云端话术与线路状态，请检查网络连接后重试。</div>
          <button type="button" id="recover-normal-btn" class="btn btn-primary">重新加载</button>
        </div>
      `;
    }
    return '';
  }

  function renderMainPage() {
    if (app.viewState !== 'normal') return renderStatePlaceholder();
    if (app.route === '/mymain/main') return P.renderDashboard();
    if (app.route === '/call/calling') return P.renderCallingPage();
    if (app.route === '/dialcenter/dayshieldmanage') return P.renderDayShieldPage();
    if (app.route === '/bot/botview') {
      if (P.ui.openScriptId && P.ui.botViewMode !== 'split') {
        return P.renderWorkbench(P.ui.openScriptId, false);
      }
      return P.renderBotManagement();
    }
    if (app.route === '/bot/semantemelabel') return P.renderSemanticLabels();
    return P.renderSimpleModulePage(app.route);
  }

  function renderShell() {
    const I = D.ICONS;
    const mod = D.NAV_MODULES[app.topModule];
    const navHtml = mod.groups.map(g => `
      <div class="nav-group-label">${g.label}</div>
      ${g.items.map(item => `
        <button type="button" class="nav-item ${app.route === item.id ? 'active' : ''}" data-nav="${item.id}" title="${item.title}">
          <span style="display:inline-flex;flex-shrink:0;">${I[item.icon] || I.file}</span>
          <span class="nav-text truncate" style="flex:1;">${item.title}</span>
          ${item.badge ? `<span class="nav-badge badge badge-neutral tabular" style="font-size:11px;padding:0 6px;">${item.badge}</span>` : ''}
        </button>
      `).join('')}
    `).join('');

    return `
      <!-- 顶部栏 -->
      <header class="topbar">
        <div class="topbar-left">
          <button type="button" id="mobile-menu-toggle" class="btn-icon mobile-menu-btn" aria-label="展开导航菜单">${I.menu}</button>
          <div class="brand" style="cursor:pointer;" data-nav="/mymain/main">
            <span class="brand-logo">AI</span>
            <span class="truncate">智能语音企业平台</span>
          </div>
          <div class="top-modules desktop-only">
            <button type="button" class="top-mod-btn ${app.topModule === 'workbench' ? 'active' : ''}" data-top-mod="workbench">AI工作台</button>
            <button type="button" class="top-mod-btn ${app.topModule === 'crm' ? 'active' : ''}" data-top-mod="crm">客户中心</button>
          </div>
          <button type="button" class="calling-pill desktop-only" data-nav="/call/calling">
            <span class="pulse-dot"></span>
            <span class="tabular">正在呼叫 ${D.activeCalls.filter(c => c.intention === 2).length}</span>
          </button>
        </div>

        <div class="topbar-right">
          <button type="button" class="btn-icon desktop-only" data-nav="/crm/workremain" title="工作提醒">${I.bell}</button>
          <button type="button" class="btn-icon desktop-only" id="topbar-theme-btn" title="切换深浅主题">${app.theme === 'dark' ? '☀' : '☾'}</button>
          <button type="button" class="avatar-btn" id="user-logout-btn" title="点击切换至未登录页">
            <span class="avatar-circle">张</span>
            <span class="desktop-only">张顾问</span>
          </button>
        </div>
      </header>

      <!-- 主体壳 -->
      <div class="shell-body">
        ${app.mobileDrawerOpen ? '<div class="overlay-backdrop" id="mobile-nav-backdrop" style="z-index:50;justify-content:flex-start;"></div>' : ''}
        <aside class="sidebar ${app.sidebarCollapsed ? 'collapsed' : ''} ${app.mobileDrawerOpen ? 'mobile-open' : ''}">
          <div class="sidebar-scroll">
            <div class="view-toggle" style="margin-bottom:6px;display:${app.mobileDrawerOpen ? 'grid' : 'none'};">
              <button type="button" class="${app.topModule === 'workbench' ? 'active' : ''}" data-top-mod="workbench">AI工作台</button>
              <button type="button" class="${app.topModule === 'crm' ? 'active' : ''}" data-top-mod="crm">客户中心</button>
            </div>
            ${navHtml}
          </div>
          <div class="sidebar-footer desktop-only">
            <button type="button" id="sidebar-collapse-btn" class="btn-icon" title="${app.sidebarCollapsed ? '展开侧栏' : '收起侧栏'}">${I.collapse}</button>
          </div>
        </aside>

        <main class="main-viewport" id="main-viewport">
          ${renderMainPage()}
        </main>
      </div>

      <!-- 移动端底部主导航（安全区适配 + 触控热区 >=44px） -->
      <nav class="mobile-bottom-nav" aria-label="移动端主导航">
        <button type="button" class="mobile-bottom-btn ${app.route === '/mymain/main' ? 'active' : ''}" data-nav="/mymain/main">
          ${I.home}<span>主页</span>
        </button>
        <button type="button" class="mobile-bottom-btn ${app.route.startsWith('/dialcenter') ? 'active' : ''}" data-nav="/dialcenter/multtask">
          ${I.phone}<span>呼叫</span>
        </button>
        <button type="button" class="mobile-bottom-btn ${app.route.startsWith('/bot') ? 'active' : ''}" data-nav="/bot/botview">
          ${I.bot}<span>BOT话术</span>
        </button>
        <button type="button" class="mobile-bottom-btn ${app.route.startsWith('/crm') ? 'active' : ''}" data-nav="/crm/mycustomer">
          ${I.users}<span>客户</span>
        </button>
      </nav>
    `;
  }

  function render() {
    document.documentElement.setAttribute('data-theme', app.theme);
    document.body.classList.toggle('mobile-sim', app.device === 'mobile');
    syncDockUi();
    syncHash();

    const root = document.getElementById('app-root');
    root.innerHTML = app.auth ? renderShell() : P.renderLogin();
    bindAllEvents();
  }

  function bindAllEvents() {
    // 登录页事件
    if (!app.auth) {
      document.getElementById('switch-login-mode')?.addEventListener('click', () => {
        P.ui.loginMode = P.ui.loginMode === 'password' ? 'qr' : 'password';
        render();
      });
      document.getElementById('do-login-btn')?.addEventListener('click', () => {
        app.auth = true;
        showToast('登录成功，欢迎回到智能语音企业平台');
        render();
      });
      return;
    }

    // 通用恢复正常状态按钮
    document.getElementById('recover-normal-btn')?.addEventListener('click', () => {
      app.viewState = 'normal';
      render();
    });

    // 全局 Toast 快捷属性
    document.querySelectorAll('[data-toast-msg]').forEach(btn => {
      btn.addEventListener('click', e => {
        e.stopPropagation();
        showToast(btn.dataset.toastMsg);
      });
    });

    // 导航与模块切换
    document.querySelectorAll('[data-top-mod]').forEach(btn => {
      btn.addEventListener('click', () => {
        app.topModule = btn.dataset.topMod;
        app.route = app.topModule === 'crm' ? '/crm/mycustomer' : '/bot/botview';
        P.ui.openScriptId = null;
        render();
      });
    });

    document.querySelectorAll('[data-nav]').forEach(btn => {
      btn.addEventListener('click', () => {
        const target = btn.dataset.nav;
        app.route = target;
        app.topModule = target.startsWith('/crm/') ? 'crm' : 'workbench';
        P.ui.openScriptId = null;
        app.mobileDrawerOpen = false;
        render();
      });
    });

    document.getElementById('sidebar-collapse-btn')?.addEventListener('click', () => {
      app.sidebarCollapsed = !app.sidebarCollapsed;
      render();
    });
    document.getElementById('mobile-menu-toggle')?.addEventListener('click', () => {
      app.mobileDrawerOpen = !app.mobileDrawerOpen;
      render();
    });
    document.getElementById('mobile-nav-backdrop')?.addEventListener('click', () => {
      app.mobileDrawerOpen = false;
      render();
    });
    document.getElementById('topbar-theme-btn')?.addEventListener('click', () => {
      app.theme = app.theme === 'dark' ? 'light' : 'dark';
      render();
    });
    document.getElementById('user-logout-btn')?.addEventListener('click', () => {
      app.auth = false;
      render();
    });

    // 打开话术配置（支持按钮点击 + 卡片双击）
    document.querySelectorAll('[data-open-script]').forEach(btn => {
      btn.addEventListener('click', e => {
        e.stopPropagation();
        app.route = '/bot/botview';
        app.topModule = 'workbench';
        P.ui.openScriptId = Number(btn.dataset.openScript);
        P.ui.botViewMode = 'card';
        render();
      });
    });

    document.querySelectorAll('[data-card-script]').forEach(card => {
      card.addEventListener('dblclick', e => {
        if (e.target.closest('button')) return;
        P.ui.openScriptId = Number(card.dataset.cardScript);
        render();
      });
    });

    // BOT管理控件
    document.querySelectorAll('[data-bot-view]').forEach(btn => {
      btn.addEventListener('click', () => {
        P.ui.botViewMode = btn.dataset.botView;
        if (P.ui.botViewMode === 'split') {
          if (!P.ui.openScriptId) P.ui.openScriptId = D.scripts[0].id;
        } else {
          P.ui.openScriptId = null;
        }
        render();
      });
    });
    document.querySelectorAll('[data-split-select]').forEach(row => {
      row.addEventListener('click', () => {
        P.ui.openScriptId = Number(row.dataset.splitSelect);
        render();
      });
    });
    document.querySelectorAll('[data-bot-group]').forEach(btn => {
      btn.addEventListener('click', () => { P.ui.botGroupId = btn.dataset.botGroup; render(); });
    });
    document.querySelectorAll('[data-bot-cat]').forEach(btn => {
      btn.addEventListener('click', () => { P.ui.botCat = btn.dataset.botCat; render(); });
    });
    document.getElementById('bot-search-input')?.addEventListener('input', e => {
      P.ui.botSearch = e.target.value;
      render();
      const el = document.getElementById('bot-search-input');
      if (el) { el.focus(); el.setSelectionRange(el.value.length, el.value.length); }
    });
    document.getElementById('bot-industry-select')?.addEventListener('change', e => {
      P.ui.botIndustry = e.target.value;
      render();
    });
    document.getElementById('add-bot-group-btn')?.addEventListener('click', () => {
      const id = D.botGroups.length + 1;
      D.botGroups.push({ id, name: '新话术分组 ' + id });
      showToast('已创建新分组');
      render();
    });
    document.getElementById('new-bot-btn')?.addEventListener('click', () => {
      const newId = 3820 + D.scripts.length;
      D.scripts.unshift({
        id: newId, name: '新建专业版话术-' + newId, category: 'pro', categoryLabel: '专业版',
        status: 'draft', enabled: false, groupId: 1, industry: '企业服务', subIndustry: '广告推广',
        account: '华东招生主账号', size: '1.2 MB', updatedAt: '2026-12-14 19:30',
        desc: '新建外呼话术配置方案，双击进入编排主流程与知识库。', needsReload: true
      });
      showToast('已新建话术，双击卡片立即配置');
      render();
    });
    document.getElementById('upload-bot-btn')?.addEventListener('click', () => showToast('支持导入 .bot / .json 话术包'));
    document.querySelectorAll('[data-toggle-enable]').forEach(sw => {
      sw.addEventListener('click', e => {
        e.stopPropagation();
        const id = Number(sw.dataset.toggleEnable);
        const s = D.scripts.find(x => x.id === id);
        if (!s) return;
        if (s.enabled) {
          showToast('当前启用中话术已锁定，请通过启用其他话术进行切换');
          return;
        }
        D.scripts.forEach(x => { x.enabled = x.id === id; });
        showToast('已切换启用话术：「' + s.name + '」');
        render();
      });
    });
    document.querySelectorAll('[data-bot-act]').forEach(btn => {
      btn.addEventListener('click', e => {
        e.stopPropagation();
        const act = btn.dataset.botAct;
        const id = Number(btn.dataset.id);
        const s = D.scripts.find(x => x.id === id);
        if (!s) return;
        if (act === 'reload') { s.needsReload = false; showToast('话术「' + s.name + '」已重载生效'); render(); }
        else if (act === 'download') showToast('正在打包导出话术资源包（' + s.size + '）');
        else if (act === 'publish') { s.status = 'online'; showToast('话术「' + s.name + '」已发布上线'); render(); }
        else if (act === 'group') showToast('已打开话术分组归属调整弹窗');
        else if (act === 'delete') {
          if (s.enabled) return showToast('启用中话术禁止直接删除');
          const idx = D.scripts.indexOf(s);
          D.scripts.splice(idx, 1);
          showToast('已删除话术「' + s.name + '」');
          render();
        }
      });
    });

    // 话术配置工作台顶栏与 Tab
    document.getElementById('wb-back-btn')?.addEventListener('click', () => {
      P.ui.openScriptId = null;
      render();
    });
    document.getElementById('wb-reload-btn')?.addEventListener('click', () => {
      const s = D.scripts.find(x => x.id === (P.ui.openScriptId || D.scripts[0].id));
      if (s) s.needsReload = false;
      showToast('话术配置已编译重载并同步至外呼语音引擎');
      render();
    });
    document.querySelectorAll('[data-wb-act]').forEach(b => {
      b.addEventListener('click', () => showToast('已触发话术顶栏操作：' + b.title));
    });
    document.querySelectorAll('[data-wb-tab]').forEach(btn => {
      btn.addEventListener('click', () => {
        P.ui.wbTab = btn.dataset.wbTab;
        render();
      });
    });

    // 流程编排器事件（主流程 & 多轮会话共用）
    if (app.route === '/bot/botview' && (P.ui.openScriptId || P.ui.botViewMode === 'split') && (P.ui.wbTab === 'flow' || P.ui.wbTab === 'multi')) {
      F.bindEvents(render, markNeedsReload, showToast);
    }

    // 知识库事件
    document.querySelectorAll('[data-kb-group]').forEach(b => b.addEventListener('click', () => { P.ui.kbGroupId = b.dataset.kbGroup; render(); }));
    document.getElementById('kb-search-input')?.addEventListener('input', e => {
      P.ui.kbSearch = e.target.value; render();
      const el = document.getElementById('kb-search-input');
      if (el) { el.focus(); el.setSelectionRange(el.value.length, el.value.length); }
    });
    document.getElementById('kb-add-group-btn')?.addEventListener('click', () => {
      D.kbGroups.push({ id: D.kbGroups.length + 1, name: '新知识分组 ' + D.kbGroups.length, count: 0 });
      showToast('已新建知识分组'); render();
    });
    document.getElementById('kb-add-btn')?.addEventListener('click', () => {
      const nid = 5010 + D.kbItems.length;
      D.kbItems.unshift({
        id: nid, groupId: 0, title: '新业务标准问题', type: '业务问题', tag: '业务咨询', highPriority: false,
        isRecord: 0, multiTurn: false, keys: '咨询,详情', ask: '具体怎么办理', answerType: 'single', jumpType: 'wait',
        ignoreSilence: false, followMain: false, setGrade: false, grade: 'C类(很少)', sendSms: false, joinBlack: false,
        continuousPlayNum: 1, voices: [{ text: '请输入标准回答语音文本。', desc: '', recorded: false }], updatedAt: '2026-12-14 19:30'
      });
      P.ui.editingKbId = nid; P.ui.kbDrawerTab = 'base'; render();
    });
    document.querySelectorAll('[data-edit-kb]').forEach(b => b.addEventListener('click', () => {
      P.ui.editingKbId = Number(b.dataset.editKb); P.ui.kbDrawerTab = 'base'; render();
    }));
    document.querySelectorAll('[data-toggle-kb-high]').forEach(b => b.addEventListener('click', () => {
      const item = D.kbItems.find(k => k.id === Number(b.dataset.toggleKbHigh));
      if (item) { item.highPriority = !item.highPriority; markNeedsReload(); render(); }
    }));
    document.querySelectorAll('[data-kb-dtab]').forEach(b => b.addEventListener('click', () => { P.ui.kbDrawerTab = b.dataset.kbDtab; render(); }));
    const closeKb = () => { P.ui.editingKbId = null; render(); };
    document.getElementById('close-kb-drawer')?.addEventListener('click', closeKb);
    document.getElementById('cancel-kb-drawer')?.addEventListener('click', closeKb);
    document.getElementById('kb-add-voice-btn')?.addEventListener('click', () => {
      const item = D.kbItems.find(k => k.id === P.ui.editingKbId);
      if (item) { item.voices.push({ text: '新增轮播回答语音内容', desc: '', recorded: false }); render(); }
    });
    document.getElementById('save-kb-drawer')?.addEventListener('click', () => {
      const item = D.kbItems.find(k => k.id === P.ui.editingKbId);
      if (item && P.ui.kbDrawerTab === 'base') {
        item.title = document.getElementById('kb-title').value.trim() || item.title;
        item.type = document.getElementById('kb-type').value;
        item.keys = document.getElementById('kb-keys').value.trim();
        item.ask = document.getElementById('kb-ask').value.trim();
        item.answerType = document.getElementById('kb-answertype').value;
        item.multiTurn = item.answerType === 'multi';
        item.jumpType = document.getElementById('kb-jumptype').value;
        item.ignoreSilence = document.getElementById('kb-ignore').checked;
        item.followMain = document.getElementById('kb-follow').checked;
        item.joinBlack = document.getElementById('kb-black').checked;
        item.setGrade = document.getElementById('kb-grade-en').checked;
      } else if (item) {
        document.querySelectorAll('[data-kb-voice-idx]').forEach(ta => {
          item.voices[Number(ta.dataset.kbVoiceIdx)].text = ta.value;
        });
      }
      P.ui.editingKbId = null;
      markNeedsReload();
      showToast('知识节点已保存');
      render();
    });

    // 话后处理事件
    document.getElementById('default-grade-sel')?.addEventListener('change', e => {
      D.scriptSettings.defaultGrade = e.target.value; markNeedsReload(); showToast('兜底意向等级已更新');
    });
    document.getElementById('restore-rules-btn')?.addEventListener('click', () => showToast('已校验并恢复系统标准判级规则'));
    document.getElementById('add-rule-btn')?.addEventListener('click', () => {
      const nid = Date.now() % 10000;
      D.afterCallRules.push({ id: nid, grade: 'B类(一般)', hits: 0, conditions: [{ field: '通话时长', op: '>=', value: '30' }] });
      P.ui.editingRuleId = nid; render();
    });
    document.querySelectorAll('[data-move-rule]').forEach(b => b.addEventListener('click', () => {
      const idx = Number(b.dataset.moveRule);
      const dir = Number(b.dataset.dir);
      const target = idx + dir;
      if (target < 0 || target >= D.afterCallRules.length) return;
      const tmp = D.afterCallRules[idx];
      D.afterCallRules[idx] = D.afterCallRules[target];
      D.afterCallRules[target] = tmp;
      markNeedsReload(); render();
    }));
    document.querySelectorAll('[data-edit-rule]').forEach(b => b.addEventListener('click', () => { P.ui.editingRuleId = Number(b.dataset.editRule); render(); }));
    document.querySelectorAll('[data-del-rule]').forEach(b => b.addEventListener('click', () => {
      const id = Number(b.dataset.delRule);
      const idx = D.afterCallRules.findIndex(r => r.id === id);
      if (idx > -1) D.afterCallRules.splice(idx, 1);
      markNeedsReload(); render();
    }));
    const closeRule = () => { P.ui.editingRuleId = null; render(); };
    document.getElementById('close-rule-modal')?.addEventListener('click', closeRule);
    document.getElementById('cancel-rule-modal')?.addEventListener('click', closeRule);
    document.getElementById('rm-add-cond')?.addEventListener('click', () => {
      const r = D.afterCallRules.find(x => x.id === P.ui.editingRuleId);
      if (r) { r.conditions.push({ field: '对话轮次', op: '>=', value: '2' }); render(); }
    });
    document.getElementById('save-rule-modal')?.addEventListener('click', () => {
      const r = D.afterCallRules.find(x => x.id === P.ui.editingRuleId);
      if (r) {
        r.grade = document.getElementById('rm-grade').value;
        r.conditions.forEach((c, i) => {
          c.field = document.querySelector(`[data-rc-field="${i}"]`).value;
          c.op = document.querySelector(`[data-rc-op="${i}"]`).value;
          c.value = document.querySelector(`[data-rc-val="${i}"]`).value;
        });
      }
      P.ui.editingRuleId = null; markNeedsReload(); showToast('意向规则已更新'); render();
    });

    // 录音与合成事件
    document.querySelectorAll('input[name="audio-mode"]').forEach(r => r.addEventListener('change', () => { D.scriptSettings.audioMode = r.value; showToast('录音模式已切换'); }));
    document.getElementById('wait-record-only')?.addEventListener('change', e => { P.ui.waitRecordOnly = e.target.checked; render(); });
    document.querySelectorAll('[data-audio-sub]').forEach(b => b.addEventListener('click', () => { P.ui.audioSubTab = b.dataset.audioSub; render(); }));
    document.getElementById('open-voicemarket-btn')?.addEventListener('click', () => { P.ui.voiceMarketOpen = true; render(); });
    document.getElementById('close-voicemarket-btn')?.addEventListener('click', () => { P.ui.voiceMarketOpen = false; render(); });
    document.querySelectorAll('[data-vm-cat]').forEach(b => b.addEventListener('click', () => { P.ui.voiceMarketCat = b.dataset.vmCat; render(); }));
    document.querySelectorAll('[data-pick-voice]').forEach(b => b.addEventListener('click', () => {
      D.scriptSettings.selectedVoice = b.dataset.pickVoice;
      P.ui.voiceMarketOpen = false;
      showToast('已选用音色：' + D.scriptSettings.selectedVoice);
      render();
    }));

    // 设置 & 大模型设置事件
    document.querySelectorAll('[data-set-sub]').forEach(b => b.addEventListener('click', () => { P.ui.settingsSub = b.dataset.setSub; render(); }));
    document.querySelectorAll('[data-back-vol]').forEach(b => b.addEventListener('click', () => { D.scriptSettings.backVolume = Number(b.dataset.backVol); render(); }));
    document.querySelectorAll('[data-llm-sub]').forEach(b => b.addEventListener('click', () => { P.ui.llmSub = b.dataset.llmSub; render(); }));
    document.getElementById('llm-insert-var')?.addEventListener('click', () => {
      const ta = document.getElementById('llm-prompt-input');
      if (ta) { ta.value += ' {客户姓名}'; D.scriptSettings.llmPrompt = ta.value; showToast('已插入动态变量 {客户姓名}'); }
    });

    // 训练仿真事件
    document.querySelectorAll('[data-train-sub]').forEach(b => b.addEventListener('click', () => { P.ui.trainSub = b.dataset.trainSub; render(); }));
    document.getElementById('start-text-train')?.addEventListener('click', () => { P.startTrain('text'); render(); });
    document.getElementById('start-llm-train')?.addEventListener('click', () => { P.startTrain('llm'); render(); });
    document.getElementById('train-reset-btn')?.addEventListener('click', () => { P.ui.trainRunning = false; P.ui.trainMessages = []; P.ui.trainAnalysis = ''; render(); });
    const sendTrain = (txt) => {
      const val = (txt ?? document.getElementById('train-user-input')?.value ?? '').trim();
      if (!val) return;
      P.processTrainReply(val);
      render();
      const box = document.getElementById('train-chat-scroll');
      if (box) box.scrollTop = box.scrollHeight;
    };
    document.getElementById('train-send-btn')?.addEventListener('click', () => sendTrain());
    document.getElementById('train-user-input')?.addEventListener('keydown', e => { if (e.key === 'Enter') sendTrain(); });
    document.querySelectorAll('[data-quick-reply]').forEach(b => b.addEventListener('click', () => sendTrain(b.dataset.quickReply)));

    // 正在呼叫 (/call/calling) 交互事件
    if (app.route === '/call/calling') {
      const ov = D.callingOverview;
      const getCur = () => D.activeCalls.find(c => c.uuid === P.ui.activeCallUuid);
      const scrollWxBottom = () => {
        const sc = document.getElementById('wx-messages-scroll');
        if (sc) sc.scrollTop = sc.scrollHeight;
      };
      scrollWxBottom();

      document.getElementById('toggle-sip-status')?.addEventListener('click', () => {
        ov.sipOnline = !ov.sipOnline;
        showToast(ov.sipOnline ? `SIP 分机 ${ov.sipExt} 已上线` : 'SIP 分机已设为离线，此时点击监听/接管将触发校验拦截');
        render();
      });
      document.getElementById('calling-round-filter')?.addEventListener('change', e => {
        P.ui.callingFilterRounds = Number(e.target.value);
        render();
      });
      document.querySelectorAll('[data-calling-view]').forEach(b => b.addEventListener('click', () => {
        P.ui.callingViewMode = b.dataset.callingView;
        render();
      }));
      document.getElementById('calling-search-input')?.addEventListener('input', e => {
        P.ui.callingSearch = e.target.value;
        render();
        const inp = document.getElementById('calling-search-input');
        if (inp) { inp.focus(); inp.setSelectionRange(inp.value.length, inp.value.length); }
      });
      document.querySelectorAll('[data-pick-call]').forEach(item => item.addEventListener('click', () => {
        P.ui.activeCallUuid = item.dataset.pickCall;
        P.ui.callingMobileInChat = true;
        render();
      }));
      document.getElementById('wx-mobile-back')?.addEventListener('click', () => {
        P.ui.callingMobileInChat = false;
        render();
      });

      const doMonitor = (c) => {
        if (!ov.sipOnline) return showToast('SIP分机未上线，请打开拨打面板点击上线。');
        const nextVal = !c.monitoring;
        D.activeCalls.forEach(x => { x.monitoring = false; });
        c.monitoring = nextVal;
        showToast(nextVal ? `已开始监听「${c.username} ${c.phone}」` : '已关闭当前监听');
        render();
      };
      const doHandover = (c) => {
        if (!ov.sipOnline) return showToast('SIP分机未上线，请打开拨打面板点击上线。');
        if (c.handover) return showToast('当前通话已处于人工接管状态');
        c.handover = true;
        c.monitoring = true;
        c.chatList.push({ type: 'divider', text: '20:12:05 · 已发送 DTMF 3，坐席分机 ' + ov.sipExt + ' 接管通话' });
        showToast(`已成功接管「${c.username}」的实时通话`);
        render();
      };
      const doValid = (c) => {
        const remarkInp = document.getElementById('wx-remark-input');
        if (remarkInp) c.remark = remarkInp.value.trim();
        c.markedValid = true;
        showToast(`已将「${c.username}」标记为有效客户并保存备注`);
        render();
      };

      document.querySelectorAll('[data-lane-act]').forEach(b => b.addEventListener('click', () => {
        const c = D.activeCalls.find(x => x.uuid === b.dataset.uuid);
        if (!c) return;
        P.ui.activeCallUuid = c.uuid;
        if (b.dataset.laneAct === 'monitor') { P.ui.callingViewMode = 'wechat'; doMonitor(c); }
        else if (b.dataset.laneAct === 'handover') { P.ui.callingViewMode = 'wechat'; doHandover(c); }
        else if (b.dataset.laneAct === 'valid') doValid(c);
      }));

      document.getElementById('wx-save-remark-btn')?.addEventListener('click', () => {
        const c = getCur();
        const inp = document.getElementById('wx-remark-input');
        if (c && inp) { c.remark = inp.value.trim(); showToast('客户描述备注已保存'); }
      });
      document.getElementById('wx-act-monitor')?.addEventListener('click', () => { const c = getCur(); if (c) doMonitor(c); });
      document.getElementById('stop-monitor-btn')?.addEventListener('click', () => { const c = getCur(); if (c) doMonitor(c); });
      document.getElementById('wx-act-handover')?.addEventListener('click', () => { const c = getCur(); if (c) doHandover(c); });
      document.getElementById('resume-ai-btn')?.addEventListener('click', () => {
        const c = getCur();
        if (!c) return;
        c.handover = false;
        c.chatList.push({ type: 'divider', text: '20:12:30 · 坐席退出接管，已交还 AI 语音继续沟通' });
        showToast('已交还 AI 继续对话');
        render();
      });
      document.getElementById('wx-act-valid')?.addEventListener('click', () => { const c = getCur(); if (c) doValid(c); });
      document.getElementById('wx-act-hangup')?.addEventListener('click', () => {
        const c = getCur();
        if (!c) return;
        if (!ov.sipOnline) return showToast('SIP分机未上线，请打开拨打面板点击上线。');
        c.intention = 9;
        c.monitoring = false;
        c.handover = false;
        c.chatList.push({ type: 'divider', text: '20:12:48 · 坐席已执行强制挂断，通话结束' });
        showToast(`已挂断「${c.username} ${c.phone}」`);
        render();
      });

      const sendAgentMsg = () => {
        const c = getCur();
        const inp = document.getElementById('wx-agent-reply-input');
        const txt = inp ? inp.value.trim() : '';
        if (!c || !txt) return;
        c.chatList.push({ role: 'agent', text: txt, time: '20:12:18', hasAudio: true });
        c.talkCount += 1;
        c.durationSec += 9;
        P.ui.agentDraft = '';
        render();
      };
      document.getElementById('wx-agent-send-btn')?.addEventListener('click', sendAgentMsg);
      document.getElementById('wx-agent-reply-input')?.addEventListener('keydown', e => { if (e.key === 'Enter') sendAgentMsg(); });

      document.getElementById('sim-next-turn-btn')?.addEventListener('click', () => {
        const c = getCur();
        if (!c || c.intention !== 2) return;
        const next = c.nextScriptedTurn && c.nextScriptedTurn.shift();
        if (next) {
          c.chatList.push({ ...next, time: '20:12:0' + (c.talkCount % 9) });
          c.talkCount += 1;
          c.durationSec += 12;
          showToast('已推送新一轮实时对话');
          render();
        } else {
          showToast('当前会话已推进至结束节点，可切换左侧其他通话继续查看');
        }
      });
    }

    // 天盾拦截 (/dialcenter/dayshieldmanage) 交互事件
    if (app.route === '/dialcenter/dayshieldmanage') {
      const DS = D.dayShield;
      document.querySelectorAll('[data-shield-tab]').forEach(b => b.addEventListener('click', () => {
        P.ui.shieldTab = b.dataset.shieldTab;
        render();
      }));
      document.querySelectorAll('[data-shield-role]').forEach(b => b.addEventListener('click', () => {
        DS.superAdminView = b.dataset.shieldRole === 'admin';
        render();
      }));

      // 关键字拦截：勾选系统词库分类（自动保存）
      document.querySelectorAll('[data-shield-cat-toggle]').forEach(chk => {
        chk.addEventListener('click', e => e.stopPropagation());
        chk.addEventListener('change', () => {
          const cat = DS.sysCategories.find(c => c.id === chk.dataset.shieldCatToggle);
          if (cat) {
            cat.enabled = chk.checked;
            showToast(`系统词库「${cat.name}」已${cat.enabled ? '启用拦截' : '停用'}`);
            render();
          }
        });
      });

      // 展开/收起系统词库
      document.querySelectorAll('[data-shield-expand]').forEach(el => {
        el.addEventListener('click', e => {
          if (e.target.closest('input') || e.target.closest('[data-copy-word]')) return;
          e.stopPropagation();
          const cat = DS.sysCategories.find(c => c.id === el.dataset.shieldExpand);
          if (cat) { cat.expanded = !cat.expanded; render(); }
        });
      });

      // 单击复制词条 & 复制全部
      document.querySelectorAll('[data-copy-word]').forEach(chip => {
        chip.addEventListener('click', e => {
          e.stopPropagation();
          const w = chip.dataset.copyWord;
          navigator.clipboard?.writeText(w);
          showToast(`已复制词条「${w}」`);
        });
      });
      document.querySelectorAll('[data-copy-all-cat]').forEach(btn => {
        btn.addEventListener('click', () => {
          const cat = DS.sysCategories.find(c => c.id === btn.dataset.copyAllCat);
          if (cat) {
            navigator.clipboard?.writeText(cat.words.join(','));
            showToast(`已复制「${cat.name}」全部 ${cat.words.length} 个词条`);
          }
        });
      });

      // 超管：全局黑名单策略与编辑系统词库
      document.querySelectorAll('[data-cat-global-pool]').forEach(chk => {
        chk.addEventListener('change', () => {
          const cat = DS.sysCategories.find(c => c.id === chk.dataset.catGlobalPool);
          if (cat) { cat.joinGlobalPool = chk.checked; showToast(`已更新「${cat.name}」全局黑名单写入策略`); }
        });
      });
      document.querySelectorAll('[data-cat-valid-days]').forEach(sel => {
        sel.addEventListener('change', () => {
          const cat = DS.sysCategories.find(c => c.id === sel.dataset.catValidDays);
          if (cat) { cat.matchValidDays = Number(sel.value); showToast(`已更新「${cat.name}」匹配有效天数`); }
        });
      });
      document.querySelectorAll('[data-cat-edit-open]').forEach(btn => {
        btn.addEventListener('click', () => {
          const cat = DS.sysCategories.find(c => c.id === btn.dataset.catEditOpen);
          if (cat) { cat.editing = true; render(); }
        });
      });
      document.querySelectorAll('[data-cat-edit-cancel]').forEach(btn => {
        btn.addEventListener('click', () => {
          const cat = DS.sysCategories.find(c => c.id === btn.dataset.catEditCancel);
          if (cat) { cat.editing = false; render(); }
        });
      });
      document.querySelectorAll('[data-cat-edit-save]').forEach(btn => {
        btn.addEventListener('click', () => {
          const cat = DS.sysCategories.find(c => c.id === btn.dataset.catEditSave);
          const ta = document.getElementById('sys-cat-edit-' + btn.dataset.catEditSave);
          if (cat && ta) {
            cat.words = ta.value.split(',').map(s => s.trim()).filter(Boolean);
            cat.editing = false;
            showToast(`系统词库「${cat.name}」已保存并全平台生效`);
            render();
          }
        });
      });

      // 步骤 2：本账号专属关键词内联编辑
      document.getElementById('shield-custom-edit-btn')?.addEventListener('click', () => { DS.customEditing = true; render(); });
      document.getElementById('shield-custom-cancel')?.addEventListener('click', () => { DS.customEditing = false; render(); });
      document.getElementById('shield-custom-save')?.addEventListener('click', () => {
        const ta = document.getElementById('shield-custom-textarea');
        if (ta) {
          DS.customWords = ta.value.split(',').map(s => s.trim()).filter(Boolean);
          DS.customEditing = false;
          showToast(`本账号专属关键词已保存（共 ${DS.customWords.length} 个词）`);
          render();
        }
      });

      // 步骤 3：命中后加入黑名单与有效期
      document.getElementById('shield-join-black-chk')?.addEventListener('change', e => {
        DS.joinBlacklist = e.target.checked;
        showToast(DS.joinBlacklist ? '已开启：命中天盾词后自动加入本账号黑名单' : '已关闭：命中天盾词仅挂机不加黑');
        render();
      });
      document.getElementById('shield-black-days-sel')?.addEventListener('change', e => {
        DS.blacklistDays = Number(e.target.value);
        showToast('黑名单拦截有效期已更新并生效');
      });

      // 声纹拦截：开关、筛选、试听弹窗与删除二次确认
      document.getElementById('vp-master-switch')?.addEventListener('click', () => {
        DS.voiceprintEnabled = !DS.voiceprintEnabled;
        showToast(DS.voiceprintEnabled ? '声纹拦截已开启' : '声纹拦截已关闭');
        render();
      });
      document.getElementById('vp-account-sel')?.addEventListener('change', e => { P.ui.vpAccountFilter = e.target.value; render(); });
      document.getElementById('vp-query-btn')?.addEventListener('click', () => {
        const inp = document.getElementById('vp-search-input');
        P.ui.vpSearch = inp ? inp.value.trim() : '';
        render();
      });
      document.getElementById('vp-search-input')?.addEventListener('keydown', e => {
        if (e.key === 'Enter') { P.ui.vpSearch = e.target.value.trim(); render(); }
      });
      document.querySelectorAll('[data-vp-play]').forEach(b => b.addEventListener('click', () => { P.ui.vpAudioModalId = b.dataset.vpPlay; render(); }));
      document.getElementById('close-vp-audio')?.addEventListener('click', () => { P.ui.vpAudioModalId = null; render(); });
      document.getElementById('vp-audio-backdrop')?.addEventListener('click', e => { if (e.target.id === 'vp-audio-backdrop') { P.ui.vpAudioModalId = null; render(); } });
      document.querySelectorAll('[data-vp-del]').forEach(b => b.addEventListener('click', () => { P.ui.vpDeleteModalId = b.dataset.vpDel; render(); }));
      const closeVpDel = () => { P.ui.vpDeleteModalId = null; render(); };
      document.getElementById('close-vp-del')?.addEventListener('click', closeVpDel);
      document.getElementById('cancel-vp-del')?.addEventListener('click', closeVpDel);
      document.getElementById('confirm-vp-del')?.addEventListener('click', () => {
        const idx = DS.voiceprints.findIndex(v => v.id === P.ui.vpDeleteModalId);
        if (idx > -1) DS.voiceprints.splice(idx, 1);
        P.ui.vpDeleteModalId = null;
        showToast('声纹记录已删除，全系统不再匹配该声纹');
        render();
      });
    }

    // 语义标签事件
    document.getElementById('open-sem-modal')?.addEventListener('click', () => { P.ui.semanticModalOpen = true; render(); });
    const closeSem = () => { P.ui.semanticModalOpen = false; render(); };
    document.getElementById('close-sem-modal')?.addEventListener('click', closeSem);
    document.getElementById('cancel-sem-modal')?.addEventListener('click', closeSem);
    document.getElementById('save-sem-modal')?.addEventListener('click', () => {
      const name = document.getElementById('sem-name').value.trim();
      const keys = document.getElementById('sem-keys').value.trim();
      if (!name || !keys) return showToast('请填写索引名称和关键字集合');
      D.semanticLabels.unshift({ id: Date.now() % 10000, name, keys, hits: 0, updatedAt: '2026-12-14 19:30' });
      P.ui.semanticModalOpen = false; showToast('语义标签「' + name + '」已生效'); render();
    });
    document.querySelectorAll('[data-del-sem]').forEach(b => b.addEventListener('click', () => {
      const id = Number(b.dataset.delSem);
      const idx = D.semanticLabels.findIndex(x => x.id === id);
      if (idx > -1) D.semanticLabels.splice(idx, 1);
      render();
    }));

    // 任务启停 / 通话抽屉 / 公海领取
    document.querySelectorAll('[data-toggle-task]').forEach(b => b.addEventListener('click', () => {
      const t = D.tasks[Number(b.dataset.toggleTask)];
      t.status = t.status === 'running' ? 'paused' : 'running';
      t.concurrency = t.status === 'running' ? 10 : 0;
      showToast('任务已' + (t.status === 'running' ? '启动' : '暂停'));
      render();
    }));
    document.querySelectorAll('[data-inspect-call]').forEach(b => b.addEventListener('click', () => { P.ui.inspectCallId = b.dataset.inspectCall; render(); }));
    document.getElementById('close-call-drawer')?.addEventListener('click', () => { P.ui.inspectCallId = null; render(); });
    document.getElementById('call-drawer-backdrop')?.addEventListener('click', e => { if (e.target.id === 'call-drawer-backdrop') { P.ui.inspectCallId = null; render(); } });
    document.querySelectorAll('[data-claim-sea]').forEach(b => b.addEventListener('click', () => {
      const [c] = D.seaCustomers.splice(Number(b.dataset.claimSea), 1);
      if (c) {
        D.customers.unshift({ id: 'CUS-' + (1090 + D.customers.length), name: c.name, phone: c.phone, grade: c.grade, owner: '张顾问', source: c.source, nextFollow: '2026-12-15 10:00', tags: ['公海领取'], status: '待跟进' });
        showToast('已领取「' + c.name + '」至我的客户');
        render();
      }
    }));
  }

  // 预览状态控制条绑定
  function syncDockUi() {
    document.querySelectorAll('[data-dock-auth]').forEach(b => b.classList.toggle('active', (b.dataset.dockAuth === 'in') === app.auth));
    document.querySelectorAll('[data-dock-state]').forEach(b => b.classList.toggle('active', b.dataset.dockState === app.viewState));
    document.querySelectorAll('[data-dock-theme]').forEach(b => b.classList.toggle('active', b.dataset.dockTheme === app.theme));
    document.querySelectorAll('[data-dock-device]').forEach(b => b.classList.toggle('active', b.dataset.dockDevice === app.device));
  }

  function initDock() {
    document.querySelectorAll('[data-dock-auth]').forEach(b => b.addEventListener('click', () => { app.auth = b.dataset.dockAuth === 'in'; render(); }));
    document.querySelectorAll('[data-dock-state]').forEach(b => b.addEventListener('click', () => { app.viewState = b.dataset.dockState; render(); }));
    document.querySelectorAll('[data-dock-theme]').forEach(b => b.addEventListener('click', () => { app.theme = b.dataset.dockTheme; render(); }));
    document.querySelectorAll('[data-dock-device]').forEach(b => b.addEventListener('click', () => { app.device = b.dataset.dockDevice; render(); }));
    const dock = document.getElementById('preview-dock');
    const toggleBtn = document.getElementById('dock-toggle-btn');
    toggleBtn?.addEventListener('click', () => {
      const collapsed = dock.classList.toggle('collapsed');
      toggleBtn.textContent = collapsed ? '预览状态' : '收起';
    });
  }

  let resizeTimer = null;
  let lastMobileFlag = window.innerWidth <= 767;
  window.addEventListener('resize', () => {
    clearTimeout(resizeTimer);
    resizeTimer = setTimeout(() => {
      const nowMobile = window.innerWidth <= 767;
      if (nowMobile !== lastMobileFlag) {
        lastMobileFlag = nowMobile;
        render();
      }
    }, 120);
  });

  window.addEventListener('hashchange', () => { parseHash(); render(); });
  parseHash();
  initDock();
  render();
})();
