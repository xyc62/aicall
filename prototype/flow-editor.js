/* 话术配置 · 可视化流程编排器（主流程 flowType=10 / 多轮会话 flowType=20 共用组件） */
window.AICallFlowEditor = (function () {
  const state = {
    flowType: 10,
    activeFlowId: 25778,
    selectedNodeId: null,
    selectedEdge: null, // { fromNodeId, branchId }
    zoom: 90,
    legendOpen: false,
    mobileViewMode: 'list', // 移动端提供「节点列表 / 画布视图」一键切换
    editingNodeId: null,
    editingBranchIdx: null,
    renamingSubflowId: null,
    branchTestInput: '',
    dragging: null,
    keyListenerBound: false
  };

  function getFlows(flowType) {
    return window.AICallData.flows[flowType] || [];
  }

  function getActiveFlow() {
    const list = getFlows(state.flowType);
    let found = list.find(f => f.id === state.activeFlowId);
    if (!found && list.length) {
      found = list[0];
      state.activeFlowId = found.id;
    }
    return found || null;
  }

  function getNodeTypeMeta(nodeType) {
    const map = {
      101: { label: '语音节点', color: 'var(--primary)' },
      102: { label: '采集节点', color: '#8b5cf6' },
      103: { label: '文字节点', color: '#0ea5e9' },
      104: { label: 'IVR节点', color: 'var(--warning)' },
      301: { label: '跳转节点', color: 'var(--success)' }
    };
    return map[nodeType] || map[101];
  }

  function getBranchStyle(branch) {
    if (branch.attr === '拒绝' || branch.sysName === 'SYS_REFUSE') {
      return { cls: 'port-refuse', stroke: 'var(--danger)', marker: 'arrow-danger' };
    }
    if (branch.attr === '否定' || branch.sysName === 'SYS_DENY') {
      return { cls: 'port-deny', stroke: 'var(--warning)', marker: 'arrow-warning' };
    }
    if (branch.attr === '肯定' || branch.sysName === 'SYS_ACCEPT') {
      return { cls: 'port-accept', stroke: 'var(--primary)', marker: 'arrow-primary' };
    }
    return { cls: 'port-default', stroke: 'var(--text-muted)', marker: 'arrow-muted' };
  }

  function getJumpDesc(node) {
    if (node.jumpType === 'hangup') return '下一步：挂机';
    if (node.jumpType === 'next') return '下一步：下一主动流程';
    if (node.jumpType === 'transfer') return '下一步：转人工';
    if (node.jumpType === 'specified') return '下一步：' + (node.jumpTargetFlowName || '指定流程');
    return '下一步：执行下一步';
  }

  function renderNodeBadges(node) {
    const badges = [];
    if (node.isRecord) {
      badges.push('<span class="node-mini-badge" style="background:var(--primary-soft);color:var(--primary)" title="已设置录音">♪</span>');
    } else {
      badges.push('<span class="node-mini-badge" style="background:var(--danger-soft);color:var(--danger)" title="待录音">●</span>');
    }
    if (node.isBreak) {
      badges.push('<span class="node-mini-badge" style="background:var(--primary-soft);color:var(--primary)" title="已设置打断">⚡</span>');
    }
    if (node.setGrade) {
      const letter = (node.grade || 'A').charAt(0);
      badges.push(`<span class="node-mini-badge" style="background:var(--success-soft);color:var(--success)" title="已设置客户等级：${node.grade}">${letter}</span>`);
    }
    if (node.enabledLlm) {
      badges.push('<span class="node-mini-badge" style="background:var(--warning-soft);color:var(--warning)" title="已开启大模型回答">AI</span>');
    }
    return badges.join('');
  }

  function getRelativeRect(el, ancestor) {
    let x = 0;
    let y = 0;
    let cur = el;
    while (cur && cur !== ancestor) {
      x += cur.offsetLeft;
      y += cur.offsetTop;
      cur = cur.offsetParent;
    }
    return { left: x, top: y, width: el.offsetWidth, height: el.offsetHeight };
  }

  function getEdgeDefs() {
    return `
      <defs>
        <marker id="arrow-primary" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
          <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--primary)" />
        </marker>
        <marker id="arrow-danger" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
          <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--danger)" />
        </marker>
        <marker id="arrow-warning" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
          <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--warning)" />
        </marker>
        <marker id="arrow-muted" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
          <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--text-muted)" />
        </marker>
      </defs>
    `;
  }

  function renderEmptyEdgesSvg() {
    return `<svg class="canvas-edges-svg" id="flow-edges-svg" viewBox="0 0 1280 760">${getEdgeDefs()}</svg>`;
  }

  function updateEdgesFromDom(flow) {
    const world = document.getElementById('flow-canvas-world');
    const svg = document.getElementById('flow-edges-svg');
    if (!world || !svg || !flow) return;

    const selId = state.selectedNodeId;
    const selEdge = state.selectedEdge;
    const parts = [];

    // 清除旧的端口高亮
    world.querySelectorAll('.port-tag.port-highlighted').forEach(el => el.classList.remove('port-highlighted'));

    flow.nodes.forEach(node => {
      if (node.nodeType === 301 || !node.branches) return;
      const activeBranches = node.allBranchSwitch
        ? [{ id: 'all', title: '全部', sysName: 'SYS_ALL', attr: '肯定', targetNodeId: (node.branches.find(b => b.targetNodeId) || {}).targetNodeId }]
        : node.branches.filter(b => b.checked && b.targetNodeId);

      activeBranches.forEach(b => {
        const portEl = world.querySelector(`.port-tag[data-port-node="${node.id}"][data-port-branch="${b.id}"]`);
        const targetEl = world.querySelector(`.flow-node[data-node-id="${b.targetNodeId}"]`);
        if (!portEl || !targetEl) return;

        // 严格从出口按钮底边正中锚点出发，精准接入目标节点顶部正中锚点
        const portRect = getRelativeRect(portEl, world);
        const targetRect = getRelativeRect(targetEl, world);
        const x1 = portRect.left + portRect.width / 2;
        const y1 = portRect.top + portRect.height + 2;
        const x2 = targetRect.left + targetRect.width / 2;
        const y2 = targetRect.top - 5;
        const dy = Math.max(42, Math.abs(y2 - y1) * 0.48);
        const cx1 = x1, cy1 = y1 + dy, cx2 = x2, cy2 = y2 - dy;
        const d = `M ${x1} ${y1} C ${cx1} ${cy1}, ${cx2} ${cy2}, ${x2} ${y2}`;

        const style = getBranchStyle(b);
        const isEdgeSelected = selEdge && selEdge.fromNodeId === node.id && String(selEdge.branchId) === String(b.id);
        const isConnectedToSelected = (selId !== null && (node.id === selId || b.targetNodeId === selId)) || isEdgeSelected;

        let edgeCls = 'flow-edge-path';
        if (selId !== null || selEdge !== null) {
          edgeCls += isConnectedToSelected ? ' edge-active-flow' : ' edge-dim';
        }
        if (isConnectedToSelected) {
          portEl.classList.add('port-highlighted');
        }

        // 宽点击热区 + 实际可见贝塞尔曲线（未选中全部实线；选中节点或选中连线时动态虚线）
        parts.push(`
          <g class="flow-edge-group" data-edge-from="${node.id}" data-edge-branch="${b.id}">
            <path class="edge-hit-path" d="${d}" />
            <path class="${edgeCls}" data-from="${node.id}" data-to="${b.targetNodeId}" d="${d}" fill="none" stroke="${style.stroke}" stroke-width="${isEdgeSelected ? 2.8 : 2}" marker-end="url(#${style.marker})" />
          </g>
        `);

        // 若该连线处于选中态，在贝塞尔曲线 t=0.5 中点绘制红色删除按钮
        if (isEdgeSelected) {
          const mx = 0.125 * x1 + 0.375 * cx1 + 0.375 * cx2 + 0.125 * x2;
          const my = 0.125 * y1 + 0.375 * cy1 + 0.375 * cy2 + 0.125 * y2;
          parts.push(`
            <g class="edge-delete-wrap" data-del-edge-from="${node.id}" data-del-edge-branch="${b.id}" transform="translate(${mx}, ${my})">
              <title>删除连线（也可按 Delete 键）</title>
              <circle class="edge-delete-circle" r="12" cx="0" cy="0" />
              <path d="M -4 -4 L 4 4 M 4 -4 L -4 4" stroke="#ffffff" stroke-width="2" stroke-linecap="round" />
            </g>
          `);
        }
      });
    });

    svg.innerHTML = getEdgeDefs() + parts.join('') + '<path id="temp-connect-path" class="edge-temp-path" d="" />';
  }

  function deleteSelectedEdge(flow, markNeedsReload, showToast, rerender) {
    if (!state.selectedEdge || !flow) return false;
    const { fromNodeId, branchId } = state.selectedEdge;
    const node = flow.nodes.find(n => n.id === fromNodeId);
    if (!node || !node.branches) return false;
    let label = '';
    if (String(branchId) === 'all') {
      const targetBranch = node.branches.find(b => b.targetNodeId);
      if (targetBranch) targetBranch.targetNodeId = null;
      label = '全部';
    } else {
      const branch = node.branches.find(b => String(b.id) === String(branchId));
      if (!branch) return false;
      branch.targetNodeId = null;
      label = branch.title;
    }
    state.selectedEdge = null;
    markNeedsReload();
    showToast(`已删除「${node.name} · ${label}」连线`);
    rerender();
    return true;
  }

  function render(flowType) {
    state.flowType = flowType;
    const flowList = getFlows(flowType);
    const activeFlow = getActiveFlow();
    const I = window.AICallData.ICONS;
    const isMobile = document.body.classList.contains('mobile-sim') || window.innerWidth <= 767;

    const subflowHtml = flowList.map(f => {
      if (state.renamingSubflowId === f.id) {
        return `
          <div class="subflow-item active" style="padding:5px 6px;gap:4px;">
            <input id="rename-subflow-input" class="input" style="padding:3px 6px;font-size:12px;min-width:0;" value="${f.name}" />
            <button type="button" id="save-rename-subflow" class="btn btn-sm btn-primary" style="min-height:24px;padding:0 7px;">存</button>
          </div>
        `;
      }
      return `
        <div class="subflow-item ${activeFlow && f.id === activeFlow.id ? 'active' : ''}" data-subflow-id="${f.id}">
          <span class="truncate" style="flex:1;min-width:0;">${f.name}</span>
          <div class="subflow-actions">
            <span class="badge badge-neutral tabular" style="font-size:11px;padding:0 5px;">${f.nodes.length}</span>
            <button type="button" class="subflow-act-btn" data-rename-subflow="${f.id}" title="重命名流程">${I.edit}</button>
            <button type="button" class="subflow-act-btn danger" data-delete-subflow="${f.id}" title="删除流程">${I.trash}</button>
          </div>
        </div>
      `;
    }).join('');

    const nodesHtml = activeFlow ? activeFlow.nodes.map(n => {
      const meta = getNodeTypeMeta(n.nodeType);
      const isJump = n.nodeType === 301;
      const allTarget = n.branches ? (n.branches.find(b => b.targetNodeId) || {}).targetNodeId : null;
      const ports = isJump
        ? `<div class="flow-node-jump-foot"><span>${getJumpDesc(n)}</span><span class="badge badge-neutral" style="font-size:11px;">双击编辑</span></div>`
        : `<div class="flow-node-ports">
            ${n.allBranchSwitch
              ? `<span class="port-tag port-accept ${allTarget ? 'has-link' : ''}" data-port-node="${n.id}" data-port-branch="all">全部（全量流转）</span>`
              : (n.branches || []).filter(b => b.checked).map(b => `<span class="port-tag ${getBranchStyle(b).cls} ${b.targetNodeId ? 'has-link' : ''}" data-port-node="${n.id}" data-port-branch="${b.id}">${b.title}</span>`).join('')
            }
          </div>`;
      return `
        <div class="flow-node ${state.selectedNodeId === n.id ? 'selected' : ''}"
             data-node-id="${n.id}"
             style="left:${n.x}px;top:${n.y}px;">
          <div class="flow-node-head">
            <div class="flow-node-title truncate">
              <span class="flow-node-type-dot" style="background:${meta.color}"></span>
              <span class="truncate">${n.name}</span>
            </div>
            <div class="node-badges">
              ${renderNodeBadges(n)}
              <button type="button" class="btn-icon" data-edit-node="${n.id}" style="width:22px;height:22px;" title="配置节点">${I.edit}</button>
            </div>
          </div>
          <div class="flow-node-body">${n.aiword || '未填写播报话术'}</div>
          ${ports}
        </div>
      `;
    }).join('') : '';

    // 移动端专属节点流卡片（避免小屏强行拖拽画布）
    const mobileListHtml = activeFlow ? activeFlow.nodes.map(n => {
      const meta = getNodeTypeMeta(n.nodeType);
      const isJump = n.nodeType === 301;
      return `
        <div class="card" style="padding:12px;display:flex;flex-direction:column;gap:8px;">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;">
            <div style="display:flex;align-items:center;gap:6px;font-weight:600;font-size:14px;">
              <span class="flow-node-type-dot" style="background:${meta.color}"></span>
              <span>${n.name}</span>
              <span class="badge badge-neutral" style="font-size:11px;">${meta.label}</span>
            </div>
            <div class="node-badges">${renderNodeBadges(n)}</div>
          </div>
          <div style="font-size:13px;color:var(--text-secondary);">${n.aiword}</div>
          <div style="display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:8px;padding-top:8px;border-top:1px solid var(--border);">
            <div style="display:flex;flex-wrap:wrap;gap:4px;">
              ${isJump
                ? `<span class="badge badge-success">${getJumpDesc(n)}</span>`
                : (n.allBranchSwitch ? '<span class="port-tag port-accept">全部</span>' : (n.branches || []).filter(b => b.checked).map(b => `<span class="port-tag ${getBranchStyle(b).cls}">${b.title}</span>`).join(''))
              }
            </div>
            <button type="button" class="btn btn-sm btn-soft" data-edit-node="${n.id}">${I.edit} 配置节点</button>
          </div>
        </div>
      `;
    }).join('') : '';

    const legendPop = state.legendOpen ? `
      <div class="card" style="position:absolute;bottom:58px;left:50%;transform:translateX(-50%);padding:12px 14px;width:290px;z-index:25;box-shadow:var(--shadow-lg);">
        <div style="font-weight:600;font-size:13px;margin-bottom:8px;display:flex;justify-content:space-between;align-items:center;">
          <span>节点状态角标图例</span>
          <button type="button" id="close-legend-btn" class="btn-icon" style="width:24px;height:24px;">${I.close}</button>
        </div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;font-size:12px;">
          <div style="display:flex;align-items:center;gap:6px;"><span class="node-mini-badge" style="background:var(--danger-soft);color:var(--danger)">●</span> 待录音</div>
          <div style="display:flex;align-items:center;gap:6px;"><span class="node-mini-badge" style="background:var(--primary-soft);color:var(--primary)">♪</span> 已设置录音</div>
          <div style="display:flex;align-items:center;gap:6px;"><span class="node-mini-badge" style="background:var(--primary-soft);color:var(--primary)">⚡</span> 已设置打断</div>
          <div style="display:flex;align-items:center;gap:6px;"><span class="node-mini-badge" style="background:var(--success-soft);color:var(--success)">A</span> 设置客户等级</div>
        </div>
      </div>
    ` : '';

    const showMobileList = isMobile && state.mobileViewMode === 'list';

    return `
      <div class="flow-workspace">
        <!-- 左侧子流程列表 -->
        <aside class="subflow-sidebar">
          <button type="button" id="add-subflow-btn" class="btn btn-primary btn-sm" style="flex-shrink:0;">
            ${I.plus} 添加${flowType === 10 ? '主流程' : '多轮流程'}
          </button>
          ${subflowHtml || '<div style="font-size:12px;color:var(--text-muted);padding:12px 6px;">暂无子流程</div>'}
        </aside>

        <!-- 中间编排工作区 -->
        <div class="canvas-stage">
          <div class="palette-bar">
            <div class="palette-items">
              <button type="button" class="palette-chip" data-add-node="101"><span class="flow-node-type-dot" style="background:var(--primary)"></span>+ 语音节点</button>
              <button type="button" class="palette-chip" data-add-node="102"><span class="flow-node-type-dot" style="background:#8b5cf6"></span>+ 采集节点</button>
              <button type="button" class="palette-chip" data-add-node="103"><span class="flow-node-type-dot" style="background:#0ea5e9"></span>+ 文字节点</button>
              <button type="button" class="palette-chip" data-add-node="104"><span class="flow-node-type-dot" style="background:var(--warning)"></span>+ IVR节点</button>
              <button type="button" class="palette-chip" data-add-node="301"><span class="flow-node-type-dot" style="background:var(--success)"></span>+ 跳转节点</button>
            </div>
            <div style="display:flex;align-items:center;gap:6px;flex-shrink:0;">
              <span class="info-tip" tabindex="0">i<span class="tip-pop">点击上方节点可添加到画布；单击连线可点中点 × 或按 Delete 删除；按住任意出口按钮拖向其他节点可快速连线；双击节点打开右侧配置抽屉。</span></span>
              ${isMobile ? `
                <div class="view-toggle" style="width:124px;">
                  <button type="button" data-mflow-mode="list" class="${state.mobileViewMode === 'list' ? 'active' : ''}">卡片流</button>
                  <button type="button" data-mflow-mode="canvas" class="${state.mobileViewMode === 'canvas' ? 'active' : ''}">画布</button>
                </div>
              ` : ''}
            </div>
          </div>

          ${showMobileList
            ? `<div class="mobile-flow-list" style="display:flex;">${mobileListHtml}</div>`
            : `
              <div class="canvas-viewport" id="flow-canvas-viewport">
                <div class="canvas-world" id="flow-canvas-world" style="transform:scale(${state.zoom / 100});">
                  ${renderEmptyEdgesSvg()}
                  ${nodesHtml}
                </div>
              </div>
              ${legendPop}
              <div class="flow-bottom-bar">
                <button type="button" id="toggle-legend-btn" class="btn btn-sm" style="border-radius:999px;" title="图例说明">?</button>
                <button type="button" id="zoom-out-btn" class="btn btn-sm" style="border-radius:999px;">−</button>
                <span class="tabular" style="font-size:12px;min-width:42px;text-align:center;font-weight:600;">${state.zoom}%</span>
                <button type="button" id="zoom-in-btn" class="btn btn-sm" style="border-radius:999px;">+</button>
                <button type="button" id="zoom-fit-btn" class="btn btn-sm desktop-only" style="border-radius:999px;">重置</button>
                <button type="button" id="save-layout-btn" class="btn btn-sm btn-primary" style="border-radius:999px;">保存布局</button>
              </div>
            `
          }
        </div>
      </div>
      ${renderNodeDrawer()}
      ${renderBranchModal()}
    `;
  }

  function findEditingNode() {
    if (!state.editingNodeId) return null;
    const flow = getActiveFlow();
    if (!flow) return null;
    return flow.nodes.find(n => n.id === state.editingNodeId) || null;
  }

  function renderNodeDrawer() {
    const node = findEditingNode();
    if (!node) return '';
    const I = window.AICallData.ICONS;
    const isJump = node.nodeType === 301;
    const mainFlows = getFlows(10);

    if (isJump) {
      return `
        <div class="overlay-backdrop" id="node-drawer-backdrop">
          <div class="drawer-panel" role="dialog" aria-label="编辑跳转节点">
            <div class="drawer-head">
              <div style="display:flex;align-items:center;gap:8px;">
                <span class="badge badge-success">跳转节点</span>
                <h3 style="font-size:15px;font-weight:700;">编辑跳转节点</h3>
              </div>
              <button type="button" id="close-node-drawer" class="btn-icon">${I.close}</button>
            </div>
            <div class="drawer-body">
              <div class="form-grid-2">
                <div>
                  <label class="field-label">节点名称</label>
                  <input id="dn-name" class="input" value="${node.name}" />
                </div>
                <div>
                  <label class="field-label">标签名称</label>
                  <input id="dn-tag" class="input" value="${node.tag || ''}" placeholder="选填，用于数据筛选" />
                </div>
              </div>

              <div class="form-section">
                <div class="form-section-title">
                  <span>话术描述</span>
                  <label style="display:inline-flex;align-items:center;gap:6px;font-size:12px;font-weight:500;cursor:pointer;">
                    <input type="checkbox" id="dn-llm" ${node.enabledLlm ? 'checked' : ''} /> 切换到大模型回答
                  </label>
                </div>
                <textarea id="dn-aiword" class="textarea" maxlength="200">${node.aiword || ''}</textarea>
                <div style="display:flex;align-items:center;justify-content:space-between;">
                  <div style="display:flex;gap:6px;">
                    <button type="button" class="btn btn-sm" data-audio-act="play">${I.volume} 试听</button>
                    <button type="button" class="btn btn-sm" data-audio-act="upload">${I.upload} 上传</button>
                    <button type="button" class="btn btn-sm" data-audio-act="record">${I.mic} 录制</button>
                  </div>
                  <span class="tabular" style="font-size:12px;color:var(--text-muted);">${(node.aiword || '').length} / 200</span>
                </div>
              </div>

              <div class="form-section">
                <div class="form-section-title">跳转策略</div>
                <div>
                  <label class="field-label"><span class="req">*</span>跳转到</label>
                  <select id="dn-jumptype" class="select">
                    <option value="hangup" ${node.jumpType === 'hangup' ? 'selected' : ''}>挂机</option>
                    <option value="next" ${node.jumpType === 'next' ? 'selected' : ''}>下一主动流程</option>
                    <option value="specified" ${node.jumpType === 'specified' ? 'selected' : ''}>指定主动流程</option>
                    <option value="transfer" ${node.jumpType === 'transfer' ? 'selected' : ''}>转人工</option>
                  </select>
                </div>
                <div id="dn-jumpflow-wrap" style="display:${node.jumpType === 'specified' ? 'block' : 'none'};">
                  <label class="field-label"><span class="req">*</span>目标流程</label>
                  <select id="dn-jumpflow" class="select">
                    ${mainFlows.map(f => `<option value="${f.id}" ${node.jumpTargetFlowId === f.id ? 'selected' : ''}>${f.name}</option>`).join('')}
                  </select>
                </div>
              </div>

              <div class="form-section">
                <div class="form-section-title">其他设置</div>
                <div style="display:flex;flex-direction:column;gap:10px;">
                  <div style="display:flex;align-items:center;gap:10px;">
                    <label style="display:inline-flex;align-items:center;gap:6px;min-width:110px;font-size:13px;">
                      <input type="checkbox" id="dn-break" ${node.isBreak ? 'checked' : ''} /> 允许打断
                    </label>
                    <select id="dn-jump-breakmode" class="select" ${node.isBreak ? '' : 'disabled'}>
                      <option value="default" ${node.jumpBreakMode === 'default' ? 'selected' : ''}>默认</option>
                      <option value="after_ai" ${node.jumpBreakMode === 'after_ai' ? 'selected' : ''}>仅判定AI说话完成后的客户说话内容</option>
                    </select>
                  </div>
                  <div style="display:flex;align-items:center;gap:10px;">
                    <label style="display:inline-flex;align-items:center;gap:6px;min-width:110px;font-size:13px;">
                      <input type="checkbox" id="dn-setgrade" ${node.setGrade ? 'checked' : ''} /> 设置客户等级
                    </label>
                    <select id="dn-grade" class="select" ${node.setGrade ? '' : 'disabled'}>
                      ${window.AICallData.GRADES.map(g => `<option value="${g}" ${node.grade === g ? 'selected' : ''}>${g}</option>`).join('')}
                    </select>
                  </div>
                  <div style="display:flex;align-items:center;gap:10px;">
                    <label style="display:inline-flex;align-items:center;gap:6px;min-width:110px;font-size:13px;">
                      <input type="checkbox" id="dn-sendsms" ${node.sendSms ? 'checked' : ''} /> 发送短信
                    </label>
                    <select id="dn-sms" class="select" ${node.sendSms ? '' : 'disabled'}>
                      ${window.AICallData.SMS_TEMPLATES.map(t => `<option value="${t.id}" ${node.smsTemplateId === t.id ? 'selected' : ''}>${t.name}</option>`).join('')}
                    </select>
                  </div>
                </div>
              </div>
            </div>
            <div class="drawer-foot">
              <button type="button" id="delete-node-btn" class="btn btn-danger" style="margin-right:auto;">删除节点</button>
              <button type="button" id="cancel-node-drawer" class="btn">取消</button>
              <button type="button" id="confirm-node-drawer" class="btn btn-primary">确认</button>
            </div>
          </div>
        </div>
      `;
    }

    // 普通语音 / 采集 / 文字 / IVR 节点抽屉
    const meta = getNodeTypeMeta(node.nodeType);
    const sysBranches = (node.branches || []).filter(b => !b.custom);
    const customBranches = (node.branches || []).filter(b => b.custom);

    return `
      <div class="overlay-backdrop" id="node-drawer-backdrop">
        <div class="drawer-panel" role="dialog" aria-label="编辑普通节点">
          <div class="drawer-head">
            <div style="display:flex;align-items:center;gap:8px;">
              <span class="badge badge-primary">${meta.label}</span>
              <h3 style="font-size:15px;font-weight:700;">编辑普通节点</h3>
            </div>
            <button type="button" id="close-node-drawer" class="btn-icon">${I.close}</button>
          </div>

          <div class="drawer-body">
            <div class="form-grid-2">
              <div>
                <label class="field-label">节点名称</label>
                <input id="dn-name" class="input" value="${node.name}" />
              </div>
              <div>
                <label class="field-label">标签名称</label>
                <input id="dn-tag" class="input" value="${node.tag || ''}" placeholder="选填，用于通话分析" />
              </div>
            </div>

            <!-- 节点话术 -->
            <div class="form-section">
              <div class="form-section-title">
                <span>节点话术</span>
                <label style="display:inline-flex;align-items:center;gap:6px;font-size:12px;font-weight:500;cursor:pointer;">
                  <input type="checkbox" id="dn-llm" ${node.enabledLlm ? 'checked' : ''} /> 切换到大模型回答
                </label>
              </div>
              <textarea id="dn-aiword" class="textarea" maxlength="200">${node.aiword || ''}</textarea>
              <div style="display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:6px;">
                <div style="display:flex;flex-wrap:wrap;gap:6px;">
                  <button type="button" class="btn btn-sm" data-audio-act="play">${I.volume} 试听</button>
                  <button type="button" class="btn btn-sm" data-audio-act="upload">${I.upload} 上传</button>
                  <button type="button" class="btn btn-sm" data-audio-act="record">${I.mic} 录制</button>
                  <button type="button" class="btn btn-sm btn-soft" id="add-extra-word-btn">${I.plus} 新建话术</button>
                </div>
                <span class="tabular" style="font-size:12px;color:var(--text-muted);">${(node.aiword || '').length} / 200</span>
              </div>
              ${(node.extraWords || []).length ? `
                <div style="font-size:12px;color:var(--text-secondary);padding-top:6px;border-top:1px dashed var(--border);">
                  已配置 ${node.extraWords.length} 条轮播备用话术
                </div>
              ` : ''}
            </div>

            <!-- 回答分支 -->
            <div class="form-section">
              <div class="form-section-title">
                <span style="display:inline-flex;align-items:center;gap:6px;">
                  回答分支
                  <span class="info-tip" tabindex="0">i<span class="tip-pop">开启“全部”后无视关键词直接流转；关闭后按各勾选分支的关键词与问法路由，点击铅笔图标可编辑关键词与正则测试。</span></span>
                </span>
                <div style="display:flex;align-items:center;gap:8px;font-size:12px;font-weight:500;">
                  <span>全部流转</span>
                  <button type="button" id="dn-allbranch-switch" class="el-switch primary ${node.allBranchSwitch ? 'on' : ''}" aria-label="全部流转开关"></button>
                </div>
              </div>

              ${node.allBranchSwitch ? `
                <div class="badge badge-primary" style="align-self:flex-start;">已开启全部流转，客户任意回答均进入统一出口</div>
              ` : `
                <div class="branch-grid">
                  ${sysBranches.map(b => {
                    const idx = node.branches.indexOf(b);
                    const kwCount = b.keys ? b.keys.split(',').filter(Boolean).length : 0;
                    return `
                      <div class="branch-item">
                        <label style="display:inline-flex;align-items:center;gap:6px;cursor:pointer;min-width:0;">
                          <input type="checkbox" data-branch-check="${idx}" ${b.checked ? 'checked' : ''} ${b.locked ? 'disabled' : ''} />
                          <span class="truncate">${b.title}</span>
                          <span class="badge badge-neutral tabular" style="font-size:11px;padding:0 5px;">${kwCount}</span>
                        </label>
                        <button type="button" class="btn-icon" style="width:26px;height:26px;flex-shrink:0;" data-edit-branch="${idx}" title="修改分支">${I.edit}</button>
                      </div>
                    `;
                  }).join('')}
                </div>

                <div style="display:flex;align-items:center;justify-content:space-between;padding-top:6px;">
                  <span style="font-size:12px;font-weight:600;color:var(--text-secondary);">自定义回答分支</span>
                  <button type="button" id="add-custom-branch-btn" class="btn btn-sm btn-soft">${I.plus} 新建分支</button>
                </div>
                <div class="branch-grid">
                  ${customBranches.map(b => {
                    const idx = node.branches.indexOf(b);
                    const kwCount = b.keys ? b.keys.split(',').filter(Boolean).length : 0;
                    return `
                      <div class="branch-item">
                        <label style="display:inline-flex;align-items:center;gap:6px;cursor:pointer;min-width:0;">
                          <input type="checkbox" data-branch-check="${idx}" ${b.checked ? 'checked' : ''} />
                          <span class="truncate">${b.title}</span>
                          <span class="badge badge-neutral tabular" style="font-size:11px;padding:0 5px;">${kwCount}</span>
                        </label>
                        <div style="display:flex;gap:2px;flex-shrink:0;">
                          <button type="button" class="btn-icon" style="width:26px;height:26px;" data-edit-branch="${idx}" title="修改分支">${I.edit}</button>
                          <button type="button" class="btn-icon" style="width:26px;height:26px;color:var(--danger);" data-del-branch="${idx}" title="删除分支">${I.trash}</button>
                        </div>
                      </div>
                    `;
                  }).join('') || '<div style="font-size:12px;color:var(--text-muted);grid-column:1/-1;">暂无自定义分支</div>'}
                </div>
              `}
            </div>

            <!-- 优先设置 -->
            <div class="form-section">
              <div class="form-section-title">优先设置</div>
              <div style="display:flex;flex-wrap:wrap;align-items:center;gap:14px;font-size:13px;">
                <span style="color:var(--text-secondary);min-width:74px;">未识别优先</span>
                <label style="display:inline-flex;align-items:center;gap:5px;"><input type="radio" name="dn-unknow" value="node" ${node.unknowPriority === 'node' ? 'checked' : ''} /> 本节点优先</label>
                <label style="display:inline-flex;align-items:center;gap:5px;"><input type="radio" name="dn-unknow" value="kb" ${node.unknowPriority === 'kb' ? 'checked' : ''} /> 知识库优先</label>
              </div>
              <div style="display:flex;align-items:center;gap:10px;font-size:13px;">
                <label style="display:inline-flex;align-items:center;gap:6px;min-width:96px;">
                  <input type="checkbox" id="dn-repeat" ${node.repeatEnable ? 'checked' : ''} /> 重复此句
                </label>
                <input type="number" id="dn-repeat-count" class="input tabular" style="width:110px;" min="0" max="5" value="${node.repeatCount || 0}" ${node.repeatEnable ? '' : 'disabled'} />
                <span style="font-size:12px;color:var(--text-muted);">次</span>
              </div>
            </div>

            <!-- 其他设置 -->
            <div class="form-section">
              <div class="form-section-title">其他设置</div>
              <div style="display:flex;flex-direction:column;gap:10px;">
                <div style="display:flex;flex-direction:column;gap:8px;">
                  <div style="display:flex;align-items:center;gap:10px;">
                    <label style="display:inline-flex;align-items:center;gap:6px;min-width:110px;font-size:13px;">
                      <input type="checkbox" id="dn-break" ${node.isBreak ? 'checked' : ''} /> 允许打断
                    </label>
                    <select id="dn-breakmode" class="select" ${node.isBreak ? '' : 'disabled'}>
                      ${window.AICallData.INTERRUPT_MODES.map(m => `<option value="${m.value}" ${node.breakMode === m.value ? 'selected' : ''}>${m.label}</option>`).join('')}
                    </select>
                  </div>
                  <div class="break-pct-row">
                    <span>录音播报至</span>
                    <input type="number" id="dn-breakpct" class="input tabular" style="width:74px;padding:4px 8px;" min="0" max="100" value="${node.breakPercent || 0}" ${node.isBreak ? '' : 'disabled'} />
                    <span>% 之前不支持打断</span>
                  </div>
                </div>

                <div style="display:flex;align-items:center;gap:10px;">
                  <label style="display:inline-flex;align-items:center;gap:6px;min-width:110px;font-size:13px;">
                    <input type="checkbox" id="dn-setgrade" ${node.setGrade ? 'checked' : ''} /> 设置客户等级
                  </label>
                  <select id="dn-grade" class="select" ${node.setGrade ? '' : 'disabled'}>
                    ${window.AICallData.GRADES.map(g => `<option value="${g}" ${node.grade === g ? 'selected' : ''}>${g}</option>`).join('')}
                  </select>
                </div>

                <div style="display:flex;align-items:center;gap:10px;">
                  <label style="display:inline-flex;align-items:center;gap:6px;min-width:110px;font-size:13px;">
                    <input type="checkbox" id="dn-speed-en" ${node.speedEnable ? 'checked' : ''} /> Bot反应速度
                  </label>
                  <select id="dn-speed" class="select" ${node.speedEnable ? '' : 'disabled'}>
                    ${window.AICallData.RESPONSE_SPEEDS.map(s => `<option value="${s.value}" ${node.responseSpeed === s.value ? 'selected' : ''}>${s.label}</option>`).join('')}
                  </select>
                </div>

                <div style="display:flex;align-items:center;gap:10px;">
                  <label style="display:inline-flex;align-items:center;gap:6px;min-width:110px;font-size:13px;">
                    <input type="checkbox" id="dn-sendsms" ${node.sendSms ? 'checked' : ''} /> 发送短信
                  </label>
                  <select id="dn-sms" class="select" ${node.sendSms ? '' : 'disabled'}>
                    ${window.AICallData.SMS_TEMPLATES.map(t => `<option value="${t.id}" ${node.smsTemplateId === t.id ? 'selected' : ''}>${t.name}</option>`).join('')}
                  </select>
                </div>
              </div>
            </div>
          </div>

          <div class="drawer-foot">
            <button type="button" id="delete-node-btn" class="btn btn-danger" style="margin-right:auto;">删除节点</button>
            <button type="button" id="cancel-node-drawer" class="btn">取消</button>
            <button type="button" id="confirm-node-drawer" class="btn btn-primary">确认</button>
          </div>
        </div>
      </div>
    `;
  }

  function renderBranchModal() {
    if (state.editingBranchIdx === null) return '';
    const node = findEditingNode();
    if (!node || !node.branches || !node.branches[state.editingBranchIdx]) return '';
    const b = node.branches[state.editingBranchIdx];
    const I = window.AICallData.ICONS;
    const flow = getActiveFlow();
    const kws = (b.keys || '').split(',').map(s => s.trim()).filter(Boolean);

    let testRes = '';
    if (state.branchTestInput.trim()) {
      const matched = kws.find(k => {
        try { return new RegExp(k).test(state.branchTestInput.trim()); } catch (e) { return state.branchTestInput.includes(k); }
      });
      testRes = matched
        ? `<span class="badge badge-success">命中规则：${matched}</span>`
        : '<span class="badge badge-danger">未命中当前分支关键词</span>';
    }

    return `
      <div class="modal-backdrop" id="branch-modal-backdrop">
        <div class="modal-card" role="dialog" aria-label="修改分支">
          <div class="drawer-head">
            <h3 style="font-size:15px;font-weight:700;">修改分支</h3>
            <button type="button" id="close-branch-modal" class="btn-icon">${I.close}</button>
          </div>
          <div class="drawer-body" style="gap:12px;">
            <div class="form-grid-2">
              <div>
                <label class="field-label"><span class="req">*</span>分支名称</label>
                <input id="bm-title" class="input" value="${b.title}" />
              </div>
              <div>
                <label class="field-label"><span class="req">*</span>分支属性</label>
                <select id="bm-attr" class="select">
                  ${['肯定', '否定', '拒绝', '默认'].map(a => `<option value="${a}" ${b.attr === a ? 'selected' : ''}>${a}</option>`).join('')}
                </select>
              </div>
            </div>

            <div>
              <label class="field-label">连线目标节点</label>
              <select id="bm-target" class="select">
                <option value="">暂不连接目标节点</option>
                ${(flow ? flow.nodes : []).filter(n => n.id !== node.id).map(n => `<option value="${n.id}" ${b.targetNodeId === n.id ? 'selected' : ''}>${n.name} (${getNodeTypeMeta(n.nodeType).label})</option>`).join('')}
              </select>
            </div>

            <div>
              <div class="field-label" style="justify-content:space-between;">
                <span><span class="req">*</span>关键词（英文逗号分隔，支持正则）</span>
                <div style="display:flex;gap:6px;">
                  <button type="button" id="bm-copy-kw" class="btn btn-sm">复制全部</button>
                  <button type="button" id="bm-clear-kw" class="btn btn-sm">清空</button>
                </div>
              </div>
              <textarea id="bm-keys" class="textarea" style="min-height:68px;">${b.keys || ''}</textarea>
              <div style="display:flex;align-items:center;gap:8px;margin-top:8px;">
                <input id="bm-test-input" class="input" placeholder="输入客户语句即时验证关键词命中..." value="${state.branchTestInput}" />
                <button type="button" id="bm-test-btn" class="btn btn-sm btn-soft">匹配校验</button>
              </div>
              ${testRes ? `<div style="margin-top:6px;">${testRes}</div>` : ''}
            </div>

            <div>
              <label class="field-label">客户问法（回车分隔，上限 5000 字）</label>
              <textarea id="bm-ask" class="textarea" maxlength="5000">${b.ask || ''}</textarea>
            </div>

            <div>
              <label class="field-label">得分（质检 / 考试评分场景）</label>
              <input id="bm-score" type="number" class="input tabular" style="width:140px;" value="${b.score || 0}" />
            </div>
          </div>
          <div class="drawer-foot">
            <button type="button" id="cancel-branch-modal" class="btn">取消</button>
            <button type="button" id="save-branch-modal" class="btn btn-primary">确定</button>
          </div>
        </div>
      </div>
    `;
  }

  function bindEvents(rerender, markNeedsReload, showToast) {
    // 切换子流程
    document.querySelectorAll('[data-subflow-id]').forEach(el => {
      el.addEventListener('click', e => {
        if (e.target.closest('button') || e.target.closest('input')) return;
        state.activeFlowId = Number(el.dataset.subflowId);
        state.selectedNodeId = null;
        state.selectedEdge = null;
        state.renamingSubflowId = null;
        rerender();
      });
    });

    // 重命名子流程
    document.querySelectorAll('[data-rename-subflow]').forEach(btn => {
      btn.addEventListener('click', e => {
        e.stopPropagation();
        state.renamingSubflowId = Number(btn.dataset.renameSubflow);
        rerender();
        const inp = document.getElementById('rename-subflow-input');
        if (inp) { inp.focus(); inp.select(); }
      });
    });
    const commitRename = () => {
      const list = getFlows(state.flowType);
      const target = list.find(f => f.id === state.renamingSubflowId);
      const inp = document.getElementById('rename-subflow-input');
      if (target && inp && inp.value.trim()) {
        target.name = inp.value.trim();
        markNeedsReload();
        showToast('流程已重命名为「' + target.name + '」');
      }
      state.renamingSubflowId = null;
      rerender();
    };
    document.getElementById('save-rename-subflow')?.addEventListener('click', e => { e.stopPropagation(); commitRename(); });
    document.getElementById('rename-subflow-input')?.addEventListener('keydown', e => {
      if (e.key === 'Enter') commitRename();
      if (e.key === 'Escape') { state.renamingSubflowId = null; rerender(); }
    });

    // 删除子流程
    document.querySelectorAll('[data-delete-subflow]').forEach(btn => {
      btn.addEventListener('click', e => {
        e.stopPropagation();
        const list = getFlows(state.flowType);
        const delId = Number(btn.dataset.deleteSubflow);
        if (state.flowType === 10 && list.length <= 1) {
          showToast('主流程至少保留 1 个子流程');
          return;
        }
        const idx = list.findIndex(f => f.id === delId);
        if (idx === -1) return;
        const [removed] = list.splice(idx, 1);
        if (state.activeFlowId === delId) {
          state.activeFlowId = list.length ? list[0].id : null;
          state.selectedNodeId = null;
        }
        markNeedsReload();
        showToast('已删除流程「' + removed.name + '」');
        rerender();
      });
    });

    // 新增子流程
    const addSubBtn = document.getElementById('add-subflow-btn');
    if (addSubBtn) {
      addSubBtn.addEventListener('click', () => {
        const list = getFlows(state.flowType);
        const newId = Date.now() % 100000;
        const name = (state.flowType === 10 ? '跟进子流程 ' : '多轮问答 ') + (list.length + 1);
        list.push({
          id: newId,
          name,
          nodes: [{
            id: newId + 1, name: '开场语音节点', tag: '新建节点', nodeType: 101, x: 300, y: 60,
            aiword: '您好，请补充该环节的播报话术内容。', extraWords: [], isRecord: 0, enabledLlm: false,
            allBranchSwitch: false, unknowPriority: 'node', repeatEnable: false, repeatCount: 0,
            isBreak: true, breakMode: 3, breakPercent: 20, setGrade: false, grade: 'C类(很少)',
            speedEnable: false, responseSpeed: 1004, sendSms: false, smsTemplateId: 101,
            branches: [
              { id: 1, title: '肯定', sysName: 'SYS_ACCEPT', attr: '肯定', checked: true, keys: '可以,好的,是的', ask: '', score: 5, targetNodeId: null },
              { id: 2, title: '拒绝', sysName: 'SYS_REFUSE', attr: '拒绝', checked: true, keys: '不需要,不用了', ask: '', score: 0, targetNodeId: null },
              { id: 3, title: '未识别', sysName: 'SYS_UNKNOW', attr: '默认', checked: true, locked: true, keys: '未匹配兜底', ask: '', score: 0, targetNodeId: null }
            ]
          }]
        });
        state.activeFlowId = newId;
        markNeedsReload();
        showToast('已新增子流程「' + name + '」');
        rerender();
      });
    }

    // 移动端视图切换
    document.querySelectorAll('[data-mflow-mode]').forEach(btn => {
      btn.addEventListener('click', () => {
        state.mobileViewMode = btn.dataset.mflowMode;
        rerender();
      });
    });

    // 从顶部面板添加 5 类节点
    document.querySelectorAll('[data-add-node]').forEach(btn => {
      btn.addEventListener('click', () => {
        const flow = getActiveFlow();
        if (!flow) return;
        const type = Number(btn.dataset.addNode);
        const meta = getNodeTypeMeta(type);
        const id = Date.now() % 1000000;
        const offset = (flow.nodes.length % 5) * 42;
        const newNode = type === 301
          ? {
              id, name: '新建跳转节点', tag: '', nodeType: 301, x: 180 + offset, y: 120 + offset,
              aiword: '好的，正在为您流转至下一环节。', isRecord: 0, enabledLlm: false,
              jumpType: 'next', jumpTargetFlowId: null, jumpTargetFlowName: '下一主动流程',
              isBreak: false, jumpBreakMode: 'default', setGrade: false, grade: 'C类(很少)', sendSms: false, smsTemplateId: 101
            }
          : {
              id, name: '新建' + meta.label, tag: '', nodeType: type, x: 160 + offset, y: 100 + offset,
              aiword: '请输入该' + meta.label + '的语音或交互内容。', extraWords: [], isRecord: 0, enabledLlm: false,
              allBranchSwitch: false, unknowPriority: 'node', repeatEnable: false, repeatCount: 0,
              isBreak: true, breakMode: 3, breakPercent: 20, setGrade: false, grade: 'C类(很少)',
              speedEnable: false, responseSpeed: 1004, sendSms: false, smsTemplateId: 101,
              branches: [
                { id: id + 1, title: '肯定', sysName: 'SYS_ACCEPT', attr: '肯定', checked: true, keys: '是的,可以,好的', ask: '', score: 5, targetNodeId: null },
                { id: id + 2, title: '否定', sysName: 'SYS_DENY', attr: '否定', checked: true, keys: '不是,没有', ask: '', score: 0, targetNodeId: null },
                { id: id + 3, title: '拒绝', sysName: 'SYS_REFUSE', attr: '拒绝', checked: true, keys: '不需要,挂了', ask: '', score: 0, targetNodeId: null },
                { id: id + 4, title: '未识别', sysName: 'SYS_UNKNOW', attr: '默认', checked: true, locked: true, keys: '未匹配兜底', ask: '', score: 0, targetNodeId: null }
              ]
            };
        flow.nodes.push(newNode);
        state.selectedNodeId = id;
        markNeedsReload();
        showToast('已添加「' + newNode.name + '」，双击或点编辑可配置详情');
        rerender();
      });
    });

    // 缩放/图例/保存布局
    const toggleLegend = document.getElementById('toggle-legend-btn');
    if (toggleLegend) toggleLegend.addEventListener('click', () => { state.legendOpen = !state.legendOpen; rerender(); });
    const closeLegend = document.getElementById('close-legend-btn');
    if (closeLegend) closeLegend.addEventListener('click', () => { state.legendOpen = false; rerender(); });
    const zoomOut = document.getElementById('zoom-out-btn');
    if (zoomOut) zoomOut.addEventListener('click', () => { state.zoom = Math.max(50, state.zoom - 10); rerender(); });
    const zoomIn = document.getElementById('zoom-in-btn');
    if (zoomIn) zoomIn.addEventListener('click', () => { state.zoom = Math.min(140, state.zoom + 10); rerender(); });
    const zoomFit = document.getElementById('zoom-fit-btn');
    if (zoomFit) zoomFit.addEventListener('click', () => { state.zoom = 90; rerender(); });
    const saveLayout = document.getElementById('save-layout-btn');
    if (saveLayout) saveLayout.addEventListener('click', () => { showToast('当前子流程节点坐标与拓扑布局已保存'); });

    // 画布节点：选中（即时切换上下连线动态虚线）、拖拽位置、双击编辑；连线点击删除 & 出口拖线连接
    const flow = getActiveFlow();
    updateEdgesFromDom(flow);

    // SVG 事件委托：选中连线 & 点击中点 × 删除连线
    const svgEl = document.getElementById('flow-edges-svg');
    if (svgEl) {
      svgEl.addEventListener('click', e => {
        const delBtn = e.target.closest('.edge-delete-wrap');
        if (delBtn) {
          e.stopPropagation();
          state.selectedEdge = {
            fromNodeId: Number(delBtn.dataset.delEdgeFrom),
            branchId: delBtn.dataset.delEdgeBranch
          };
          deleteSelectedEdge(flow, markNeedsReload, showToast, rerender);
          return;
        }
        const group = e.target.closest('.flow-edge-group');
        if (group) {
          e.stopPropagation();
          state.selectedNodeId = null;
          document.querySelectorAll('.flow-node.selected').forEach(n => n.classList.remove('selected'));
          state.selectedEdge = {
            fromNodeId: Number(group.dataset.edgeFrom),
            branchId: group.dataset.edgeBranch
          };
          updateEdgesFromDom(flow);
        }
      });
    }

    // 键盘 Delete / Backspace 删除当前选中连线
    if (!state.keyListenerBound) {
      state.keyListenerBound = true;
      window.addEventListener('keydown', e => {
        if (e.key !== 'Delete' && e.key !== 'Backspace') return;
        const tag = (document.activeElement && document.activeElement.tagName || '').toLowerCase();
        if (tag === 'input' || tag === 'textarea' || tag === 'select') return;
        if (state.selectedEdge) {
          e.preventDefault();
          const curFlow = getActiveFlow();
          deleteSelectedEdge(curFlow, markNeedsReload, showToast, rerender);
        }
      });
    }

    // 从出口按钮拖拽拉线连接到目标节点
    const worldEl = document.getElementById('flow-canvas-world');
    document.querySelectorAll('.flow-node-ports .port-tag').forEach(portEl => {
      portEl.addEventListener('mousedown', e => {
        e.stopPropagation();
        if (!worldEl || !flow) return;
        const fromNodeId = Number(portEl.dataset.portNode);
        const branchId = portEl.dataset.portBranch;
        const portRect = getRelativeRect(portEl, worldEl);
        const x1 = portRect.left + portRect.width / 2;
        const y1 = portRect.top + portRect.height + 2;
        const scale = state.zoom / 100;
        let hoveredTargetId = null;

        function onMove(ev) {
          const wRect = worldEl.getBoundingClientRect();
          const x2 = (ev.clientX - wRect.left) / scale;
          const y2 = (ev.clientY - wRect.top) / scale;
          const dy = Math.max(40, Math.abs(y2 - y1) * 0.45);
          const tempPath = document.getElementById('temp-connect-path');
          if (tempPath) {
            tempPath.setAttribute('d', `M ${x1} ${y1} C ${x1} ${y1 + dy}, ${x2} ${y2 - dy}, ${x2} ${y2}`);
          }
          const elUnder = document.elementFromPoint(ev.clientX, ev.clientY);
          const targetNodeEl = elUnder && elUnder.closest('.flow-node');
          const tid = targetNodeEl ? Number(targetNodeEl.dataset.nodeId) : null;
          hoveredTargetId = (tid && tid !== fromNodeId) ? tid : null;
          document.querySelectorAll('.flow-node.drop-target').forEach(n => n.classList.remove('drop-target'));
          if (hoveredTargetId && targetNodeEl) targetNodeEl.classList.add('drop-target');
        }

        function onUp() {
          window.removeEventListener('mousemove', onMove);
          window.removeEventListener('mouseup', onUp);
          const tempPath = document.getElementById('temp-connect-path');
          if (tempPath) tempPath.setAttribute('d', '');
          document.querySelectorAll('.flow-node.drop-target').forEach(n => n.classList.remove('drop-target'));

          if (hoveredTargetId) {
            const srcNode = flow.nodes.find(n => n.id === fromNodeId);
            const tgtNode = flow.nodes.find(n => n.id === hoveredTargetId);
            if (srcNode && tgtNode && srcNode.branches) {
              if (String(branchId) === 'all') {
                if (srcNode.branches[0]) srcNode.branches[0].targetNodeId = hoveredTargetId;
              } else {
                const br = srcNode.branches.find(b => String(b.id) === String(branchId));
                if (br) br.targetNodeId = hoveredTargetId;
              }
              state.selectedEdge = null;
              markNeedsReload();
              showToast(`已连接至「${tgtNode.name}」`);
              rerender();
            }
          }
        }
        window.addEventListener('mousemove', onMove);
        window.addEventListener('mouseup', onUp);
      });
    });

    // 点击画布空白处取消选中节点/连线并恢复静态连线
    const viewport = document.getElementById('flow-canvas-viewport');
    if (viewport) {
      viewport.addEventListener('mousedown', e => {
        if (e.target.closest('.flow-node') || e.target.closest('.flow-edge-group') || e.target.closest('.edge-delete-wrap')) return;
        if (state.selectedNodeId !== null || state.selectedEdge !== null) {
          state.selectedNodeId = null;
          state.selectedEdge = null;
          document.querySelectorAll('.flow-node.selected').forEach(n => n.classList.remove('selected'));
          updateEdgesFromDom(flow);
        }
      });
    }

    document.querySelectorAll('.flow-node').forEach(el => {
      const nid = Number(el.dataset.nodeId);
      el.addEventListener('mousedown', e => {
        if (e.target.closest('button') || e.target.closest('.port-tag')) return;
        state.selectedNodeId = nid;
        state.selectedEdge = null;
        document.querySelectorAll('.flow-node').forEach(n => n.classList.toggle('selected', Number(n.dataset.nodeId) === nid));
        updateEdgesFromDom(flow);
        const node = flow && flow.nodes.find(n => n.id === nid);
        if (!node) return;
        const startX = e.clientX;
        const startY = e.clientY;
        const origX = node.x;
        const origY = node.y;
        const scale = state.zoom / 100;
        let moved = false;

        function onMove(ev) {
          const dx = (ev.clientX - startX) / scale;
          const dy = (ev.clientY - startY) / scale;
          if (Math.abs(dx) > 3 || Math.abs(dy) > 3) moved = true;
          node.x = Math.max(12, Math.round(origX + dx));
          node.y = Math.max(12, Math.round(origY + dy));
          el.style.left = node.x + 'px';
          el.style.top = node.y + 'px';
          updateEdgesFromDom(flow);
        }
        function onUp() {
          window.removeEventListener('mousemove', onMove);
          window.removeEventListener('mouseup', onUp);
          if (moved) markNeedsReload();
        }
        window.addEventListener('mousemove', onMove);
        window.addEventListener('mouseup', onUp);
      });

      el.addEventListener('dblclick', e => {
        if (e.target.closest('button')) return;
        state.editingNodeId = nid;
        state.selectedNodeId = nid;
        rerender();
      });
    });

    // 显性编辑按钮（PC/移动端均可用）
    document.querySelectorAll('[data-edit-node]').forEach(btn => {
      btn.addEventListener('click', e => {
        e.stopPropagation();
        state.editingNodeId = Number(btn.dataset.editNode);
        state.selectedNodeId = state.editingNodeId;
        rerender();
      });
    });

    // 抽屉事件绑定
    const node = findEditingNode();
    if (node) {
      const closeDrawer = () => { state.editingNodeId = null; state.editingBranchIdx = null; rerender(); };
      document.getElementById('close-node-drawer')?.addEventListener('click', closeDrawer);
      document.getElementById('cancel-node-drawer')?.addEventListener('click', closeDrawer);
      document.getElementById('node-drawer-backdrop')?.addEventListener('click', e => {
        if (e.target.id === 'node-drawer-backdrop') closeDrawer();
      });

      // 实时保存文本框并启用联动控件
      const syncLinkToggle = (chkId, targetIds) => {
        const chk = document.getElementById(chkId);
        if (!chk) return;
        chk.addEventListener('change', () => {
          targetIds.forEach(tid => {
            const el = document.getElementById(tid);
            if (el) el.disabled = !chk.checked;
          });
        });
      };
      syncLinkToggle('dn-repeat', ['dn-repeat-count']);
      syncLinkToggle('dn-break', ['dn-breakmode', 'dn-breakpct', 'dn-jump-breakmode']);
      syncLinkToggle('dn-setgrade', ['dn-grade']);
      syncLinkToggle('dn-speed-en', ['dn-speed']);
      syncLinkToggle('dn-sendsms', ['dn-sms']);

      const jumpTypeSel = document.getElementById('dn-jumptype');
      if (jumpTypeSel) {
        jumpTypeSel.addEventListener('change', () => {
          const wrap = document.getElementById('dn-jumpflow-wrap');
          if (wrap) wrap.style.display = jumpTypeSel.value === 'specified' ? 'block' : 'none';
        });
      }

      document.querySelectorAll('[data-audio-act]').forEach(b => {
        b.addEventListener('click', () => {
          const act = b.dataset.audioAct;
          if (act === 'play') showToast('正在试听当前节点语音...');
          if (act === 'upload') { node.isRecord = 1; showToast('本地音频文件已关联到当前节点'); }
          if (act === 'record') showToast('已唤起录音采集面板（支持网页与小程序同步）');
        });
      });

      document.getElementById('add-extra-word-btn')?.addEventListener('click', () => {
        node.extraWords = node.extraWords || [];
        node.extraWords.push('补充轮播话术 #' + (node.extraWords.length + 1));
        showToast('已添加一条轮播备用话术');
        rerender();
      });

      document.getElementById('dn-allbranch-switch')?.addEventListener('click', () => {
        node.allBranchSwitch = !node.allBranchSwitch;
        rerender();
      });

      document.querySelectorAll('[data-branch-check]').forEach(chk => {
        chk.addEventListener('change', () => {
          const idx = Number(chk.dataset.branchCheck);
          node.branches[idx].checked = chk.checked;
        });
      });

      document.getElementById('add-custom-branch-btn')?.addEventListener('click', () => {
        node.branches.push({
          id: Date.now() % 100000, title: '自定义意图' + (node.branches.length + 1),
          sysName: null, attr: '默认', checked: true, custom: true,
          keys: '咨询详情,发资料', ask: '', score: 0, targetNodeId: null
        });
        state.editingBranchIdx = node.branches.length - 1;
        state.branchTestInput = '';
        rerender();
      });

      document.querySelectorAll('[data-edit-branch]').forEach(btn => {
        btn.addEventListener('click', () => {
          state.editingBranchIdx = Number(btn.dataset.editBranch);
          state.branchTestInput = '';
          rerender();
        });
      });

      document.querySelectorAll('[data-del-branch]').forEach(btn => {
        btn.addEventListener('click', () => {
          node.branches.splice(Number(btn.dataset.delBranch), 1);
          rerender();
        });
      });

      document.getElementById('delete-node-btn')?.addEventListener('click', () => {
        if (flow && flow.nodes.length <= 1) {
          showToast('子流程至少保留 1 个节点');
          return;
        }
        flow.nodes = flow.nodes.filter(n => n.id !== node.id);
        state.editingNodeId = null;
        markNeedsReload();
        showToast('节点已删除');
        rerender();
      });

      document.getElementById('confirm-node-drawer')?.addEventListener('click', () => {
        node.name = document.getElementById('dn-name').value.trim() || node.name;
        node.tag = document.getElementById('dn-tag').value.trim();
        node.aiword = document.getElementById('dn-aiword').value.trim();
        node.enabledLlm = document.getElementById('dn-llm').checked;
        node.isBreak = document.getElementById('dn-break').checked;
        node.setGrade = document.getElementById('dn-setgrade').checked;
        node.grade = document.getElementById('dn-grade').value;
        node.sendSms = document.getElementById('dn-sendsms').checked;
        node.smsTemplateId = Number(document.getElementById('dn-sms').value);

        if (node.nodeType === 301) {
          node.jumpType = document.getElementById('dn-jumptype').value;
          node.jumpBreakMode = document.getElementById('dn-jump-breakmode').value;
          if (node.jumpType === 'specified') {
            const fid = Number(document.getElementById('dn-jumpflow').value);
            node.jumpTargetFlowId = fid;
            const tf = getFlows(10).find(f => f.id === fid);
            node.jumpTargetFlowName = tf ? tf.name : '指定流程';
          }
        } else {
          const unk = document.querySelector('input[name="dn-unknow"]:checked');
          if (unk) node.unknowPriority = unk.value;
          node.repeatEnable = document.getElementById('dn-repeat').checked;
          node.repeatCount = Number(document.getElementById('dn-repeat-count').value) || 0;
          node.breakMode = Number(document.getElementById('dn-breakmode').value);
          node.breakPercent = Number(document.getElementById('dn-breakpct').value) || 0;
          node.speedEnable = document.getElementById('dn-speed-en').checked;
          node.responseSpeed = Number(document.getElementById('dn-speed').value);
        }

        state.editingNodeId = null;
        markNeedsReload();
        showToast('节点配置已更新，请点击顶部“重载生效”同步至引擎');
        rerender();
      });
    }

    // 修改分支弹窗事件
    if (state.editingBranchIdx !== null && node) {
      const b = node.branches[state.editingBranchIdx];
      const closeBm = () => { state.editingBranchIdx = null; rerender(); };
      document.getElementById('close-branch-modal')?.addEventListener('click', closeBm);
      document.getElementById('cancel-branch-modal')?.addEventListener('click', closeBm);
      document.getElementById('bm-copy-kw')?.addEventListener('click', () => {
        navigator.clipboard?.writeText(document.getElementById('bm-keys').value);
        showToast('已复制全部分支关键词');
      });
      document.getElementById('bm-clear-kw')?.addEventListener('click', () => {
        document.getElementById('bm-keys').value = '';
      });
      document.getElementById('bm-test-btn')?.addEventListener('click', () => {
        b.keys = document.getElementById('bm-keys').value;
        state.branchTestInput = document.getElementById('bm-test-input').value;
        rerender();
      });
      document.getElementById('save-branch-modal')?.addEventListener('click', () => {
        b.title = document.getElementById('bm-title').value.trim() || b.title;
        b.attr = document.getElementById('bm-attr').value;
        b.keys = document.getElementById('bm-keys').value.trim();
        b.ask = document.getElementById('bm-ask').value.trim();
        b.score = Number(document.getElementById('bm-score').value) || 0;
        const tgt = document.getElementById('bm-target').value;
        b.targetNodeId = tgt ? Number(tgt) : null;
        state.editingBranchIdx = null;
        markNeedsReload();
        showToast('分支「' + b.title + '」已更新');
        rerender();
      });
    }
  }

  return { render, bindEvents, state };
})();
