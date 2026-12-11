// Faz o papel da ponte nativa do Android (objeto "App") no navegador.
(() => {
  const ls = (k, d) => { try { const v = localStorage.getItem(k); return v === null ? d : v } catch (e) { return d } };
  const lset = (k, v) => { try { localStorage.setItem(k, v) } catch (e) {} };
  const post = (p, o) => fetch(p, { method: 'POST', headers: { 'x-tc': '1', 'content-type': 'application/json' }, body: JSON.stringify(o || {}) }).then(r => r.json());
  let last = null, busy = false;

  async function refresh() {
    if (busy) return; busy = true;
    let j;
    try { j = await post('/data'); } catch (e) { j = { error: 'Sem conexão com o servidor local. ' + e }; }
    busy = false;
    if (j && j.ok) last = j;
    window.onData && window.onData(JSON.stringify(j));
  }

  const notifOk = () => 'Notification' in window && Notification.permission === 'granted';
  window.App = {
    // tema
    themeMode: () => ls('theme', 'auto'),
    sysDark: () => matchMedia('(prefers-color-scheme: dark)').matches,
    setTheme: m => lset('theme', m),
    // dados
    api: (id, method, path, body) => {
      post('/rpc', { method, path, body: body || undefined })
        .then(r => window.onApi(id, JSON.stringify(r)))
        .catch(e => window.onApi(id, JSON.stringify({ status: 0, body: 'Sem conexão com o servidor local. ' + e })));
    },
    refresh, ready: () => { refresh(); setInterval(refresh, 10 * 60 * 1000); },
    forget: id => { post('/forget', { id }).catch(() => {}) },
    usage: () => JSON.stringify({ usage: last && last.usage, plan: '', at: last ? Date.parse(last.fetchedAt) : 0 }),
    openUsage: () => window.open('https://claude.ai/settings/usage', '_blank', 'noopener'),
    copy: t => { try { navigator.clipboard.writeText(t) } catch (e) {} },
    // avisos: no navegador só funcionam com a aba aberta, então ficam como "em breve"
    notifSettings: () => ls('notifSettings', '{}'),
    setNotifSettings: j => lset('notifSettings', j),
    notifStatus: () => JSON.stringify({ notif: notifOk(), exact: true }),
    upcoming: () => '[]',
    askNotif: () => { if ('Notification' in window) Notification.requestPermission().then(() => window.onNotifStatus && onNotifStatus(App.notifStatus())) },
    askExact: () => {},
    testNotif: () => { if (notifOk()) new Notification('Tarefas Claude', { body: 'Aviso de teste' }); else App.askNotif() },
    // coisas só do Android
    widgetChanged: () => {}, pinWidget: () => true, pinUsageWidget: () => true,
    login: () => {}, logout: () => { alert('Aqui o login é o do Claude Code deste PC. Para trocar de conta, entre de novo no Claude Code.') },
  };
})();
