<template>
  <el-drawer v-model="visible" title="群聊 AI 工作区与协作台" size="520px" destroy-on-close>
    <div class="ai-drawer" v-loading="loading">
      <div class="mode-strip">
        <div class="mode-left">
          <el-tag
            :type="workspace?.harnessEnabled ? 'primary' : 'info'"
            size="small"
            effect="dark">
            {{ workspace?.harnessEnabled ? 'Harness 沙盒工作区' : '轻量 API 模式' }}
          </el-tag>
          <el-tag
            v-if="workspace"
            :type="contextUsageRatio >= 0.85 ? 'danger' : contextUsageRatio >= 0.65 ? 'warning' : 'success'"
            size="small"
            effect="light">
            公共上下文 {{ formatTokenCount(workspace.currentTokens) }} / {{ formatTokenCount(workspace.compactTriggerTokens) }}
          </el-tag>
        </div>
        <div class="mode-right">
          <el-button
            size="small"
            type="danger"
            plain
            :loading="stoppingRun"
            @click="onStopAiRun">
            停止协作
          </el-button>
          <el-button link type="primary" size="small" @click="goAiSetting">驱动/模型设置</el-button>
        </div>
      </div>

      <el-tabs v-model="activeTab" class="drawer-tabs" @tab-change="onTabChange">
        <!-- Tab 1: 群内 AI（分“直连大模型 AI”与“协作角色 AI”） -->
        <el-tab-pane label="AI 成员" name="bots">
          <div class="tip-box">
            <div>本群是一个独立 AI 工作区，所有人类与 AI 共享同一份透明公共上下文（默认 80w 自动压缩至 40w）。群内发送 <code>/stop</code> 可随时中止 AI 接力，<code>/compact</code> 可手动压缩上下文。</div>
            <el-button
              v-if="hasUnjoinedBot"
              type="primary"
              size="small"
              :loading="joiningAll"
              style="margin-top: 8px"
              @click="onJoinAllBots">
              一键将全部已启用 AI 拉入本群
            </el-button>
          </div>

          <!-- 分组 1：服务商直连对话模型 -->
          <div class="group-heading">直连大模型 AI（各服务商独立对话）</div>
          <div class="bot-list">
            <div v-for="bot in providerBots" :key="bot.id" class="bot-row" :class="{ disabled: !bot.enabled }">
              <div class="bot-row-head">
                <div class="bot-row-title">
                  <strong>@{{ bot.name }}</strong>
                  <el-tag size="small" :type="bot.providerReady ? 'success' : 'info'" effect="light">
                    {{ bot.providerModel }}
                  </el-tag>
                  <el-tag
                    v-if="bot.enabled"
                    size="small"
                    :type="bot.providerDriverType === 'api' ? 'info' : 'primary'"
                    effect="plain">
                    {{ formatDriverType(bot.providerDriverType) }}
                  </el-tag>
                  <el-tag v-if="bot.enabled" size="small" type="info" effect="plain">
                    上限 {{ formatTokenCount(bot.providerContextLimit ?? 1000000) }} · 思考:{{ formatThinkingEffort(bot.providerThinkingEffort) }}
                  </el-tag>
                </div>
                <el-switch
                  v-if="bot.enabled"
                  :model-value="bot.inGroup"
                  :loading="togglingBotId === bot.id"
                  @change="(val: string | number | boolean) => onToggleBot(bot, Boolean(val))" />
                <el-button v-else link type="primary" size="small" @click="goAiSetting">去配置启用</el-button>
              </div>
              <div class="bot-row-desc">
                {{ bot.providerReady ? `由 ${formatDriverType(bot.providerDriverType)} 驱动（${bot.providerName} · ${bot.providerModel}），群内共享上下文，亦支持 1 对 1 私聊` : '尚未在设置页配置 API Key 或未启用' }}
              </div>
              <div v-if="bot.enabled" class="bot-row-footer">
                <el-button v-if="bot.inGroup" type="primary" plain size="small" @click="onQuickAt(bot)">在群里 @{{ bot.name }}</el-button>
                <el-button
                  type="success"
                  plain
                  size="small"
                  :loading="startingChatBotId === bot.id"
                  @click="onStartPrivate(bot)">
                  单独私聊
                </el-button>
              </div>
            </div>
          </div>

          <!-- 分组 2：默认协作角色 -->
          <div class="group-heading" style="margin-top: 14px">默认协作角色 AI（工作区/待办/知识库/多AI接力）</div>
          <div class="bot-list">
            <div v-for="bot in roleBots" :key="bot.id" class="bot-row">
              <div class="bot-row-head">
                <div class="bot-row-title">
                  <strong>@{{ bot.name }}</strong>
                  <el-tag size="small" effect="plain">{{ bot.badge }}</el-tag>
                  <el-tag size="small" :type="bot.providerReady ? 'success' : 'warning'" effect="light">
                    {{ bot.providerName }}
                  </el-tag>
                  <el-tag size="small" :type="bot.providerDriverType === 'api' ? 'info' : 'primary'" effect="plain">
                    {{ formatDriverType(bot.providerDriverType) }}
                  </el-tag>
                </div>
                <el-switch
                  :model-value="bot.inGroup"
                  :disabled="!bot.enabled"
                  :loading="togglingBotId === bot.id"
                  @change="(val: string | number | boolean) => onToggleBot(bot, Boolean(val))" />
              </div>
              <div class="bot-row-desc">{{ bot.description }}</div>
              <div v-if="bot.enabled" class="bot-row-footer">
                <el-button v-if="bot.inGroup" type="primary" plain size="small" @click="onQuickAt(bot)">在群里 @{{ bot.name }}</el-button>
                <el-button
                  type="success"
                  plain
                  size="small"
                  :loading="startingChatBotId === bot.id"
                  @click="onStartPrivate(bot)">
                  单独私聊
                </el-button>
              </div>
            </div>
          </div>
        </el-tab-pane>

        <!-- Tab 2: 透明公共上下文（80w -> 40w 自动压缩） -->
        <el-tab-pane label="公共上下文" name="context">
          <div v-if="sharedContext" class="ctx-summary-card">
            <div class="ctx-meter-head">
              <div>
                <strong>本群公共记忆水位</strong>
                <span class="ctx-num">
                  {{ formatTokenCount(sharedContext.workspace.currentTokens) }} / {{ formatTokenCount(sharedContext.workspace.compactTriggerTokens) }}
                </span>
              </div>
              <el-tag size="small" type="info" effect="plain">
                达 {{ formatTokenCount(sharedContext.workspace.compactTriggerTokens) }} 自动压至 {{ formatTokenCount(sharedContext.workspace.compactTargetTokens) }}
              </el-tag>
            </div>
            <el-progress
              :percentage="Math.min(100, Math.round(contextUsageRatio * 100))"
              :status="contextUsageRatio >= 0.9 ? 'exception' : contextUsageRatio >= 0.7 ? 'warning' : undefined"
              :stroke-width="10"
              style="margin: 8px 0" />
            <div class="ctx-stats-row">
              <span>有效条目：<b>{{ sharedContext.activeCount }}</b></span>
              <span>已归档：<b>{{ sharedContext.archivedCount }}</b></span>
              <span>累计压缩：<b>{{ sharedContext.workspace.compactionCount || 0 }} 次</b></span>
              <span>软上限：<b>{{ formatTokenCount(sharedContext.workspace.contextMaxTokens) }}</b></span>
            </div>
            <div class="ctx-actions-row">
              <el-button size="small" plain :loading="loadingContext" @click="loadSharedContext">刷新</el-button>
              <el-button size="small" type="primary" plain :loading="compacting" @click="onCompactContext">
                立即压缩
              </el-button>
              <el-button size="small" type="danger" plain :loading="resettingContext" @click="onResetContext">
                重置上下文
              </el-button>
              <el-checkbox v-model="includeArchived" size="small" style="margin-left: auto" @change="loadSharedContext">
                含已归档
              </el-checkbox>
            </div>
          </div>

          <div v-if="sharedContext && sharedContext.entries.length" class="ctx-entry-list">
            <div
              v-for="entry in sharedContext.entries"
              :key="entry.id"
              class="ctx-entry"
              :class="[
                `type-${entry.entryType}`,
                `speaker-${entry.speakerType}`,
                { archived: entry.compacted }
              ]">
              <div class="ctx-entry-head">
                <div class="ctx-entry-title">
                  <el-tag
                    size="small"
                    :type="entry.entryType === 'compaction_summary' ? 'warning' : entry.entryType === 'file' ? 'success' : entry.speakerType === 'ai' ? 'primary' : 'info'"
                    effect="light">
                    {{ entryTypeLabel(entry) }}
                  </el-tag>
                  <strong>{{ entry.speakerName }}</strong>
                  <el-tag v-if="entry.compacted" size="small" type="info" effect="plain">已压缩归档</el-tag>
                </div>
                <span class="ctx-entry-meta">
                  ~{{ formatTokenCount(entry.tokenCount) }} tok · {{ formatShortTime(entry.createdTime) }}
                </span>
              </div>
              <div
                class="ctx-entry-body"
                :class="{ collapsed: !expandedEntries[entry.id] && entry.content.length > 260 }">
                {{ entry.content }}
              </div>
              <el-button
                v-if="entry.content.length > 260"
                link
                type="primary"
                size="small"
                @click="expandedEntries[entry.id] = !expandedEntries[entry.id]">
                {{ expandedEntries[entry.id] ? '收起' : '展开全部' }}
              </el-button>
            </div>
          </div>
          <el-empty v-else description="本群公共上下文暂无记录，在群里发消息或上传文件会自动汇入" :image-size="60" />
        </el-tab-pane>

        <!-- Tab 3: 工作区、HTML 沙盒与防循环规则 -->
        <el-tab-pane label="工作区 & 沙盒" name="workspace">
          <!-- 3.0 本群动态后端服务与常驻热进程管控 -->
          <div class="ws-block runtime-block">
            <div class="ws-block-head">
              <strong>🚀 本群运行中的动态服务 &amp; 进程</strong>
              <div class="head-inline-btns">
                <el-button link type="primary" size="small" :loading="loadingWorkspace" @click="loadWorkspaceDetail">刷新</el-button>
                <el-button
                  v-if="groupServices.length || groupWarmWorker"
                  link
                  type="danger"
                  size="small"
                  :loading="stoppingGroupRuntime"
                  @click="onStopGroupRuntime">
                  一键释放
                </el-button>
              </div>
            </div>
            <div v-if="groupWarmWorker" class="warm-strip">
              <span>⚡ 常驻 Harness 热进程驻留中（<code>{{ groupWarmWorker.modelId }}</code> · 内存 {{ groupWarmWorker.rssMb }}MB · 空闲 {{ groupWarmWorker.idleSec }}s）</span>
            </div>
            <div v-if="groupServices.length" class="file-list" style="margin-top: 6px">
              <div v-for="sv in groupServices" :key="sv.id" class="file-row service">
                <div class="file-info">
                  <div class="file-name">{{ sv.name }} <span class="svc-port-tag">:{{ sv.port }} · {{ sv.rssMb }}MB</span></div>
                  <div class="file-meta">空闲 {{ Math.ceil(sv.remainTtlSec / 60) }} 分钟后自动休眠 · <code>{{ sv.command }}</code></div>
                </div>
                <div class="row-btns">
                  <a class="sandbox-open-link svc-link" :href="sv.previewUrl" target="_blank" rel="noopener noreferrer">打开 ↗</a>
                  <el-button size="small" type="danger" plain @click="onStopOneService(sv)">停止</el-button>
                </div>
              </div>
            </div>
            <div v-else-if="!groupWarmWorker && !groupStoppedServices.length" class="empty-inline">
              本群当前无运行中的动态服务或常驻进程（0 占用）。群内发 <code>/sandbox stop</code> 可随时关闭本群所有服务，全局管理请前往「设置 → AI 助手配置」。
            </div>

            <div v-if="groupStoppedServices.length" class="stopped-sub-block">
              <div class="stopped-sub-label">⏸️ 已休眠 / 已停止服务（支持一键重新启动）</div>
              <div class="file-list" style="margin-top: 6px">
                <div v-for="sv in groupStoppedServices" :key="sv.id" class="file-row stopped-svc">
                  <div class="file-info">
                    <div class="file-name">{{ sv.name }} <span class="svc-stopped-tag">已休眠</span></div>
                    <div class="file-meta">
                      <span v-if="sv.lastStoppedReason">{{ sv.lastStoppedReason }} · </span>
                      <code>{{ sv.command }}</code>
                    </div>
                  </div>
                  <div class="row-btns">
                    <el-button
                      size="small"
                      type="success"
                      plain
                      :loading="restartingServiceId === sv.id"
                      @click="onRestartOneService(sv)">
                      一键重启
                    </el-button>
                    <el-button link type="danger" size="small" @click="onRemoveStoppedService(sv)">移除</el-button>
                  </div>
                </div>
              </div>
            </div>
          </div>

          <!-- 3.1 HTML 沙盒隔离预览区 -->
          <div class="ws-block">
            <div class="ws-block-head">
              <strong>🌐 HTML 沙盒隔离预览区（<code>sandbox/</code>）</strong>
              <div class="head-inline-btns">
                <el-button
                  v-if="sandboxFiles.length"
                  link
                  type="danger"
                  size="small"
                  @click="onClearAllSandboxHtml">
                  下线全部
                </el-button>
                <el-button link type="primary" size="small" :loading="loadingWorkspace" @click="loadWorkspaceDetail">刷新文件</el-button>
              </div>
            </div>
            <div class="sub-hint" style="margin-bottom: 8px">
              AI 写入群目录 <code>sandbox/</code> 的网页会自动发布到带 CSP sandbox 隔离头的独立只读预览区，无法触碰主站登录态与宿主机目录。
            </div>
            <div v-if="sandboxFiles.length" class="file-list">
              <div v-for="sf in sandboxFiles" :key="sf.path" class="file-row sandbox">
                <div class="file-info">
                  <div class="file-name">{{ sf.path }}</div>
                  <div class="file-meta">{{ formatBytes(sf.size) }} · {{ formatShortTime(sf.updatedTime) }}</div>
                </div>
                <div class="row-btns">
                  <a
                    v-if="sf.previewUrl"
                    class="sandbox-open-link"
                    :href="sf.previewUrl"
                    target="_blank"
                    rel="noopener noreferrer">
                    沙盒预览 ↗
                  </a>
                  <el-button link type="danger" size="small" @click="onDeleteOneSandboxFile(sf.path)">删除</el-button>
                </div>
              </div>
            </div>
            <div v-else class="empty-inline">
              暂无沙盒产物。试试在群里输入：<code>@DeepSeek 在 sandbox/demo.html 帮我做一个交互式项目进度看板</code>
            </div>
          </div>

          <!-- 3.2 工作区共享文件 -->
          <div class="ws-block">
            <div class="ws-block-head">
              <strong>📁 群工作区文件（<code>files/</code> &amp; <code>outputs/</code>）</strong>
            </div>
            <div v-if="workspaceFiles.length" class="file-list">
              <div v-for="wf in workspaceFiles" :key="wf.path" class="file-row">
                <div class="file-info">
                  <div class="file-name">{{ wf.path }}</div>
                  <div class="file-meta">{{ formatBytes(wf.size) }} · {{ formatShortTime(wf.updatedTime) }}</div>
                </div>
              </div>
            </div>
            <div v-else class="empty-inline">
              群聊上传的文档/表格/代码附件会自动同步到工作区 <code>files/</code>，供所有 AI 读写分析。
            </div>
          </div>

          <!-- 3.3 本群独立驱动、压缩阈值与防循环规则 -->
          <div class="ws-block">
            <div class="ws-block-head">
              <strong>⚙️ 本群工作区与防循环规则配置</strong>
              <el-button size="small" type="primary" :loading="savingWorkspace" @click="onSaveWorkspace">
                保存配置
              </el-button>
            </div>

            <el-form label-width="118px" size="small" class="ws-form">
              <el-form-item label="Harness 工作区">
                <el-switch v-model="wsForm.harnessEnabled" />
                <span class="ws-tip">关闭后本群所有 AI 临时降级为轻量 API 驱动</span>
              </el-form-item>
              <el-form-item label="允许沙盒终端">
                <el-switch v-model="wsForm.allowTerminal" :disabled="!wsForm.harnessEnabled" />
                <span class="ws-tip">仅在 bwrap 隔离的本群目录内执行脚本/分析</span>
              </el-form-item>
              <el-form-item label="允许 HTML 沙盒">
                <el-switch v-model="wsForm.allowHtmlSandbox" :disabled="!wsForm.harnessEnabled" />
                <span class="ws-tip">允许 AI 生成并发布隔离可预览网页</span>
              </el-form-item>

              <el-divider content-position="left">公共上下文软上限与自动压缩</el-divider>
              <el-form-item label="快捷预设">
                <div class="preset-row">
                  <el-button size="small" plain @click="applyContextPreset(1000000, 800000, 400000)">100w (80w→40w 推荐)</el-button>
                  <el-button size="small" plain @click="applyContextPreset(200000, 160000, 80000)">20w (16w→8w)</el-button>
                  <el-button size="small" plain @click="applyContextPreset(100000, 80000, 40000)">10w (8w→4w)</el-button>
                </div>
              </el-form-item>
              <el-form-item label="上下文软上限">
                <el-input-number v-model="wsForm.contextMaxTokens" :min="4000" :max="1000000" :step="10000" controls-position="right" />
                <span class="ws-tip">{{ formatTokenCount(wsForm.contextMaxTokens) }} tokens</span>
              </el-form-item>
              <el-form-item label="触发压缩阈值">
                <el-input-number v-model="wsForm.compactTriggerTokens" :min="1000" :max="950000" :step="10000" controls-position="right" />
                <span class="ws-tip">达到 {{ formatTokenCount(wsForm.compactTriggerTokens) }} 时自动压缩</span>
              </el-form-item>
              <el-form-item label="压缩目标水位">
                <el-input-number v-model="wsForm.compactTargetTokens" :min="500" :max="900000" :step="10000" controls-position="right" />
                <span class="ws-tip">压后保留约 {{ formatTokenCount(wsForm.compactTargetTokens) }}</span>
              </el-form-item>

              <el-divider content-position="left">多 AI 受控互相调用（防循环硬熔断）</el-divider>
              <el-form-item label="允许 AI 互调">
                <el-switch v-model="wsForm.peerCallEnabled" />
                <span class="ws-tip">内置防自调用、防乒乓重复边、禁单 AI 超过 2 次</span>
              </el-form-item>
              <el-form-item label="单轮最大跳数">
                <el-input-number v-model="wsForm.peerCallMaxHops" :min="1" :max="6" :disabled="!wsForm.peerCallEnabled" />
                <span class="ws-tip">单次提问最多接力次数（推荐 3 跳）</span>
              </el-form-item>
              <el-form-item label="单轮总超时(秒)">
                <el-input-number v-model="wsForm.peerCallMaxSeconds" :min="30" :max="300" :step="15" />
                <span class="ws-tip">超时自动熔断</span>
              </el-form-item>
              <el-form-item label="互调白名单">
                <el-input
                  v-model="wsForm.peerCallWhitelist"
                  :disabled="!wsForm.peerCallEnabled"
                  placeholder="逗号分隔 AI 名称，留空表示允许本群全部已加入 AI" />
              </el-form-item>

              <el-divider content-position="left">工作区专属协作规则（AGENTS.md）</el-divider>
              <el-form-item label="群规范说明">
                <el-input
                  v-model="wsForm.workspaceRules"
                  type="textarea"
                  :rows="3"
                  placeholder="例如：本项目使用 Vue3 + Spring Boot；所有生成的 HTML 看板使用浅色商务风..." />
              </el-form-item>
            </el-form>
          </div>
        </el-tab-pane>

        <!-- Tab 4: 群待办看板 -->
        <el-tab-pane :label="`群待办 (${openTaskCount})`" name="tasks">
          <div class="tab-toolbar">
            <el-radio-group v-model="taskFilter" size="small">
              <el-radio-button value="all">全部</el-radio-button>
              <el-radio-button value="todo">待办</el-radio-button>
              <el-radio-button value="in_progress">进行中</el-radio-button>
              <el-radio-button value="done">已完成</el-radio-button>
            </el-radio-group>
            <el-button type="primary" size="small" plain @click="showNewTask = !showNewTask">+ 新建</el-button>
          </div>

          <div v-if="showNewTask" class="quick-form">
            <el-input v-model="newTask.title" size="small" placeholder="待办标题（必填）" />
            <div class="row-2">
              <el-input v-model="newTask.assignee" size="small" placeholder="负责人" />
              <el-select v-model="newTask.priority" size="small" style="width: 90px">
                <el-option value="P0" label="P0" />
                <el-option value="P1" label="P1" />
                <el-option value="P2" label="P2" />
              </el-select>
            </div>
            <el-input v-model="newTask.description" size="small" type="textarea" :rows="2" placeholder="描述或验收标准（选填）" />
            <div class="form-actions">
              <el-button size="small" @click="showNewTask = false">取消</el-button>
              <el-button size="small" type="primary" @click="onCreateTask">创建</el-button>
            </div>
          </div>

          <div v-if="filteredTasks.length" class="card-list">
            <div v-for="t in filteredTasks" :key="t.id" class="task-item" :class="{ done: t.status === 'done' }">
              <div class="task-top">
                <span class="task-title">{{ t.title }}</span>
                <el-button link type="danger" size="small" @click="onDeleteTask(t.id)">删除</el-button>
              </div>
              <div v-if="t.description" class="task-desc">{{ t.description }}</div>
              <div class="task-meta">
                <div class="task-tags">
                  <el-tag size="small" :type="t.priority === 'P0' ? 'danger' : t.priority === 'P1' ? 'warning' : 'info'">
                    {{ t.priority }}
                  </el-tag>
                  <el-tag size="small" type="info" effect="plain">{{ t.assignee || '待认领' }}</el-tag>
                  <el-tag v-if="t.createdByAi" size="small" type="primary" effect="light">AI 创建</el-tag>
                </div>
                <el-button size="small" round @click="onCycleTaskStatus(t)">
                  {{ statusLabel(t.status) }}
                </el-button>
              </div>
            </div>
          </div>
          <el-empty v-else description="暂无待办，可在群里 @AI纪要 自动拆解" :image-size="60" />
        </el-tab-pane>

        <!-- Tab 5: 群与团队知识库 -->
        <el-tab-pane :label="`知识库 (${knowledgeList.length})`" name="knowledge">
          <div class="tab-toolbar">
            <span class="sub-hint">AI 在本群回答时会自动检索以下条目</span>
            <el-button type="primary" size="small" plain @click="showNewKb = !showNewKb">+ 录入</el-button>
          </div>

          <div v-if="showNewKb" class="quick-form">
            <el-input v-model="newKb.title" size="small" placeholder="规范/文档标题（必填）" />
            <div class="row-2">
              <el-input v-model="newKb.category" size="small" placeholder="分类（如 研发规范）" />
              <el-input v-model="newKb.tags" size="small" placeholder="关键词（逗号分隔）" />
            </div>
            <el-input v-model="newKb.content" size="small" type="textarea" :rows="3" placeholder="知识库正文（必填）" />
            <div class="form-actions">
              <el-button size="small" @click="showNewKb = false">取消</el-button>
              <el-button size="small" type="primary" @click="onAddKb">保存到本群知识库</el-button>
            </div>
          </div>

          <div v-if="knowledgeList.length" class="card-list">
            <div v-for="kb in knowledgeList" :key="kb.id" class="kb-card">
              <div class="kb-head">
                <div class="kb-title-wrap">
                  <strong>{{ kb.title }}</strong>
                  <el-tag size="small" type="info">{{ kb.groupId === 0 ? '全团队' : '本群' }}</el-tag>
                  <el-tag size="small" effect="plain">{{ kb.category }}</el-tag>
                </div>
                <el-button v-if="kb.groupId !== 0" link type="danger" size="small" @click="onDeleteKb(kb.id)">删除</el-button>
              </div>
              <div class="kb-body">{{ kb.content }}</div>
            </div>
          </div>
          <el-empty v-else description="暂无知识库条目" :image-size="60" />
        </el-tab-pane>
      </el-tabs>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue';
import { useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import {
  addAiKnowledge,
  clearGroupAiSandboxHtml,
  compactGroupAiSharedContext,
  createGroupAiTask,
  deleteAiKnowledge,
  deleteAiSandboxService,
  deleteAiTask,
  deleteGroupAiSandboxFile,
  getAiConfig,
  getGroupAiSharedContext,
  getGroupAiWorkspace,
  joinAllGroupAiBots,
  listAiBots,
  listAiKnowledge,
  listGroupAiTasks,
  resetGroupAiSharedContext,
  restartAiSandboxService,
  stopAiSandboxService,
  stopGroupAiRun,
  stopGroupAiSandboxRuntime,
  toggleGroupAiBot,
  updateAiTask,
  updateGroupAiWorkspace
} from '@/api/ai';
import type {
  AiBotVO,
  AiConfigVO,
  AiGroupWorkspaceVO,
  AiKnowledgeVO,
  AiSandboxServiceVO,
  AiSandboxStoppedServiceVO,
  AiSandboxWarmWorkerVO,
  AiSharedContextEntryVO,
  AiSharedContextPanelVO,
  AiTaskVO,
  AiWorkspaceFileVO
} from '@/api/ai/types';
import {
  formatBytes,
  formatDriverType,
  formatThinkingEffort,
  formatTokenCount,
  openAiPrivateChat
} from '@/utils/aiChat';

const props = defineProps<{
  groupId: number;
}>();

const emit = defineEmits<{
  reloadGroup: [];
  atBot: [bot: { userId: number; showNickName: string }];
}>();

const router = useRouter();
const visible = ref(false);
const loading = ref(false);
const activeTab = ref('bots');
const togglingBotId = ref<number | null>(null);
const joiningAll = ref(false);
const startingChatBotId = ref<number | null>(null);
const stoppingRun = ref(false);

const aiConfig = ref<AiConfigVO | null>(null);
const bots = ref<AiBotVO[]>([]);
const tasks = ref<AiTaskVO[]>([]);
const knowledgeList = ref<AiKnowledgeVO[]>([]);

// 群工作区 & HTML 沙盒状态
const workspace = ref<AiGroupWorkspaceVO | null>(null);
const workspaceFiles = ref<AiWorkspaceFileVO[]>([]);
const sandboxFiles = ref<AiWorkspaceFileVO[]>([]);
const groupServices = ref<AiSandboxServiceVO[]>([]);
const groupStoppedServices = ref<AiSandboxStoppedServiceVO[]>([]);
const groupWarmWorker = ref<AiSandboxWarmWorkerVO | null>(null);
const loadingWorkspace = ref(false);
const savingWorkspace = ref(false);
const stoppingGroupRuntime = ref(false);
const restartingServiceId = ref('');

const wsForm = reactive({
  harnessEnabled: true,
  allowTerminal: true,
  allowHtmlSandbox: true,
  contextMaxTokens: 1000000,
  compactTriggerTokens: 800000,
  compactTargetTokens: 400000,
  peerCallEnabled: true,
  peerCallMaxHops: 3,
  peerCallMaxSeconds: 180,
  peerCallWhitelist: '',
  workspaceRules: ''
});

// 群公共上下文状态
const sharedContext = ref<AiSharedContextPanelVO | null>(null);
const includeArchived = ref(false);
const loadingContext = ref(false);
const compacting = ref(false);
const resettingContext = ref(false);
const expandedEntries = reactive<Record<number, boolean>>({});

const taskFilter = ref('all');
const showNewTask = ref(false);
const newTask = reactive({
  title: '',
  assignee: '',
  priority: 'P1' as 'P0' | 'P1' | 'P2',
  description: ''
});

const showNewKb = ref(false);
const newKb = reactive({
  title: '',
  category: '项目文档',
  tags: '',
  content: ''
});

const providerBots = computed(() => bots.value.filter((b) => b.botType === 'provider'));
const roleBots = computed(() => bots.value.filter((b) => b.botType !== 'provider'));
const openTaskCount = computed(() => tasks.value.filter((t) => t.status !== 'done').length);
const hasUnjoinedBot = computed(() => bots.value.some((b) => b.enabled && !b.inGroup));
const filteredTasks = computed(() =>
  taskFilter.value === 'all' ? tasks.value : tasks.value.filter((t) => t.status === taskFilter.value)
);

const contextUsageRatio = computed(() => {
  const ws = sharedContext.value?.workspace || workspace.value;
  if (!ws || !ws.compactTriggerTokens) return 0;
  return Math.max(0, (ws.currentTokens || 0) / ws.compactTriggerTokens);
});

const statusLabel = (s: string) => {
  if (s === 'in_progress') return '进行中';
  if (s === 'done') return '已完成';
  return '待处理';
};

const entryTypeLabel = (e: AiSharedContextEntryVO) => {
  if (e.entryType === 'compaction_summary') return '压缩摘要';
  if (e.entryType === 'file') return '工作区文件';
  if (e.speakerType === 'ai') return 'AI 发言';
  if (e.speakerType === 'system') return '系统';
  return '群成员';
};

const formatShortTime = (raw?: string | null) => {
  if (!raw) return '';
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) return String(raw).slice(0, 16);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

const syncWsForm = (ws: AiGroupWorkspaceVO) => {
  wsForm.harnessEnabled = Boolean(ws.harnessEnabled);
  wsForm.allowTerminal = Boolean(ws.allowTerminal);
  wsForm.allowHtmlSandbox = Boolean(ws.allowHtmlSandbox);
  wsForm.contextMaxTokens = ws.contextMaxTokens || 1000000;
  wsForm.compactTriggerTokens = ws.compactTriggerTokens || 800000;
  wsForm.compactTargetTokens = ws.compactTargetTokens || 400000;
  wsForm.peerCallEnabled = Boolean(ws.peerCallEnabled);
  wsForm.peerCallMaxHops = ws.peerCallMaxHops || 3;
  wsForm.peerCallMaxSeconds = ws.peerCallMaxSeconds || 180;
  wsForm.peerCallWhitelist = ws.peerCallWhitelist || '';
  wsForm.workspaceRules = ws.workspaceRules || '';
};

const loadWorkspaceDetail = async () => {
  if (!props.groupId) return;
  loadingWorkspace.value = true;
  try {
    const detail = await getGroupAiWorkspace(props.groupId);
    workspace.value = detail.workspace;
    workspaceFiles.value = detail.workspaceFiles || [];
    sandboxFiles.value = detail.sandboxFiles || [];
    groupServices.value = detail.services || [];
    groupStoppedServices.value = detail.stoppedServices || [];
    groupWarmWorker.value = detail.warmWorker || null;
    syncWsForm(detail.workspace);
  } finally {
    loadingWorkspace.value = false;
  }
};

const loadSharedContext = async () => {
  if (!props.groupId) return;
  loadingContext.value = true;
  try {
    const data = await getGroupAiSharedContext(props.groupId, includeArchived.value, 100);
    sharedContext.value = data;
    workspace.value = data.workspace;
  } finally {
    loadingContext.value = false;
  }
};

const loadAll = async () => {
  if (!props.groupId) return;
  loading.value = true;
  try {
    const [cfg, botList, taskList, kbs, wsDetail, ctxData] = await Promise.all([
      getAiConfig(),
      listAiBots(props.groupId),
      listGroupAiTasks(props.groupId),
      listAiKnowledge(props.groupId),
      getGroupAiWorkspace(props.groupId),
      getGroupAiSharedContext(props.groupId, includeArchived.value, 100)
    ]);
    aiConfig.value = cfg;
    bots.value = botList;
    tasks.value = taskList;
    knowledgeList.value = kbs;
    workspace.value = wsDetail.workspace;
    workspaceFiles.value = wsDetail.workspaceFiles || [];
    sandboxFiles.value = wsDetail.sandboxFiles || [];
    groupServices.value = wsDetail.services || [];
    groupStoppedServices.value = wsDetail.stoppedServices || [];
    groupWarmWorker.value = wsDetail.warmWorker || null;
    syncWsForm(wsDetail.workspace);
    sharedContext.value = ctxData;
  } finally {
    loading.value = false;
  }
};

const onTabChange = (name: string | number) => {
  if (name === 'context') {
    void loadSharedContext();
  } else if (name === 'workspace') {
    void loadWorkspaceDetail();
  }
};

const open = (tab = 'bots') => {
  activeTab.value = tab;
  visible.value = true;
  void loadAll();
};

const applyContextPreset = (maxT: number, triggerT: number, targetT: number) => {
  wsForm.contextMaxTokens = maxT;
  wsForm.compactTriggerTokens = triggerT;
  wsForm.compactTargetTokens = targetT;
};

const onSaveWorkspace = async () => {
  if (wsForm.compactTargetTokens >= wsForm.compactTriggerTokens) {
    ElMessage.warning('压缩目标水位必须小于触发压缩阈值');
    return;
  }
  savingWorkspace.value = true;
  try {
    const updated = await updateGroupAiWorkspace(props.groupId, {
      harnessEnabled: wsForm.harnessEnabled,
      allowTerminal: wsForm.allowTerminal,
      allowHtmlSandbox: wsForm.allowHtmlSandbox,
      contextMaxTokens: wsForm.contextMaxTokens,
      compactTriggerTokens: wsForm.compactTriggerTokens,
      compactTargetTokens: wsForm.compactTargetTokens,
      peerCallEnabled: wsForm.peerCallEnabled,
      peerCallMaxHops: wsForm.peerCallMaxHops,
      peerCallMaxSeconds: wsForm.peerCallMaxSeconds,
      peerCallWhitelist: wsForm.peerCallWhitelist.trim(),
      workspaceRules: wsForm.workspaceRules.trim()
    });
    workspace.value = updated;
    syncWsForm(updated);
    if (sharedContext.value) {
      sharedContext.value.workspace = updated;
    }
    ElMessage.success('本群工作区驱动与防循环规则已保存并生效');
  } finally {
    savingWorkspace.value = false;
  }
};

const onCompactContext = async () => {
  compacting.value = true;
  try {
    const res = await compactGroupAiSharedContext(props.groupId);
    if (res.compacted) {
      ElMessage.success(`压缩完成：${res.message}`);
    } else {
      ElMessage.info(res.message || '当前暂无需压缩');
    }
    await loadSharedContext();
  } finally {
    compacting.value = false;
  }
};

const onResetContext = async () => {
  await ElMessageBox.confirm(
    '确认清空并重置本群公共上下文吗？重置后群聊消息记录仍在，但所有 AI 将从零重新累积公共记忆。',
    '重置公共上下文',
    { type: 'warning' }
  );
  resettingContext.value = true;
  try {
    await resetGroupAiSharedContext(props.groupId);
    ElMessage.success('已重置本群公共上下文');
    await loadSharedContext();
  } finally {
    resettingContext.value = false;
  }
};

const onStopAiRun = async () => {
  stoppingRun.value = true;
  try {
    await stopGroupAiRun(props.groupId);
    ElMessage.success('已向本群发送 AI 协作中止指令');
  } finally {
    stoppingRun.value = false;
  }
};

const onStopOneService = async (sv: AiSandboxServiceVO) => {
  await stopAiSandboxService(sv.id);
  ElMessage.success(`已停止动态服务「${sv.name}」`);
  await loadWorkspaceDetail();
};

const onRestartOneService = async (sv: AiSandboxStoppedServiceVO) => {
  restartingServiceId.value = sv.id;
  try {
    const res = await restartAiSandboxService(sv.id);
    if (res.ok && res.service) {
      ElMessage.success(`已重新启动动态服务「${sv.name}」（:${res.service.port}）`);
    } else {
      ElMessage.error(`重启失败：${res.error || '请让 AI 重新启动'}`);
    }
    await loadWorkspaceDetail();
  } finally {
    restartingServiceId.value = '';
  }
};

const onRemoveStoppedService = async (sv: AiSandboxStoppedServiceVO) => {
  await deleteAiSandboxService(sv.id);
  ElMessage.success(`已移除「${sv.name}」的历史记录`);
  await loadWorkspaceDetail();
};

const onStopGroupRuntime = async () => {
  stoppingGroupRuntime.value = true;
  try {
    const res = await stopGroupAiSandboxRuntime(props.groupId);
    ElMessage.success(`已停止 ${res.stoppedServices} 个动态服务${res.releasedWorker ? '并释放常驻热进程' : ''}`);
    await loadWorkspaceDetail();
  } finally {
    stoppingGroupRuntime.value = false;
  }
};

const onDeleteOneSandboxFile = async (relPath: string) => {
  await ElMessageBox.confirm(`确认删除沙盒页面「${relPath}」并下线其预览链接吗？`, '删除沙盒文件', { type: 'warning' });
  await deleteGroupAiSandboxFile(props.groupId, relPath);
  ElMessage.success(`已删除并下线 ${relPath}`);
  await loadWorkspaceDetail();
};

const onClearAllSandboxHtml = async () => {
  await ElMessageBox.confirm('确认下线并清空本群全部 HTML 沙盒预览文件吗？', '下线全部预览', { type: 'warning' });
  await clearGroupAiSandboxHtml(props.groupId);
  ElMessage.success('已下线并清空本群 HTML 沙盒');
  await loadWorkspaceDetail();
};

const onToggleBot = async (bot: AiBotVO, joined: boolean) => {
  togglingBotId.value = bot.id;
  try {
    bots.value = await toggleGroupAiBot(props.groupId, bot.id, joined);
    emit('reloadGroup');
    ElMessage.success(joined ? `已邀请 @${bot.name} 入群` : `已将 @${bot.name} 移出本群`);
  } finally {
    togglingBotId.value = null;
  }
};

const onJoinAllBots = async () => {
  joiningAll.value = true;
  try {
    bots.value = await joinAllGroupAiBots(props.groupId);
    emit('reloadGroup');
    ElMessage.success('已将全部已启用的 AI 拉入本群，现在输入 @ 即可选择');
  } finally {
    joiningAll.value = false;
  }
};

const onQuickAt = (bot: AiBotVO) => {
  visible.value = false;
  setTimeout(() => {
    emit('atBot', { userId: bot.userId, showNickName: bot.name });
  }, 80);
};

const onStartPrivate = async (bot: AiBotVO) => {
  startingChatBotId.value = bot.id;
  try {
    visible.value = false;
    await openAiPrivateChat(bot.id, router);
  } finally {
    startingChatBotId.value = null;
  }
};

const onCreateTask = async () => {
  if (!newTask.title.trim()) {
    ElMessage.warning('请填写待办标题');
    return;
  }
  await createGroupAiTask(props.groupId, {
    title: newTask.title.trim(),
    assignee: newTask.assignee.trim() || '待认领',
    priority: newTask.priority,
    description: newTask.description.trim()
  });
  newTask.title = '';
  newTask.assignee = '';
  newTask.description = '';
  showNewTask.value = false;
  tasks.value = await listGroupAiTasks(props.groupId);
  ElMessage.success('已创建群待办');
};

const onCycleTaskStatus = async (t: AiTaskVO) => {
  const order: Array<'todo' | 'in_progress' | 'done'> = ['todo', 'in_progress', 'done'];
  const next = order[(order.indexOf(t.status) + 1) % order.length];
  await updateAiTask(t.id, { status: next });
  tasks.value = await listGroupAiTasks(props.groupId);
};

const onDeleteTask = async (id: number) => {
  await deleteAiTask(id);
  tasks.value = await listGroupAiTasks(props.groupId);
};

const onAddKb = async () => {
  if (!newKb.title.trim() || !newKb.content.trim()) {
    ElMessage.warning('请填写标题与正文');
    return;
  }
  await addAiKnowledge({
    groupId: props.groupId,
    title: newKb.title.trim(),
    category: newKb.category.trim() || '项目文档',
    tags: newKb.tags.trim(),
    content: newKb.content.trim()
  });
  newKb.title = '';
  newKb.tags = '';
  newKb.content = '';
  showNewKb.value = false;
  knowledgeList.value = await listAiKnowledge(props.groupId);
  ElMessage.success('已添加到本群知识库');
};

const onDeleteKb = async (id: number) => {
  await deleteAiKnowledge(id);
  knowledgeList.value = await listAiKnowledge(props.groupId);
};

const goAiSetting = () => {
  visible.value = false;
  void router.push({ path: '/home/setting', query: { tab: '3' } });
};

defineExpose({ open });
</script>

<style scoped lang="scss">
.ai-drawer {
  display: flex;
  flex-direction: column;
  height: 100%;

  .mode-strip {
    display: flex;
    align-items: center;
    justify-content: space-between;
    flex-wrap: wrap;
    gap: 8px;
    padding: 8px 12px;
    background: #f5f7fb;
    border-radius: 8px;
    margin-bottom: 10px;
  }

  .mode-left,
  .mode-right {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }

  .tip-box {
    font-size: 12px;
    color: #6b7280;
    background: #f8fafc;
    border: 1px solid #e5e7eb;
    border-radius: 8px;
    padding: 8px 10px;
    margin-bottom: 12px;
    line-height: 1.55;

    code {
      background: #e2e8f0;
      padding: 0 4px;
      border-radius: 3px;
      color: #1e3a8a;
    }
  }

  .group-heading {
    font-size: 12px;
    font-weight: 700;
    color: #6b7280;
    margin-bottom: 8px;
  }

  .bot-list,
  .card-list,
  .ctx-entry-list,
  .file-list {
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .bot-row,
  .task-item,
  .kb-card,
  .ws-block {
    border: 1px solid #e5e7eb;
    border-radius: 10px;
    padding: 10px 12px;
    background: #fff;
  }

  .ws-block {
    margin-bottom: 12px;
  }

  .ws-block-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 8px;
    font-size: 13px;
    color: #111827;

    code {
      background: #f1f5f9;
      padding: 1px 4px;
      border-radius: 4px;
      font-size: 11.5px;
      color: #1d4ed8;
    }
  }

  .empty-inline {
    font-size: 12px;
    color: #6b7280;
    background: #f8fafc;
    border-radius: 8px;
    padding: 9px 10px;
    line-height: 1.5;

    code {
      background: #e2e8f0;
      padding: 1px 4px;
      border-radius: 3px;
      color: #1e3a8a;
    }
  }

  .file-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    padding: 8px 10px;
    border-radius: 8px;
    background: #f8fafc;
    border: 1px solid #e5e7eb;

    &.sandbox {
      background: #eff6ff;
      border-color: #bfdbfe;
    }

    &.service {
      background: #ecfdf5;
      border-color: #a7f3d0;
    }
  }

  .runtime-block {
    border-color: #fed7aa;
    background: #fffdf9;
  }

  .head-inline-btns,
  .row-btns {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-shrink: 0;
  }

  .warm-strip {
    font-size: 11.5px;
    color: #1e40af;
    background: #eff6ff;
    border: 1px solid #bfdbfe;
    border-radius: 6px;
    padding: 5px 8px;

    code {
      background: rgba(255, 255, 255, 0.7);
      padding: 0 4px;
      border-radius: 3px;
    }
  }

  .svc-port-tag {
    font-size: 11px;
    font-weight: 500;
    color: #047857;
    margin-left: 4px;
  }

  .sandbox-open-link.svc-link {
    background: #059669;

    &:hover {
      background: #047857;
    }
  }

  .file-info {
    min-width: 0;
  }

  .file-name {
    font-size: 12.5px;
    font-weight: 600;
    color: #1f2937;
    word-break: break-all;
  }

  .file-meta {
    font-size: 11px;
    color: #6b7280;
    margin-top: 2px;
  }

  .sandbox-open-link {
    flex-shrink: 0;
    font-size: 12px;
    font-weight: 600;
    color: #ffffff;
    background: #2563eb;
    padding: 4px 10px;
    border-radius: 6px;
    text-decoration: none;

    &:hover {
      background: #1d4ed8;
    }
  }

  .ws-form {
    margin-top: 6px;

    .ws-tip {
      margin-left: 8px;
      font-size: 11.5px;
      color: #6b7280;
    }

    .preset-row {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }
  }

  .ctx-summary-card {
    background: #f8fafc;
    border: 1px solid #dbeafe;
    border-radius: 10px;
    padding: 12px;
    margin-bottom: 12px;
  }

  .ctx-meter-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    flex-wrap: wrap;
    font-size: 13px;

    .ctx-num {
      margin-left: 8px;
      color: #2563eb;
      font-weight: 700;
    }
  }

  .ctx-stats-row {
    display: flex;
    flex-wrap: wrap;
    gap: 12px;
    font-size: 11.5px;
    color: #4b5563;
    margin-bottom: 10px;
  }

  .ctx-actions-row {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    gap: 6px;
  }

  .ctx-entry {
    border: 1px solid #e5e7eb;
    border-radius: 9px;
    padding: 9px 11px;
    background: #ffffff;

    &.type-compaction_summary {
      background: #fffbeb;
      border-color: #fcd34d;
    }

    &.type-file {
      background: #f0fdf4;
      border-color: #bbf7d0;
    }

    &.speaker-ai {
      border-left: 3px solid #3b82f6;
    }

    &.archived {
      opacity: 0.62;
      background: #f9fafb;
    }
  }

  .ctx-entry-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 6px;
    margin-bottom: 5px;
  }

  .ctx-entry-title {
    display: flex;
    align-items: center;
    gap: 6px;
    font-size: 12.5px;
    color: #111827;
  }

  .ctx-entry-meta {
    font-size: 11px;
    color: #9ca3af;
    flex-shrink: 0;
  }

  .ctx-entry-body {
    font-size: 12px;
    color: #374151;
    line-height: 1.55;
    white-space: pre-wrap;
    word-break: break-word;

    &.collapsed {
      display: -webkit-box;
      -webkit-line-clamp: 4;
      -webkit-box-orient: vertical;
      overflow: hidden;
    }
  }

  .bot-row.disabled {
    background: #f9fafb;
    opacity: 0.78;
  }

  .bot-row-head,
  .task-top,
  .kb-head,
  .tab-toolbar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
  }

  .tab-toolbar {
    margin-bottom: 10px;
  }

  .sub-hint {
    font-size: 12px;
    color: #6b7280;
    line-height: 1.5;

    code {
      background: #f1f5f9;
      padding: 0 4px;
      border-radius: 3px;
      color: #1d4ed8;
    }
  }

  .bot-row-title,
  .kb-title-wrap,
  .task-tags {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }

  .bot-row-desc,
  .task-desc,
  .kb-body {
    margin-top: 6px;
    font-size: 12.5px;
    color: #4b5563;
    line-height: 1.5;
    white-space: pre-wrap;
  }

  .bot-row-footer {
    margin-top: 8px;
    display: flex;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }

  .quick-form {
    display: flex;
    flex-direction: column;
    gap: 8px;
    padding: 10px;
    background: #f8fafc;
    border: 1px solid #e5e7eb;
    border-radius: 8px;
    margin-bottom: 12px;

    .row-2 {
      display: flex;
      gap: 8px;
    }

    .form-actions {
      display: flex;
      justify-content: flex-end;
      gap: 8px;
    }
  }

  .task-item.done {
    opacity: 0.65;
    background: #f9fafb;

    .task-title {
      text-decoration: line-through;
    }
  }

  .task-title {
    font-weight: 600;
    font-size: 13px;
    color: #111827;
  }

  .task-meta {
    margin-top: 8px;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 6px;
  }

  .stopped-sub-block {
    margin-top: 10px;
    padding-top: 8px;
    border-top: 1px dashed #e5e7eb;
  }

  .stopped-sub-label {
    font-size: 12px;
    font-weight: 600;
    color: #6b7280;
  }

  .file-row.stopped-svc {
    background: #f8fafc;
    border-color: #e2e8f0;
  }

  .svc-stopped-tag {
    margin-left: 6px;
    font-size: 11px;
    font-weight: 500;
    color: #64748b;
    background: #e2e8f0;
    padding: 1px 6px;
    border-radius: 4px;
  }
}
</style>
