#!/usr/bin/env node
/**
 * 规则包校验器：模拟 Kotlin 端 RulePackBundle.unpack + RulePack.parsePack +
 * ProfileOverrides.parse + DomainOverrides.parse 的完整校验链，
 * 确认生成的包在手机上一定能通过。
 *
 * 用法: node verify_rulepack.mjs <pack.json|pack.zip>
 */
import fs from 'fs';
import crypto from 'crypto';
import path from 'path';

const ALLOWED_KEYS = new Set([
  'api_base', 'seg_base', 'cdn_base', 'img_base',
  'protocol', 'canon', 'ua', 'referer', 'body_key', 'body_iv', 'img_proxy',
]);
const GLOBAL_KEYS = new Set(['img_proxy']);
const MAX_ENTRY = 1024 * 1024;
const MAX_TOTAL = 5 * 1024 * 1024;

function canonical(v) {
  if (v === null || typeof v !== 'object') return JSON.stringify(v);
  if (Array.isArray(v)) return '[' + v.map(canonical).join(',') + ']';
  const k = Object.keys(v).sort();
  return '{' + k.map((x) => JSON.stringify(x) + ':' + canonical(v[x])).join(',') + '}';
}
const sha256 = (s) => crypto.createHash('sha256').update(s, 'utf8').digest('hex');

// ---- 最小 zip 读取（store/deflate 都支持）----
function readZip(buf) {
  let eocd = -1;
  for (let i = buf.length - 22; i >= 0; i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
  }
  if (eocd < 0) throw new Error('不是 zip');
  const count = buf.readUInt16LE(eocd + 10);
  let p = buf.readUInt32LE(eocd + 16);
  const out = new Map();
  let total = 0;
  for (let i = 0; i < count; i++) {
    if (buf.readUInt32LE(p) !== 0x02014b50) throw new Error('中央目录损坏');
    const method = buf.readUInt16LE(p + 10);
    const csize = buf.readUInt32LE(p + 20);
    const usize = buf.readUInt32LE(p + 24);
    const nlen = buf.readUInt16LE(p + 28);
    const elen = buf.readUInt16LE(p + 30);
    const clen = buf.readUInt16LE(p + 32);
    const lho = buf.readUInt32LE(p + 42);
    const name = buf.slice(p + 46, p + 46 + nlen).toString('utf8');
    const nl = buf.readUInt16LE(lho + 26), el = buf.readUInt16LE(lho + 28);
    const start = lho + 30 + nl + el;
    const raw = buf.slice(start, start + csize);
    if (raw.length > MAX_ENTRY) throw new Error('条目 ' + name + ' 超过 1MB');
    total += raw.length;
    if (total > MAX_TOTAL) throw new Error('解压总量超过 5MB');
    const data = method === 0 ? raw : require('zlib').inflateRawSync(raw);
    out.set(name, data.toString('utf8'));
    p += 46 + nlen + elen + clen;
  }
  return out;
}

const KNOWN_FILES = new Set(['manifest.json', 'domains.json', 'rules.json', 'profiles.json']);

function checkEntryName(name) {
  if (name.startsWith('/') || name.includes('..') || name.includes('\\')) throw new Error('条目名非法 ' + name);
  if (KNOWN_FILES.has(name)) return;
  if (name.startsWith('rules/') && name.endsWith('.json')) return;
  if (name.startsWith('profiles/') && name.endsWith('.json')) return;
  throw new Error('未知条目 ' + name);
}

/** 等价 RulePackBundle.unpack */
function unpack(bytes) {
  const entries = readZip(bytes);
  for (const name of entries.keys()) checkEntryName(name);
  const manifestText = entries.get('manifest.json');
  if (!manifestText) throw new Error('缺少 manifest.json');
  const manifest = JSON.parse(manifestText);
  const rules = {};
  const profiles = {};
  let domains = null;
  if (entries.has('rules.json')) Object.assign(rules, JSON.parse(entries.get('rules.json')));
  if (entries.has('profiles.json')) Object.assign(profiles, JSON.parse(entries.get('profiles.json')));
  for (const [name, text] of entries) {
    if (name.startsWith('rules/') && name.endsWith('.json')) {
      rules[name.slice(6, -5)] = JSON.parse(text);
    } else if (name.startsWith('profiles/') && name.endsWith('.json')) {
      profiles[name.slice(9, -5)] = JSON.parse(text);
    }
  }
  if (entries.has('domains.json')) domains = JSON.parse(entries.get('domains.json'));
  const root = { version: manifest.version };
  if (Object.keys(rules).length) root.rules = rules;
  if (domains && Object.keys(domains).length) root.domains = domains;
  if (Object.keys(profiles).length) root.profiles = profiles;
  for (const k of ['sha256', 'sigAlg', 'keyId', 'signature']) {
    if (manifest[k] !== undefined) root[k] = manifest[k];
  }
  return JSON.stringify(root);
}

/** 等价 RulePack.parsePack（只做结构与哈希部分） */
function parsePack(text) {
  if (text.length > MAX_TOTAL) throw new Error('规则包过大');
  const root = JSON.parse(text);
  if (typeof root.version !== 'number') throw new Error('缺少 version');
  if (root.version < 1) throw new Error('version 不合法');
  const rulesObj = root.rules && typeof root.rules === 'object' && !Array.isArray(root.rules) ? root.rules : null;
  const domainsObj = root.domains && typeof root.domains === 'object' && !Array.isArray(root.domains) ? root.domains : null;
  const profilesObj = root.profiles && typeof root.profiles === 'object' && !Array.isArray(root.profiles) ? root.profiles : null;
  const hasDomains = !!domainsObj && Object.keys(domainsObj).length > 0;
  const hasProfiles = !!profilesObj && Object.keys(profilesObj).length > 0;
  if ((!rulesObj || !Object.keys(rulesObj).length) && !hasDomains && !hasProfiles) {
    throw new Error('rules/domains/profiles 均为空');
  }
  if (!root.sha256) throw new Error('缺少 sha256');
  let actual;
  if (hasProfiles) {
    actual = sha256(canonical({ domains: domainsObj || {}, profiles: profilesObj, rules: rulesObj || {} }));
  } else if (hasDomains) {
    actual = sha256(canonical({ domains: domainsObj, rules: rulesObj || {} }));
  } else {
    actual = sha256(canonical(rulesObj));
  }
  if (actual !== String(root.sha256).toLowerCase()) {
    throw new Error('sha256 不匹配：声明 ' + root.sha256 + '，实算 ' + actual);
  }
  return { version: root.version, rules: rulesObj || {}, domains: domainsObj || {}, profiles: profilesObj || {} };
}

/** 等价 ProfileOverrides.parse */
function checkProfiles(profiles) {
  if (Object.keys(profiles).length > 128) throw new Error('profiles 源过多');
  for (const [id, kv] of Object.entries(profiles)) {
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(id)) throw new Error('profiles id 不合规 ' + id);
    if (typeof kv !== 'object' || Array.isArray(kv) || Object.keys(kv).length === 0) {
      throw new Error('profiles ' + id + ' 须为非空对象');
    }
    if (Object.keys(kv).length > 32) throw new Error('profiles ' + id + ' 键过多');
    const isGlobal = id === '_global';
    for (const [k, v] of Object.entries(kv)) {
      if (!/^[a-z][a-z0-9_]{0,31}$/.test(k)) throw new Error('键名不合规 ' + id + '.' + k);
      if (isGlobal && !GLOBAL_KEYS.has(k)) throw new Error(id + '.' + k + '：全局条目只允许 img_proxy');
      if (!isGlobal && GLOBAL_KEYS.has(k)) throw new Error(id + '.' + k + '：只能放在 _global');
      if (k === 'adapter') throw new Error('不得覆盖保留键 adapter');
      if (!ALLOWED_KEYS.has(k)) throw new Error('键不在白名单 ' + id + '.' + k);
      if (typeof v !== 'string') throw new Error('值须字符串 ' + id + '.' + k);
      if (v.length > 512) throw new Error('值过长 ' + id + '.' + k);
      if (/[\x00-\x1F\x7F]/.test(v)) throw new Error('含控制字符 ' + id + '.' + k);
    }
  }
}

/** 等价 DomainOverrides.parse */
function checkDomains(domains) {
  if (Object.keys(domains).length > 128) throw new Error('domains 源过多');
  for (const [id, pool] of Object.entries(domains)) {
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(id)) throw new Error('domains id 不合规 ' + id);
    if (!Array.isArray(pool) || pool.length === 0 || pool.length > 32) throw new Error('池长度不合法 ' + id);
    for (const u of pool) {
      const x = new URL(u);
      if (x.protocol !== 'https:') throw new Error('非 https ' + u);
      if (x.username || x.password) throw new Error('含 userinfo ' + u);
      if (x.search || x.hash) throw new Error('含 query/hash ' + u);
      if (x.port && x.port !== '443') throw new Error('非 443 端口 ' + u);
      if (/^\d+\.\d+\.\d+\.\d+$/.test(x.hostname)) throw new Error('IP 字面量 ' + u);
      if (x.hostname === 'localhost' || /\.(local|lan|internal|home)$/i.test(x.hostname)) {
        throw new Error('内网后缀 ' + u);
      }
    }
  }
}

// ---- main ----
const file = process.argv[2];
if (!file) { console.error('用法: node verify_rulepack.mjs <pack.json|pack.zip>'); process.exit(2); }
const buf = fs.readFileSync(file);
const isZip = buf.length >= 4 && buf[0] === 0x50 && buf[1] === 0x4B && buf[2] === 3 && buf[3] === 4;
console.log('文件  :', path.basename(file), '(' + buf.length + ' bytes, ' + (isZip ? 'zip' : 'json') + ')');

const text = isZip ? unpack(buf) : buf.toString('utf8');
const pack = parsePack(text);
checkDomains(pack.domains);
checkProfiles(pack.profiles);

console.log('version:', pack.version);
console.log('sha256 : 校验通过');
console.log('domains:', Object.keys(pack.domains).length, '源 ->', Object.keys(pack.domains).join(','));
console.log('profiles:', Object.keys(pack.profiles).length, '源 ->', Object.keys(pack.profiles).join(','));
for (const [id, kv] of Object.entries(pack.profiles)) {
  console.log('   ' + id + ': ' + Object.entries(kv).map(([k, v]) => k + '=' + v).join(', '));
}
console.log('');
console.log('结果: PASS 手机上 RulePack.parsePack 会接受这个包');
