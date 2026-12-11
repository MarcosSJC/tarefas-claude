# Tarefas Claude (web)

Servidor local que serve a mesma interface do app e lê/edita as tarefas com o login do
Claude Code deste PC (`~/.claude/.credentials.json`). O token fica só no PC e nunca é renovado
aqui (o Claude Code renova por conta própria).

    node web/server.js        # ou web\iniciar.cmd   ->   http://127.0.0.1:8787

Variáveis: `PORT` (8787), `BIND` (127.0.0.1), `ALLOWED_HOSTS` (hosts extras, ex.: o do túnel).
O arquivo das tarefas que já rodaram fica em `web/state.json`.
Ainda não tem: avisos agendados (no navegador só funcionariam com a aba aberta) e widgets.

## Acesso de fora (Tailscale Funnel + senha)

1. Instale o Tailscale e entre na conta; ative o Funnel no painel do Tailscale.
2. `tailscale funnel --bg 8787`
3. Crie `web/host.txt` com o host público (ex.: `tarefas.xxxx.ts.net`); o `iniciar.cmd` lê esse arquivo.
4. Defina a senha: `web\trocar-senha.cmd` (prompt escondido) ou `node web/auth.js --aleatoria`.
   De fora o site exige login; no próprio PC (localhost) não. 5 erros por IP ou 15 no total travam por 15 min.
5. Para iniciar com o Windows, ponha um `.vbs` na pasta Inicializar que rode `web\iniciar.cmd` oculto.
