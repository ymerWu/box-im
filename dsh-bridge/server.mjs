import http from 'node:http';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import readline from 'node:readline';
import crypto from 'node:crypto';

const PORT = Number(process.env.BRIDGE_PORT || 8899);
const HOST = process.env.BRIDGE_HOST || '127.0.0.1';
const BRIDGE_TOKEN = process.env.BRIDGE_TOKEN || '';
const NODE_BIN = process.env.NODE_BIN || '/opt/node24/bin/node';
const DSH_BIN = process.env.DSH_BIN || '/opt/deepseek-harness/node_modules/@deepseek-ai/dsh/lib/bin.js';
const WORKSPACE_ROOT = process.env.WORKSPACE_ROOT || '/data/dsh-workspaces';
const SANDBOX_PUBLIC_ROOT = process.env.SANDBOX_PUBLIC_ROOT || '/data/dsh-sandbox';
const PUBLIC_SANDBOX_URL_PREFIX = (process.env.PUBLIC_SANDBOX_URL_PREFIX || 'http://117.72.32.151/boxim/sandbox').replace(/\/+$/, '');
const DSH_HOME_BASE = process.env.DSH_HOME_BASE || '/home/dshrun/.dsh-groups';
const MAX_SANDBOX_FILE_BYTES = 10 * 1024 * 1024;

// 按群常驻热进程复用池（避免每次冷启动浪费 2~3 秒；2C/3.9G 机器限制最多 3 个热进程，空闲 6 分钟自动回收）
const MAX_WARM_WORKERS = Number(process.env.MAX_WARM_WORKERS || 3);
const WARM_IDLE_TTL_MS = Number(process.env.WARM_IDLE_TTL_MS || 6 * 60 * 1000);

const warmPool = new Map(); // groupId -> WorkerEntry
const activeRuns = new Map(); // groupId -> { worker, aborted, startedAt }

function ensureSafeGroupId(raw) {
  const s = String(raw ?? '').trim();
  if (!/^[0-9]{1,18}$/.test(s)) {
    throw new Error('非法的 groupId');
  }
  return s;
}

function getGroupWorkspaceDir(groupId) {
  return path.join(WORKSPACE_ROOT, `group_${groupId}`);
}

function getGroupSandboxPublicDir(groupId) {
  return path.join(SANDBOX_PUBLIC_ROOT, `group_${groupId}`);
}

function getGroupDshHome(groupId) {
  return path.join(DSH_HOME_BASE, `group_${groupId}`);
}

async function ensureGroupWorkspace(groupId, customRules = '', peerBots = []) {
  const wsDir = getGroupWorkspaceDir(groupId);
  const filesDir = path.join(wsDir, 'files');
  const sandboxDir = path.join(wsDir, 'sandbox');
  const outputsDir = path.join(wsDir, 'outputs');
  const dshHome = getGroupDshHome(groupId);
  const pubSandbox = getGroupSandboxPublicDir(groupId);

  await Promise.all([
    fsp.mkdir(filesDir, { recursive: true }),
    fsp.mkdir(sandboxDir, { recursive: true }),
    fsp.mkdir(outputsDir, { recursive: true }),
    fsp.mkdir(dshHome, { recursive: true }),
    fsp.mkdir(pubSandbox, { recursive: true }),
  ]);

  const peerList = Array.isArray(peerBots) && peerBots.length > 0
    ? peerBots.map((b) => `- ${b.name} (code: ${b.code}, 专长: ${b.description || b.badge || '综合协作'})`).join('\n')
    : '（暂无其他可调用 AI 成员）';

  const agentsMd = [
    `# Box-IM 群组工作区 #${groupId}`,
    '',
    '## 目录边界与安全规则（必须严格遵守）',
    `- 当前群工作区根目录：\`${wsDir}\``,
    '- 严禁读取、列出或修改当前工作区目录之外的任何宿主机路径（如 `/root`、`/etc`、`/opt` 或其他 `group_*` 目录）。',
    '- 群聊成员上传的附件位于 `files/` 目录，可随时读取分析。',
    '- 普通分析结果、脚本与导出文档请放入 `outputs/` 目录。',
    `- **HTML 沙盒预览区**：当需要制作 HTML 页面、交互原型、数据可视化看板或图表网页时，请把文件写入 \`sandbox/\` 目录（例如 \`sandbox/report.html\`）；系统会自动将其发布到隔离沙盒预览地址 \`${PUBLIC_SANDBOX_URL_PREFIX}/group_${groupId}/<文件名>\`，请直接把预览链接提供给群成员。`,
    '',
    '## 群内其他 AI 协作成员',
    peerList,
    '',
    customRules ? `## 本群自定义规则\n${customRules.trim()}\n` : '',
  ].join('\n');

  await fsp.writeFile(path.join(wsDir, 'AGENTS.md'), agentsMd, 'utf8');
  return { wsDir, filesDir, sandboxDir, outputsDir, dshHome, pubSandbox };
}

function yamlStr(val) {
  return JSON.stringify(String(val ?? ''));
}

function buildPatchYaml({
  wsDir,
  providerRoute,
  isDeepSeekOfficial,
  providerDisplayName,
  baseUrl,
  modelId,
  contextWindow,
  thinkingEffort,
  compactThresholdRatio,
  compactRetainRatio,
  allowTerminal,
}) {
  const lines = [];
  const safeCtx = Math.max(16000, Math.min(1048576, Number(contextWindow) || 1000000));
  const thresh = Math.max(0.2, Math.min(0.92, Number(compactThresholdRatio) || 0.8));
  const retain = Math.max(0.08, Math.min(thresh - 0.05, Number(compactRetainRatio) || 0.4));

  if (!isDeepSeekOfficial) {
    let normalizedBase = String(baseUrl || '').trim().replace(/\/+$/, '');
    if (normalizedBase.endsWith('/chat/completions')) {
      normalizedBase = normalizedBase.slice(0, -'/chat/completions'.length);
    }
    const modelEntry = [
      `- insert:`,
      `    - id: boxim-dynamic-provider`,
      `      name: '@deepseek-ai/dsh-llm-pi-ai/provider'`,
      `      config:`,
      `        provider: ${yamlStr(providerRoute)}`,
      `        displayName: ${yamlStr(providerDisplayName || providerRoute)}`,
      `        apiKeyEnv: BOXIM_DYNAMIC_API_KEY`,
      `        api: openai-completions`,
      `        baseURL: ${yamlStr(normalizedBase)}`,
      `        models:`,
      `          - id: ${yamlStr(modelId)}`,
      `            name: ${yamlStr(modelId)}`,
      `            contextWindow: ${safeCtx}`,
      `            maxTokens: 16384`,
    ];
    if (thinkingEffort && thinkingEffort !== 'off') {
      modelEntry.push(`            reasoning: true`);
    }
    lines.push(...modelEntry, '');
  }

  lines.push(
    `- id: compaction-basic`,
    `  config:`,
    `    thresholdRatio: ${thresh}`,
    `    retainRatio: ${retain}`,
    `    auto: true`,
    ``,
    `- id: fs-sandbox`,
    `  config:`,
    `    cwd: ${yamlStr(wsDir)}`,
    ``,
    `- id: action-cards`,
    `  disabled: true`,
    `- id: creation-recommendations`,
    `  disabled: true`,
    `- id: plugin-recommendations`,
    `  disabled: true`,
    `- id: tool-plugin-manager`,
    `  disabled: true`,
    ``
  );

  if (!allowTerminal) {
    lines.push(
      `- id: tool-bash`,
      `  disabled: true`,
      ``
    );
  }

  return lines.join('\n');
}

function isSuspiciousEscape(params, wsDir) {
  const raw = JSON.stringify(params || {});
  const lower = raw.toLowerCase();
  const forbidden = [
    '/root',
    '/etc/shadow',
    '/etc/passwd',
    '/opt/box-im/config',
    '.boxim_credentials',
    '.htmlhost_credentials',
    'jd_server_key',
    'mysqldump',
    'systemctl ',
    'iptables',
    'rm -rf /',
  ];
  for (const token of forbidden) {
    if (lower.includes(token)) {
      return `拦截敏感路径或系统命令: ${token}`;
    }
  }
  const m = raw.match(/\/data\/dsh-workspaces\/group_[0-9]+/g);
  if (m) {
    for (const hit of m) {
      if (path.resolve(hit) !== path.resolve(wsDir)) {
        return `禁止跨群访问其他工作区: ${hit}`;
      }
    }
  }
  return null;
}

async function snapshotSandboxFiles(sandboxDir) {
  const map = new Map();
  async function walk(dir, relBase) {
    let entries;
    try {
      entries = await fsp.readdir(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const ent of entries) {
      if (ent.name.startsWith('.') || ent.isSymbolicLink()) continue;
      const full = path.join(dir, ent.name);
      const rel = relBase ? `${relBase}/${ent.name}` : ent.name;
      if (ent.isDirectory()) {
        await walk(full, rel);
      } else if (ent.isFile()) {
        const st = await fsp.stat(full);
        map.set(rel, { mtimeMs: st.mtimeMs, size: st.size });
      }
    }
  }
  await walk(sandboxDir, '');
  return map;
}

async function syncSandboxToPublic(groupId, beforeSnap) {
  const wsSandbox = path.join(getGroupWorkspaceDir(groupId), 'sandbox');
  const pubDir = getGroupSandboxPublicDir(groupId);
  await fsp.mkdir(pubDir, { recursive: true });
  const changedUrls = [];

  async function copyTree(srcDir, dstDir, relBase) {
    let entries;
    try {
      entries = await fsp.readdir(srcDir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const ent of entries) {
      if (ent.name.startsWith('.') || ent.isSymbolicLink()) continue;
      const srcPath = path.join(srcDir, ent.name);
      const dstPath = path.join(dstDir, ent.name);
      const rel = relBase ? `${relBase}/${ent.name}` : ent.name;
      if (ent.isDirectory()) {
        await fsp.mkdir(dstPath, { recursive: true });
        await fsp.chmod(dstPath, 0o755);
        await copyTree(srcPath, dstPath, rel);
      } else if (ent.isFile()) {
        const st = await fsp.stat(srcPath);
        if (st.size > MAX_SANDBOX_FILE_BYTES) continue;
        await fsp.copyFile(srcPath, dstPath);
        await fsp.chmod(dstPath, 0o644);
        const prev = beforeSnap.get(rel);
        if (!prev || prev.mtimeMs !== st.mtimeMs || prev.size !== st.size) {
          const encodedRel = rel.split('/').map(encodeURIComponent).join('/');
          changedUrls.push({
            file: rel,
            size: st.size,
            url: `${PUBLIC_SANDBOX_URL_PREFIX}/group_${groupId}/${encodedRel}`,
          });
        }
      }
    }
  }
  await copyTree(wsSandbox, pubDir, '');
  return changedUrls;
}

function extractTextFromContent(content) {
  if (typeof content === 'string') return content;
  if (!Array.isArray(content)) return '';
  return content
    .filter((b) => b && b.type === 'text' && typeof b.text === 'string')
    .map((b) => b.text)
    .join('\n')
    .trim();
}

function extractReasoningFromContent(content) {
  if (!Array.isArray(content)) return '';
  return content
    .filter((b) => b && (b.type === 'reasoning' || b.type === 'thinking'))
    .map((b) => b.text || b.thinking || '')
    .filter(Boolean)
    .join('\n')
    .trim();
}

function hasToolCallInContent(content) {
  return Array.isArray(content) && content.some((b) => b && (b.type === 'tool-call' || b.type === 'tool_use'));
}

function summarizeToolCall(name, argsRaw) {
  let obj = {};
  try {
    obj = typeof argsRaw === 'string' ? JSON.parse(argsRaw) : (argsRaw || {});
  } catch {}
  if (name === 'write' || name === 'edit' || name === 'read') {
    const p = obj.file_path || obj.path || '';
    const base = p ? path.basename(p) : '';
    return `Harness 工具 [${name}] ${base || p}`;
  }
  if (name === 'bash' || name === 'terminal') {
    const desc = obj.description || obj.command || '';
    return `Harness 沙盒终端：${String(desc).slice(0, 80)}`;
  }
  if (name.includes('web') || name.includes('search')) {
    const q = obj.query || obj.url || '';
    return `Harness 联网 [${name}]：${String(q).slice(0, 80)}`;
  }
  return `Harness 工具 [${name}]`;
}

// ==================== 按群常驻热进程复用池 ====================

async function disposeWorker(worker) {
  if (!worker || worker.disposed) return;
  worker.disposed = true;
  if (warmPool.get(worker.groupId) === worker) {
    warmPool.delete(worker.groupId);
  }
  try {
    worker.rl.close();
  } catch {}
  try {
    worker.proc.kill('SIGTERM');
    setTimeout(() => {
      try { worker.proc.kill('SIGKILL'); } catch {}
    }, 800);
  } catch {}
  if (worker.patchPath) {
    await fsp.rm(worker.patchPath, { force: true }).catch(() => {});
  }
}

function evictIdleWorkersIfNeeded() {
  const now = Date.now();
  // 先回收超时空闲进程
  for (const [, w] of warmPool) {
    if (!w.busy && (now - w.lastUsedAt) > WARM_IDLE_TTL_MS) {
      void disposeWorker(w);
    }
  }
  // 超出最大数量上限时淘汰最久未用的空闲进程
  while (warmPool.size >= MAX_WARM_WORKERS) {
    let oldest = null;
    for (const [, w] of warmPool) {
      if (!w.busy && (!oldest || w.lastUsedAt < oldest.lastUsedAt)) {
        oldest = w;
      }
    }
    if (!oldest) break;
    void disposeWorker(oldest);
  }
}

setInterval(() => {
  const now = Date.now();
  for (const [, w] of warmPool) {
    if (!w.busy && (now - w.lastUsedAt) > WARM_IDLE_TTL_MS) {
      void disposeWorker(w);
    }
  }
}, 60_000).unref();

async function acquireWorker({
  groupId,
  wsDir,
  dshHome,
  sig,
  patchYaml,
  childEnv,
  providerRoute,
  modelId,
  thinkingEffort,
  allowTerminal,
  emit,
}) {
  const existing = warmPool.get(groupId);
  if (existing && !existing.disposed && !existing.busy && existing.sig === sig && existing.proc.exitCode === null) {
    existing.busy = true;
    existing.lastUsedAt = Date.now();
    emit({ type: 'stage', stage: 'thinking', text: '已命中常驻工作区热进程，立即开始思考...' });
    return { worker: existing, reused: true };
  }

  if (existing && !existing.busy) {
    await disposeWorker(existing);
  }
  evictIdleWorkersIfNeeded();

  emit({ type: 'stage', stage: 'preparing', text: '正在初始化 DeepSeek Harness 沙盒工作区...' });
  const patchPath = path.join(dshHome, `patch_${crypto.randomBytes(6).toString('hex')}.yml`);
  await fsp.writeFile(patchPath, patchYaml, { mode: 0o600 });

  const proc = spawn(NODE_BIN, [DSH_BIN, '--profile', 'sdk', '--patch', patchPath], {
    cwd: wsDir,
    env: childEnv,
    stdio: ['pipe', 'pipe', 'pipe'],
  });

  const worker = {
    groupId,
    sig,
    wsDir,
    allowTerminal,
    patchPath,
    proc,
    rl: readline.createInterface({ input: proc.stdout }),
    nextId: 1,
    pending: new Map(),
    stderrBuf: '',
    busy: true,
    disposed: false,
    lastUsedAt: Date.now(),
    turnHandler: null,
  };

  proc.stderr.on('data', (chunk) => {
    worker.stderrBuf += chunk.toString();
    if (worker.stderrBuf.length > 8000) worker.stderrBuf = worker.stderrBuf.slice(-8000);
  });

  proc.on('exit', (code, signal) => {
    const err = new Error(`dsh 进程退出 (code=${code}, signal=${signal})${worker.stderrBuf ? ': ' + worker.stderrBuf.trim().slice(-240) : ''}`);
    for (const [, p] of worker.pending) {
      p.reject(err);
    }
    worker.pending.clear();
    void disposeWorker(worker);
  });

  worker.callRpc = (method, params = {}) => {
    const id = worker.nextId++;
    return new Promise((resolve, reject) => {
      if (worker.disposed || proc.exitCode !== null) {
        reject(new Error('dsh 进程已关闭'));
        return;
      }
      worker.pending.set(id, { resolve, reject });
      try {
        proc.stdin.write(JSON.stringify({ jsonrpc: '2.0', id, method, params }) + '\n');
      } catch (e) {
        worker.pending.delete(id);
        reject(e);
      }
    });
  };

  worker.rl.on('line', (line) => {
    if (!line.trim()) return;
    let msg;
    try {
      msg = JSON.parse(line);
    } catch {
      return;
    }
    if (msg.id != null && !msg.method) {
      const p = worker.pending.get(msg.id);
      if (p) {
        worker.pending.delete(msg.id);
        if (msg.error) p.reject(new Error(msg.error.message || JSON.stringify(msg.error)));
        else p.resolve(msg.result);
      }
    } else if (msg.id != null && msg.method) {
      let result = { cancelled: true };
      if (msg.method === 'approval/request') {
        const toolName = String(msg.params?.toolName || '');
        const denyReason = isSuspiciousEscape(msg.params, wsDir);
        if (!worker.allowTerminal && (toolName.includes('bash') || toolName.includes('terminal'))) {
          result = { outcome: 'rejected' };
          worker.turnHandler?.onApprovalDenied(`🚫 沙盒拦截 [${toolName}]：本群已关闭终端执行权限`);
        } else if (denyReason) {
          result = { outcome: 'rejected' };
          worker.turnHandler?.onApprovalDenied(`🚫 沙盒安全拦截 [${toolName}]：${denyReason}`);
        } else {
          result = { outcome: 'allowed-once' };
        }
      }
      try {
        proc.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: msg.id, result }) + '\n');
      } catch {}
    } else if (msg.method) {
      worker.turnHandler?.onNotification(msg.method, msg.params);
    }
  });

  const initParams = {
    cwd: wsDir,
    provider: providerRoute,
    model: modelId,
    approvalRequests: true,
  };
  if (thinkingEffort && thinkingEffort !== 'off' && ['low', 'medium', 'high'].includes(thinkingEffort)) {
    initParams.reasoningEffort = thinkingEffort;
  }

  try {
    await worker.callRpc('initialize', initParams);
  } catch (initErr) {
    if (initParams.reasoningEffort) {
      delete initParams.reasoningEffort;
      try {
        await worker.callRpc('initialize', initParams);
      } catch (e2) {
        await disposeWorker(worker);
        throw e2;
      }
    } else {
      await disposeWorker(worker);
      throw initErr;
    }
  }

  warmPool.set(groupId, worker);
  return { worker, reused: false };
}

async function runHarnessTurn(payload, onEvent = null) {
  const emit = (ev) => {
    if (typeof onEvent === 'function') {
      try { onEvent(ev); } catch {}
    }
  };

  const groupId = ensureSafeGroupId(payload.groupId);
  const { wsDir, sandboxDir, dshHome } = await ensureGroupWorkspace(
    groupId,
    payload.workspaceRules || '',
    payload.peerBots || []
  );
  const beforeSnap = await snapshotSandboxFiles(sandboxDir);

  const baseUrl = String(payload.baseUrl || 'https://api.deepseek.com/v1').trim();
  const apiKey = String(payload.apiKey || '').trim();
  const rawModel = String(payload.model || 'deepseek-flash').trim();
  const providerCode = String(payload.providerCode || 'deepseek').trim().toLowerCase().replace(/[^a-z0-9_-]/g, '_');
  const isDeepSeekOfficial = baseUrl.toLowerCase().includes('api.deepseek.com');
  const providerRoute = isDeepSeekOfficial ? 'deepseek-official' : `boxim_${providerCode}`;
  const modelId = isDeepSeekOfficial && rawModel === 'deepseek-chat' ? 'deepseek-flash' : rawModel;

  const thinkingEffort = String(payload.thinkingEffort || '').trim().toLowerCase();
  const allowTerminal = payload.allowTerminal !== false;
  const timeoutSec = Math.max(20, Math.min(240, Number(payload.timeoutSec) || 150));
  const ctxLimit = payload.contextLimit || (isDeepSeekOfficial ? 1000000 : 128000);
  const threshRatio = payload.compactThresholdRatio || 0.8;
  const retainRatio = payload.compactRetainRatio || 0.4;

  const keyHash = crypto.createHash('sha256').update(apiKey).digest('hex').slice(0, 12);
  const sig = `${providerRoute}|${baseUrl}|${keyHash}|${modelId}|${thinkingEffort}|${allowTerminal}|${ctxLimit}|${threshRatio}|${retainRatio}`;

  const patchYaml = buildPatchYaml({
    wsDir,
    providerRoute,
    isDeepSeekOfficial,
    providerDisplayName: payload.providerName || providerCode,
    baseUrl,
    modelId,
    contextWindow: ctxLimit,
    thinkingEffort,
    compactThresholdRatio: threshRatio,
    compactRetainRatio: retainRatio,
    allowTerminal,
  });

  const childEnv = {
    PATH: '/opt/node24/bin:/usr/local/bin:/usr/bin:/bin',
    HOME: '/home/dshrun',
    USER: 'dshrun',
    LANG: 'C.UTF-8',
    DSH_HOME: dshHome,
  };
  if (isDeepSeekOfficial) {
    childEnv.DEEPSEEK_API_KEY = apiKey;
  } else {
    childEnv.BOXIM_DYNAMIC_API_KEY = apiKey || 'ollama';
  }

  const startedAt = Date.now();
  let worker = null;
  let reused = false;
  let runState = null;
  let timer = null;
  let shouldDisposeWorker = false;

  const toolLogs = [];
  let lastAssistantText = '';
  let returnedModel = modelId;
  let totalTokens = 0;
  let inputTokens = 0;
  let outputTokens = 0;
  let reasoningTokens = 0;
  let compacted = false;
  let turnError = null;
  let attemptCount = 0;

  try {
    const acquired = await acquireWorker({
      groupId,
      wsDir,
      dshHome,
      sig,
      patchYaml,
      childEnv,
      providerRoute,
      modelId,
      thinkingEffort,
      allowTerminal,
      emit,
    });
    worker = acquired.worker;
    reused = acquired.reused;
    worker.stderrBuf = '';

    runState = { worker, aborted: false, startedAt };
    activeRuns.set(groupId, runState);

    const sessionId = String(payload.sessionId || `group_${groupId}_${Date.now()}`);

    worker.turnHandler = {
      onApprovalDenied(msg) {
        toolLogs.push(msg);
        emit({ type: 'tool_start', summary: msg });
        emit({ type: 'tool_end', ok: false });
      },
      onNotification(method, params) {
        if (method === 'subagent.started') {
          emit({ type: 'tool_start', name: 'subagent', summary: '启动 Harness 子代理协作...' });
          return;
        }
        if (method === 'subagent.finished') {
          emit({ type: 'tool_end', ok: params?.status === 'ok' });
          return;
        }
        if (method !== 'session.event') return;
        const evSessionId = params?.sessionId;
        if (evSessionId && evSessionId !== sessionId) return;
        const ev = params?.event;
        if (!ev) return;

        if (ev.type === 'turn/start' || ev.type === 'assistant/attempt') {
          attemptCount++;
          emit({
            type: 'stage',
            stage: 'thinking',
            text: attemptCount <= 1 ? '智能体正在分析问题并制定执行计划...' : `智能体正在进行第 ${attemptCount} 步推理与验证...`,
          });
        } else if (ev.type === 'tool/call') {
          const summary = summarizeToolCall(ev.data?.name || 'tool', ev.data?.arguments);
          toolLogs.push(summary);
          emit({ type: 'tool_start', name: ev.data?.name || 'tool', summary });
        } else if (ev.type === 'tool/result') {
          const isErr = Boolean(ev.data?.isError || ev.data?.error);
          emit({ type: 'tool_end', ok: !isErr });
        } else if (ev.type === 'compaction/start' || ev.type === 'compaction/end') {
          compacted = true;
          emit({ type: 'compaction' });
        } else if (ev.type === 'assistant/message') {
          const blocks = ev.data?.message?.content;
          const reasoning = extractReasoningFromContent(blocks);
          if (reasoning) {
            emit({ type: 'thinking', text: (attemptCount > 1 ? '\n' : '') + reasoning });
          }
          const text = extractTextFromContent(blocks);
          if (text) {
            if (hasToolCallInContent(blocks)) {
              // 调用工具前的中间思考说明，归入思考流
              emit({ type: 'thinking', text: '\n' + text + '\n' });
            } else {
              lastAssistantText = text;
              emit({ type: 'text_delta', text });
            }
          }
          const m = ev.data?.model || ev.data?.message?.model;
          if (m) returnedModel = String(m);
          const u = ev.data?.usage || ev.data?.message?.usage;
          if (u) {
            const inp = Number(u.inputTokens ?? u.prompt_tokens ?? u.input_tokens ?? 0);
            const out = Number(u.outputTokens ?? u.completion_tokens ?? u.output_tokens ?? 0);
            const tot = Number(u.totalTokens ?? u.total_tokens ?? (inp + out));
            const reas = Number(u.reasoningTokens ?? u.reasoning_tokens ?? 0);
            inputTokens += inp;
            outputTokens += out;
            totalTokens += tot;
            reasoningTokens += reas;
          }
        } else if (ev.type === 'turn/end') {
          const reason = ev.data?.reason;
          if (reason && reason.kind && reason.kind !== 'completed') {
            turnError = reason.message || reason.error || reason.kind;
          }
        } else if (ev.type === 'error') {
          turnError = ev.data?.message || JSON.stringify(ev.data || {});
        }
      },
    };

    timer = setTimeout(() => {
      if (runState) runState.aborted = true;
      shouldDisposeWorker = true;
      turnError = `Harness 任务执行超时（>${timeoutSec}s）`;
      void disposeWorker(worker);
    }, timeoutSec * 1000);

    const contentBlocks = [{ type: 'text', text: String(payload.prompt || '') }];
    if (Array.isArray(payload.images)) {
      for (const img of payload.images.slice(0, 3)) {
        if (img && img.data && img.mimeType) {
          contentBlocks.push({ type: 'image', data: img.data, mimeType: img.mimeType });
        }
      }
    }

    emit({ type: 'stage', stage: 'thinking', text: '正在思考并规划工作区步骤...' });
    await worker.callRpc('session/query', {
      sessionId,
      contentBlocks,
      timeZone: 'Asia/Shanghai',
    });
    await worker.callRpc('session/wait', { sessionId });

    const sandboxFiles = await syncSandboxToPublic(groupId, beforeSnap);
    const elapsedMs = Date.now() - startedAt;

    return {
      ok: !runState.aborted && (!turnError || !!lastAssistantText),
      reply: lastAssistantText || (turnError ? `⚠️ Harness 执行未返回正文：${turnError}` : '已完成工作区任务处理。'),
      error: turnError,
      aborted: runState.aborted,
      reusedWorker: reused,
      driver: 'deepseek-harness',
      dshVersion: '0.3.0-rc.4',
      providerRoute,
      requestModel: modelId,
      returnedModel,
      elapsedMs,
      toolLogs: toolLogs.slice(0, 20),
      sandboxFiles,
      compacted,
      usage: { inputTokens, outputTokens, totalTokens, reasoningTokens },
      stderrTail: turnError ? (worker?.stderrBuf || '').slice(-400) : '',
    };
  } catch (err) {
    shouldDisposeWorker = true;
    const elapsedMs = Date.now() - startedAt;
    return {
      ok: false,
      reply: '',
      error: `${err?.message || err}${worker?.stderrBuf ? ' | ' + worker.stderrBuf.trim().slice(-260) : ''}`,
      aborted: Boolean(runState?.aborted),
      reusedWorker: reused,
      driver: 'deepseek-harness',
      dshVersion: '0.3.0-rc.4',
      providerRoute,
      requestModel: modelId,
      returnedModel,
      elapsedMs,
      toolLogs,
      sandboxFiles: [],
      compacted,
      usage: { inputTokens, outputTokens, totalTokens, reasoningTokens },
    };
  } finally {
    if (timer) clearTimeout(timer);
    if (runState && activeRuns.get(groupId) === runState) {
      activeRuns.delete(groupId);
    }
    if (worker) {
      worker.turnHandler = null;
      worker.busy = false;
      worker.lastUsedAt = Date.now();
      if (shouldDisposeWorker || runState?.aborted || turnError) {
        await disposeWorker(worker);
      }
    }
  }
}

async function listWorkspaceFiles(groupId) {
  const { wsDir, sandboxDir } = await ensureGroupWorkspace(groupId);
  const result = { workspaceFiles: [], sandboxFiles: [] };

  async function scan(dir, relBase, bucket, isSandbox) {
    let entries;
    try {
      entries = await fsp.readdir(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const ent of entries) {
      if (ent.name.startsWith('.') || ent.isSymbolicLink()) continue;
      const full = path.join(dir, ent.name);
      const rel = relBase ? `${relBase}/${ent.name}` : ent.name;
      if (ent.isDirectory()) {
        await scan(full, rel, bucket, isSandbox);
      } else if (ent.isFile()) {
        const st = await fsp.stat(full);
        const item = {
          path: rel,
          name: ent.name,
          size: st.size,
          updatedTime: new Date(st.mtimeMs).toISOString(),
        };
        if (isSandbox) {
          const encodedRel = rel.split('/').map(encodeURIComponent).join('/');
          item.previewUrl = `${PUBLIC_SANDBOX_URL_PREFIX}/group_${groupId}/${encodedRel}`;
        }
        bucket.push(item);
      }
    }
  }

  await scan(path.join(wsDir, 'files'), 'files', result.workspaceFiles, false);
  await scan(path.join(wsDir, 'outputs'), 'outputs', result.workspaceFiles, false);
  await scan(sandboxDir, '', result.sandboxFiles, true);
  await syncSandboxToPublic(groupId, new Map());
  return result;
}

function readJsonBody(req, maxBytes = 25 * 1024 * 1024) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on('data', (c) => {
      total += c.length;
      if (total > maxBytes) {
        reject(new Error('请求体超过上限'));
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', () => {
      try {
        const text = Buffer.concat(chunks).toString('utf8');
        resolve(text ? JSON.parse(text) : {});
      } catch {
        reject(new Error('JSON 格式非法'));
      }
    });
    req.on('error', reject);
  });
}

function sendJson(res, status, data) {
  const body = JSON.stringify(data);
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(body);
}

const server = http.createServer(async (req, res) => {
  try {
    const urlObj = new URL(req.url || '/', `http://${HOST}:${PORT}`);
    const pathname = urlObj.pathname;

    if (req.method === 'GET' && pathname === '/health') {
      const mem = process.memoryUsage();
      return sendJson(res, 200, {
        ok: true,
        service: 'boxim-dsh-bridge',
        nodeVersion: process.version,
        dshVersion: '0.3.0-rc.4',
        bwrapAvailable: fs.existsSync('/usr/bin/bwrap'),
        activeRunCount: activeRuns.size,
        warmWorkerCount: warmPool.size,
        rssMb: Math.round(mem.rss / 1024 / 1024),
        workspaceRoot: WORKSPACE_ROOT,
        sandboxPublicPrefix: PUBLIC_SANDBOX_URL_PREFIX,
      });
    }

    if (BRIDGE_TOKEN) {
      const provided = String(req.headers['x-bridge-token'] || '');
      if (provided !== BRIDGE_TOKEN) {
        return sendJson(res, 401, { ok: false, error: 'Unauthorized bridge token' });
      }
    }

    if (req.method === 'POST' && pathname === '/api/workspace/run-stream') {
      const body = await readJsonBody(req);
      res.writeHead(200, {
        'Content-Type': 'application/x-ndjson; charset=utf-8',
        'Cache-Control': 'no-cache',
        'Connection': 'keep-alive',
      });
      const writeEvent = (ev) => {
        if (!res.writableEnded) {
          try { res.write(JSON.stringify(ev) + '\n'); } catch {}
        }
      };
      const result = await runHarnessTurn(body, writeEvent);
      writeEvent({ type: 'final', result });
      if (!res.writableEnded) res.end();
      return;
    }

    if (req.method === 'POST' && pathname === '/api/workspace/run') {
      const body = await readJsonBody(req);
      const resObj = await runHarnessTurn(body);
      return sendJson(res, 200, resObj);
    }

    if (req.method === 'POST' && pathname === '/api/workspace/sync-file') {
      const body = await readJsonBody(req);
      const groupId = ensureSafeGroupId(body.groupId);
      const safeName = path.basename(String(body.fileName || 'file.bin')).replace(/[\\/:*?"<>|]/g, '_');
      const { filesDir } = await ensureGroupWorkspace(groupId);
      const buf = Buffer.from(String(body.contentBase64 || ''), 'base64');
      const dst = path.join(filesDir, safeName);
      await fsp.writeFile(dst, buf);
      return sendJson(res, 200, { ok: true, relativePath: `files/${safeName}`, size: buf.length });
    }

    const filesMatch = pathname.match(/^\/api\/workspace\/([0-9]+)\/files$/);
    if (req.method === 'GET' && filesMatch) {
      const groupId = ensureSafeGroupId(filesMatch[1]);
      const data = await listWorkspaceFiles(groupId);
      return sendJson(res, 200, { ok: true, ...data });
    }

    const abortMatch = pathname.match(/^\/api\/workspace\/([0-9]+)\/abort$/);
    if (req.method === 'POST' && abortMatch) {
      const groupId = ensureSafeGroupId(abortMatch[1]);
      const running = activeRuns.get(groupId);
      if (running) {
        running.aborted = true;
        await disposeWorker(running.worker);
        return sendJson(res, 200, { ok: true, aborted: true });
      }
      const warm = warmPool.get(groupId);
      if (warm) {
        await disposeWorker(warm);
      }
      return sendJson(res, 200, { ok: true, aborted: false });
    }

    const resetMatch = pathname.match(/^\/api\/workspace\/([0-9]+)\/reset$/);
    if (req.method === 'POST' && resetMatch) {
      const groupId = ensureSafeGroupId(resetMatch[1]);
      const warm = warmPool.get(groupId);
      if (warm) {
        await disposeWorker(warm);
      }
      const dshHome = getGroupDshHome(groupId);
      await fsp.rm(path.join(dshHome, 'sessions'), { recursive: true, force: true }).catch(() => {});
      return sendJson(res, 200, { ok: true });
    }

    return sendJson(res, 404, { ok: false, error: 'Not found' });
  } catch (err) {
    if (!res.headersSent) {
      return sendJson(res, 500, { ok: false, error: err?.message || String(err) });
    }
    if (!res.writableEnded) res.end();
  }
});

server.listen(PORT, HOST, () => {
  console.log(`[boxim-dsh-bridge] listening on http://${HOST}:${PORT} (node ${process.version}, bwrap=${fs.existsSync('/usr/bin/bwrap')}, maxWarm=${MAX_WARM_WORKERS})`);
});
