#!/usr/bin/env node
/**
 * 规则包生成器（免发版换域名）。
 *
 * 背景：RulePack + DomainOverrides 已经能把任何源（含 code: 适配器）
 * 的 baseUrls 整体替换掉，不需要重新出包。
 * 本脚本把「当前 sources.json 的域名状态 + 覆盖池」导出成合规规则包，
 * 并算出 RulePack.parsePack 要的 sha256。
 *
 * 用法：
 *   node gen_rulepack.mjs                 # 生成到 ./yueying-rulepack.json
 *   node gen_rulepack.mjs --version 2     # 指定版本号（必须大于手机上当前版本）
 *   node gen_rulepack.mjs --out /path/x.json
 *
 * sha256 口径（与 RulePack.kt 一致）：
 *   带 domains 时 = sha256(canonical({"domains":..., "rules":...}))
 *   无 domains 时 = sha256(canonical(rules))
 *   canonical = 键排序、无空白、UTF-8
 */
import fs from 'fs';
import crypto from 'crypto';
import path from 'path';

const ROOT = '/root/projects/default/yueying';
const SOURCES = path.join(ROOT, 'app/src/main/assets/sources.json');

function arg(name, def) {
  const i = process.argv.indexOf(name);
  return i >= 0 && process.argv[i + 1] ? process.argv[i + 1] : def;
}

const VERSION = parseInt(arg('--version', '1'), 10);
const OUT = arg('--out', path.join(process.cwd(), 'yueying-rulepack.json'));

/** 键排序 + 紧凑输出（等价 Python sort_keys + separators(',',':')） */
function canonical(value) {
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  if (Array.isArray(value)) return '[' + value.map(canonical).join(',') + ']';
  const keys = Object.keys(value).sort();
  return '{' + keys.map((k) => JSON.stringify(k) + ':' + canonical(value[k])).join(',') + '}';
}

function sha256(s) {
  return crypto.createHash('sha256').update(s, 'utf8').digest('hex');
}

/**
 * 域名覆盖池：这里放「已确认可用的新域名」。
 * 只写要改的源，其余源保持 sources.json 原样。
 * 约束（DomainOverrides 会校验，不合规整包被拒）：
 *   - 必须 https
 *   - 不许 userinfo / query / fragment / 非 443 端口 / IP 字面量 / 内网后缀
 *   - 单源最多 32 条，整包最多 128 源
 */
const DOMAINS = {
  // 春色短剧：旧域 mobile.opcbzrh.com 301 到网站首页，新域直连
  chunse: ['https://mobile.yznmje.com/app-api/v1'],
  // 野果短剧：旧域全部 301 到 qnbkvocd.cc
  yeguo: ['https://22e8d4.qnbkvocd.cc', 'https://blue.qnbkvocd.cc'],
  // 黄果短剧：EdgeCrypto 只在 .io 域存活，排在前面
  huangguo: [
    'https://huangguoai.io',
    'https://huangguodrama.io',
    'https://f17d8.gcnvuvpqf.cc',
    'https://thu.ebjztzjm.cc',
    'https://pku.ebjztzjm.cc',
    'https://fdu.ebjztzjm.cc',
    'https://nju.ebjztzjm.cc',
    'https://zju.ebjztzjm.cc',
    'https://xmu.ebjztzjm.cc',
    'https://fdu.gcnvuvpqf.cc',
    'https://thu.gcnvuvpqf.cc',
    'https://46a98.tzxlhplk.cc',
    'https://d2f1636icqru0f.cloudfront.net',
    'https://d2prlw64zv3q3a.cloudfront.net',
    'https://nju.spvozikpe.cc',
  ],
  // 黄果AI 与黄果短剧同一套线路
  huangguoai: [
    'https://huangguoai.io',
    'https://huangguodrama.io',
    'https://f17d8.gcnvuvpqf.cc',
    'https://thu.ebjztzjm.cc',
    'https://pku.ebjztzjm.cc',
    'https://fdu.ebjztzjm.cc',
    'https://nju.ebjztzjm.cc',
    'https://zju.ebjztzjm.cc',
    'https://xmu.ebjztzjm.cc',
    'https://d2f1636icqru0f.cloudfront.net',
    'https://d2prlw64zv3q3a.cloudfront.net',
    'https://nju.spvozikpe.cc',
  ],
};

/** 已知可用的域名池（从 sources.json 现状抽，用于校验 id 存在） */
function loadKnownIds() {
  const list = JSON.parse(fs.readFileSync(SOURCES, 'utf8'));
  return new Set(list.map((s) => s.id));
}

function main() {
  const known = loadKnownIds();

  // 丢弃未知 id（RulePack 也会丢弃，这里提前过滤让包干净）
  const domains = {};
  const dropped = [];
  for (const [id, pool] of Object.entries(DOMAINS)) {
    if (!known.has(id)) { dropped.push(id); continue; }
    domains[id] = pool;
  }
  if (dropped.length) console.warn('警告：以下 id 不在 sources.json，已跳过：' + dropped.join(', '));
  if (!Object.keys(domains).length) {
    console.error('没有任何有效域名覆盖，退出');
    process.exit(1);
  }

  // 校验每条 URL 符合 DomainOverrides 的约束
  const bad = [];
  for (const [id, pool] of Object.entries(domains)) {
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(id)) bad.push(id + '：id 不合规');
    if (pool.length === 0 || pool.length > 32) bad.push(id + '：池长度 ' + pool.length + ' 不在 1..32');
    for (const u of pool) {
      let ok = true;
      try {
        const x = new URL(u);
        if (x.protocol !== 'https:') ok = false;
        if (x.username || x.password) ok = false;
        if (x.search || x.hash) ok = false;
        if (x.port && x.port !== '443') ok = false;
        if (/^\d+\.\d+\.\d+\.\d+$/.test(x.hostname)) ok = false;
        if (x.hostname === 'localhost' || /\.(local|lan|internal|home)$/i.test(x.hostname)) ok = false;
      } catch (e) { ok = false; }
      if (!ok) bad.push(id + '：URL 不合规 ' + u);
    }
  }
  if (bad.length) {
    console.error('规则包校验失败：');
    for (const b of bad) console.error('  ' + b);
    process.exit(1);
  }

  const payload = { domains: domains, rules: {} };
  const hash = sha256(canonical(payload));

  const pack = {
    version: VERSION,
    domains: domains,
    rules: {},
    sha256: hash,
  };

  fs.writeFileSync(OUT, JSON.stringify(pack, null, 2) + '\n', 'utf8');

  console.log('规则包已生成: ' + OUT);
  console.log('  version : ' + VERSION + '（手机上当前版本必须小于它才会更新）');
  console.log('  sha256  : ' + hash);
  console.log('  覆盖源  : ' + Object.keys(domains).length + ' 个');
  for (const [id, pool] of Object.entries(domains)) {
    console.log('    ' + id.padEnd(14) + pool.length + ' 个域名  ' + pool[0]);
  }
  console.log('');
  console.log('自检：canonical payload 长度 = ' + canonical(payload).length + ' 字符');
}

main();
