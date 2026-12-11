// Login com senha para acesso de fora (pelo Tailscale Funnel). No próprio PC (localhost) não pede senha.
'use strict';
const fs = require('fs'), path = require('path'), crypto = require('crypto');
const FILE = path.join(__dirname, 'auth.json');
let A = { hash: null, salt: null, sessions: {} };
const load = () => { try { A = Object.assign({ hash: null, salt: null, sessions: {} }, JSON.parse(fs.readFileSync(FILE, 'utf8'))); } catch {} };
load();
const save = () => fs.writeFileSync(FILE, JSON.stringify(A));
const sha = t => crypto.createHash('sha256').update(t).digest('hex');
const hasPassword = () => { load(); return !!A.hash; };
function setPassword(p) {
  A.salt = crypto.randomBytes(16).toString('hex');
  A.hash = crypto.scryptSync(String(p), A.salt, 64).toString('hex');
  A.sessions = {}; save();
}
function check(p) {
  load();
  if (!A.hash) return false;
  const h = crypto.scryptSync(String(p), A.salt, 64), want = Buffer.from(A.hash, 'hex');
  return h.length === want.length && crypto.timingSafeEqual(h, want);
}
function newSession() {
  load();
  const t = crypto.randomBytes(32).toString('hex');
  const now = Date.now();
  for (const k of Object.keys(A.sessions)) if (A.sessions[k] < now) delete A.sessions[k];
  A.sessions[sha(t)] = now + 30 * 864e5; save(); return t;
}
function valid(cookie) {
  load();
  const m = /(?:^|; )tc_s=([a-f0-9]{64})/.exec(cookie || ''); if (!m) return false;
  const k = sha(m[1]), e = A.sessions[k];
  if (!e) return false;
  if (e < Date.now()) { delete A.sessions[k]; save(); return false; }
  return true;
}
function logout(cookie) { const m = /(?:^|; )tc_s=([a-f0-9]{64})/.exec(cookie || ''); if (m) { delete A.sessions[sha(m[1])]; save(); } }
const fails = {}, WIN = 15 * 60e3;
let all = [];
const limited = ip => { const now = Date.now(); all = all.filter(t => now - t < WIN); if (all.length >= 15) return true; const f = fails[ip]; return !!f && f.n >= 5 && now - f.t < WIN; };
const fail = ip => { all.push(Date.now()); const f = fails[ip] && Date.now() - fails[ip].t < WIN ? fails[ip] : (fails[ip] = { n: 0, t: Date.now() }); f.n++; f.t = Date.now(); };
const clear = ip => { delete fails[ip]; };

const page = (msg) => `<!doctype html><html lang="pt-BR"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Tarefas Claude</title>
<style>:root{color-scheme:dark light}body{margin:0;min-height:100vh;display:grid;place-items:center;font:16px system-ui,sans-serif;background:#121617;color:#eee}
form{width:min(320px,86vw);display:grid;gap:12px}h1{font-size:24px;margin:0 0 4px}input,button{font:inherit;padding:12px 14px;border-radius:12px;border:1px solid #3a4244;background:#1c2224;color:inherit}
button{background:#d97757;border-color:#d97757;color:#fff;font-weight:600}p{margin:0;color:#f87171;font-size:14px}</style></head>
<body><form method="post" action="/login"><h1>Tarefas Claude</h1><input type="password" name="senha" placeholder="Senha" autofocus autocomplete="current-password" required><button>Entrar</button>${msg ? '<p>' + msg + '</p>' : ''}</form></body></html>`;

module.exports = { hasPassword, setPassword, check, newSession, valid, logout, limited, fail, clear, page };

if (require.main === module) {
  const ask = q => new Promise(ok => {
    const rl = require('readline').createInterface({ input: process.stdin, output: process.stdout, terminal: true });
    const w = rl._writeToOutput; rl._writeToOutput = t => { if (t.includes(q)) w.call(rl, t); };
    rl.question(q, a => { rl.close(); process.stdout.write('\n'); ok(a); });
  });
  (async () => {
    if (process.argv[2] === '--aleatoria') {
      const pw = crypto.randomBytes(12).toString('base64url');
      setPassword(pw); fs.writeFileSync(path.join(__dirname, 'senha.txt'), pw + '\n');
      return console.log('Senha aleatória gravada em web/senha.txt. Todas as sessões foram encerradas.');
    }
    const a = await ask('Nova senha (mínimo 10 caracteres): ');
    if (a.length < 10) return console.log('Muito curta. Nada foi alterado.');
    const b = await ask('Repita a senha: ');
    if (a !== b) return console.log('As senhas não batem. Nada foi alterado.');
    setPassword(a);
    try { fs.unlinkSync(path.join(__dirname, 'senha.txt')); } catch {}
    console.log('Senha trocada. Todas as sessões foram encerradas (cada aparelho entra de novo).');
  })();
}
