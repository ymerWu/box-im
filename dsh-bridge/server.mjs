import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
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
const BRIDGE_BIN_DIR = process.env.BRIDGE_BIN_DIR || '/opt/boxim-dsh-bridge/bin';
const WORKSPACE_ROOT = process.env.WORKSPACE_ROOT || '/data/dsh-workspaces';
const SANDBOX_PUBLIC_ROOT = process.env.SANDBOX_PUBLIC_ROOT || '/data/dsh-sandbox';
const PUBLIC_SANDBOX_URL_PREFIX = (process.env.PUBLIC_SANDBOX_URL_PREFIX || 'http://117.72.32.151/boxim/sandbox').replace(/\/+$/, '');
const PUBLIC_APP_URL_PREFIX = (process.env.PUBLIC_APP_URL_PREFIX || 'http://117.72.32.151/boxim/app').replace(/\/+$/, '');
const DSH_HOME_BASE = process.env.DSH_HOME_BASE || '/home/dshrun/.dsh-groups';
const PLATFORM_CALLBACK_URL = process.env.PLATFORM_CALLBACK_URL || 'http://127.0.0.1:8888/ai/internal/sandbox-event';
const POLICY_STATE_FILE = path.join(WORKSPACE_ROOT, '.sandbox-policy.json');
const SERVICE_CATALOG_FILE = path.join(WORKSPACE_ROOT, '.sandbox-services.json');
const MAX_SANDBOX_FILE_BYTES = 10 * 1024 * 1024;
const BWRAP_BIN = '/usr/bin/bwrap';
const BWRAP_AVAILABLE = fs.existsSync(BWRAP_BIN);

// 动态可调的全局沙盒管控策略（2C/3.9G 安全默认值，启动时自动从持久化文件恢复）
const sandboxPolicy = {
  portStart: Number(process.env.SANDBOX_PORT_START || 18001),
  portEnd: Number(process.env.SANDBOX_PORT_END || 18005),
  maxServices: Number(process.env.SANDBOX_MAX_SERVICES || 3),
  defaultTtlMinutes: Number(process.env.SANDBOX_DEFAULT_TTL_MIN || 30),
  maxRuntimeMinutes: Number(process.env.SANDBOX_MAX_RUNTIME_MIN || 120),
  maxServiceMemMb: Number(process.env.SANDBOX_MAX_SERVICE_MEM_MB || 256),
  maxWarmWorkers: Number(process.env.MAX_WARM_WORKERS || 3),
  warmIdleMinutes: Number(process.env.WARM_IDLE_MIN || 6),
  minHostAvailMemMb: Number(process.env.SANDBOX_MIN_HOST_AVAIL_MB || 420),
};

const warmPool = new Map(); // groupId -> WorkerEntry
const activeRuns = new Map(); // groupId -> { worker, aborted, startedAt }
const managedServices = new Map(); // serviceId ("g<gid>_<name>") -> ServiceEntry
const serviceCatalog = new Map(); // serviceId -> { id, groupId, name, command, ttlMinutes, previewUrl, lastStoppedReason, lastStoppedAt, updatedAt }
const recentStoppedEvents = []; // 最近 30 条自动休眠/手动停止记录，供管控台展示

function loadPersistedState() {
  try {
    if (fs.existsSync(POLICY_STATE_FILE)) {
      const saved = JSON.parse(fs.readFileSync(POLICY_STATE_FILE, 'utf8'));
      if (saved && typeof saved === 'object') {
        if (saved.maxServices != null) sandboxPolicy.maxServices = Math.max(1, Math.min(5, Number(saved.maxServices)));
        if (saved.defaultTtlMinutes != null) sandboxPolicy.defaultTtlMinutes = Math.max(5, Math.min(240, Number(saved.defaultTtlMinutes)));
        if (saved.maxRuntimeMinutes != null) sandboxPolicy.maxRuntimeMinutes = Math.max(15, Math.min(480, Number(saved.maxRuntimeMinutes)));
        if (saved.maxServiceMemMb != null) sandboxPolicy.maxServiceMemMb = Math.max(128, Math.min(512, Number(saved.maxServiceMemMb)));
        if (saved.warmIdleMinutes != null) sandboxPolicy.warmIdleMinutes = Math.max(1, Math.min(30, Number(saved.warmIdleMinutes)));
        console.log('[boxim-dsh-bridge] loaded persisted sandboxPolicy:', JSON.stringify(sandboxPolicy));
      }
    }
  } catch (e) {
    console.warn('[boxim-dsh-bridge] load policy failed:', e?.message);
  }
  try {
    if (fs.existsSync(SERVICE_CATALOG_FILE)) {
      const arr = JSON.parse(fs.readFileSync(SERVICE_CATALOG_FILE, 'utf8'));
      if (Array.isArray(arr)) {
        for (const item of arr) {
          if (item && item.id && item.groupId && item.name && item.command) {
            serviceCatalog.set(String(item.id), {
              ...item,
              groupId: String(item.groupId),
            });
          }
        }
        console.log(`[boxim-dsh-bridge] loaded ${serviceCatalog.size} persisted service catalog entries`);
      }
    }
  } catch (e) {
    console.warn('[boxim-dsh-bridge] load service catalog failed:', e?.message);
  }
}

async function savePersistedPolicy() {
  try {
    await fsp.mkdir(WORKSPACE_ROOT, { recursive: true });
    const tmp = `${POLICY_STATE_FILE}.tmp`;
    await fsp.writeFile(tmp, JSON.stringify(sandboxPolicy, null, 2), { mode: 0o600 });
    await fsp.rename(tmp, POLICY_STATE_FILE);
  } catch (e) {
    console.warn('[boxim-dsh-bridge] save policy failed:', e?.message);
  }
}

async function saveServiceCatalog() {
  try {
    await fsp.mkdir(WORKSPACE_ROOT, { recursive: true });
    const tmp = `${SERVICE_CATALOG_FILE}.tmp`;
    const list = [...serviceCatalog.values()].slice(-60);
    await fsp.writeFile(tmp, JSON.stringify(list, null, 2), { mode: 0o600 });
    await fsp.rename(tmp, SERVICE_CATALOG_FILE);
  } catch (e) {
    console.warn('[boxim-dsh-bridge] save service catalog failed:', e?.message);
  }
}

function notifyPlatformSandboxEvent(eventObj) {
  if (!PLATFORM_CALLBACK_URL) return;
  try {
    const u = new URL(PLATFORM_CALLBACK_URL);
    const payload = JSON.stringify(eventObj);
    const headers = {
      'Content-Type': 'application/json',
      'Content-Length': Buffer.byteLength(payload),
    };
    if (BRIDGE_TOKEN) headers['X-Bridge-Token'] = BRIDGE_TOKEN;
    const req = http.request(
      {
        hostname: u.hostname,
        port: Number(u.port || 80),
        path: u.pathname + u.search,
        method: 'POST',
        headers,
        timeout: 5000,
      },
      (res) => { res.resume(); }
    );
    req.on('error', () => {});
    req.write(payload);
    req.end();
  } catch {}
}

loadPersistedState();

function ensureSafeGroupId(raw) {
  const s = String(raw ?? '').trim();
  if (!/^[0-9]{1,18}$/.test(s)) {
    throw new Error('非法的 groupId');
  }
  return s;
}

function ensureSafeServiceName(raw) {
  const s = String(raw ?? '').trim().toLowerCase();
  if (!/^[a-z0-9][a-z0-9_-]{0,31}$/.test(s)) {
    throw new Error('服务名仅支持小写字母、数字、短横线或下划线（1~32位，且以字母或数字开头）');
  }
  return s;
}

function makeGroupServiceToken(groupId) {
  const secret = BRIDGE_TOKEN || 'boxim-local-sandbox-fallback';
  return crypto.createHmac('sha256', secret).update(`group_svc:${groupId}`).digest('hex').slice(0, 32);
}

function verifyGroupServiceToken(groupId, provided) {
  if (!provided) return false;
  const expected = makeGroupServiceToken(groupId);
  try {
    return crypto.timingSafeEqual(Buffer.from(String(provided)), Buffer.from(expected));
  } catch {
    return false;
  }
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
    `- **静态 HTML 沙盒预览区（推荐）**：制作纯前端 HTML/JS/CSS 页面、图表看板时，请把文件写入 \`sandbox/\`（如 \`sandbox/report.html\`）；系统会自动发布到隔离只读预览地址 \`${PUBLIC_SANDBOX_URL_PREFIX}/group_${groupId}/<文件名>\`。`,
    '',
    '## 动态后端服务托管规范（必须使用 sandbox-service 启动）',
    '- 严禁使用 `nohup`、`&` 或后台守护方式私自起野生进程；所有需要常驻监听端口的动态服务（如 Node.js / Python Web/API 演示服务）**必须**通过内置命令 `sandbox-service` 登记启动：',
    '  1. 代码必须监听 `127.0.0.1` 和环境变量 `PORT`（不要写死端口）；页面内调用自身 API 请一律使用相对路径（如 `./api/xxx`）。',
    '  2. 启动命令示例：`sandbox-service start --name demo-api --cmd "node sandbox/server.js"` 或 `sandbox-service start --name py-app --cmd "python3 sandbox/app.py"`。',
    `  3. 启动成功后会返回受控公网访问地址 \`${PUBLIC_APP_URL_PREFIX}/group_${groupId}/<服务名>/\`，请直接发给群成员；服务会受 IM 端「沙盒空间管控台」监控（支持一键关闭与空闲自动休眠）。`,
    '  4. 管理本群服务：`sandbox-service list` / `sandbox-service logs --name <名>` / `sandbox-service stop --name <名>`。',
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
    '/etc/boxim-dsh-bridge',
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

// ==================== 宿主机资源与进程内存采集 ====================

function readPidRssMb(pid) {
  if (!pid || pid <= 0) return 0;
  try {
    const txt = fs.readFileSync(`/proc/${pid}/status`, 'utf8');
    const m = txt.match(/^VmRSS:\s+(\d+)\s+kB/m);
    return m ? Math.round(Number(m[1]) / 1024) : 0;
  } catch {
    return 0;
  }
}

function readProcessGroupRssMb(leaderPid) {
  if (!leaderPid || leaderPid <= 0) return 0;
  let totalKb = 0;
  try {
    const entries = fs.readdirSync('/proc');
    for (const name of entries) {
      if (!/^\d+$/.test(name)) continue;
      try {
        const stat = fs.readFileSync(`/proc/${name}/stat`, 'utf8');
        const rparen = stat.lastIndexOf(')');
        if (rparen < 0) continue;
        const fields = stat.slice(rparen + 2).split(' ');
        // fields[2] is pgrp, pid is Number(name)
        const pgrp = Number(fields[2]);
        if (Number(name) === leaderPid || pgrp === leaderPid) {
          const st = fs.readFileSync(`/proc/${name}/status`, 'utf8');
          const m = st.match(/^VmRSS:\s+(\d+)\s+kB/m);
          if (m) totalKb += Number(m[1]);
        }
      } catch {}
    }
  } catch {
    return readPidRssMb(leaderPid);
  }
  return Math.round(totalKb / 1024);
}

function readHostMemory() {
  try {
    const raw = fs.readFileSync('/proc/meminfo', 'utf8');
    const getKb = (k) => {
      const m = raw.match(new RegExp(`^${k}:\\s+(\\d+)\\s+kB`, 'm'));
      return m ? Number(m[1]) : 0;
    };
    const totalMb = Math.round(getKb('MemTotal') / 1024);
    const availMb = Math.round(getKb('MemAvailable') / 1024);
    const usedMb = Math.max(0, totalMb - availMb);
    const usedPct = totalMb > 0 ? Math.round((usedMb / totalMb) * 100) : 0;
    return { totalMb, availMb, usedMb, usedPct };
  } catch {
    const totalMb = Math.round(os.totalmem() / 1024 / 1024);
    const availMb = Math.round(os.freemem() / 1024 / 1024);
    return { totalMb, availMb, usedMb: totalMb - availMb, usedPct: totalMb > 0 ? Math.round(((totalMb - availMb) / totalMb) * 100) : 0 };
  }
}

async function readDiskStats() {
  try {
    const st = await fsp.statfs(WORKSPACE_ROOT);
    const totalGb = Number(((st.blocks * st.bsize) / (1024 ** 3)).toFixed(1));
    const availGb = Number(((st.bavail * st.bsize) / (1024 ** 3)).toFixed(1));
    const usedGb = Number(Math.max(0, totalGb - availGb).toFixed(1));
    const usedPct = totalGb > 0 ? Math.round((usedGb / totalGb) * 100) : 0;
    return { totalGb, availGb, usedGb, usedPct };
  } catch {
    return { totalGb: 0, availGb: 0, usedGb: 0, usedPct: 0 };
  }
}

async function getDirStats(dirPath) {
  let bytes = 0;
  let files = 0;
  let latestMtimeMs = 0;
  async function walk(d) {
    let entries;
    try {
      entries = await fsp.readdir(d, { withFileTypes: true });
    } catch {
      return;
    }
    for (const ent of entries) {
      if (ent.name.startsWith('.') || ent.isSymbolicLink()) continue;
      const full = path.join(d, ent.name);
      if (ent.isDirectory()) {
        await walk(full);
      } else if (ent.isFile()) {
        try {
          const st = await fsp.stat(full);
          bytes += st.size;
          files++;
          if (st.mtimeMs > latestMtimeMs) latestMtimeMs = st.mtimeMs;
        } catch {}
      }
    }
  }
  await walk(dirPath);
  return { bytes, files, latestMtimeMs };
}

// ==================== 托管动态后端服务引擎 ====================

function parseAndValidateServiceCommand(rawCmd, wsDir) {
  const cmdStr = String(rawCmd || '').trim();
  if (!cmdStr || cmdStr.length > 300) {
    throw new Error('启动命令为空或过长');
  }
  if (/[;&|`$><\r\n]/.test(cmdStr)) {
    throw new Error('出于安全限制，启动命令不允许包含 shell 管道、重定向或命令拼接符（;&|`$><）');
  }
  // 简单按空格/引号拆参
  const tokens = [];
  const re = /"([^"]*)"|'([^']*)'|(\S+)/g;
  let m;
  while ((m = re.exec(cmdStr)) !== null) {
    tokens.push(m[1] ?? m[2] ?? m[3]);
  }
  if (tokens.length === 0) {
    throw new Error('无法解析启动命令');
  }
  const exeRaw = tokens[0];
  let exeBin;
  if (exeRaw === 'node' || exeRaw === '/opt/node24/bin/node') {
    exeBin = NODE_BIN;
  } else if (exeRaw === 'python3' || exeRaw === 'python' || exeRaw === '/usr/bin/python3') {
    exeBin = '/usr/bin/python3';
  } else {
    throw new Error(`仅允许使用 node 或 python3 启动受控沙盒动态服务，当前命令为: ${exeRaw}`);
  }

  const args = tokens.slice(1);
  // 检查参数中是否存在敏感路径越权
  const escapeHit = isSuspiciousEscape(args, wsDir);
  if (escapeHit) {
    throw new Error(escapeHit);
  }
  for (const a of args) {
    if (a.includes('..')) {
      throw new Error(`参数禁止包含上级目录跳转 "..": ${a}`);
    }
  }
  return { exeBin, args, displayCmd: cmdStr };
}

function allocatePort() {
  const used = new Set([...managedServices.values()].map((s) => s.port));
  for (let p = sandboxPolicy.portStart; p <= sandboxPolicy.portEnd; p++) {
    if (!used.has(p)) return p;
  }
  return null;
}

function waitTcpReady(port, timeoutMs = 10000, isExitedFn = () => false) {
  const deadline = Date.now() + timeoutMs;
  return new Promise((resolve) => {
    function probe() {
      if (isExitedFn()) {
        resolve(false);
        return;
      }
      const sock = net.createConnection({ host: '127.0.0.1', port });
      sock.once('connect', () => {
        sock.destroy();
        resolve(true);
      });
      sock.once('error', () => {
        sock.destroy();
        if (Date.now() >= deadline) {
          resolve(false);
        } else {
          setTimeout(probe, 250);
        }
      });
    }
    probe();
  });
}

function pushStoppedEvent(entry, reason) {
  recentStoppedEvents.unshift({
    id: entry.id,
    groupId: entry.groupId,
    name: entry.name,
    port: entry.port,
    reason,
    stoppedAt: new Date().toISOString(),
  });
  if (recentStoppedEvents.length > 30) {
    recentStoppedEvents.length = 30;
  }
}

async function stopManagedService(serviceId, reason = '手动停止', notifyGroup = false) {
  const entry = managedServices.get(serviceId);
  if (!entry) return false;
  managedServices.delete(serviceId);
  entry.status = 'stopped';
  entry.stopReason = reason;
  try {
    if (entry.pid > 0) {
      try { process.kill(-entry.pid, 'SIGTERM'); } catch {}
      setTimeout(() => {
        try { process.kill(-entry.pid, 'SIGKILL'); } catch {}
      }, 600);
    }
  } catch {}
  pushStoppedEvent(entry, reason);
  const cat = serviceCatalog.get(serviceId);
  if (cat) {
    cat.lastStoppedReason = reason;
    cat.lastStoppedAt = new Date().toISOString();
    void saveServiceCatalog();
  }
  if (notifyGroup) {
    notifyPlatformSandboxEvent({
      event: 'auto_sleep',
      serviceId: entry.id,
      groupId: Number(entry.groupId),
      name: entry.name,
      port: entry.port,
      reason,
    });
  }
  console.log(`[sandbox-svc] stopped ${entry.id} (port ${entry.port}) reason=${reason} notifyGroup=${notifyGroup}`);
  return true;
}

function serializeService(s) {
  const now = Date.now();
  const rssMb = s.status === 'running' ? readProcessGroupRssMb(s.pid) : 0;
  const idleSec = Math.max(0, Math.round((now - s.lastAccessAt) / 1000));
  const uptimeSec = Math.max(0, Math.round((now - s.startedAt) / 1000));
  const ttlSec = s.ttlMinutes * 60;
  const remainTtlSec = Math.max(0, ttlSec - idleSec);
  return {
    id: s.id,
    groupId: Number(s.groupId),
    name: s.name,
    port: s.port,
    pid: s.pid,
    command: s.command,
    status: s.status,
    rssMb,
    uptimeSec,
    idleSec,
    ttlMinutes: s.ttlMinutes,
    remainTtlSec,
    startedAt: new Date(s.startedAt).toISOString(),
    lastAccessAt: new Date(s.lastAccessAt).toISOString(),
    previewUrl: `${PUBLIC_APP_URL_PREFIX}/group_${s.groupId}/${encodeURIComponent(s.name)}/`,
    logLines: s.logs.length,
  };
}

async function startManagedService({ groupId, name, command, ttlMinutes }) {
  const gid = ensureSafeGroupId(groupId);
  const svcName = ensureSafeServiceName(name);
  const { wsDir } = await ensureGroupWorkspace(gid);
  const { exeBin, args, displayCmd } = parseAndValidateServiceCommand(command, wsDir);

  // 检查宿主机可用内存红线
  const hostMem = readHostMemory();
  if (hostMem.availMb < sandboxPolicy.minHostAvailMemMb) {
    // 先回收全部空闲热进程再判断一次
    for (const [, w] of warmPool) {
      if (!w.busy) await disposeWorker(w);
    }
    const mem2 = readHostMemory();
    if (mem2.availMb < sandboxPolicy.minHostAvailMemMb) {
      throw new Error(`服务器当前可用内存仅 ${mem2.availMb}MB（安全红线 ${sandboxPolicy.minHostAvailMemMb}MB），请先在管控台释放旧沙盒服务`);
    }
  }

  const serviceId = `g${gid}_${svcName}`;
  // 同名服务先平滑替换
  if (managedServices.has(serviceId)) {
    await stopManagedService(serviceId, '重启替换同名服务');
  }

  // 并发上限控制：满员时自动休眠最久未访问的服务
  while (managedServices.size >= sandboxPolicy.maxServices) {
    let oldest = null;
    for (const [, s] of managedServices) {
      if (!oldest || s.lastAccessAt < oldest.lastAccessAt) {
        oldest = s;
      }
    }
    if (!oldest) break;
    await stopManagedService(oldest.id, '并发数达上限，自动休眠最久未访问服务');
  }

  const port = allocatePort();
  if (!port) {
    throw new Error(`受控端口池 (${sandboxPolicy.portStart}-${sandboxPolicy.portEnd}) 已全部分配，请先停止不需要的服务`);
  }

  const safeTtl = Math.max(5, Math.min(240, Number(ttlMinutes) || sandboxPolicy.defaultTtlMinutes));
  const basePath = `/boxim/app/group_${gid}/${svcName}`;

  const svcEnv = {
    PATH: '/opt/node24/bin:/usr/local/bin:/usr/bin:/bin',
    HOME: wsDir,
    LANG: 'C.UTF-8',
    PORT: String(port),
    HOST: '127.0.0.1',
    BOXIM_GROUP_ID: gid,
    BASE_PATH: basePath,
    PYTHONUNBUFFERED: '1',
  };

  let spawnBin = exeBin;
  let spawnArgs = args;
  if (BWRAP_AVAILABLE) {
    const bwrapArgs = [
      '--die-with-parent',
      '--ro-bind', '/usr', '/usr',
      '--ro-bind', '/bin', '/bin',
      '--ro-bind', '/lib', '/lib',
    ];
    if (fs.existsSync('/lib64')) bwrapArgs.push('--ro-bind', '/lib64', '/lib64');
    if (fs.existsSync('/opt/node24')) bwrapArgs.push('--ro-bind', '/opt/node24', '/opt/node24');
    if (fs.existsSync('/etc/ssl')) bwrapArgs.push('--ro-bind', '/etc/ssl', '/etc/ssl');
    if (fs.existsSync('/etc/ca-certificates')) bwrapArgs.push('--ro-bind', '/etc/ca-certificates', '/etc/ca-certificates');
    if (fs.existsSync('/etc/resolv.conf')) bwrapArgs.push('--ro-bind', '/etc/resolv.conf', '/etc/resolv.conf');
    if (fs.existsSync('/etc/hosts')) bwrapArgs.push('--ro-bind', '/etc/hosts', '/etc/hosts');
    bwrapArgs.push(
      '--proc', '/proc',
      '--dev', '/dev',
      '--tmpfs', '/tmp',
      '--bind', wsDir, wsDir,
      '--chdir', wsDir,
      '--',
      exeBin,
      ...args
    );
    spawnBin = BWRAP_BIN;
    spawnArgs = bwrapArgs;
  }

  const child = spawn(spawnBin, spawnArgs, {
    cwd: wsDir,
    env: svcEnv,
    detached: true,
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  const now = Date.now();
  const entry = {
    id: serviceId,
    groupId: gid,
    name: svcName,
    port,
    pid: child.pid,
    command: displayCmd,
    proc: child,
    status: 'starting',
    startedAt: now,
    lastAccessAt: now,
    ttlMinutes: safeTtl,
    logs: [],
    exited: false,
    exitCode: null,
  };

  const appendLog = (prefix, chunk) => {
    const lines = chunk.toString('utf8').replace(/\r\n/g, '\n').split('\n');
    for (const l of lines) {
      if (!l) continue;
      entry.logs.push(`[${new Date().toISOString().slice(11, 19)} ${prefix}] ${l.slice(0, 400)}`);
      if (entry.logs.length > 150) entry.logs.shift();
    }
  };
  child.stdout.on('data', (c) => appendLog('OUT', c));
  child.stderr.on('data', (c) => appendLog('ERR', c));
  child.on('exit', (code, signal) => {
    entry.exited = true;
    entry.exitCode = code;
    if (managedServices.get(serviceId) === entry) {
      managedServices.delete(serviceId);
      entry.status = 'exited';
      pushStoppedEvent(entry, `进程自行退出 (code=${code}, signal=${signal})`);
    }
  });

  managedServices.set(serviceId, entry);

  const ready = await waitTcpReady(port, 10000, () => entry.exited);
  if (!ready) {
    const logsSnapshot = entry.logs.slice(-30).join('\n');
    await stopManagedService(serviceId, '启动探测超时或进程退出');
    const err = new Error(`服务在 10 秒内未能监听 127.0.0.1:${port}（请确认代码监听了 process.env.PORT / os.environ["PORT"]）`);
    err.logs = logsSnapshot;
    throw err;
  }

  entry.status = 'running';
  entry.lastAccessAt = Date.now();
  const serialized = serializeService(entry);
  serviceCatalog.set(serviceId, {
    id: serviceId,
    groupId: gid,
    name: svcName,
    command: displayCmd,
    ttlMinutes: safeTtl,
    previewUrl: serialized.previewUrl,
    lastStoppedReason: '',
    lastStoppedAt: null,
    updatedAt: new Date().toISOString(),
  });
  void saveServiceCatalog();
  console.log(`[sandbox-svc] started ${entry.id} pid=${entry.pid} port=${entry.port} cmd=${entry.command}`);
  return serialized;
}

async function restartManagedService(serviceId) {
  const running = managedServices.get(serviceId);
  if (running) {
    const snap = {
      groupId: running.groupId,
      name: running.name,
      command: running.command,
      ttlMinutes: running.ttlMinutes,
    };
    return await startManagedService(snap);
  }
  const cat = serviceCatalog.get(serviceId);
  if (!cat) {
    throw new Error('未找到该服务的历史启动定义，无法热唤醒，请回到群里让 AI 重新启动');
  }
  const wsDir = getGroupWorkspaceDir(cat.groupId);
  if (!fs.existsSync(wsDir)) {
    serviceCatalog.delete(serviceId);
    void saveServiceCatalog();
    throw new Error('该群工作区已被清空，无法重启服务');
  }
  return await startManagedService({
    groupId: cat.groupId,
    name: cat.name,
    command: cat.command,
    ttlMinutes: cat.ttlMinutes,
  });
}

// 统一反向代理：/boxim/app/group_<gid>/<svcName>[/<rest>] -> 127.0.0.1:<port>/<rest>
function proxyDynamicApp(req, res, pathname, search) {
  const m = pathname.match(/^\/boxim\/app\/group_([0-9]+)\/([a-zA-Z0-9_-]+)(\/.*)?$/);
  if (!m) {
    res.writeHead(404, { 'Content-Type': 'text/html; charset=utf-8' });
    res.end('<h3>404 - 无效的沙盒服务路径</h3>');
    return;
  }
  const gid = m[1];
  const svcName = m[2].toLowerCase();
  const restPath = m[3] || '/';
  const serviceId = `g${gid}_${svcName}`;

  if (req.method === 'OPTIONS') {
    res.writeHead(204, {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'GET,POST,PUT,DELETE,PATCH,OPTIONS',
      'Access-Control-Allow-Headers': '*',
    });
    res.end();
    return;
  }

  const entry = managedServices.get(serviceId);
  if (!entry || entry.status !== 'running') {
    res.writeHead(503, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
    res.end(`<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><title>沙盒服务已休眠</title>
<style>body{font-family:system-ui,-apple-system,sans-serif;background:#f8fafc;color:#1e293b;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0}
.box{background:#fff;border:1px solid #e2e8f0;border-radius:14px;padding:28px 32px;max-width:460px;box-shadow:0 6px 24px rgba(15,23,42,.06)}
h2{margin:0 0 10px;font-size:18px;color:#0f172a}p{margin:6px 0;font-size:14px;line-height:1.6;color:#475569}code{background:#f1f5f9;padding:2px 6px;border-radius:4px}</style></head>
<body><div class="box"><h2>⏸️ 群沙盒服务已停止或自动休眠</h2>
<p>服务 <code>${svcName}</code>（群 #${gid}）当前未运行，可能已被管理员手动关闭，或因空闲超时自动休眠以释放服务器资源。</p>
<p>如需继续使用，请在对应群聊中让 AI 重新启动，或前往 IM「设置 → AI 助手配置 → 沙盒空间管控」查看状态。</p></div></body></html>`);
    return;
  }

  // 刷新最后访问时间（自动续期 TTL）
  entry.lastAccessAt = Date.now();

  const proxyHeaders = { ...req.headers };
  delete proxyHeaders.cookie; // 绝不把主站 Cookie 透传给沙盒动态服务
  delete proxyHeaders.authorization;
  proxyHeaders.host = `127.0.0.1:${entry.port}`;
  proxyHeaders['x-forwarded-prefix'] = `/boxim/app/group_${gid}/${svcName}`;

  const upReq = http.request(
    {
      hostname: '127.0.0.1',
      port: entry.port,
      path: restPath + (search || ''),
      method: req.method,
      headers: proxyHeaders,
      timeout: 30000,
    },
    (upRes) => {
      const outHeaders = { ...upRes.headers };
      delete outHeaders['set-cookie']; // 禁止沙盒服务向主站域名种 Cookie
      outHeaders['Access-Control-Allow-Origin'] = '*';
      outHeaders['X-Content-Type-Options'] = 'nosniff';
      outHeaders['Referrer-Policy'] = 'no-referrer';
      outHeaders['Cache-Control'] = 'no-store';
      const ct = String(outHeaders['content-type'] || '').toLowerCase();
      if (ct.includes('text/html')) {
        // 强制 HTML 运行在严格 CSP 沙盒源，彻底隔离主站 sessionStorage/localStorage Token
        outHeaders['Content-Security-Policy'] = 'sandbox allow-scripts allow-forms allow-popups allow-modals';
      }
      res.writeHead(upRes.statusCode || 200, outHeaders);
      upRes.pipe(res);
    }
  );
  upReq.on('error', (err) => {
    if (!res.headersSent) {
      res.writeHead(502, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ ok: false, error: `沙盒服务连接异常: ${err.message}` }));
    }
  });
  req.pipe(upReq);
}

// ==================== 静态 HTML 沙盒扫描与同步 ====================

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
  const ttlMs = sandboxPolicy.warmIdleMinutes * 60 * 1000;
  for (const [, w] of warmPool) {
    if (!w.busy && (now - w.lastUsedAt) > ttlMs) {
      void disposeWorker(w);
    }
  }
  while (warmPool.size >= sandboxPolicy.maxWarmWorkers) {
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

// 后台每 30 秒巡检：自动回收超时热进程、自动休眠空闲/超时/超内存动态服务、守护主机安全内存水位
setInterval(async () => {
  const now = Date.now();
  const warmTtlMs = sandboxPolicy.warmIdleMinutes * 60 * 1000;
  for (const [, w] of warmPool) {
    if (!w.busy && (now - w.lastUsedAt) > warmTtlMs) {
      await disposeWorker(w);
    }
  }

  for (const [id, svc] of [...managedServices.entries()]) {
    if (svc.status !== 'running') continue;
    const idleMs = now - svc.lastAccessAt;
    const uptimeMs = now - svc.startedAt;
    const rssMb = readProcessGroupRssMb(svc.pid);
    if (rssMb > sandboxPolicy.maxServiceMemMb) {
      await stopManagedService(id, `内存超限 (${rssMb}MB > ${sandboxPolicy.maxServiceMemMb}MB) 自动保护停止`, true);
    } else if (idleMs > svc.ttlMinutes * 60 * 1000) {
      await stopManagedService(id, `空闲超过 ${svc.ttlMinutes} 分钟自动休眠`, true);
    } else if (uptimeMs > sandboxPolicy.maxRuntimeMinutes * 60 * 1000) {
      await stopManagedService(id, `已达单次最长运行上限 (${sandboxPolicy.maxRuntimeMinutes} 分钟) 自动停止`, true);
    }
  }

  // 主机可用内存保底红线回收
  const mem = readHostMemory();
  if (mem.availMb < sandboxPolicy.minHostAvailMemMb) {
    for (const [, w] of warmPool) {
      if (!w.busy) await disposeWorker(w);
    }
    const memAfterWarm = readHostMemory();
    if (memAfterWarm.availMb < sandboxPolicy.minHostAvailMemMb && managedServices.size > 0) {
      const sorted = [...managedServices.values()].sort((a, b) => a.lastAccessAt - b.lastAccessAt);
      for (const s of sorted) {
        await stopManagedService(s.id, `宿主机可用内存低于 ${sandboxPolicy.minHostAvailMemMb}MB，保底回收`, true);
        if (readHostMemory().availMb >= sandboxPolicy.minHostAvailMemMb) break;
      }
    }
  }
}, 30_000).unref();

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
    modelId,
    allowTerminal,
    patchPath,
    proc,
    rl: readline.createInterface({ input: proc.stdout }),
    nextId: 1,
    pending: new Map(),
    stderrBuf: '',
    busy: true,
    disposed: false,
    startedAt: Date.now(),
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
    PATH: `${BRIDGE_BIN_DIR}:/opt/node24/bin:/usr/local/bin:/usr/bin:/bin`,
    HOME: '/home/dshrun',
    USER: 'dshrun',
    LANG: 'C.UTF-8',
    DSH_HOME: dshHome,
    BOXIM_GROUP_ID: groupId,
    BOXIM_GROUP_TICKET: makeGroupServiceToken(groupId),
    BOXIM_BRIDGE_HOST: HOST,
    BOXIM_BRIDGE_PORT: String(PORT),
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
    const groupServices = [...managedServices.values()]
      .filter((s) => s.groupId === groupId && s.status === 'running')
      .map(serializeService);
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
      runningServices: groupServices,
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
      runningServices: [],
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
  const result = { workspaceFiles: [], sandboxFiles: [], services: [] };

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

  result.services = [...managedServices.values()]
    .filter((s) => s.groupId === groupId && s.status === 'running')
    .map(serializeService);
  result.stoppedServices = [...serviceCatalog.values()]
    .filter((c) => c.groupId === groupId && !managedServices.has(c.id))
    .map((c) => ({ ...c, groupId: Number(c.groupId), status: 'stopped' }));
  const w = warmPool.get(groupId);
  result.warmWorker = w && !w.disposed
    ? {
        pid: w.proc.pid,
        modelId: w.modelId,
        busy: w.busy,
        rssMb: readPidRssMb(w.proc.pid),
        idleSec: Math.max(0, Math.round((Date.now() - w.lastUsedAt) / 1000)),
      }
    : null;
  return result;
}

// ==================== 全局沙盒空间与服务管控概览 ====================

async function buildSandboxOverview() {
  const hostMem = readHostMemory();
  const disk = await readDiskStats();
  const now = Date.now();

  const groupIds = new Set();
  const scanDirForGroups = async (root) => {
    try {
      const ents = await fsp.readdir(root, { withFileTypes: true });
      for (const e of ents) {
        if (e.isDirectory()) {
          const m = e.name.match(/^group_([0-9]+)$/);
          if (m) groupIds.add(m[1]);
        }
      }
    } catch {}
  };
  await Promise.all([scanDirForGroups(WORKSPACE_ROOT), scanDirForGroups(SANDBOX_PUBLIC_ROOT)]);
  for (const gid of warmPool.keys()) groupIds.add(gid);
  for (const s of managedServices.values()) groupIds.add(s.groupId);

  const services = [...managedServices.values()].map(serializeService);
  const warmWorkers = [...warmPool.values()]
    .filter((w) => !w.disposed)
    .map((w) => ({
      groupId: Number(w.groupId),
      pid: w.proc.pid,
      modelId: w.modelId,
      busy: w.busy,
      rssMb: readPidRssMb(w.proc.pid),
      idleSec: Math.max(0, Math.round((now - w.lastUsedAt) / 1000)),
      startedAt: new Date(w.startedAt).toISOString(),
    }));

  const spaces = [];
  for (const gid of [...groupIds].sort((a, b) => Number(a) - Number(b))) {
    const wsDir = getGroupWorkspaceDir(gid);
    const pubDir = getGroupSandboxPublicDir(gid);
    const [wsStat, sbStat] = await Promise.all([getDirStats(wsDir), getDirStats(pubDir)]);
    const gServices = services.filter((s) => String(s.groupId) === gid);
    const gWarm = warmWorkers.find((w) => String(w.groupId) === gid) || null;
    const latestMs = Math.max(
      wsStat.latestMtimeMs,
      sbStat.latestMtimeMs,
      gWarm ? now - gWarm.idleSec * 1000 : 0,
      ...gServices.map((s) => new Date(s.lastAccessAt).getTime())
    );
    const staleDays = latestMs > 0 ? Math.floor((now - latestMs) / (86400 * 1000)) : 0;
    const totalBytes = wsStat.bytes + sbStat.bytes;
    const totalRssMb = (gWarm ? gWarm.rssMb : 0) + gServices.reduce((acc, s) => acc + (s.rssMb || 0), 0);

    spaces.push({
      groupId: Number(gid),
      workspaceBytes: wsStat.bytes,
      sandboxBytes: sbStat.bytes,
      totalBytes,
      workspaceFileCount: wsStat.files,
      sandboxFileCount: sbStat.files,
      runningServiceCount: gServices.length,
      services: gServices,
      hasWarmWorker: Boolean(gWarm),
      warmWorker: gWarm,
      totalRssMb,
      lastActiveTime: latestMs > 0 ? new Date(latestMs).toISOString() : null,
      staleDays,
    });
  }

  // 正在跑服务或热进程的排最前面，其次按磁盘/活跃度排
  spaces.sort((a, b) => {
    const scoreA = a.runningServiceCount * 100 + (a.hasWarmWorker ? 10 : 0);
    const scoreB = b.runningServiceCount * 100 + (b.hasWarmWorker ? 10 : 0);
    if (scoreA !== scoreB) return scoreB - scoreA;
    return b.totalBytes - a.totalBytes;
  });

  return {
    ok: true,
    host: {
      memTotalMb: hostMem.totalMb,
      memAvailMb: hostMem.availMb,
      memUsedMb: hostMem.usedMb,
      memUsedPct: hostMem.usedPct,
      diskTotalGb: disk.totalGb,
      diskAvailGb: disk.availGb,
      diskUsedPct: disk.usedPct,
      loadAvg1m: Number(os.loadavg()[0].toFixed(2)),
      bridgeRssMb: Math.round(process.memoryUsage().rss / 1024 / 1024),
      bwrapAvailable: BWRAP_AVAILABLE,
    },
    policy: { ...sandboxPolicy },
    services,
    stoppedServices: [...serviceCatalog.values()]
      .filter((c) => !managedServices.has(c.id) && fs.existsSync(getGroupWorkspaceDir(c.groupId)))
      .map((c) => ({ ...c, groupId: Number(c.groupId), status: 'stopped' })),
    warmWorkers,
    spaces,
    recentStopped: recentStoppedEvents.slice(0, 15),
  };
}

async function stopGroupRuntime(groupId, reason = '管理员手动停止') {
  const gid = ensureSafeGroupId(groupId);
  let stoppedServices = 0;
  for (const [id, s] of [...managedServices.entries()]) {
    if (s.groupId === gid) {
      if (await stopManagedService(id, reason)) stoppedServices++;
    }
  }
  let releasedWorker = false;
  const running = activeRuns.get(gid);
  if (running) {
    running.aborted = true;
    await disposeWorker(running.worker);
    releasedWorker = true;
  }
  const warm = warmPool.get(gid);
  if (warm) {
    await disposeWorker(warm);
    releasedWorker = true;
  }
  return { stoppedServices, releasedWorker };
}

async function deleteSingleSandboxFile(groupId, relPathRaw) {
  const gid = ensureSafeGroupId(groupId);
  const rel = String(relPathRaw || '').replace(/\\/g, '/').replace(/^\/+/, '');
  if (!rel || rel.includes('..')) {
    throw new Error('非法的沙盒文件路径');
  }
  const wsSandbox = path.resolve(getGroupWorkspaceDir(gid), 'sandbox');
  const pubSandbox = path.resolve(getGroupSandboxPublicDir(gid));
  const targetWs = path.resolve(wsSandbox, rel);
  const targetPub = path.resolve(pubSandbox, rel);
  if (!targetWs.startsWith(wsSandbox + path.sep) || !targetPub.startsWith(pubSandbox + path.sep)) {
    throw new Error('路径越界拦截');
  }
  await Promise.all([
    fsp.rm(targetWs, { force: true }).catch(() => {}),
    fsp.rm(targetPub, { force: true }).catch(() => {}),
  ]);
  return { ok: true, deleted: rel };
}

async function clearGroupSandboxHtml(groupId) {
  const gid = ensureSafeGroupId(groupId);
  const wsSandbox = path.join(getGroupWorkspaceDir(gid), 'sandbox');
  const pubSandbox = getGroupSandboxPublicDir(gid);
  await Promise.all([
    fsp.rm(wsSandbox, { recursive: true, force: true }).catch(() => {}),
    fsp.rm(pubSandbox, { recursive: true, force: true }).catch(() => {}),
  ]);
  await Promise.all([
    fsp.mkdir(wsSandbox, { recursive: true }).catch(() => {}),
    fsp.mkdir(pubSandbox, { recursive: true }).catch(() => {}),
  ]);
  return { ok: true };
}

async function purgeGroupSpace(groupId, reason = '管理员彻底清空群沙盒空间') {
  const gid = ensureSafeGroupId(groupId);
  const runtime = await stopGroupRuntime(gid, reason);
  let catalogChanged = false;
  for (const [id, c] of [...serviceCatalog.entries()]) {
    if (c.groupId === gid) {
      serviceCatalog.delete(id);
      catalogChanged = true;
    }
  }
  if (catalogChanged) void saveServiceCatalog();
  await Promise.all([
    fsp.rm(getGroupWorkspaceDir(gid), { recursive: true, force: true }).catch(() => {}),
    fsp.rm(getGroupSandboxPublicDir(gid), { recursive: true, force: true }).catch(() => {}),
    fsp.rm(getGroupDshHome(gid), { recursive: true, force: true }).catch(() => {}),
  ]);
  return { ok: true, ...runtime };
}

// ==================== HTTP 辅助与主路由 ====================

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

    // 1. 动态沙盒应用公网反代路由（Nginx /boxim/app/ -> 此处）
    if (pathname.startsWith('/boxim/app/')) {
      return proxyDynamicApp(req, res, pathname, urlObj.search);
    }

    // 2. 健康检查
    if (req.method === 'GET' && pathname === '/health') {
      const mem = process.memoryUsage();
      return sendJson(res, 200, {
        ok: true,
        service: 'boxim-dsh-bridge',
        nodeVersion: process.version,
        dshVersion: '0.3.0-rc.4',
        bwrapAvailable: BWRAP_AVAILABLE,
        activeRunCount: activeRuns.size,
        warmWorkerCount: warmPool.size,
        managedServiceCount: managedServices.size,
        rssMb: Math.round(mem.rss / 1024 / 1024),
        workspaceRoot: WORKSPACE_ROOT,
        sandboxPublicPrefix: PUBLIC_SANDBOX_URL_PREFIX,
        appPublicPrefix: PUBLIC_APP_URL_PREFIX,
      });
    }

    // 3. 沙盒内 AI 专用的单群 scoped 动态服务接口（仅验该群 HMAC token，绝不接触主 BRIDGE_TOKEN）
    if (pathname.startsWith('/api/agent/sandbox-service/')) {
      const headerGid = String(req.headers['x-group-id'] || '').trim();
      const headerTok = String(req.headers['x-group-service-token'] || '').trim();
      if (!headerGid || !verifyGroupServiceToken(headerGid, headerTok)) {
        return sendJson(res, 401, { ok: false, error: '无效的群沙盒服务凭证' });
      }
      if (req.method === 'POST' && pathname === '/api/agent/sandbox-service/start') {
        const body = await readJsonBody(req);
        try {
          const svc = await startManagedService({
            groupId: headerGid,
            name: body.name,
            command: body.command,
            ttlMinutes: body.ttlMinutes,
          });
          return sendJson(res, 200, { ok: true, service: svc });
        } catch (err) {
          return sendJson(res, 200, { ok: false, error: err?.message || String(err), logs: err?.logs || '' });
        }
      }
      if (req.method === 'GET' && pathname === '/api/agent/sandbox-service/list') {
        const list = [...managedServices.values()]
          .filter((s) => s.groupId === headerGid)
          .map(serializeService);
        return sendJson(res, 200, { ok: true, services: list });
      }
      if (req.method === 'POST' && pathname === '/api/agent/sandbox-service/stop') {
        const body = await readJsonBody(req);
        const svcName = ensureSafeServiceName(body.name);
        const stopped = await stopManagedService(`g${headerGid}_${svcName}`, 'AI 在工作区内主动停止');
        return sendJson(res, 200, { ok: true, stopped });
      }
      if (req.method === 'GET' && pathname === '/api/agent/sandbox-service/logs') {
        const svcName = ensureSafeServiceName(urlObj.searchParams.get('name') || '');
        const entry = managedServices.get(`g${headerGid}_${svcName}`);
        if (!entry) return sendJson(res, 404, { ok: false, error: '未找到运行中的该服务' });
        return sendJson(res, 200, { ok: true, logs: entry.logs.join('\n') });
      }
      return sendJson(res, 404, { ok: false, error: 'Not found' });
    }

    // 4. 以下所有后台管理与工作区执行接口严格校验主 BRIDGE_TOKEN
    if (BRIDGE_TOKEN) {
      const provided = String(req.headers['x-bridge-token'] || '');
      if (provided !== BRIDGE_TOKEN) {
        return sendJson(res, 401, { ok: false, error: 'Unauthorized bridge token' });
      }
    }

    // === 全局与单群沙盒空间管控 API ===
    if (req.method === 'GET' && pathname === '/api/sandbox/overview') {
      return sendJson(res, 200, await buildSandboxOverview());
    }

    if (req.method === 'PUT' && pathname === '/api/sandbox/policy') {
      const body = await readJsonBody(req);
      if (body.maxServices != null) sandboxPolicy.maxServices = Math.max(1, Math.min(5, Number(body.maxServices)));
      if (body.defaultTtlMinutes != null) sandboxPolicy.defaultTtlMinutes = Math.max(5, Math.min(240, Number(body.defaultTtlMinutes)));
      if (body.maxRuntimeMinutes != null) sandboxPolicy.maxRuntimeMinutes = Math.max(15, Math.min(480, Number(body.maxRuntimeMinutes)));
      if (body.maxServiceMemMb != null) sandboxPolicy.maxServiceMemMb = Math.max(128, Math.min(512, Number(body.maxServiceMemMb)));
      if (body.warmIdleMinutes != null) sandboxPolicy.warmIdleMinutes = Math.max(1, Math.min(30, Number(body.warmIdleMinutes)));
      await savePersistedPolicy();
      return sendJson(res, 200, { ok: true, policy: { ...sandboxPolicy } });
    }

    if (req.method === 'POST' && pathname === '/api/sandbox/stop-all') {
      let stoppedServices = 0;
      for (const id of [...managedServices.keys()]) {
        if (await stopManagedService(id, '管理员一键全局停止')) stoppedServices++;
      }
      let releasedWorkers = 0;
      for (const [, w] of [...warmPool.entries()]) {
        await disposeWorker(w);
        releasedWorkers++;
      }
      return sendJson(res, 200, { ok: true, stoppedServices, releasedWorkers });
    }

    const svcStopMatch = pathname.match(/^\/api\/sandbox\/services\/([a-zA-Z0-9_-]+)\/stop$/);
    if (req.method === 'POST' && svcStopMatch) {
      const stopped = await stopManagedService(svcStopMatch[1], '管理员在管控台手动停止');
      return sendJson(res, 200, { ok: true, stopped });
    }

    const svcRestartMatch = pathname.match(/^\/api\/sandbox\/services\/([a-zA-Z0-9_-]+)\/restart$/);
    if (req.method === 'POST' && svcRestartMatch) {
      try {
        const svc = await restartManagedService(svcRestartMatch[1]);
        return sendJson(res, 200, { ok: true, service: svc });
      } catch (err) {
        return sendJson(res, 200, { ok: false, error: err?.message || String(err), logs: err?.logs || '' });
      }
    }

    const svcDelMatch = pathname.match(/^\/api\/sandbox\/services\/([a-zA-Z0-9_-]+)$/);
    if (req.method === 'DELETE' && svcDelMatch) {
      const sid = svcDelMatch[1];
      await stopManagedService(sid, '管理员删除服务记录');
      const existed = serviceCatalog.delete(sid);
      if (existed) await saveServiceCatalog();
      return sendJson(res, 200, { ok: true, deleted: existed });
    }

    const svcLogsMatch = pathname.match(/^\/api\/sandbox\/services\/([a-zA-Z0-9_-]+)\/logs$/);
    if (req.method === 'GET' && svcLogsMatch) {
      const entry = managedServices.get(svcLogsMatch[1]);
      if (!entry) return sendJson(res, 404, { ok: false, error: '服务未运行或已停止' });
      return sendJson(res, 200, { ok: true, service: serializeService(entry), logs: entry.logs.join('\n') });
    }

    const grpStopMatch = pathname.match(/^\/api\/sandbox\/groups\/([0-9]+)\/stop-all$/);
    if (req.method === 'POST' && grpStopMatch) {
      const resData = await stopGroupRuntime(grpStopMatch[1], '管理员在管控台停止该群服务与进程');
      return sendJson(res, 200, { ok: true, ...resData });
    }

    const grpFileDelMatch = pathname.match(/^\/api\/sandbox\/groups\/([0-9]+)\/sandbox-file$/);
    if (req.method === 'DELETE' && grpFileDelMatch) {
      const rel = urlObj.searchParams.get('path') || '';
      return sendJson(res, 200, await deleteSingleSandboxFile(grpFileDelMatch[1], rel));
    }

    const grpClearSbMatch = pathname.match(/^\/api\/sandbox\/groups\/([0-9]+)\/clear-sandbox$/);
    if (req.method === 'POST' && grpClearSbMatch) {
      return sendJson(res, 200, await clearGroupSandboxHtml(grpClearSbMatch[1]));
    }

    const grpPurgeMatch = pathname.match(/^\/api\/sandbox\/groups\/([0-9]+)\/purge$/);
    if (req.method === 'POST' && grpPurgeMatch) {
      return sendJson(res, 200, await purgeGroupSpace(grpPurgeMatch[1]));
    }

    // === 原有工作区流式/同步执行与文件同步 API ===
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

// 优雅退出时一并清理所有托管动态服务，绝不留孤儿进程
async function gracefulShutdown() {
  for (const id of [...managedServices.keys()]) {
    await stopManagedService(id, 'Bridge 服务关闭');
  }
  for (const [, w] of [...warmPool.entries()]) {
    await disposeWorker(w);
  }
  process.exit(0);
}
process.on('SIGTERM', () => { void gracefulShutdown(); });
process.on('SIGINT', () => { void gracefulShutdown(); });

server.listen(PORT, HOST, () => {
  console.log(`[boxim-dsh-bridge] listening on http://${HOST}:${PORT} (node ${process.version}, bwrap=${BWRAP_AVAILABLE}, maxServices=${sandboxPolicy.maxServices}, ports=${sandboxPolicy.portStart}-${sandboxPolicy.portEnd})`);
});
