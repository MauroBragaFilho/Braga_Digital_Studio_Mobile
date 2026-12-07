# Resumo para a Asuna: Fase 1 do BSP v2 (07/12/2026)

A Fase 1 seguiu o `CONTEXTO_BSP_E_NDI.md`.
- **Pronto:** as correções críticas da auditoria, o preset Low em 40 ms e o plugin novo do OBS publicado e instalado.
- **Falta para o primeiro teste real celular ↔ OBS 33:** gerar o APK novo do BDSM.

## Braga Link (plugin do OBS): publicado e instalado

- **Versão:** 1.1.0, commit `645ee55` no `main`, também na branch `fase1-bsp-v2` e na tag `v1.1.0`.
- **Release:** https://github.com/MauroBragaFilho/Braga_Link/releases/tag/v1.1.0, com instalador, ZIP e PDB.
- **Correções:**
  - **R-1:** o decodificador não chama mais o FFmpeg (delay-load) ao fechar quando ele não está disponível ou nada foi alocado. Isso evita o crash 0xC06D007E.
  - **R-2:** o quadro é limpo (`on_no_signal`) em toda queda: TCP fechado, BYE, ERROR e "Reconectar agora". O último quadro não fica mais congelado.
  - **R-3:** `paused_` volta a `false` em `begin_connect`, `fail` e `on_reconnect_due`.
  - **R-5 (nome do dock × anúncio `_bsp._tcp`):**
    - Ignora o sufixo " (2)" do NSD.
    - Aceita o prefixo de fabricante (ex.: "samsung SM-…") só de uma lista fechada de marcas.
    - Desempata celulares com o mesmo nome pelo último IP conhecido.
    - A busca tenta nome, depois IP, e só no fim `last_host:7070`.
    - Fontes novas gravam a chave do celular pareado (`link_key`). Quando o IP muda, a credencial certa é achada e não dá `NoCredentials`.
  - **`NOMINMAX`:** definido antes de `winsock2.h` no cliente de teste.
- **Validação:**
  - 170 de 170 testes com g++ e com MSVC 19.44, 0 warnings.
  - e2e: 4 de 4 cenários, com atraso alvo de 40 ms.
  - CI da tag: `src/` compilou com 0 warnings, o CTest passou e o teste do instalador passou.
- **Instalado no OBS 33.0.3 desta máquina:** as duas cópias, em ProgramData e em %APPDATA%. O log confirma:
  - "plugin carregado (versao 1.1.0)"
  - "fonte BSP registrada… decodificador FFmpeg: sim"
  - "dock registrado"
- **Backup da 1.0.0:** `%LOCALAPPDATA%\BDSM-Link-backup\1.0.0-2026-10-06`.

## BDSM (app Android): corrigido e testado, SEM commit e SEM APK

Arquivos em `core-media`: `PacedPacketQueue.kt`, `BspProtocol.kt`, `domain/BspManager.kt` e os testes de `bsp/`.

- **E-1, corrida na `PacedPacketQueue`:**
  - O quadro em montagem agora guarda os pacotes por slot, e não pela posição no anel relativa ao `head`.
  - Um quadro deixado pela metade é descartado e a fila pede um quadro-chave (IDR), em vez de travar.
  - Há 4 testes novos, entre eles um concorrente com 4000 quadros. Três deles falhavam no código antigo.
- **E-2:** o META omite `battery` quando a bateria é desconhecida, em vez de mandar -1.
- **R-4:** `LATENCY_MS` passou de 80 para 40.
- **Validação:** 166 testes de `bsp` e `ktlintCheck` OK.
- **Atenção:** há arquivos de outra sessão sem commit no mesmo repositório. Para commitar só a Fase 1, separe os 5 arquivos acima.

## Próximos passos

1. Commitar os 5 arquivos do BDSM e gerar o APK novo. Sem ele, o celular continua com 80 ms, `battery=-1` e a corrida na fila.
2. Primeiro teste real: celular na mesma rede e OBS 33. Criar a fonte BSP pelo dock, para ela gravar o `link_key`.
3. Atualizar o `CONTEXTO_BSP_E_NDI.md`, marcando E-1, E-2, R-1 a R-5 e o `NOMINMAX` como corrigidos.

## Limitações conhecidas

- Dois celulares com nome idêntico: o certo é a fonte gravar o `id` do TXT do mDNS.
- Fontes antigas, e as criadas por "Adicionar existente", não têm `link_key`. Recriar pelo dock resolve.
- APKs antigos mandam `battery=-1`. Opcionalmente, o Braga Link poderia tolerar esse valor; hoje há um teste que o rejeita de propósito.
- Ainda não existem NACK, FEC, bitrate adaptativo, HEVC nem Opus no emissor. Com 3% de perda chegam só cerca de 25% dos quadros. É o candidato natural à Fase 2.
- Para remover o NDI, é preciso antes separar o `GlesEngine`, o nome BSP que vem do NDI e o tally automático, que só casa fontes NDI.
