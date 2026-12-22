import { html2Escape } from '@/utils/str';
import { transform } from '@/utils/emotion';

const RECEIPT_PREFIX = '—— ✅ API回执：';
const MOCK_PREFIX = '—— 🧪 运行模式：';
const TOOL_HEADER = '【AI 协作动作】';

const escapeAttr = (str: string) =>
  str
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');

/**
 * 判断该消息是否应以 AI Markdown 卡片样式渲染：
 * - 非自己发出的消息
 * - 发送者在已知 AI 机器人集合中，或内容带 AI 回执/协作动作标记
 */
export const shouldRenderAiMarkdown = (
  content: string | undefined,
  mine: boolean,
  isSenderAiBot: boolean
): boolean => {
  if (mine || !content) {
    return false;
  }
  if (isSenderAiBot) {
    return true;
  }
  return (
    content.includes(RECEIPT_PREFIX) ||
    content.includes(MOCK_PREFIX) ||
    content.startsWith(TOOL_HEADER) ||
    content.startsWith('⚠️ [') ||
    content.startsWith('❌ [')
  );
};

interface SplitAiParts {
  toolLines: string[];
  body: string;
  footerType: 'receipt' | 'mock' | null;
  footerText: string;
}

const splitAiStructuredParts = (raw: string): SplitAiParts => {
  let text = raw.replace(/\r\n/g, '\n').replace(/\r/g, '\n');
  const toolLines: string[] = [];
  let footerType: 'receipt' | 'mock' | null = null;
  let footerText = '';

  // 1. 提取顶部【AI 协作动作】区块
  if (text.startsWith(TOOL_HEADER + '\n')) {
    const sepIdx = text.indexOf('\n\n');
    const block = sepIdx >= 0 ? text.slice(0, sepIdx) : text;
    const lines = block.split('\n').slice(1);
    for (const line of lines) {
      const cleaned = line.replace(/^[•·\-*]\s*/, '').trim();
      if (cleaned) {
        toolLines.push(cleaned);
      }
    }
    text = sepIdx >= 0 ? text.slice(sepIdx + 2) : '';
  }

  // 2. 提取底部 API 回执 / 演示引擎尾注
  const receiptIdx = text.lastIndexOf('\n\n' + RECEIPT_PREFIX);
  const receiptIdxSingle = receiptIdx >= 0 ? receiptIdx : text.lastIndexOf('\n' + RECEIPT_PREFIX);
  if (receiptIdxSingle >= 0) {
    footerType = 'receipt';
    footerText = text.slice(receiptIdxSingle).trim().replace(/^——\s*/, '');
    text = text.slice(0, receiptIdxSingle).trimEnd();
  } else {
    const mockIdx = text.lastIndexOf('\n\n' + MOCK_PREFIX);
    const mockIdxSingle = mockIdx >= 0 ? mockIdx : text.lastIndexOf('\n' + MOCK_PREFIX);
    if (mockIdxSingle >= 0) {
      footerType = 'mock';
      footerText = text.slice(mockIdxSingle).trim().replace(/^——\s*/, '');
      text = text.slice(0, mockIdxSingle).trimEnd();
    }
  }

  return { toolLines, body: text.trim(), footerType, footerText };
};

/**
 * 渲染行内 Markdown（先做严格 HTML 转义，保护行内代码与链接，完美兼容中文标点紧贴 ** 和负号）
 */
const renderInline = (
  rawText: string,
  atState: { ids: number[]; idx: number }
): string => {
  const codeTokens: string[] = [];
  const linkTokens: string[] = [];

  // 1. 先提取行内代码 `...` 防止内部符号被二次转译
  let work = rawText.replace(/`([^`\n]+)`/g, (_m, code: string) => {
    const idx = codeTokens.length;
    codeTokens.push(`<code class="md-inline-code">${html2Escape(code)}</code>`);
    return `\u0000CODE${idx}\u0000`;
  });

  // 2. 提取 Markdown 链接 [label](https://...)，严格校验 http/https 防 XSS
  work = work.replace(/\[([^\]\n]+)\]\((https?:\/\/[^\s)]+)\)/g, (_m, label: string, url: string) => {
    const idx = linkTokens.length;
    const safeUrl = escapeAttr(url.trim());
    const safeLabel = html2Escape(label);
    linkTokens.push(
      `<a class="md-link" href="${safeUrl}" target="_blank" rel="noopener noreferrer">${safeLabel}</a>`
    );
    return `\u0000LINK${idx}\u0000`;
  });

  // 3. 对剩余正文进行严格 HTML 转义
  let escaped = html2Escape(work);

  // 4. 裸露 http/https 链接转为可点击外链
  escaped = escaped.replace(
    /(https?:\/\/[^\s<>"'，。；！？、）)】》]+)/g,
    (url: string) =>
      `<a class="md-link" href="${escapeAttr(url)}" target="_blank" rel="noopener noreferrer">${url}</a>`
  );

  // 5. 行内格式：粗斜体 -> 粗体（兼容中文标点与尾随空格如 **出行建议： ** / **-4℃**）-> 删除线 -> 斜体（不误伤乘号空格）
  escaped = escaped.replace(/\*\*\*([^*\n]*?\S[^*\n]*?)\*\*\*/g, '<strong><em>$1</em></strong>');
  escaped = escaped.replace(/\*\*([^\n]*?\S[^\n]*?)\*\*/g, '<strong>$1</strong>');
  escaped = escaped.replace(/~~([^~\n]*?\S[^~\n]*?)~~/g, '<del>$1</del>');
  escaped = escaped.replace(/(^|[^*\w])\*(?!\s)([^*\n]+?)(?<!\s)\*(?!\*)/g, '$1<em>$2</em>');

  // 6. 还原 @成员 高亮
  if (atState.ids.length > 0) {
    escaped = escaped.replace(/@([^\s@<]+)/g, (match: string, nick: string) => {
      if (atState.idx < atState.ids.length) {
        const uid = atState.ids[atState.idx++];
        return `<span class="at-user-name" data-user-id="${uid}">@${nick}</span>`;
      }
      return match;
    });
  }

  // 7. 原生表情符号替换（仅在非代码区）
  escaped = transform(escaped, 'emoji-normal');

  // 8. 还原链接与行内代码占位符
  escaped = escaped.replace(/\u0000LINK(\d+)\u0000/g, (_m, i: string) => linkTokens[Number(i)] || '');
  escaped = escaped.replace(/\u0000CODE(\d+)\u0000/g, (_m, i: string) => codeTokens[Number(i)] || '');

  return escaped;
};

const splitTableRow = (line: string): string[] => {
  let trimmed = line.trim();
  if (trimmed.startsWith('|')) trimmed = trimmed.slice(1);
  if (trimmed.endsWith('|')) trimmed = trimmed.slice(0, -1);
  return trimmed.split('|').map((cell) => cell.trim());
};

const isTableSeparator = (line: string): boolean => {
  const trimmed = line.trim();
  if (!trimmed.includes('-')) return false;
  const cells = splitTableRow(trimmed);
  if (cells.length === 0) return false;
  return cells.every((c) => /^:?-{2,}:?$/.test(c));
};

const parseTableAligns = (sepLine: string): Array<'left' | 'center' | 'right'> => {
  return splitTableRow(sepLine).map((c) => {
    const left = c.startsWith(':');
    const right = c.endsWith(':');
    if (left && right) return 'center';
    if (right) return 'right';
    return 'left';
  });
};

const renderMarkdownBody = (
  markdown: string,
  atState: { ids: number[]; idx: number }
): string => {
  if (!markdown) return '';
  const lines = markdown.split('\n');
  const out: string[] = [];
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];
    const trimmed = line.trim();

    // 空行
    if (!trimmed) {
      i++;
      continue;
    }

    // 1. 围栏代码块 ```lang
    const fenceMatch = trimmed.match(/^```([A-Za-z0-9_+#.-]*)\s*$/);
    if (fenceMatch) {
      const lang = fenceMatch[1] || '';
      const codeLines: string[] = [];
      i++;
      while (i < lines.length && !lines[i].trim().startsWith('```')) {
        codeLines.push(lines[i]);
        i++;
      }
      if (i < lines.length && lines[i].trim().startsWith('```')) {
        i++;
      }
      const rawCode = codeLines.join('\n');
      const encodedCode = encodeURIComponent(rawCode);
      out.push(
        `<div class="md-code-block">` +
          `<div class="md-code-head">` +
            `<span class="md-code-lang">${html2Escape(lang || 'code')}</span>` +
            `<span class="md-code-copy" data-code="${encodedCode}">复制</span>` +
          `</div>` +
          `<pre><code>${html2Escape(rawCode)}</code></pre>` +
        `</div>`
      );
      continue;
    }

    // 2. 分割线 --- / *** / ___
    if (/^(-{3,}|\*{3,}|_{3,})$/.test(trimmed)) {
      out.push('<hr class="md-hr" />');
      i++;
      continue;
    }

    // 3. 标题 # ~ ######
    const headingMatch = trimmed.match(/^(#{1,6})\s+(.+)$/);
    if (headingMatch) {
      const level = headingMatch[1].length;
      const content = renderInline(headingMatch[2].trim(), atState);
      out.push(`<h${level} class="md-h md-h${level}">${content}</h${level}>`);
      i++;
      continue;
    }

    // 4. GFM 表格（当前行含 | 且下一行是 |---|---| 分隔行）
    if (line.includes('|') && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
      const headers = splitTableRow(line);
      const aligns = parseTableAligns(lines[i + 1]);
      i += 2;
      const rows: string[][] = [];
      while (i < lines.length) {
        const rowLine = lines[i];
        if (!rowLine.trim() || !rowLine.includes('|')) {
          break;
        }
        rows.push(splitTableRow(rowLine));
        i++;
      }
      const theadCells = headers
        .map((h, idx) => {
          const align = aligns[idx] || 'left';
          return `<th style="text-align:${align}">${renderInline(h, atState)}</th>`;
        })
        .join('');
      const tbodyRows = rows
        .map((row) => {
          const tds = headers
            .map((_h, idx) => {
              const align = aligns[idx] || 'left';
              return `<td style="text-align:${align}">${renderInline(row[idx] ?? '', atState)}</td>`;
            })
            .join('');
          return `<tr>${tds}</tr>`;
        })
        .join('');
      out.push(
        `<div class="md-table-wrap"><table class="md-table"><thead><tr>${theadCells}</tr></thead><tbody>${tbodyRows}</tbody></table></div>`
      );
      continue;
    }

    // 5. 引用块 > ...
    if (/^>\s?/.test(trimmed)) {
      const quoteLines: string[] = [];
      while (i < lines.length && /^>\s?/.test(lines[i].trim())) {
        quoteLines.push(lines[i].trim().replace(/^>\s?/, ''));
        i++;
      }
      const inner = quoteLines.map((ql) => renderInline(ql, atState)).join('<br />');
      out.push(`<blockquote class="md-quote">${inner}</blockquote>`);
      continue;
    }

    // 6. 无序列表 (- / * / •)
    if (/^(\s*)([-*•])\s+(.+)$/.test(line)) {
      const items: string[] = [];
      while (i < lines.length) {
        const lm = lines[i].match(/^(\s*)([-*•])\s+(.+)$/);
        if (!lm) break;
        const indent = lm[1].length >= 2 ? ' class="md-li-sub"' : '';
        items.push(`<li${indent}>${renderInline(lm[3].trim(), atState)}</li>`);
        i++;
      }
      out.push(`<ul class="md-ul">${items.join('')}</ul>`);
      continue;
    }

    // 7. 有序列表 (1. / 2. / ...)
    if (/^(\s*)\d+[.)]\s+(.+)$/.test(line)) {
      const items: string[] = [];
      while (i < lines.length) {
        const om = lines[i].match(/^(\s*)\d+[.)]\s+(.+)$/);
        if (!om) break;
        const indent = om[1].length >= 2 ? ' class="md-li-sub"' : '';
        items.push(`<li${indent}>${renderInline(om[2].trim(), atState)}</li>`);
        i++;
      }
      out.push(`<ol class="md-ol">${items.join('')}</ol>`);
      continue;
    }

    // 8. 普通段落（合并连续普通文本行，遇块级标记停止）
    const paraLines: string[] = [];
    while (i < lines.length) {
      const cur = lines[i];
      const curTrim = cur.trim();
      if (
        !curTrim ||
        /^```/.test(curTrim) ||
        /^#{1,6}\s+/.test(curTrim) ||
        /^(-{3,}|\*{3,}|_{3,})$/.test(curTrim) ||
        /^>\s?/.test(curTrim) ||
        /^(\s*)([-*•])\s+/.test(cur) ||
        /^(\s*)\d+[.)]\s+/.test(cur) ||
        (cur.includes('|') && i + 1 < lines.length && isTableSeparator(lines[i + 1]))
      ) {
        break;
      }
      paraLines.push(renderInline(curTrim, atState));
      i++;
    }
    if (paraLines.length > 0) {
      out.push(`<p class="md-p">${paraLines.join('<br />')}</p>`);
    }
  }

  return out.join('');
};

/**
 * 将 AI 回复渲染为带表格、粗体、列表、代码块、协作动作条与 API 回执条的精致安全 HTML
 */
export const renderAiMarkdown = (rawContent: string, atUserIds?: number[]): string => {
  const parts = splitAiStructuredParts(rawContent || '');
  const atState = { ids: Array.isArray(atUserIds) ? atUserIds : [], idx: 0 };
  const chunks: string[] = [];

  if (parts.toolLines.length > 0) {
    const items = parts.toolLines
      .map((t) => `<div class="ai-tool-line">• ${html2Escape(t)}</div>`)
      .join('');
    chunks.push(
      `<div class="ai-tool-box">` +
        `<div class="ai-tool-title">AI 协作动作</div>` +
        `${items}` +
      `</div>`
    );
  }

  if (parts.body) {
    chunks.push(`<div class="ai-md-body">${renderMarkdownBody(parts.body, atState)}</div>`);
  }

  if (parts.footerText) {
    const cls = parts.footerType === 'mock' ? 'ai-receipt-bar is-mock' : 'ai-receipt-bar';
    chunks.push(`<div class="${cls}">${html2Escape(parts.footerText)}</div>`);
  }

  return chunks.join('');
};
