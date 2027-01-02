#!/usr/bin/env node
/**
 * 规则包生成器（免发版改源）。
 *
 * 输出两种形态，校验口径完全一致：
 *   1) 单 JSON 包（默认）—— 直接托管到静态 URL，手机上填 URL 更新
 *   2) zip 容器（--zip）—— manifest.json + rules/ + profiles/ 分文件，
 *      手机上「从文件导入」侧载
 *
 * 用法：
 *   node gen_rulepack.mjs                     # 生成 yueying-rulepack.json
 *   node gen_rulepack.mjs --version 2         # 指定版本（须大于手机上当前版本）
 *   node gen_rulepack.mjs --zip               # 同时生成 yueying-rulepack.zip
 *   node gen_rulepack.mjs --out /path/x.json
 *
 * sha256 口径（与 RulePack.kt 完全一致，三段式向后兼容）：
 *   有 profiles → sha256(canonical({domains, profiles, rules}))
 *   仅 domains  → sha256(canonical({domains, rules}))
 *   仅 rules    → sha256(canonical(rules))
 * canonical = 键排序、无空白、UTF-8
 */
import fs from 'fs';
import crypto from 'crypto';
import path from 'path';
import zlib from 'zlib';

const ROOT = '/root/projects/default/yueying';
const SOURCES = path.join(ROOT, 'app/src/main/assets/sources.json');

function arg(name, def) {
  const i = process.argv.indexOf(name);
  return i >= 0 && process.argv[i + 1] && !process.argv[i + 1].startsWith('--')
    ? process.argv[i + 1] : def;
}
const hasFlag = (n) => process.argv.includes(n);

const VERSION = parseInt(arg('--version', '1'), 10);
const OUT = arg('--out', path.join(process.cwd(), 'yueying-rulepack.json'));
const WANT_ZIP = hasFlag('--zip') || OUT.endsWith('.zip');
const ZIP_OUT = OUT.endsWith('.zip') ? OUT : OUT.replace(/\.json$/, '') + '.zip';
const JSON_OUT = OUT.endsWith('.zip') ? OUT.replace(/\.zip$/, '') + '.json' : OUT;

/** 键排序 + 紧凑输出（等价 Python sort_keys + separators(',',':')） */
function canonical(value) {
  if (value === null || typeof value !== 'object') return JSON.stringify(value);
  if (Array.isArray(value)) return '[' + value.map(canonical).join(',') + ']';
  const keys = Object.keys(value).sort();
  return '{' + keys.map((k) => JSON.stringify(k) + ':' + canonical(value[k])).join(',') + '}';
}
const sha256 = (s) => crypto.createHash('sha256').update(s, 'utf8').digest('hex');

/**
 * 域名覆盖池。约束（DomainOverrides 会校验，不合规整包被拒）：
 * 必须 https；不许 userinfo / query / fragment / 非 443 端口 / IP 字面量 /
 * 内网后缀；单源 ≤ 32 条，整包 ≤ 128 源。
 */
const PROXY = 'https://dhshe.tommyfac.ccwu.cc';

const DOMAINS = {
  chunse: ['https://mobile.yznmje.com/app-api/v1'],
  yeguo: ['https://22e8d4.qnbkvocd.cc', 'https://blue.qnbkvocd.cc'],
  huangguo: [
    'https://huangguoai.io', 'https://huangguodrama.io',
    'https://f17d8.gcnvuvpqf.cc', 'https://thu.ebjztzjm.cc',
    'https://pku.ebjztzjm.cc', 'https://fdu.ebjztzjm.cc',
    'https://nju.ebjztzjm.cc', 'https://zju.ebjztzjm.cc',
    'https://xmu.ebjztzjm.cc', 'https://fdu.gcnvuvpqf.cc',
    'https://thu.gcnvuvpqf.cc', 'https://46a98.tzxlhplk.cc',
    'https://d2f1636icqru0f.cloudfront.net',
    'https://d2prlw64zv3q3a.cloudfront.net', 'https://nju.spvozikpe.cc',
  ],
  // ── 直连超时，走 Worker 反代（2027-01-02 实测直连不通）──
  huakui: [PROXY + '/h/huakui.net'],
  madou: [PROXY + '/h/madou.club'],
  naixx: [PROXY + '/h/www.naixxzy.com'],
  senlin: [PROXY + '/h/slapibf.com', PROXY + '/h/beiyong.slapibf.com'],
  changzhang: [PROXY + '/h/www.changzhang.tv'],
  huangguoai: [
    'https://huangguoai.io', 'https://huangguodrama.io',
    'https://f17d8.gcnvuvpqf.cc', 'https://thu.ebjztzjm.cc',
    'https://pku.ebjztzjm.cc', 'https://fdu.ebjztzjm.cc',
    'https://nju.ebjztzjm.cc', 'https://zju.ebjztzjm.cc',
    'https://xmu.ebjztzjm.cc',
    'https://d2f1636icqru0f.cloudfront.net',
    'https://d2prlw64zv3q3a.cloudfront.net', 'https://nju.spvozikpe.cc',
  ],
};

/**
 * 适配器参数覆盖（profiles 段）。键必须在 ProfileOverrides.ALLOWED_KEYS 内：
 *   api_base seg_base cdn_base img_base protocol canon ua referer body_key body_iv
 * 不在白名单的键整包被拒（不静默忽略）。
 */
const PROFILES = {
  // 全局：图片反代（App 侧 ImageProxy 读它改写封面域）
  _global: { img_proxy: PROXY },
  chunse: {
    seg_base: 'https://segs.vuvtrnw.com',
  },
  huangguo: {
    protocol: 'dx150-edge-v1',
    canon: 'huangguoai.com',
  },
};

const ALLOWED_KEYS = new Set([
  'api_base', 'seg_base', 'cdn_base', 'img_base',
  'protocol', 'canon', 'ua', 'referer', 'body_key', 'body_iv', 'img_proxy',
]);

function loadKnownIds() {
  return new Set(JSON.parse(fs.readFileSync(SOURCES, 'utf8')).map((s) => s.id));
}

function validateDomains(domains, known) {
  const bad = [];
  for (const [id, pool] of Object.entries(domains)) {
    if (!known.has(id)) { bad.push(id + '：不在 sources.json'); continue; }
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(id)) bad.push(id + '：id 不合规');
    if (!Array.isArray(pool) || pool.length === 0 || pool.length > 32) {
      bad.push(id + '：池长度须 1..32'); continue;
    }
    for (const u of pool) {
      let ok = true;
      try {
        const x = new URL(u);
        if (x.protocol !== 'https:') ok = false;
        if (x.username || x.password) ok = false;
        if (x.search || x.hash) ok = false;
        if (x.port && x.port !== '443') ok = false;
        if (/^\d+\.\d+\.\d+\.\d+$/.test(x.hostname)) ok = false;
        if (x.hostname === 'localhost' ||
            /\.(local|lan|internal|home)$/i.test(x.hostname)) ok = false;
      } catch (e) { ok = false; }
      if (!ok) bad.push(id + '：URL 不合规 ' + u);
    }
  }
  return bad;
}

function validateProfiles(profiles, known) {
  const bad = [];
  const GLOBAL_KEYS = new Set(['img_proxy']);
  for (const [id, kv] of Object.entries(profiles)) {
    const isGlobal = id === '_global';
    if (!isGlobal && !known.has(id)) { bad.push(id + '：不在 sources.json'); continue; }
    if (typeof kv !== 'object' || Array.isArray(kv)) { bad.push(id + '：须为对象'); continue; }
    const keys = Object.keys(kv);
    if (keys.length === 0) bad.push(id + '：空对象');
    if (keys.length > 32) bad.push(id + '：键过多');
    for (const k of keys) {
      if (!/^[a-z][a-z0-9_]{0,31}$/.test(k)) bad.push(id + '.' + k + '：键名不合规');
      if (k === 'adapter') bad.push(id + '：不得覆盖保留键 adapter');
      if (!ALLOWED_KEYS.has(k)) bad.push(id + '.' + k + '：键不在白名单');
      if (isGlobal && !GLOBAL_KEYS.has(k)) bad.push(id + '.' + k + '：全局条目只允许 img_proxy');
      if (!isGlobal && GLOBAL_KEYS.has(k)) bad.push(id + '.' + k + '：只能放在 _global');
      if (typeof kv[k] !== 'string') bad.push(id + '.' + k + '：值须为字符串');
      else if (kv[k].length > 512) bad.push(id + '.' + k + '：值过长');
      else if (/[\x00-\x1F\x7F]/.test(kv[k])) bad.push(id + '.' + k + '：含控制字符');
    }
  }
  return bad;
}

/** 最小 zip 写入（store 不压缩即可被 ZipInputStream 读取，避免额外依赖） */
function writeZip(entries, outPath) {
  const locals = [];
  const centrals = [];
  let offset = 0;
  for (const [name, content] of entries) {
    const nameBuf = Buffer.from(name, 'utf8');
    const data = Buffer.from(content, 'utf8');
    const crc = crc32(data);

    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);       // version needed
    local.writeUInt16LE(0x0800, 6);   // UTF-8 flag
    local.writeUInt16LE(0, 8);        // store
    local.writeUInt16LE(0, 10);       // time
    local.writeUInt16LE(0, 12);       // date
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(data.length, 18);
    local.writeUInt32LE(data.length, 22);
    local.writeUInt16LE(nameBuf.length, 26);
    local.writeUInt16LE(0, 28);
    locals.push(local, nameBuf, data);

    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(0x0800, 8);
    central.writeUInt16LE(0, 10);
    central.writeUInt16LE(0, 12);
    central.writeUInt16LE(0, 14);
    central.writeUInt32LE(crc, 16);
    central.writeUInt32LE(data.length, 20);
    central.writeUInt32LE(data.length, 24);
    central.writeUInt16LE(nameBuf.length, 28);
    central.writeUInt16LE(0, 30);
    central.writeUInt16LE(0, 32);
    central.writeUInt16LE(0, 34);
    central.writeUInt16LE(0, 36);
    central.writeUInt32LE(0, 38);
    central.writeUInt32LE(offset, 42);
    centrals.push(central, nameBuf);

    offset += local.length + nameBuf.length + data.length;
  }
  const centralBuf = Buffer.concat(centrals);
  const eocd = Buffer.alloc(22);
  eocd.writeUInt32LE(0x06054b50, 0);
  eocd.writeUInt16LE(0, 4);
  eocd.writeUInt16LE(0, 6);
  eocd.writeUInt16LE(entries.size, 8);
  eocd.writeUInt16LE(entries.size, 10);
  eocd.writeUInt32LE(centralBuf.length, 12);
  eocd.writeUInt32LE(offset, 16);
  eocd.writeUInt16LE(0, 20);
  fs.writeFileSync(outPath, Buffer.concat([Buffer.concat(locals), centralBuf, eocd]));
}

let CRC_TABLE = null;
function crc32(buf) {
  if (!CRC_TABLE) {
    CRC_TABLE = new Int32Array(256);
    for (let i = 0; i < 256; i++) {
      let c = i;
      for (let k = 0; k < 8; k++) c = c & 1 ? 0xEDB88320 ^ (c >>> 1) : c >>> 1;
      CRC_TABLE[i] = c;
    }
  }
  let c = 0xFFFFFFFF;
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xFF] ^ (c >>> 8);
  return (c ^ 0xFFFFFFFF) >>> 0;
}

function main() {
  const known = loadKnownIds();
  const bad = [...validateDomains(DOMAINS, known), ...validateProfiles(PROFILES, known)];
  if (bad.length) {
    console.error('规则包校验失败：');
    for (const b of bad) console.error('  ' + b);
    process.exit(1);
  }

  const payload = {
    domains: DOMAINS,
    profiles: PROFILES,
    rules: {},
  };
  const hash = sha256(canonical(payload));

  const pack = {
    version: VERSION,
    domains: DOMAINS,
    profiles: PROFILES,
    rules: {},
    sha256: hash,
  };

  // 单 JSON
  fs.writeFileSync(JSON_OUT, JSON.stringify(pack, null, 2) + '\n', 'utf8');

  console.log('规则包已生成');
  console.log('  JSON    : ' + JSON_OUT);
  console.log('  version : ' + VERSION + '（手机上当前版本必须小于它）');
  console.log('  sha256  : ' + hash);
  console.log('  domains : ' + Object.keys(DOMAINS).length + ' 源');
  console.log('  profiles: ' + Object.keys(PROFILES).length + ' 源');
  for (const [id, kv] of Object.entries(PROFILES)) {
    console.log('    ' + id.padEnd(14) + Object.keys(kv).join(','));
  }

  // zip 容器
  if (WANT_ZIP) {
    const entries = new Map();
    entries.set('manifest.json', JSON.stringify({
      version: VERSION,
      sha256: hash,
    }, null, 2) + '\n');
    entries.set('domains.json', JSON.stringify(DOMAINS, null, 2) + '\n');
    entries.set('profiles.json', JSON.stringify(PROFILES, null, 2) + '\n');
    writeZip(entries, ZIP_OUT);
    const size = fs.statSync(ZIP_OUT).size;
    console.log('');
    console.log('  ZIP     : ' + ZIP_OUT + '  (' + size + ' bytes)');
    console.log('            手机上：我的 → 规则包 → 从文件导入');
  }
}

main();
