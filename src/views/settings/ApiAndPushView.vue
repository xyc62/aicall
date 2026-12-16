<template>
  <div class="page-wrap">
    <div class="page-header">
      <div class="page-title-row">
        <h1 class="page-title">对接与推送</h1>
        <InfoTip text="按当前账号独立配置意向推送、下级轮询分配、企业微信消息、第三方 Webhook 回调、拨打间隔及自动清理策略；敏感密钥后端 AES-256-GCM 加密存储。" />
      </div>
      <div class="header-actions">
        <el-button class="mob-touch" @click="loadAll">刷新配置</el-button>
        <el-button class="mob-touch" type="primary" plain @click="docDrawerOpen = true">接口文档</el-button>
      </div>
    </div>

    <div class="app-card tabs-card" v-loading="loading">
      <el-tabs v-model="activeTab" class="push-tabs">
        <!-- Tab 1: 推送设置 -->
        <el-tab-pane label="推送设置" name="push">
          <div class="stack-cards">
            <!-- 1. 话后处理意向推送 -->
            <section class="sub-card">
              <div class="sub-head">
                <div class="sub-title-row">
                  <el-tag type="primary" effect="dark" size="small">话后处理</el-tag>
                  <h2>意向规则命中后推送</h2>
                  <InfoTip text="通话结束完成话后处理后，系统按话术意向规则打标；命中勾选等级即推送站内消息与已绑定渠道。勾选后自动保存。" />
                </div>
                <el-tag size="small" :type="pushForm.intentGrades.length ? 'success' : 'info'" class="tabular">
                  已选 {{ pushForm.intentGrades.length }} 项
                </el-tag>
              </div>
              <el-checkbox-group v-model="pushForm.intentGrades" class="grade-grid" @change="saveIntentAuto">
                <el-checkbox v-for="g in INTENT_GRADES" :key="g" :value="g">{{ g }}</el-checkbox>
              </el-checkbox-group>
            </section>

            <!-- 2. 大模型助手分析推送 -->
            <section class="sub-card">
              <div class="sub-head">
                <div class="sub-title-row">
                  <el-tag type="success" effect="dark" size="small">大模型助手</el-tag>
                  <h2>助手分析完成后推送</h2>
                  <InfoTip text="按大模型助手分析结果触发推送（已由上方意向规则推送过的通话不会重复推送）。勾选立即保存，补充规则支持逗号分隔或正则表达式。" />
                </div>
                <el-tag size="small" :type="pushForm.llmGrades.length || pushForm.llmCustomRule ? 'success' : 'info'" class="tabular">
                  已选 {{ pushForm.llmGrades.length }} 项
                </el-tag>
              </div>
              <el-checkbox-group v-model="pushForm.llmGrades" class="llm-grid" @change="saveLlmGradesAuto">
                <el-checkbox v-for="g in LLM_GRADES" :key="g" :value="g">{{ g }}</el-checkbox>
              </el-checkbox-group>
              <div class="inline-rule-row">
                <el-input
                  v-model="pushForm.llmCustomRule"
                  placeholder="补充规则（逗号分隔或正则，如：优秀,良好,普通）"
                  clearable
                />
                <el-button class="mob-touch" type="primary" :loading="saving.llmRule" @click="saveLlmRule">
                  保存规则
                </el-button>
              </div>
            </section>

            <!-- 3. 分配下级 -->
            <section class="sub-card">
              <div class="sub-head">
                <div class="sub-title-row">
                  <el-tag type="warning" effect="dark" size="small">分配下级</el-tag>
                  <h2>自动轮询分配已拨出客户</h2>
                  <InfoTip text="命中下方意向等级或助手等级后轮流分配给选中的坐席账号；若单个外呼任务已单独配置分配策略，优先按任务配置执行。" />
                </div>
                <el-switch v-model="pushForm.assignEnabled" active-text="启用分配" />
              </div>

              <el-form label-position="top" :disabled="!pushForm.assignEnabled" class="compact-form">
                <div class="form-grid-2">
                  <el-form-item label="分配目标账号">
                    <el-select
                      v-model="pushForm.assignUserIds"
                      multiple
                      collapse-tags
                      collapse-tags-tooltip
                      placeholder="请选择参与轮询分配的坐席账号"
                      style="width: 100%"
                    >
                      <el-option
                        v-for="u in subordinates"
                        :key="u.id"
                        :label="`${u.displayName || u.username} (${u.username})`"
                        :value="u.id"
                      />
                    </el-select>
                  </el-form-item>
                  <el-form-item label="客户数据落库位置">
                    <el-select v-model="pushForm.assignTarget" style="width: 100%">
                      <el-option value="call_only" label="仅推送到 AI 工作台「呼出记录」" />
                      <el-option value="call_and_crm" label="同时推送到「呼出记录」与「客户中心-我的客户」" />
                    </el-select>
                  </el-form-item>
                </div>

                <el-form-item label="按意向等级分配">
                  <el-checkbox-group v-model="pushForm.assignIntentGrades" class="grade-grid">
                    <el-checkbox v-for="g in INTENT_GRADES" :key="g" :value="g">{{ g }}</el-checkbox>
                  </el-checkbox-group>
                </el-form-item>

                <el-form-item label="按助手分析等级分配">
                  <div class="full-col">
                    <el-checkbox-group v-model="pushForm.assignLlmGrades" class="llm-grid">
                      <el-checkbox v-for="g in LLM_GRADES" :key="g" :value="g">{{ g }}</el-checkbox>
                    </el-checkbox-group>
                    <el-input
                      v-model="pushForm.assignLlmCustomRule"
                      placeholder="补充规则（逗号分隔或正则，如：优秀,良好,普通）"
                      clearable
                    />
                  </div>
                </el-form-item>

                <div class="advanced-toggle-row">
                  <el-button link type="primary" :disabled="false" @click="assignAdvancedOpen = !assignAdvancedOpen">
                    {{ assignAdvancedOpen ? '收起高级分配策略' : '展开高级分配策略（在线/未读上限/动态并发）' }}
                  </el-button>
                </div>

                <div v-if="assignAdvancedOpen" class="advanced-box">
                  <div class="adv-row">
                    <div class="adv-label">
                      <span>仅在线坐席参与分配</span>
                      <InfoTip text="开启后仅向当前在线坐席轮询派单；未开启则所有选中账号均参与轮询。" />
                    </div>
                    <el-switch v-model="pushForm.assignOnlineOnly" />
                  </div>

                  <template v-if="pushForm.assignOnlineOnly">
                    <div class="adv-row">
                      <div class="adv-label">
                        <span>当日未读达到上限后跳过</span>
                        <InfoTip text="仅统计当天分给该坐席且未查看的记录数；若所有在线坐席均达上限，继续轮询分配，次日零点重置。" />
                      </div>
                      <div class="adv-control">
                        <el-switch v-model="pushForm.assignUnreadStop" />
                        <el-input-number
                          v-model="pushForm.assignUnreadLimit"
                          :disabled="!pushForm.assignEnabled || !pushForm.assignUnreadStop"
                          :min="1"
                          :max="5000"
                          size="small"
                        />
                        <span class="unit-text">条</span>
                      </div>
                    </div>

                    <div class="adv-row">
                      <div class="adv-label">
                        <span>按在线人数动态修正任务并发</span>
                        <InfoTip text="开启后以「在线坐席数 × 单人并发数」动态覆盖本账号所有外呼任务并发上限（最高优先级）。" />
                      </div>
                      <div class="adv-control">
                        <el-switch v-model="pushForm.assignForceConcurrent" />
                        <el-input-number
                          v-model="pushForm.assignForceConcurrentPer"
                          :disabled="!pushForm.assignEnabled || !pushForm.assignForceConcurrent"
                          :min="1"
                          :max="500"
                          size="small"
                        />
                        <span class="unit-text">路/人</span>
                      </div>
                    </div>
                  </template>
                </div>
              </el-form>

              <div class="card-footer">
                <el-button class="mob-touch" type="primary" :loading="saving.assign" @click="saveAssignConfig">
                  保存分配配置
                </el-button>
              </div>
            </section>
          </div>
        </el-tab-pane>

        <!-- Tab 2: 企业微信 -->
        <el-tab-pane label="企业微信" name="wecom">
          <div class="sub-card">
            <div class="sub-head">
              <div class="sub-title-row">
                <h2>企业微信应用推送</h2>
                <InfoTip text="命中目标意向或大模型等级后，主动将通话摘要与客户信息推送给企业微信指定成员。未填写应用ID时，至少需配置 2 名接收成员。" />
              </div>
              <el-switch v-model="wecomForm.enabled" active-text="启用推送" />
            </div>

            <el-form label-position="top" :disabled="!wecomForm.enabled" class="compact-form">
              <div class="form-grid-3">
                <el-form-item label="CorpId" required>
                  <el-input v-model="wecomForm.corpId" placeholder="请输入企业微信 CorpId" />
                </el-form-item>
                <el-form-item label="CorpSecret" required>
                  <el-input
                    v-model="wecomForm.corpSecret"
                    type="password"
                    show-password
                    placeholder="已保存密钥显示为 ********，保持不变即沿用原密钥"
                  />
                </el-form-item>
                <el-form-item label="应用 ID (AgentId)">
                  <el-input v-model="wecomForm.agentId" placeholder="选填，自建应用 AgentId" />
                </el-form-item>
              </div>

              <el-form-item label="推送意向等级">
                <el-checkbox-group v-model="wecomForm.intentGrades" class="grade-grid">
                  <el-checkbox v-for="g in INTENT_GRADES" :key="g" :value="g">{{ g }}</el-checkbox>
                </el-checkbox-group>
              </el-form-item>

              <el-form-item label="大模型识别等级">
                <div class="full-col">
                  <el-checkbox-group v-model="wecomForm.llmGrades" class="llm-grid">
                    <el-checkbox v-for="g in LLM_GRADES" :key="g" :value="g">{{ g }}</el-checkbox>
                  </el-checkbox-group>
                  <el-input
                    v-model="wecomForm.llmCustomRule"
                    placeholder="补充匹配规则（逗号分隔或正则，如：优秀,良好,普通）"
                    clearable
                  />
                </div>
              </el-form-item>

              <el-form-item label="推送接收成员">
                <div class="member-bar">
                  <div class="member-tags">
                    <el-tag
                      v-for="m in wecomForm.selectedMembers"
                      :key="m.userId"
                      :closable="wecomForm.enabled"
                      @close="removeWecomMember(m.userId)"
                    >
                      {{ m.name }} ({{ m.userId }})
                    </el-tag>
                    <span v-if="!wecomForm.selectedMembers.length" class="muted-text">暂未配置接收成员</span>
                  </div>
                  <el-button class="mob-touch" plain @click="openMemberDialog">配置成员名单</el-button>
                </div>
                <div v-if="wecomWarning" class="warn-hint">{{ wecomWarning }}</div>
              </el-form-item>
            </el-form>

            <div class="card-footer">
              <el-button class="mob-touch" type="primary" :loading="saving.wecom" @click="saveWecom">保存企微配置</el-button>
              <el-button class="mob-touch" :loading="testing.wecom" :disabled="!wecomForm.enabled" @click="runTestWecom">
                测试凭证连通性
              </el-button>
            </div>
          </div>
        </el-tab-pane>

        <!-- Tab 3: Webhook 回调与接口 -->
        <el-tab-pane label="Webhook回调与接口" name="webhook">
          <div class="stack-cards">
            <!-- 卡片1：第三方回调配置 -->
            <section class="sub-card">
              <div class="sub-head">
                <div class="sub-title-row">
                  <h2>第三方 Webhook 回调</h2>
                  <InfoTip text="通话挂机或人工将线索移入客户中心时，服务端以 HTTP POST JSON 推送事件；填写签名密钥后将在 Header 携带 X-AiCall-Timestamp 与 X-AiCall-Signature (HMAC-SHA256)。" />
                </div>
                <el-button link type="primary" @click="docDrawerOpen = true">查看报文规范</el-button>
              </div>

              <el-form label-position="top" class="compact-form">
                <el-form-item label="推送数据范围">
                  <el-radio-group v-model="webhookForm.pushScope">
                    <el-radio value="connected">仅推送已接通数据</el-radio>
                    <el-radio value="all">推送全部拨打数据（含未接通）</el-radio>
                  </el-radio-group>
                </el-form-item>

                <el-form-item label="按意向等级推送">
                  <el-checkbox-group v-model="webhookForm.intentGrades" class="grade-grid">
                    <el-checkbox v-for="g in INTENT_GRADES" :key="g" :value="g">{{ g }}</el-checkbox>
                  </el-checkbox-group>
                </el-form-item>

                <el-form-item label="按大模型助手等级推送">
                  <div class="full-col">
                    <el-checkbox-group v-model="webhookForm.llmGrades" class="llm-grid">
                      <el-checkbox v-for="g in LLM_GRADES" :key="g" :value="g">{{ g }}</el-checkbox>
                    </el-checkbox-group>
                    <el-input
                      v-model="webhookForm.llmCustomRule"
                      placeholder="补充规则（逗号分隔或正则）"
                      clearable
                    />
                  </div>
                </el-form-item>

                <div class="form-grid-2">
                  <el-form-item label="自动拨打完成回调 URL (USER_PHONE_FINISH_NOTIFY)">
                    <el-input v-model="webhookForm.callFinishUrl" placeholder="https://crm.example.com/hooks/call-finish" clearable />
                  </el-form-item>
                  <el-form-item label="移动到客户中心回调 URL (CRM_MOVE_NOTIFY)">
                    <el-input v-model="webhookForm.crmMoveUrl" placeholder="https://crm.example.com/hooks/crm-move" clearable />
                  </el-form-item>
                </div>

                <el-form-item label="签名密钥 (可选 · HMAC-SHA256)">
                  <el-input
                    v-model="webhookForm.signingSecret"
                    type="password"
                    show-password
                    placeholder="填写后请求头附带 X-AiCall-Signature；清空则取消签名"
                    style="max-width: 460px"
                  />
                </el-form-item>
              </el-form>

              <div class="card-footer">
                <el-button class="mob-touch" type="primary" :loading="saving.webhook" @click="saveWebhook">保存回调配置</el-button>
                <el-button
                  class="mob-touch"
                  :loading="testing.callFinish"
                  :disabled="!webhookForm.callFinishUrl.trim()"
                  @click="runTestWebhook('call_finish')"
                >
                  测试拨打完成回调
                </el-button>
                <el-button
                  class="mob-touch"
                  :loading="testing.crmMove"
                  :disabled="!webhookForm.crmMoveUrl.trim()"
                  @click="runTestWebhook('crm_move')"
                >
                  测试移入客户中心回调
                </el-button>
              </div>
            </section>

            <!-- 卡片2：反向回调 - 设为有效客户 -->
            <section class="sub-card">
              <div class="sub-head">
                <div class="sub-title-row">
                  <h2>设为有效客户 · 反向回调地址</h2>
                  <InfoTip text="由第三方业务系统在审核线索后反向 POST 调用本地址（Body 传 phone 或 callUuid），系统将自动把对应通话标记为有效客户。" />
                </div>
                <el-tag size="small" type="info">专属 Token 鉴权</el-tag>
              </div>
              <div class="token-url-row">
                <el-input :model-value="validPhoneCallbackUrl" readonly class="mono-input" />
                <el-button
                  class="mob-touch"
                  type="primary"
                  plain
                  :disabled="!validPhoneToken"
                  @click="copyText(validPhoneCallbackUrl, '回调地址已复制')"
                >
                  复制地址
                </el-button>
                <el-button class="mob-touch" type="danger" plain :loading="rotatingToken" @click="rotateToken">
                  重置 Token
                </el-button>
              </div>
            </section>

            <!-- 卡片3：最近推送与回调日志 -->
            <section class="sub-card">
              <div class="sub-head">
                <div class="sub-title-row">
                  <h2>最近推送与回调日志</h2>
                  <InfoTip text="记录本账号最近的测试推送、Webhook 回调与反向有效客户回调结果，便于排查网络连通性与状态码。" />
                </div>
                <div class="log-actions">
                  <el-button class="mob-touch" size="small" @click="loadLogs">刷新</el-button>
                  <el-button class="mob-touch" size="small" type="danger" plain :disabled="!logs.length" @click="clearLogs">清空</el-button>
                </div>
              </div>

              <el-table v-if="!appStore.isMobile" :data="logs" stripe size="small" style="width: 100%">
                <el-table-column label="时间" width="155" class-name="tabular">
                  <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
                </el-table-column>
                <el-table-column label="通道" width="130">
                  <template #default="{ row }">{{ channelLabel(row.channel) }}</template>
                </el-table-column>
                <el-table-column prop="eventAction" label="事件" width="195" show-overflow-tooltip />
                <el-table-column prop="targetUrl" label="目标地址" min-width="180" show-overflow-tooltip />
                <el-table-column label="状态" width="96" class-name="tabular">
                  <template #default="{ row }">
                    <el-tag size="small" :type="row.success ? 'success' : 'danger'">
                      {{ row.httpStatus || 'ERR' }} · {{ row.success ? '成功' : '失败' }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="耗时" width="76" class-name="tabular">
                  <template #default="{ row }">{{ row.latencyMs }}ms</template>
                </el-table-column>
                <el-table-column label="详情" width="70" align="center">
                  <template #default="{ row }">
                    <el-button link type="primary" size="small" @click="activeLog = row">报文</el-button>
                  </template>
                </el-table-column>
              </el-table>

              <div v-else class="mobile-logs">
                <div v-for="row in logs" :key="row.id" class="mobile-log-item" @click="activeLog = row">
                  <div class="ml-top">
                    <strong>{{ channelLabel(row.channel) }}</strong>
                    <el-tag size="small" :type="row.success ? 'success' : 'danger'">
                      {{ row.httpStatus || 'ERR' }} · {{ row.success ? '成功' : '失败' }}
                    </el-tag>
                  </div>
                  <div class="ml-meta tabular">{{ fmtTime(row.createdAt) }} · {{ row.latencyMs }}ms</div>
                  <div class="ml-url">{{ row.targetUrl }}</div>
                </div>
                <el-empty v-if="!logs.length" :image-size="60" description="暂无推送记录" />
              </div>
            </section>
          </div>
        </el-tab-pane>

        <!-- Tab 4: 更多设置 -->
        <el-tab-pane label="更多设置" name="more">
          <div class="stack-cards">
            <section class="sub-card">
              <div class="sub-head">
                <div class="sub-title-row">
                  <h2>拨打节奏</h2>
                  <InfoTip text="上一通已接通通话挂机后，等待设定间隔再发起下一通呼叫（未接通不计入等待）；设为 0 秒表示不限制。" />
                </div>
              </div>
              <div class="interval-row">
                <span class="field-label">间隔时间（秒）</span>
                <el-input-number v-model="moreForm.dialIntervalSec" :min="0" :max="3600" />
                <el-button class="mob-touch" type="primary" :loading="saving.moreInterval" @click="saveDialInterval">保存</el-button>
              </div>
            </section>

            <section class="sub-card">
              <div class="sub-head">
                <div class="sub-title-row">
                  <h2>凌晨自动清理未接通数据</h2>
                  <InfoTip text="勾选后将在对应星期次日凌晨 03:00 自动清理未接通明细数据；勾选即自动保存。" />
                </div>
                <el-tag size="small" :type="moreForm.cleanupDays.length ? 'warning' : 'info'" class="tabular">
                  已选 {{ moreForm.cleanupDays.length }} 天
                </el-tag>
              </div>
              <el-checkbox-group v-model="moreForm.cleanupDays" class="week-grid" @change="saveCleanupDaysAuto">
                <el-checkbox v-for="w in WEEKDAYS" :key="w.value" :value="w.value">{{ w.label }}</el-checkbox>
              </el-checkbox-group>
            </section>
          </div>
        </el-tab-pane>
      </el-tabs>
    </div>

    <!-- 企业微信成员配置弹窗（使用本地草稿副本，取消不污染表单） -->
    <el-dialog v-model="memberDialogOpen" title="配置企业微信接收成员" width="min(560px, 94vw)" destroy-on-close>
      <div class="member-add-row">
        <el-input v-model="memberDraft.userId" placeholder="成员 UserId（必填）" />
        <el-input v-model="memberDraft.name" placeholder="成员姓名" />
        <el-input v-model="memberDraft.department" placeholder="部门（选填）" />
        <el-button class="mob-touch" type="primary" @click="addDraftWecomMember">添加</el-button>
      </div>
      <el-table :data="memberDraftList" size="small" style="width: 100%; margin-top: 12px" max-height="260">
        <el-table-column prop="userId" label="UserId" min-width="120" />
        <el-table-column prop="name" label="姓名" min-width="110" />
        <el-table-column prop="department" label="部门" min-width="110" />
        <el-table-column label="操作" width="76" align="center">
          <template #default="{ row }">
            <el-button link type="danger" size="small" @click="removeDraftWecomMember(row.userId)">移除</el-button>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="memberDialogOpen = false">取消</el-button>
        <el-button type="primary" @click="confirmMemberDialog">确认名单</el-button>
      </template>
    </el-dialog>

    <!-- 日志报文详情弹窗 -->
    <el-dialog :model-value="!!activeLog" title="推送报文与响应详情" width="min(640px, 94vw)" @close="activeLog = null">
      <div v-if="activeLog" class="log-detail">
        <div class="detail-meta">
          <span>通道：<strong>{{ channelLabel(activeLog.channel) }}</strong></span>
          <span>状态：<strong class="tabular">{{ activeLog.httpStatus || 'ERR' }}</strong></span>
          <span>耗时：<strong class="tabular">{{ activeLog.latencyMs }}ms</strong></span>
        </div>
        <div class="code-title">请求地址</div>
        <pre class="code-block">{{ activeLog.targetUrl }}</pre>
        <div class="code-title">请求报文</div>
        <pre class="code-block">{{ prettyJson(activeLog.requestPreview) }}</pre>
        <div class="code-title">响应内容</div>
        <pre class="code-block">{{ activeLog.responsePreview || '(空)' }}</pre>
      </div>
    </el-dialog>

    <!-- 接口文档抽屉 -->
    <el-drawer v-model="docDrawerOpen" title="Webhook 与开放回调接口规范" :size="appStore.isMobile ? '94%' : '560px'">
      <div class="doc-body">
        <h3>1. 请求方式与验签</h3>
        <p>所有回调均以 <code>POST application/json; charset=utf-8</code> 发送，超时 5 秒。若配置了签名密钥，请求头附带：</p>
        <pre class="code-block">X-AiCall-Event: USER_PHONE_FINISH_NOTIFY
X-AiCall-Timestamp: 1765764000
X-AiCall-Signature: sha256=hex(HMAC_SHA256(secret, timestamp + "." + rawBody))</pre>

        <h3>2. 自动拨打完成事件（USER_PHONE_FINISH_NOTIFY）</h3>
        <pre class="code-block">{{ DOC_CALL_FINISH }}</pre>

        <h3>3. 移动到客户中心事件（CRM_MOVE_NOTIFY）</h3>
        <pre class="code-block">{{ DOC_CRM_MOVE }}</pre>

        <h3>4. 接收端标准响应</h3>
        <pre class="code-block">{"errorCode": 0, "description": "操作成功"}</pre>

        <h3>5. 反向回调：设为有效客户</h3>
        <pre class="code-block">POST {{ validPhoneCallbackUrl }}
Content-Type: application/json

{"phone": "13800138000", "callUuid": "可选通话UUID"}</pre>
      </div>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { integrationApi } from '@/api/integrations'
import { useAppStore } from '@/stores/app'
import InfoTip from '@/components/InfoTip.vue'
import type { AssignableUserItem, PushDeliveryLogItem, WecomMemberItem } from '@/types/domain'

const appStore = useAppStore()

const INTENT_GRADES = [
  'A类(较强)', 'B类(一般)', 'C类(很少)', 'D类(需筛选)',
  'E类(需再次跟进)', 'F类', 'G类', 'H类', 'I类'
]
const LLM_GRADES = ['A', 'B', 'C', 'D', 'E', 'F', '高', '中', '低', '无']
const WEEKDAYS = [
  { value: 1, label: '星期一' },
  { value: 2, label: '星期二' },
  { value: 3, label: '星期三' },
  { value: 4, label: '星期四' },
  { value: 5, label: '星期五' },
  { value: 6, label: '星期六' },
  { value: 7, label: '星期日' }
]

const DOC_CALL_FINISH = `{
  "action": "USER_PHONE_FINISH_NOTIFY",
  "uuid": "call-20261215-001",
  "phone": "13800138000",
  "name": "张先生",
  "intention": 2,
  "grade": "A类(较强)",
  "llmAssistantGrade": "A",
  "llmAssistantOut": "客户同意添加微信进一步沟通",
  "conversationtime": 54,
  "talkRoundCount": 4,
  "hangupParty": "callee",
  "chatList": [
    { "khtype": 0, "khcontent": "您好，这里是智能顾问...", "inserttime": 1765764000000 },
    { "khtype": 1, "khcontent": "发我一份详细资料吧", "inserttime": 1765764008000 }
  ]
}`

const DOC_CRM_MOVE = `{
  "action": "CRM_MOVE_NOTIFY",
  "member_info": {
    "mobile": "13800138000",
    "name": "张先生",
    "grade": "A类(较强)",
    "conversationtime": 54,
    "description": "人工审核后移入客户中心",
    "touchPhoneId": "CALL-10086"
  }
}`

const activeTab = ref<'push' | 'wecom' | 'webhook' | 'more'>('push')
const loading = ref(false)
const assignAdvancedOpen = ref(false)
const memberDialogOpen = ref(false)
const docDrawerOpen = ref(false)
const rotatingToken = ref(false)
const validPhoneToken = ref('')
const subordinates = ref<AssignableUserItem[]>([])
const logs = ref<PushDeliveryLogItem[]>([])
const activeLog = ref<PushDeliveryLogItem | null>(null)
const memberDraftList = ref<WecomMemberItem[]>([])

let intentSeq = 0
let llmGradeSeq = 0
let cleanupSeq = 0

const saving = reactive({
  llmRule: false,
  assign: false,
  wecom: false,
  webhook: false,
  moreInterval: false
})
const testing = reactive({ wecom: false, callFinish: false, crmMove: false })

const pushForm = reactive({
  intentGrades: ['A类(较强)', 'B类(一般)'] as string[],
  llmGrades: [] as string[],
  llmCustomRule: '',
  assignEnabled: false,
  assignUserIds: [] as number[],
  assignTarget: 'call_only' as 'call_only' | 'call_and_crm',
  assignIntentGrades: ['A类(较强)', 'B类(一般)'] as string[],
  assignLlmGrades: [] as string[],
  assignLlmCustomRule: '',
  assignOnlineOnly: false,
  assignUnreadStop: false,
  assignUnreadLimit: 50,
  assignForceConcurrent: false,
  assignForceConcurrentPer: 20
})

const wecomForm = reactive({
  enabled: false,
  corpId: '',
  corpSecret: '',
  agentId: '',
  intentGrades: ['A类(较强)', 'B类(一般)'] as string[],
  llmGrades: [] as string[],
  llmCustomRule: '',
  selectedMembers: [] as WecomMemberItem[]
})

const memberDraft = reactive({ userId: '', name: '', department: '' })

const webhookForm = reactive({
  pushScope: 'connected' as 'all' | 'connected',
  intentGrades: ['A类(较强)', 'B类(一般)'] as string[],
  llmGrades: [] as string[],
  llmCustomRule: '',
  callFinishUrl: '',
  crmMoveUrl: '',
  signingSecret: ''
})

const moreForm = reactive({
  dialIntervalSec: 0,
  cleanupDays: [] as number[]
})

const validPhoneCallbackUrl = computed(() => {
  if (!validPhoneToken.value) return '正在生成专属回调地址...'
  const origin = typeof window !== 'undefined' ? window.location.origin : 'http://127.0.0.1:5173'
  return `${origin}/api/v1/open/valid-phone/${validPhoneToken.value}`
})

const wecomWarning = computed(() => {
  if (!wecomForm.enabled) return ''
  if (!wecomForm.corpId.trim() || !wecomForm.corpSecret.trim()) {
    return '启用企业微信推送时，CorpId 与 CorpSecret 为必填项。'
  }
  if (!wecomForm.agentId.trim() && wecomForm.selectedMembers.length < 2) {
    return '未填写应用 ID (AgentId) 时，最少需配置 2 名推送接收成员。'
  }
  return ''
})

function strArr(v: unknown, fallback: string[] = []): string[] {
  return Array.isArray(v) ? v.map(x => String(x)) : fallback
}

function numArr(v: unknown): number[] {
  return Array.isArray(v) ? v.map(x => Number(x)).filter(n => !Number.isNaN(n)) : []
}

function applyPushValues(v: Record<string, unknown>) {
  pushForm.intentGrades = strArr(v.intentGrades, ['A类(较强)', 'B类(一般)'])
  pushForm.llmGrades = strArr(v.llmGrades)
  pushForm.llmCustomRule = String(v.llmCustomRule || '')
  pushForm.assignEnabled = Boolean(v.assignEnabled)
  pushForm.assignUserIds = numArr(v.assignUserIds)
  pushForm.assignTarget = v.assignTarget === 'call_and_crm' ? 'call_and_crm' : 'call_only'
  pushForm.assignIntentGrades = strArr(v.assignIntentGrades, ['A类(较强)', 'B类(一般)'])
  pushForm.assignLlmGrades = strArr(v.assignLlmGrades)
  pushForm.assignLlmCustomRule = String(v.assignLlmCustomRule || '')
  pushForm.assignOnlineOnly = Boolean(v.assignOnlineOnly)
  pushForm.assignUnreadStop = Boolean(v.assignUnreadStop)
  pushForm.assignUnreadLimit = Number(v.assignUnreadLimit ?? 50)
  pushForm.assignForceConcurrent = Boolean(v.assignForceConcurrent)
  pushForm.assignForceConcurrentPer = Number(v.assignForceConcurrentPer ?? 20)
}

function applyWecomValues(v: Record<string, unknown>) {
  wecomForm.enabled = Boolean(v.enabled)
  wecomForm.corpId = String(v.corpId || '')
  wecomForm.corpSecret = String(v.corpSecret || '')
  wecomForm.agentId = String(v.agentId || '')
  wecomForm.intentGrades = strArr(v.intentGrades, ['A类(较强)', 'B类(一般)'])
  wecomForm.llmGrades = strArr(v.llmGrades)
  wecomForm.llmCustomRule = String(v.llmCustomRule || '')
  wecomForm.selectedMembers = Array.isArray(v.selectedMembers)
    ? (v.selectedMembers as WecomMemberItem[]).map(m => ({
        userId: String(m.userId || ''),
        name: String(m.name || ''),
        department: String(m.department || '')
      }))
    : []
}

function applyWebhookValues(v: Record<string, unknown>) {
  webhookForm.pushScope = v.pushScope === 'all' ? 'all' : 'connected'
  webhookForm.intentGrades = strArr(v.intentGrades, ['A类(较强)', 'B类(一般)'])
  webhookForm.llmGrades = strArr(v.llmGrades)
  webhookForm.llmCustomRule = String(v.llmCustomRule || '')
  webhookForm.callFinishUrl = String(v.callFinishUrl || '')
  webhookForm.crmMoveUrl = String(v.crmMoveUrl || '')
  webhookForm.signingSecret = String(v.signingSecret || '')
}

function applyMoreValues(v: Record<string, unknown>) {
  moreForm.dialIntervalSec = Number(v.dialIntervalSec ?? 0)
  moreForm.cleanupDays = numArr(v.cleanupDays)
}

async function loadAll() {
  loading.value = true
  try {
    const [all, subs, logRows] = await Promise.all([
      integrationApi.getAll(),
      integrationApi.listSubordinates(),
      integrationApi.listLogs(20)
    ])
    applyPushValues(all.push.values)
    applyWecomValues(all.wecom.values)
    applyWebhookValues(all.webhook.values)
    applyMoreValues(all.more.values)
    validPhoneToken.value = all.validPhoneToken || ''
    subordinates.value = subs
    logs.value = logRows
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载对接与推送配置失败')
  } finally {
    loading.value = false
  }
}

async function loadLogs() {
  try {
    logs.value = await integrationApi.listLogs(20)
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '加载日志失败')
  }
}

async function saveIntentAuto() {
  const seq = ++intentSeq
  try {
    const res = await integrationApi.updateSection('push', { intentGrades: [...pushForm.intentGrades] })
    if (seq === intentSeq) {
      pushForm.intentGrades = strArr(res.values.intentGrades, pushForm.intentGrades)
      ElMessage.success('意向推送等级已自动保存')
    }
  } catch (e: unknown) {
    if (seq === intentSeq) ElMessage.error(e instanceof Error ? e.message : '保存失败')
  }
}

async function saveLlmGradesAuto() {
  const seq = ++llmGradeSeq
  try {
    const res = await integrationApi.updateSection('push', { llmGrades: [...pushForm.llmGrades] })
    if (seq === llmGradeSeq) {
      pushForm.llmGrades = strArr(res.values.llmGrades, pushForm.llmGrades)
      ElMessage.success('大模型推送等级已自动保存')
    }
  } catch (e: unknown) {
    if (seq === llmGradeSeq) ElMessage.error(e instanceof Error ? e.message : '保存失败')
  }
}

async function saveLlmRule() {
  saving.llmRule = true
  try {
    const res = await integrationApi.updateSection('push', { llmCustomRule: pushForm.llmCustomRule })
    pushForm.llmCustomRule = String(res.values.llmCustomRule || '')
    ElMessage.success('大模型补充规则已保存')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.llmRule = false
  }
}

async function saveAssignConfig() {
  saving.assign = true
  try {
    const res = await integrationApi.updateSection('push', {
      assignEnabled: pushForm.assignEnabled,
      assignUserIds: [...pushForm.assignUserIds],
      assignTarget: pushForm.assignTarget,
      assignIntentGrades: [...pushForm.assignIntentGrades],
      assignLlmGrades: [...pushForm.assignLlmGrades],
      assignLlmCustomRule: pushForm.assignLlmCustomRule,
      assignOnlineOnly: pushForm.assignOnlineOnly,
      assignUnreadStop: pushForm.assignUnreadStop,
      assignUnreadLimit: pushForm.assignUnreadLimit,
      assignForceConcurrent: pushForm.assignForceConcurrent,
      assignForceConcurrentPer: pushForm.assignForceConcurrentPer
    })
    applyPushValues(res.values)
    ElMessage.success('分配下级配置已保存')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.assign = false
  }
}

async function saveWecom() {
  if (wecomWarning.value) {
    ElMessage.warning(wecomWarning.value)
    return
  }
  saving.wecom = true
  try {
    const res = await integrationApi.updateSection('wecom', { ...wecomForm })
    applyWecomValues(res.values)
    ElMessage.success('企业微信配置已保存')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.wecom = false
  }
}

async function saveWebhook() {
  saving.webhook = true
  try {
    const res = await integrationApi.updateSection('webhook', { ...webhookForm })
    applyWebhookValues(res.values)
    if (res.validPhoneToken) validPhoneToken.value = res.validPhoneToken
    ElMessage.success('Webhook 回调配置已保存')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.webhook = false
  }
}

async function saveDialInterval() {
  saving.moreInterval = true
  try {
    const res = await integrationApi.updateSection('more', { dialIntervalSec: moreForm.dialIntervalSec })
    moreForm.dialIntervalSec = Number(res.values.dialIntervalSec ?? 0)
    ElMessage.success('拨打间隔已保存')
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败')
  } finally {
    saving.moreInterval = false
  }
}

async function saveCleanupDaysAuto() {
  const seq = ++cleanupSeq
  try {
    const res = await integrationApi.updateSection('more', { cleanupDays: [...moreForm.cleanupDays] })
    if (seq === cleanupSeq) {
      moreForm.cleanupDays = numArr(res.values.cleanupDays)
      ElMessage.success('自动清理周期已保存')
    }
  } catch (e: unknown) {
    if (seq === cleanupSeq) ElMessage.error(e instanceof Error ? e.message : '保存失败')
  }
}

function openMemberDialog() {
  memberDraftList.value = wecomForm.selectedMembers.map(m => ({ ...m }))
  memberDraft.userId = ''
  memberDraft.name = ''
  memberDraft.department = ''
  memberDialogOpen.value = true
}

function addDraftWecomMember() {
  const uid = memberDraft.userId.trim()
  if (!uid) {
    ElMessage.warning('请填写成员 UserId')
    return
  }
  if (memberDraftList.value.some(m => m.userId === uid)) {
    ElMessage.warning('该成员已在名单中')
    return
  }
  memberDraftList.value.push({
    userId: uid,
    name: memberDraft.name.trim() || uid,
    department: memberDraft.department.trim()
  })
  memberDraft.userId = ''
  memberDraft.name = ''
  memberDraft.department = ''
}

function removeDraftWecomMember(uid: string) {
  memberDraftList.value = memberDraftList.value.filter(m => m.userId !== uid)
}

function confirmMemberDialog() {
  wecomForm.selectedMembers = memberDraftList.value.map(m => ({ ...m }))
  memberDialogOpen.value = false
}

function removeWecomMember(uid: string) {
  if (!wecomForm.enabled) return
  wecomForm.selectedMembers = wecomForm.selectedMembers.filter(m => m.userId !== uid)
}

async function runTestWecom() {
  testing.wecom = true
  try {
    const log = await integrationApi.testWecom({
      corpId: wecomForm.corpId,
      corpSecret: wecomForm.corpSecret,
      agentId: wecomForm.agentId
    })
    logs.value = [log, ...logs.value].slice(0, 20)
    if (log.success) {
      ElMessage.success(log.responsePreview || '企业微信凭证校验通过')
    } else {
      ElMessage.warning(log.responsePreview || '企业微信凭证校验失败')
    }
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '测试发送失败')
  } finally {
    testing.wecom = false
  }
}

async function runTestWebhook(targetType: 'call_finish' | 'crm_move') {
  if (targetType === 'call_finish') testing.callFinish = true
  else testing.crmMove = true
  try {
    const url = targetType === 'call_finish' ? webhookForm.callFinishUrl : webhookForm.crmMoveUrl
    const log = await integrationApi.testWebhook({
      targetType,
      url,
      signingSecret: webhookForm.signingSecret
    })
    logs.value = [log, ...logs.value].slice(0, 20)
    if (log.success) {
      ElMessage.success(`测试推送成功（HTTP ${log.httpStatus} · ${log.latencyMs}ms）`)
    } else {
      ElMessage.warning(`测试推送未返回 2xx：${log.responsePreview}`)
    }
  } catch (e: unknown) {
    ElMessage.error(e instanceof Error ? e.message : '测试推送失败')
  } finally {
    if (targetType === 'call_finish') testing.callFinish = false
    else testing.crmMove = false
  }
}

async function rotateToken() {
  try {
    await ElMessageBox.confirm('重置后旧的反向回调地址将立即失效，确认继续？', '重置 Token', { type: 'warning' })
    rotatingToken.value = true
    const res = await integrationApi.rotateValidPhoneToken()
    validPhoneToken.value = res.validPhoneToken
    ElMessage.success('回调 Token 已重置')
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '重置失败')
  } finally {
    rotatingToken.value = false
  }
}

async function clearLogs() {
  try {
    await ElMessageBox.confirm('确认清空当前账号的推送与回调日志？', '清空日志', { type: 'warning' })
    await integrationApi.clearLogs()
    logs.value = []
    ElMessage.success('日志已清空')
  } catch (e: unknown) {
    if (e !== 'cancel') ElMessage.error(e instanceof Error ? e.message : '清空失败')
  }
}

async function copyText(text: string, msg: string) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(msg)
  } catch {
    ElMessage.warning('复制失败，请手动选中复制')
  }
}

function channelLabel(ch: string) {
  if (ch === 'webhook_call_finish') return '拨打完成回调'
  if (ch === 'webhook_crm_move') return '移入客户中心'
  if (ch === 'wecom') return '企业微信'
  if (ch === 'valid_phone_inbound') return '设为有效客户'
  return ch
}

function fmtTime(val: string | null) {
  return val ? val.replace('T', ' ').slice(0, 19) : '-'
}

function prettyJson(raw: string) {
  if (!raw) return '(空)'
  try {
    return JSON.stringify(JSON.parse(raw), null, 2)
  } catch {
    return raw
  }
}

onMounted(loadAll)
</script>

<style scoped>
.header-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.tabs-card {
  padding: 12px 18px 20px;
}
.stack-cards {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.sub-card {
  border: 1px solid var(--app-border);
  border-radius: 10px;
  padding: 16px;
  background: var(--app-surface);
}
.sub-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 14px;
}
.sub-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.sub-title-row h2 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
}
.grade-grid {
  width: 100%;
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(136px, 1fr));
  gap: 8px 12px;
}
.llm-grid {
  width: 100%;
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(74px, 1fr));
  gap: 8px 10px;
}
.grade-grid :deep(.el-checkbox),
.llm-grid :deep(.el-checkbox) {
  margin-right: 0;
}
.week-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 10px 18px;
}
.inline-rule-row {
  display: flex;
  gap: 10px;
  margin-top: 12px;
  max-width: 560px;
}
.compact-form {
  margin-top: 4px;
}
.form-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 16px;
}
.form-grid-3 {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0 14px;
}
.full-col {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.advanced-toggle-row {
  margin: 2px 0 8px;
}
.advanced-box {
  border: 1px dashed var(--app-border);
  border-radius: 8px;
  padding: 12px 14px;
  background: var(--app-surface-subtle);
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.adv-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.adv-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
}
.adv-control {
  display: inline-flex;
  align-items: center;
  gap: 10px;
}
.unit-text {
  font-size: 12px;
  color: var(--app-text-muted);
}
.card-footer {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--app-border);
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}
.member-bar {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 10px 12px;
  border: 1px solid var(--app-border);
  border-radius: 8px;
  background: var(--app-surface-subtle);
}
.member-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
}
.muted-text {
  font-size: 12px;
  color: var(--app-text-muted);
}
.warn-hint {
  margin-top: 6px;
  font-size: 12px;
  color: var(--el-color-danger);
}
.token-url-row {
  display: flex;
  gap: 8px;
  align-items: center;
}
.mono-input :deep(input) {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
}
.log-actions {
  display: flex;
  gap: 8px;
}
.interval-row {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.field-label {
  font-size: 13px;
  color: var(--app-text-secondary);
}
.member-add-row {
  display: grid;
  grid-template-columns: 1fr 1fr 1fr auto;
  gap: 8px;
}
.mobile-logs {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.mobile-log-item {
  border: 1px solid var(--app-border);
  border-radius: 8px;
  padding: 10px 12px;
  background: var(--app-surface-subtle);
  cursor: pointer;
}
.ml-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}
.ml-meta {
  margin-top: 4px;
  font-size: 12px;
  color: var(--app-text-muted);
}
.ml-url {
  margin-top: 4px;
  font-size: 12px;
  color: var(--app-text-secondary);
  word-break: break-all;
}
.log-detail {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.detail-meta {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 13px;
}
.code-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--app-text-secondary);
}
.code-block {
  margin: 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--app-surface-subtle);
  border: 1px solid var(--app-border);
  font-size: 12px;
  line-height: 1.5;
  overflow-x: auto;
  white-space: pre-wrap;
  word-break: break-all;
}
.doc-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.doc-body h3 {
  margin: 6px 0 0;
  font-size: 14px;
  font-weight: 600;
}
.doc-body p {
  margin: 0;
  font-size: 13px;
  color: var(--app-text-secondary);
}
@media (max-width: 768px) {
  .tabs-card {
    padding: 8px 12px 14px;
  }
  .sub-card {
    padding: 12px;
  }
  .form-grid-2,
  .form-grid-3,
  .member-add-row {
    grid-template-columns: 1fr;
  }
  .inline-rule-row,
  .token-url-row {
    flex-direction: column;
    align-items: stretch;
  }
  .token-url-row :deep(.el-button + .el-button),
  .card-footer :deep(.el-button + .el-button),
  .inline-rule-row :deep(.el-button + .el-button),
  .interval-row :deep(.el-button + .el-button) {
    margin-left: 0;
  }
  .mob-touch {
    min-height: 40px;
  }
  .card-footer .el-button {
    flex: 1 1 auto;
  }
}
</style>
