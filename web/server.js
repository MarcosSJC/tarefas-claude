// Tarefas Claude (web): serve a mesma interface do app e faz a ponte com a API de tarefas
// usando o login do Claude Code deste PC (~/.claude/.credentials.json).
// O token nunca vai para o navegador e NUNCA é renovado aqui (o Claude Code renova por conta própria).
'use strict';
const auth = require('./auth');
const http = require('http'), fs = require('fs'), os = require('os'), path = require('path');

const PORT = +process.env.PORT || 8787;
const HOST = process.env.BIND || '127.0.0.1';
const EXTRA_HOSTS = (process.env.ALLOWED_HOSTS || '').split(',').map(s => s.trim().toLowerCase()).filter(Boolean);
const CRED = process.env.CLAUDE_CREDENTIALS || path.join(os.homedir(), '.claude', '.credentials.json');
const INDEX = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'index.html');
const STATE = path.join(__dirname, 'state.json');
const API = 'https://api.anthropic.com';
const BETA = 'oauth-2025-04-20,ccr-triggers-2026-01-30';

// ---------- login do Claude Code ----------
function token() {
  let c;
  try { c = JSON.parse(fs.readFileSync(CRED, 'utf8')).claudeAiOauth; } catch { throw new Error('Não achei o login do Claude Code neste PC (' + CRED + ').'); }
  if (!c || !c.accessToken) throw new Error('Login do Claude Code sem token.');
  if (c.expiresAt && c.expiresAt < Date.now() + 15000) throw new Error('O login do Claude Code expirou. Ele renova sozinho quando o Claude Code é aberto.');
  return c.accessToken;
}
async function upstream(method, p, body, tok) {
  const r = await fetch(API + p, {
    method, body: body || undefined,
    headers: { Authorization: 'Bearer ' + tok, 'anthropic-version': '2023-06-01', 'anthropic-beta': BETA, 'content-type': 'application/json' },
    signal: AbortSignal.timeout(30000),
  });
  return { status: r.status, body: await r.text() };
}

// ---------- estado local (arquivo das tarefas que já rodaram) ----------
let st = { arquivo: {}, vistas: {} };
try { st = Object.assign(st, JSON.parse(fs.readFileSync(STATE, 'utf8'))); } catch {}
const save = () => fs.writeFileSync(STATE, JSON.stringify(st));
const nul = v => (v === undefined || v === null || v === 'null') ? '' : String(v);
const lastOf = t => nul(t.last_run && t.last_run.fired_at) || nul(t.last_fired_at);
function ranAndOff(t) {
  if (!lastOf(t)) return false;
  if (t.enabled === false || nul(t.ended_reason)) return true;
  const once = nul(t.run_once_at); if (!once) return false;
  if (nul(t.cron_expression)) return false;
  const at = Date.parse(nul(t.next_run_at) || once); if (isNaN(at)) return false;
  return at < Date.now() - 60000;
}
function slim(t) {
  const o = JSON.parse(JSON.stringify(t));
  for (const k of ['job_config', 'session_request', 'mcp_connections']) delete o[k];
  if (o.derived_state) o.derived_state = { prompt: nul(o.derived_state.prompt) };
  if (o.enabled !== false && !nul(o.ended_reason)) o.enabled = false;
  return o;
}
function withArchive(data) {
  const arch = st.arquivo, seen = st.vistas, nowSeen = {}, ids = new Set();
  for (const t of data) {
    if (!t || !t.id) continue; ids.add(t.id);
    if (ranAndOff(t)) arch[t.id] = slim(t); else delete arch[t.id];
    if (nul(t.cron_expression) === "" && t.enabled !== false && nul(t.run_once_at)) nowSeen[t.id] = Object.assign(slim(t), { enabled: true });
  }
  const now = Date.now();
  for (const id of Object.keys(seen)) {
    if (ids.has(id) || arch[id]) continue;
    const t = seen[id], at = Date.parse(nul(t.run_once_at)); if (isNaN(at) || at > now) continue;
    arch[id] = Object.assign(t, { enabled: false, last_fired_at: t.run_once_at });
  }
  const out = data.slice();
  for (const id of Object.keys(arch)) if (!ids.has(id)) out.push(Object.assign(JSON.parse(JSON.stringify(arch[id])), { _sumiu: true }));
  st.vistas = nowSeen; save();
  return out;
}

// ---------- rotas ----------
async function fetchAll() {
  const tok = token(), seen = new Map();
  let cursor = null;
  for (let page = 0; page < 40; page++) {
    const r = await upstream('GET', '/v1/code/triggers?limit=100&omit_system_prompts=true' + (cursor ? '&cursor=' + encodeURIComponent(cursor) : ''), null, tok);
    if (r.status === 401) throw new Error('O claude.ai recusou o login do Claude Code (401). Abra o Claude Code para renovar.');
    if (r.status < 200 || r.status >= 300) throw Object.assign(new Error('HTTP ' + r.status), { body: r.body.slice(0, 400) });
    const j = JSON.parse(r.body);
    for (const t of (j.data || [])) if (t && t.id && !seen.has(t.id)) seen.set(t.id, t);
    if (!j.has_more || !j.next_cursor) break;
    cursor = j.next_cursor;
  }
  let usage = null;
  try { const u = await upstream('GET', '/api/oauth/usage', null, tok); if (u.status === 200) usage = JSON.parse(u.body); } catch {}
  return { ok: true, fetchedAt: new Date().toISOString(), data: withArchive([...seen.values()]), usage, plan: '' };
}

// Criar tarefa: a rota /cowork/scheduled_tasks do site recusa o login do Claude Code, então a criação
// vai por /v1/code/triggers, copiando a estrutura de uma tarefa existente (mesmo ambiente) e trocando texto e horário.
async function createTask(nb, tok) {
  const l = await upstream('GET', '/v1/code/triggers?limit=100&omit_system_prompts=true', null, tok);
  if (l.status !== 200) return l;
  const tpl = (JSON.parse(l.body).data || [])
    .filter(t => !t.persist_session && t.job_config && t.job_config.ccr && t.job_config.ccr.environment_id)
    .sort((a, b) => String(b.created_at).localeCompare(String(a.created_at)))[0];
  if (!tpl) return { status: 0, body: 'Não achei uma tarefa modelo na conta para copiar o ambiente.' };
  const jc = JSON.parse(JSON.stringify(tpl.job_config)), evs = jc.ccr.events = jc.ccr.events || [];
  jc.ccr.title = nb.name; // o título (assunto do e-mail) vem da tarefa modelo se não for trocado
  let i = -1; evs.forEach((e, k) => { if (e.data && e.data.type === 'user') i = k; });
  const data = Object.assign(i >= 0 ? evs[i].data : { type: 'user', parent_tool_use_id: null }, { message: { role: 'user', content: nb.prompt }, uuid: require('crypto').randomUUID() });
  if (i >= 0) evs[i].data = data; else evs.push({ data });
  const body = { name: nb.name, enabled: true, persist_session: false, notifications: nb.notifications, job_config: jc };
  if (nb.run_once_at) { body.run_once_at = nb.run_once_at; body.cron_expression = ''; } else { body.cron_expression = nb.cron_expression; body.run_once_at = null; }
  return upstream('POST', '/v1/code/triggers', JSON.stringify(body), tok);
}

const okHost = h => { h = String(h || '').toLowerCase().replace(/:\d+$/, ''); return h === 'localhost' || h === '127.0.0.1' || h === '[::1]' || EXTRA_HOSTS.includes(h); };
const send = (res, code, obj, type) => { res.writeHead(code, { 'content-type': type || 'application/json; charset=utf-8', 'cache-control': 'no-store' }); res.end(typeof obj === 'string' ? obj : JSON.stringify(obj)); };
const readBody = req => new Promise((ok, no) => { let b = ''; req.on('data', d => { b += d; if (b.length > 1e6) { no(new Error('grande')); req.destroy(); } }); req.on('end', () => ok(b)); });

http.createServer(async (req, res) => {
  try {
    if (!okHost(req.headers.host)) return send(res, 403, 'host não permitido', 'text/plain');
    const u = new URL(req.url, 'http://x');
    // de fora (Tailscale Funnel manda x-forwarded-for) exige senha; no próprio PC (localhost) não
    const remote = !!req.headers['x-forwarded-for'] || !/^(localhost|127\.0\.0\.1|\[::1\])(:\d+)?$/i.test(req.headers.host || '');
    const ip = String(req.headers['x-forwarded-for'] || req.socket.remoteAddress).split(',').pop().trim();
    const secure = remote ? '; Secure' : '';
    if (u.pathname === '/login') {
      if (req.method === 'POST') {
        if (auth.limited(ip)) return send(res, 429, auth.page('Muitas tentativas. Espere 15 minutos.'), 'text/html; charset=utf-8');
        const senha = new URLSearchParams(await readBody(req)).get('senha') || '';
        if (auth.check(senha)) {
          auth.clear(ip);
          res.writeHead(302, { location: '/', 'set-cookie': 'tc_s=' + auth.newSession() + '; HttpOnly; SameSite=Strict; Path=/; Max-Age=2592000' + secure });
          return res.end();
        }
        auth.fail(ip);
        return send(res, 401, auth.page('Senha incorreta.'), 'text/html; charset=utf-8');
      }
      return send(res, 200, auth.page(''), 'text/html; charset=utf-8');
    }
    if (u.pathname === '/logout') {
      auth.logout(req.headers.cookie);
      res.writeHead(302, { location: '/login', 'set-cookie': 'tc_s=; HttpOnly; SameSite=Strict; Path=/; Max-Age=0' + secure }); return res.end();
    }
    if (remote && !(auth.hasPassword() && auth.valid(req.headers.cookie))) {
      if (req.method === 'GET' && u.pathname === '/') { res.writeHead(302, { location: '/login' }); return res.end(); }
      return send(res, 401, 'login necessário', 'text/plain');
    }
    if (req.method === 'GET' && u.pathname === '/') {
      let h = fs.readFileSync(INDEX, 'utf8');
      const css = '<style>@media(min-width:900px){header>*{max-width:728px;margin-left:auto;margin-right:auto}.uso{max-width:728px;margin-left:auto;margin-right:auto}.chips{max-width:760px;margin-left:auto;margin-right:auto;box-sizing:border-box}header .top{position:relative;justify-content:center}header .ttl{text-align:center}header .top .ib{position:absolute;top:0}header .top #ref{right:0}header .top #srchB{right:50px}header .sub{text-align:center}.uso{justify-content:center}.chips{justify-content:center}.bnav{left:50%;right:auto;width:520px;transform:translateX(-50%)}.selbar{left:50%;right:auto;width:520px;transform:translateX(-50%);border-radius:16px 16px 0 0}}@media(min-width:1100px){html{zoom:1.5}body{min-height:calc(100vh / 1.5)}}</style>';
      h = h.replace('</head>', css + '</head>').replace('<script>', '<script src="/shim.js"></script> <script>');
      return send(res, 200, h, 'text/html; charset=utf-8');
    }
    if (req.method === 'GET' && u.pathname === '/shim.js') return send(res, 200, fs.readFileSync(path.join(__dirname, 'shim.js'), 'utf8'), 'text/javascript; charset=utf-8');
    if (req.method === 'GET' && (u.pathname === '/favicon.ico' || u.pathname === '/icon.png')) {
      const p = path.join(__dirname, 'icon.png');
      if (fs.existsSync(p)) { res.writeHead(200, { 'content-type': 'image/png' }); return res.end(fs.readFileSync(p)); }
      res.writeHead(204); return res.end();
    }
    if (req.method === 'POST' && req.headers['x-tc'] === '1') {
      if (u.pathname === '/data') {
        try { return send(res, 200, await fetchAll()); } catch (e) { return send(res, 200, { error: e.message, body: e.body }); }
      }
      if (u.pathname === '/rpc') {
        const { method, path: p, body } = JSON.parse(await readBody(req) || '{}');
        const m = String(method || '').toUpperCase();
        if (p === '/cowork/scheduled_tasks' && m === 'POST') {
          try { return send(res, 200, await createTask(JSON.parse(body || '{}'), token())); } catch (e) { return send(res, 200, { status: 0, body: e.message }); }
        }
        if (!String(p || '').startsWith('/v1/code/triggers') || !['GET', 'POST', 'DELETE'].includes(m)) return send(res, 200, { status: 0, body: 'caminho recusado' });
        try { return send(res, 200, await upstream(m, p, body, token())); } catch (e) { return send(res, 200, { status: 0, body: e.message }); }
      }
      if (u.pathname === '/forget') {
        const { id } = JSON.parse(await readBody(req) || '{}');
        delete st.arquivo[id]; delete st.vistas[id]; save();
        return send(res, 200, { ok: true });
      }
    }
    send(res, 404, 'não encontrado', 'text/plain');
  } catch (e) { send(res, 500, { error: String(e && e.message || e) }); }
}).listen(PORT, HOST, () => console.log(`Tarefas Claude (web) em http://${HOST}:${PORT}`));
