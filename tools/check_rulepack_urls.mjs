#!/usr/bin/env node
/**
 * 规则包托管 URL 可用性检测（含重试），用于选出手机端最稳的地址。
 */
import https from 'https';

const URLS = [
  'https://raw.githubusercontent.com/Tommyface/yueying/main/rulepack/current.json',
  'https://cdn.jsdelivr.net/gh/Tommyface/yueying@main/rulepack/current.json',
  'https://gcore.jsdelivr.net/gh/Tommyface/yueying@main/rulepack/current.json',
  'https://fastly.jsdelivr.net/gh/Tommyface/yueying@main/rulepack/current.json',
];

function get(u, ms = 15000) {
  return new Promise((res) => {
    const r = https.get(u, {
      headers: { 'user-agent': 'Mozilla/5.0', accept: '*/*' },
      timeout: ms,
      rejectUnauthorized: false,
    }, (x) => {
      const b = [];
      x.on('data', (d) => b.push(d));
      x.on('end', () => res({ code: x.statusCode, body: Buffer.concat(b).toString('utf8') }));
    });
    r.on('timeout', () => { r.destroy(); res({ code: 'TIMEOUT', body: '' }); });
    r.on('error', (e) => res({ code: e.code || 'ERR', body: '' }));
  });
}

(async () => {
  for (const raw of URLS) {
    // 加时间戳绕开 CDN 缓存，看真实状态
    const u = raw + (raw.includes('?') ? '&' : '?') + '_t=' + Date.now();
    let last = null;
    for (let i = 0; i < 3; i++) {
      last = await get(u);
      if (last.code === 200) break;
      await new Promise((s) => setTimeout(s, 1200));
    }
    let info = '';
    if (last.code === 200) {
      try {
        const j = JSON.parse(last.body);
        info = 'version=' + j.version +
          ' domains=' + Object.keys(j.domains || {}).length +
          ' profiles=' + Object.keys(j.profiles || {}).length +
          ' sha=' + String(j.sha256).slice(0, 12);
      } catch (e) { info = '非JSON'; }
    } else {
      info = (last.body || '').replace(/\s+/g, ' ').slice(0, 70);
    }
    console.log(String(last.code).padEnd(10) + raw.replace('https://', '').slice(0, 58).padEnd(60) + info);
  }
})();
