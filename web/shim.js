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

// Botão direito num card (só na web): menu com "Excluir", que entra no modo de seleção da própria tela
// (caixinhas, "Todas" e confirmação), já com o card clicado marcado.
(() => {
  const st = document.createElement('style');
  st.textContent = '.ctx{position:fixed;z-index:60;min-width:180px;padding:6px;border-radius:14px;background:var(--solid,#1d2223);color:var(--ink,#eee);border:1px solid var(--line,#444);box-shadow:0 12px 32px rgba(0,0,0,.45);font:14px system-ui,sans-serif}'
    + '.ctx small{display:block;padding:6px 12px 4px;color:var(--mute,#999);font-size:12px;max-width:260px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}'
    + '.ctx button{display:block;width:100%;text-align:left;padding:10px 12px;border:0;border-radius:9px;background:none;color:var(--bad,#ef4444);font:inherit;font-weight:600;cursor:pointer}'
    + '.ctx button:hover{background:var(--soft,rgba(255,255,255,.08))}';
  document.head.appendChild(st);
  let menu = null;
  const close = () => { if (menu) { menu.remove(); menu = null; } };
  document.addEventListener('contextmenu', e => {
    if (e.pointerType === 'touch') return; // no toque continua valendo o segurar para selecionar
    const card = e.target.closest && e.target.closest('.card[data-id]');
    if (!card) { close(); return; }
    e.preventDefault(); close();
    if (document.body.classList.contains('sel')) return; // já está selecionando
    const id = card.dataset.id, nome = (card.querySelector('.name') || {}).textContent || 'tarefa';
    menu = document.createElement('div'); menu.className = 'ctx';
    menu.innerHTML = '<small></small><button type="button">Excluir</button>';
    menu.querySelector('small').textContent = nome;
    menu.querySelector('button').onclick = ev => { ev.stopPropagation(); close(); enterSel(id); };
    document.body.appendChild(menu);
    // posiciona no ponteiro, compensando o zoom da página (a escala entre o CSS e o retângulo na tela)
    menu.style.left = '100px'; menu.style.top = '100px';
    let r = menu.getBoundingClientRect(); const k = r.left > 0 ? r.left / 100 : 1;
    let L = e.clientX / k, T = e.clientY / k;
    menu.style.left = L + 'px'; menu.style.top = T + 'px';
    r = menu.getBoundingClientRect();
    const vw = document.documentElement.clientWidth * k, vh = document.documentElement.clientHeight * k;
    if (r.right > vw - 8) L -= (r.right - (vw - 8)) / k;
    if (r.bottom > vh - 8) T -= (r.bottom - (vh - 8)) / k;
    menu.style.left = Math.max(0, L) + 'px'; menu.style.top = Math.max(0, T) + 'px';
  });
  document.addEventListener('click', e => { if (menu && !menu.contains(e.target)) close(); });
  document.addEventListener('keydown', e => {
    if (e.key !== 'Escape') return;
    if (menu) close(); else if (document.body.classList.contains('sel')) exitSel();
  });
  window.addEventListener('scroll', close, true); window.addEventListener('resize', close);
})();

// Segurar o botão esquerdo num card (mouse) também entra no modo de seleção, como o "segurar" no toque.
(() => {
  let timer = null, start = null, held = false;
  const cancel = () => { clearTimeout(timer); timer = null; };
  document.addEventListener('pointerdown', e => {
    held = false; cancel();
    if (e.pointerType !== 'mouse' || e.button !== 0 || document.body.classList.contains('sel')) return;
    const row = e.target.closest && e.target.closest('.card[data-id] .row');
    if (!row) return;
    start = [e.clientX, e.clientY];
    timer = setTimeout(() => { held = true; getSelection().removeAllRanges(); enterSel(row.closest('.card').dataset.id); }, 500);
  });
  document.addEventListener('pointermove', e => { if (timer && Math.abs(e.clientX - start[0]) + Math.abs(e.clientY - start[1]) > 8) cancel(); });
  document.addEventListener('pointerup', cancel);
  // o clique que vem ao soltar não pode desmarcar o card recém-marcado
  window.addEventListener('click', e => { if (held) { held = false; e.preventDefault(); e.stopPropagation(); } }, true);
  // a lista é redesenhada a cada atualização: mantém as caixinhas marcadas
  window.addEventListener('load', () => {
    const draw = window.render;
    window.render = function (...a) { const r = draw.apply(this, a); if (document.body.classList.contains('sel')) updSel(); return r; };
  });
})();
