#!/usr/bin/env node
// AudioLink 文档与回归哨兵自检脚本：从脚本自身位置定位仓库根，根目录/子目录运行结果一致。
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const errors = [];
const warnings = [];

const checkFiles = [
  'AGENTS.md',
  'README.md',
  'docs/requirements.md',
  'docs/ai/STATE.md',
  'docs/ai/CHANGELOG.md',
  'docs/testing-matrix.md',
  'docs/command-failure-playbook.md',
  'docs/plans/_template.md',
  'docs/plans/v221-bugfix.md',
  'docs/adr/README.md',
  'docs/adr/0000-template.md',
  'docs/archive/README.md',
  '.agents/skills/verify-audiolink/SKILL.md',
  '.agents/skills/verify-audiolink/checklists.md',
];

for (const rel of checkFiles) {
  if (!fs.existsSync(path.join(root, rel))) {
    errors.push(`${rel}: missing required document`);
  }
}

const skipDirs = new Set(['.git', 'node_modules', '.local', 'build', 'dist', '.gradle', 'android', 'native', 'vbcable']);

function walk(dir, filter, skipArchive = false) {
  const out = [];
  if (!fs.existsSync(dir)) return out;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      const relDir = path.relative(root, full).replaceAll('\\', '/');
      if (skipDirs.has(entry.name)) continue;
      if (skipArchive && relDir === 'docs/archive') continue;
      out.push(...walk(full, filter, skipArchive));
    } else if (entry.isFile() && filter(full)) {
      out.push(path.relative(root, full).replaceAll('\\', '/'));
    }
  }
  return out;
}

const allMarkdown = walk(root, (f) => f.endsWith('.md'));
const activeDocs = allMarkdown.filter((f) => !f.startsWith('docs/archive/'));
if (allMarkdown.length === 0 || activeDocs.length === 0) {
  errors.push('no markdown files scanned — check repository root resolution');
}

for (const rel of activeDocs) {
  const abs = path.join(root, rel);
  const content = fs.readFileSync(abs, 'utf8');
  const lines = content.split(/\r?\n/);

  if (rel.startsWith('.agents/skills/') && rel.endsWith('/SKILL.md')) {
    const fm = content.match(/^---\r?\n([\s\S]*?)\r?\n---/);
    if (!fm) {
      errors.push(`${rel}: missing YAML frontmatter`);
    } else {
      if (!/^name:\s*\S+/m.test(fm[1])) errors.push(`${rel}: frontmatter missing name`);
      if (!/^description:\s*\S+/m.test(fm[1])) errors.push(`${rel}: frontmatter missing description`);
    }
  }

  if (rel === 'docs/requirements.md') {
    const headerRe = /\|\s*编号\s*\|\s*级别\s*\|\s*问题\s*\|\s*状态\s*\|\s*当前落点\s*\|\s*下一步 \/ 验证\s*\|/;
    if (!headerRe.test(content)) {
      errors.push(`${rel}: main status table header must be 6 columns: 编号 | 级别 | 问题 | 状态 | 当前落点 | 下一步 / 验证`);
    }
    const allowed = new Set(['✅', '🧪', '🚧', '⬜', '➖']);
    let inTable = false;
    lines.forEach((line, idx) => {
      if (/^\|\s*编号\s*\|/.test(line)) {
        inTable = true;
        return;
      }
      if (inTable) {
        if (!line.startsWith('|')) {
          inTable = false;
          return;
        }
        const cells = line.split('|').map((s) => s.trim()).filter(Boolean);
        if (cells.length >= 6 && !cells.every((c) => /^-{2,}$/.test(c))) {
          const hit = (cells[3].match(/[✅🧪🚧⬜➖]/gu) || [])[0];
          if (!hit || !allowed.has(hit)) {
            errors.push(`${rel}:${idx + 1}: status must use ✅/🧪/🚧/⬜/➖`);
          }
        }
      }
    });
  }

  if (/^docs\/plans\/.+\.md$/.test(rel) && !rel.endsWith('_template.md')) {
    if (!/状态[：:]/.test(content)) errors.push(`${rel}: plan missing 状态 field`);
  }
  if (/^docs\/adr\/\d{4}-.+\.md$/.test(rel)) {
    if (!/状态[：:]/.test(content)) errors.push(`${rel}: ADR missing 状态 field`);
  }

  // 连续重复行检查（表格行除外）
  let prev = null;
  lines.forEach((line, idx) => {
    const trimmed = line.trim();
    if (trimmed.length >= 25 && trimmed === prev && !trimmed.startsWith('|')) {
      warnings.push(`${rel}:${idx + 1}: consecutive duplicate line`);
    }
    prev = trimmed.length > 0 ? trimmed : null;
  });

  // 相对 Markdown 链接断链检查
  const linkRe = /\[[^\]]+\]\(([^)#]+)(?:#[^)]+)?\)/g;
  for (const m of content.matchAll(linkRe)) {
    const target = m[1].trim();
    if (/^[a-z][a-z0-9+.-]*:/i.test(target) || target.startsWith('#')) continue;
    const resolved = path.resolve(path.dirname(abs), target);
    if (!fs.existsSync(resolved)) {
      errors.push(`${rel}: broken relative link -> ${target}`);
    }
  }

  // 脱敏：当前生效文档不得包含本机绝对路径或内网 IP 地址
  if (/(?:^|[^A-Za-z])[A-Za-z]:\\/.test(content)) {
    errors.push(`${rel}: contains Windows absolute path`);
  }
  if (/\b192\.168\.\d+\.\d+\b/.test(content)) {
    errors.push(`${rel}: contains private LAN IPv4 address`);
  }
}

// 代码回归哨兵（对应 verify-audiolink/checklists.md S-01 / S-02）
const mainActivityPath = path.join(root, 'android/src/com/audiolink/app/MainActivity.java');
if (fs.existsSync(mainActivityPath)) {
  const main = fs.readFileSync(mainActivityPath, 'utf8');
  if (/\buplinkDelayMs\s*\(/.test(main)) {
    errors.push('S-01: MainActivity.java contains hardcoded uplinkDelayMs() — latency must be measured');
  }
  if (!main.includes('uplinkDelayStatsText')) {
    errors.push('S-01: MainActivity.java missing uplinkDelayStatsText()');
  }
  if (/USB 连接需开启/.test(main)) {
    errors.push('S-02: MainActivity.java still says USB debugging is required');
  }
  if (!main.includes('openTetherSettings')) {
    errors.push('S-02: MainActivity.java missing USB tethering settings entry');
  }
} else {
  errors.push('android/src/com/audiolink/app/MainActivity.java: missing');
}
const serverPath = path.join(root, 'audiolink.py');
if (fs.existsSync(serverPath)) {
  const server = fs.readFileSync(serverPath, 'utf8');
  if (!server.includes('uplink_buffer_ms')) errors.push('S-01: audiolink.py missing uplink_buffer_ms in /api/hello');
} else {
  errors.push('audiolink.py: missing');
}

// 测试文件：永久 skip 扫描（扫描 0 个测试文件必须报错）
const skipPatterns = [/\bskip\s*:\s*true\b/, /@pytest\.mark\.skip\b/, /\bpytest\.skip\b/, /\bunittest\.skip\b/];
const testFiles = ['smoke_test.py'].filter((f) => fs.existsSync(path.join(root, f)));
if (testFiles.length === 0) {
  errors.push('no test files scanned (smoke_test.py missing)');
}
for (const rel of testFiles) {
  const content = fs.readFileSync(path.join(root, rel), 'utf8');
  for (const re of skipPatterns) {
    if (re.test(content)) errors.push(`${rel}: permanent skip is not allowed (${re})`);
  }
}

if (errors.length) {
  console.error(`check-docs FAILED (${errors.length} error(s), ${warnings.length} warning(s))`);
  for (const e of errors) console.error(`  ERROR: ${e}`);
  for (const w of warnings) console.error(`  WARN:  ${w}`);
  process.exit(1);
}
console.log(`check-docs PASSED: ${activeDocs.length} active markdown files checked, ${testFiles.length} test file scanned, ${warnings.length} warning(s)`);
for (const w of warnings) console.log(`  WARN: ${w}`);
