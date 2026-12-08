# Tarefas Claude

App Android que lista, cria e edita as tarefas agendadas do Claude (claude.ai/code/scheduled).

- Login: tela do próprio claude.ai dentro do app; a sessão fica salva.
- Lista com filtros (Ativas, Recorrentes, Únicas, Pausadas, Todas), busca e detalhes de cada tarefa.
- Criar e editar: nome, aviso com texto ou instrução livre, uma vez (data e hora) ou repetir (dias da semana e horário), como avisar (notificação deste app no celular, push do app do Claude e/ou e-mail), ativa ou pausada. Também Pausar/Ativar, Rodar agora e Excluir.
- Lembretes ligados a uma conversa do Claude no PC: dá para mudar nome, horário e ligar/desligar; o texto não.
- Notificações no celular no horário das tarefas (ou com antecedência), para todas ou só as escolhidas, com som ou silenciosas.
- Sincroniza sozinho a cada 3 horas, mesmo com o app fechado.
- Visual em linha do tempo: anéis de uso no topo, horário · ponto · cartão para cada tarefa e barra inferior (Tarefas, Uso, +, Avisos, Ajustes).
- Tema: Ajustes → Tema (Automático, que segue o modo noturno do celular; Escuro; Claro). Vale para o app e o widget.
- Widget "Claude": lista rolável das próximas tarefas por dia, com as que já rodaram hoje (e ainda não foram apagadas) no topo; horário laranja = repete, escuro = uma vez, cinza = já rodou. Tocar abre a tarefa no app; "↻" atualiza; "+" cria uma nova. Para adicionar: Ajustes → Adicionar widget de tarefas.
- Widget "Uso do Claude": anéis da sessão de 5 horas, do limite semanal e do semanal por modelo, com o plano, o horário em que cada um reinicia e o ritmo de uso (visual inspirado no PhoneBox). Atualiza a cada 30 min; tocar no horário atualiza na hora; tocar no widget abre a página de uso do claude.ai. Para adicionar: Ajustes → Adicionar widget de uso. A aba Uso mostra os mesmos anéis dentro do app.

## Compilar

Requer o Android SDK (caminho em `local.properties`) e JDK 17.

```
gradlew assembleDebug
```

O APK sai em `app/build/outputs/apk/debug/app-debug.apk`; uma cópia fica em `TarefasClaude.apk` na raiz.

## Estrutura

- `app/src/main/assets/index.html` — telas do app (lista, editor, notificações).
- `app/src/main/java/br/marcos/tarefasclaude/` — `MainActivity` (WebViews e login), `Notifier` (alarmes e notificações), `SyncJob` (sincronização em segundo plano), `TaskWidget` (widget).
- `app/src/main/res/` — ícones, cores, layouts do widget.
