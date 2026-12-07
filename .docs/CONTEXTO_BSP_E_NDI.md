# Contexto técnico: BSP v2 e NDI (estado real do código)

Data: 2026-12-07. Objetivo: substituir o NDI pelo protocolo próprio de baixíssima latência **BSP v2** (Braga Stream Protocol).
Este documento descreve o que **existe, compila e é chamado hoje**, separado do que é stub, código morto ou só documentação.

---

## 0. Como ler

### 0.1 Versões inspecionadas

| Projeto | Caminho | Versão lida |
|---|---|---|
| BDSM (emissor Android) | `D:\Projetos\Braga Digital Studio Mobile` | HEAD `d405489` + cópia de trabalho. Há mudanças não commitadas de **outra sessão** (LUTs e banco). Elas não tocam BSP nem NDI, mas deslocam a numeração de `MediaGraph.kt`: de +3 linhas antes de `startBsp` até cerca de +38 antes do coletor `bspSettings`. As linhas deste documento são as da cópia de trabalho de hoje. |
| Braga Link (receptor, plugin OBS) | `D:\Projetos\Braga Link\Inicial` | HEAD `415fb76`, árvore limpa. |

### 0.2 Prefixos de caminho

| Prefixo | Caminho completo |
|---|---|
| `BDSM:` | raiz do BDSM |
| `bsp/` | `BDSM:core-media/src/main/java/com/bragastudio/mobile/coremedia/bsp/` |
| `domain/` | `BDSM:core-media/src/main/java/com/bragastudio/mobile/coremedia/domain/` |
| `ndi/` | `BDSM:core-media/src/main/java/com/bragastudio/mobile/coremedia/ndi/` |
| `cpp/` | `BDSM:core-media/src/main/cpp/` |
| `fs/` | `BDSM:feature-settings/src/main/java/com/bragastudio/mobile/featuresettings/` |
| `net/` | `BDSM:core-network/src/main/java/com/bragastudio/mobile/network/` |
| `cap/` | `BDSM:core-capture/src/main/java/com/bragastudio/mobile/corecapture/` |
| `BL:` | raiz do Braga Link (`Inicial/`) |

### 0.3 Rótulos de status

| Rótulo | Significado |
|---|---|
| **[CHAMADO]** | Implementado, com cadeia de chamada real a partir de um ponto de entrada (UI, DI, serviço, `obs_module_load`). |
| **[NÃO CHAMADO]** | Existe, mas nada no caminho de produção usa; só testes ou ninguém. |
| **[PARCIAL]** | Existe, mas incompleto: só um lado, ou só parse sem efeito. |
| **[STUB]** | Corpo vazio, TODO ou retorno fixo. |
| **[SÓ DOC]** | Aparece só em `.docs/`, README ou comentário. |
| **[NÃO EXISTE]** | Procurado por grep com vários termos e não encontrado. |

### 0.4 Método

- **Leitura e verificação:** 5 frentes de leitura em paralelo sobre o código atual, cada uma seguida de um verificador adversarial que releu os arquivos para tentar refutar. Resultado: 211 afirmações, 186 confirmadas, 25 corrigidas (as correções já estão incorporadas aqui) e 0 refutadas.
- **Checagem própria:** depois disso, conferi manualmente os achados mais graves: delay-load do FFmpeg, bateria no META, piso do preset de 40 ms, `catch` do `NdiManager`, corrida na `PacedPacketQueue` e a release com o código GPL.
- **Execução real:** testes do core com g++ e com MSVC, e2e contra o simulador e leitura dos logs do GitHub Actions (seção 6).

---

## 1. Resumo executivo

1. **O BSP v2 está implementado e ligado de ponta a ponta nos dois lados, na "Fase 1".**
   - Emissor: só H.264 + AAC-LC, RTP com AES-128-GCM por pacote, PLI→IDR, SR por JSON, heartbeat e mDNS `_bsp._tcp`. Ver `domain/BspManager.kt` e `bsp/`, ambos [CHAMADO].
   - Receptor: fonte OBS `bdsm_bsp_source` com jitter buffer adaptativo, sincronia A/V por SR e decodificação FFmpeg em software. Ver `BL:src/bsp_*.cpp` e `BL:core/bsp_*.cpp`, [CHAMADO].
2. **A "Fase 2" não existe no código.** Não há NACK/retransmissão, FEC nem bitrate adaptativo. HEVC e Opus também não existem no emissor (o receptor sabe depacotar os dois, mas isso nunca é exercitado). Ver a tabela da seção 4.
3. **O BSP reaproveita o pareamento do link do celular.** Não há pareamento próprio. A chave nasce de `Kt = SHA-256(token do Link)`:
   - no BDSM, por `BspManager` → `LinkAuthManager.clientKey` (`domain/BspManager.kt:87-90,174-177`);
   - no BL, por `g_bsp->attachDevices(...)` (`BL:src/plugin-main.cpp:136-137`).

   Consequência: qualquer cliente pareado no Link, inclusive o app desktop Electron, tem um `Kt` válido para receber o BSP.
4. **Build Windows: a "primeira compilação real no MSVC" já aconteceu e passou.**
   - O CI (MSVC 19.44, `windows-2022`, OBS 32.2.2) compila core, plugin e testes com **0 warnings e 0 erros**, e o CTest passa.
   - Os 2 últimos runs ficaram vermelhos **só por cota de armazenamento de artefatos**.
   - Localmente compilei o `core/` com MSVC 2022: 0 warnings e 168/168 testes.
5. **O receptor BSP nunca foi carregado num OBS real.**
   - O `bdsm-link.dll` instalado nesta máquina (em `C:\ProgramData\...` e numa cópia idêntica em `%APPDATA%\...`) é de **2026-10-06**, anterior ao commit do BSP (`77a1254`, 2026-10-17).
   - Nos logs do OBS 33.0.3 nunca aparece "fonte BSP registrada".
   - Também nunca houve teste celular ↔ OBS. O e2e é contra um simulador Python.
6. **Testes executados agora:**
   - `run-core-tests.sh`: **168 de 168** com g++ e **168 de 168** com MSVC.
   - `run-bsp-e2e.sh`: **4 de 4 cenários OK**.
   - No cenário com 3% de perda, só 45 de cerca de 180 quadros chegaram (25%), com buracos de até 1,2 s. Isso mede na prática a falta de NACK/FEC.
7. **Defeitos e riscos encontrados** (detalhes nas seções 2.11 e 3.9):
   - **META com bateria fora de 0..100 derruba a sessão** e gera um ciclo de reconexão a cada 15 s. O BDSM manda `-1` em caso de exceção.
   - **Corrida na `PacedPacketQueue`** do emissor, que pode travar o vídeo e, no áudio, travar de vez. Achada por leitura do código; não foi reproduzida.
   - **O plugin derruba o OBS** se as DLLs do FFmpeg forem de outra versão principal (delay-load chamado antes da checagem).
   - **O preset "Baixa latência (40 ms)" vale 80 ms**, porque o `latencyMs=80` do WELCOME funciona como piso.
   - **O último quadro fica congelado na fonte** quando a conexão cai por TCP, BYE ou ERROR.
   - **Estado "pausado" velho** depois de uma reconexão.
   - **O nome mDNS do BSP diverge do nome que o dock grava**, o que leva a `last_host:7070` e a `NoCredentials` quando o IP muda.
8. **O NDI está entranhado no BDSM:**
   - `libbdsm-media.so` junta `GlesEngine` (que o BSP usa), `NdiEngine` e `NdiNetwork`, e liga contra `libndi.so`.
   - **O nome da fonte BSP vem das configurações do NDI.**
   - No Braga Link, **o tally automático só reconhece fontes NDI**. Fontes BSP só recebem tally por mapeamento manual, que o dock grava sozinho na hora de criar a fonte. **O pareamento não depende do NDI.**
9. **Elgato HD60 S (GPL-2.0):**
   - 4 arquivos com 3.012 linhas GPL vão junto com o código próprio numa única `libbdsm-hd60s.so`, que **entra sempre no APK**.
   - Esse código já foi **publicado na release pública `v1.2.0`** (APK e AAB), num repositório **público** cujo `LICENSE` é proprietário.

---

## 2. BDSM: emissor BSP v2

### 2.1 Arquivos envolvidos

Todo o BSP de mídia é **Kotlin**, em 17 arquivos de `bsp/` (3.211 linhas). Em C++ há só o slot de saída EGL no `GlesEngine`; não há RTP, cripto nem sockets em C++. Em `core-network` não há código BSP: de lá o BSP usa só `LinkAuthManager.clientKey/pairedClient` (`net/auth/LinkAuthManager.kt:197,211`).

| Arquivo | Papel | Status |
|---|---|---|
| `domain/BspManager.kt` (477 l.) | Fachada `@Singleton`. Sobe e derruba pipeline, controle TCP, retorno UDP e mDNS; cria os cifradores no READY; trata PLI/REPORT; `tickLoop` de META/SR/estatísticas; WifiLock. | [CHAMADO] por `MediaGraph.startBsp` |
| `bsp/BspMediaPipeline.kt` | Encoders, empacotadores, filas com pacing, `BspSender`, relógios RTP, resync/IDR, SR. | [CHAMADO] |
| `bsp/BspVideoEncoder.kt` | `MediaCodec` H.264 com entrada por Surface, assíncrono, CBR→VBR, GOP de 2 s. | [CHAMADO] |
| `bsp/BspAudioEncoder.kt` | `MediaCodec` AAC-LC 48 kHz estéreo 96 kbps. | [CHAMADO] |
| `bsp/H264RtpPacketizer.kt` | RTP H.264 RFC 6184 (NAL único, FU-A, STAP-A). | [CHAMADO] |
| `bsp/AacRtpPacketizer.kt` | RTP AAC RFC 3640 AAC-hbr. | [CHAMADO] |
| `bsp/AnnexB.kt` | Separação Annex-B e extração de SPS/PPS. | [CHAMADO] |
| `bsp/BspClock.kt` | `RtpClock` (origem comum A/V), `PtsDomain` (BOOTTIME→monotônico), suavizador do áudio. | [CHAMADO] |
| `bsp/PacedPacketQueue.kt` | Fila circular com horário de saída (pacing). | [CHAMADO], com risco de corrida (2.11) |
| `bsp/BspSender.kt` | Thread única de envio, 2 sockets UDP (DSCP AF41/EF), cifra por alvo. | [CHAMADO] |
| `bsp/BspCrypto.kt` | HMAC/HKDF/AES-GCM; `BspStreamSealer`. | sealer [CHAMADO]; `BspStreamOpener` [NÃO CHAMADO] (só testes) |
| `bsp/BspControlServer.kt` (651 l.) | Servidor TCP de controle: HELLO/prova, admissão, WELCOME, READY, HEARTBEAT, START/STOP/BYE. | [CHAMADO] |
| `bsp/BspProtocol.kt` | JSON do controle; `BoundedLineReader`. | [CHAMADO] |
| `bsp/BspFeedback.kt`, `bsp/BspFeedbackReceiver.kt` | Retorno binário UDP (REPORT/NACK/PLI/SR_ECHO). | [CHAMADO]; `onNack`/`onSrEcho` [STUB] |
| `bsp/BspSessionPolicy.kt` | Limites: 2 sessões, 4 s de autenticação, heartbeat 1 s/5 s, IDR a cada 500 ms. | [CHAMADO]; `authTimeLeftMs`, `authExpired`, `META_MIN_INTERVAL_MS` e `SR_INTERVAL_MS` [NÃO CHAMADO] (`:24,27,87-89`) |
| `bsp/BspDiscovery.kt`, `bsp/BspTxt.kt` | Anúncio NSD `_bsp._tcp` e TXT. | [CHAMADO] |
| `domain/MediaGraph.kt` | Coletor `bspSettings` → `startBsp`/`stopBsp`; entrega a Surface ao renderer; PCM ao BSP. | [CHAMADO] |
| `BDSM:core-media/.../graphics/NativeRenderer.kt:164-171` + `cpp/GlesEngine.cpp:437-439,642-645,976-980` | Slot EGL "BDSM_BSP": desenha o passe limpo na Surface do encoder. | [CHAMADO] |
| `fs/BspScreen.kt`, `fs/BspViewModel.kt`, `fs/BspScreenLogic.kt`, `fs/SettingsModules.kt:86-100,248-249` | Tela do módulo BSP (Ajustes > Módulos). | [CHAMADO] |
| `BDSM:core-media/src/test/.../bsp/` (9 arquivos, 2.426 l.) | Empacotadores, fila, cripto, controle, sender, protocolo, política. | Não cobre `BspMediaPipeline`, os encoders, o `BspFeedbackReceiver` nem o `BspManager` (só `bitrateBpsFor`). |

Histórico: `H264RtpPacketizer.kt` e `BspManager.kt` nasceram no commit `0a3f8ec` (2026-10-06, BSP v1 cliente). O `96bd990` (2026-10-08) criou os demais 16 arquivos de `bsp/`, reescreveu esses dois e apagou o v1 `BspControlChannel.kt`.

### 2.2 Cadeia de chamada (do botão ao UDP)

Não há feature flag: `BdsmModule.featureFlag` é `null` por padrão (`BDSM:common/.../module/BdsmModule.kt:75-77`) e o app usa `AllFeaturesEnabled` (`BDSM:app/.../modules/AppModules.kt:76`). As travas são só de runtime: `bsp_enabled` e `bsp_allow_plain`, ambas falsas por padrão (`BDSM:core/.../data/SettingsRepositoryImpl.kt:119,123`).

1. **Ligar:** Ajustes > Módulos > BSP (`fs/SettingsModules.kt:248-249` `@IntoSet`, placement `MORE`) → botão "Iniciar" (`fs/BspScreen.kt:94`) → `BspViewModel.setEnabled` (`fs/BspViewModel.kt:107`) → DataStore `bsp_enabled`.
2. **Reação do grafo:** o `MediaGraph` (`@Singleton`, injetado pelo `HomeViewModel`, `BDSM:feature-home/.../HomeViewModel.kt:31`) tem o coletor `bspSettings` (`domain/MediaGraph.kt:1317-1336`), que chama `startBsp` (`:398-411`) e este `BspManager.start` (`domain/BspManager.kt:288-316`).
3. **Pipeline:** `BspMediaPipeline.start` cria o `BspSender` (2 sockets e a thread `bsp-sender`) e o encoder, e devolve a Surface (`bsp/BspMediaPipeline.kt:103-110`). Depois sobem o retorno UDP, o `BspControlServer.start()` e o anúncio mDNS. A Surface vai para o `GlesEngine` por `nativeRenderer.setBspSurface` (`domain/MediaGraph.kt:407-408`).
4. **Envio:** a mídia só sai depois do **READY** do receptor. `BspControlServer.kt:586-596` chama `onSessionReady` (`domain/BspManager.kt:214-226`), que cria os cifradores e o `BspMediaTarget` e chama `addTarget`, o que força um IDR. Sem alvo, o pipeline não empacota nada (`bsp/BspMediaPipeline.kt:201`).
5. **Ciclo de vida:** o BSP não segura câmera nem microfone (só o REC segura; `domain/CaptureSessionPolicy.kt:26`). Com o Monitor fechado, o serviço continua no ar sem quadros e avisa `STOP{reason:"monitor_closed"}` / `START` (`domain/BspManager.kt:275-281`). O "Parar" da notificação desliga BSP e NDI (`domain/MediaGraph.kt:230-234`).

### 2.3 Vídeo

- **Origem dos quadros:** a câmera não vai direto ao encoder. O `GlesEngine` desenha o passe "limpo" na Surface de `MediaCodec.createInputSurface()` (`bsp/BspVideoEncoder.kt:71`; `cpp/GlesEngine.cpp:643-645`) e carimba o PTS de captura com `eglPresentationTimeANDROID` (`:625-626`).
- **Codec:** só H.264/AVC (`bsp/BspVideoEncoder.kt:56`). O WELCOME fixa `codec:"h264"` (`bsp/BspProtocol.kt:233`), o TXT anuncia só `vc=h264` (`bsp/BspTxt.kt:44`) e um HELLO sem h264 recebe `ERROR CODEC` (`bsp/BspControlServer.kt:474`). **HEVC: [SÓ DOC]** (`.docs/BSP_ESPECIFICACAO.md:74,123`; o próprio `bsp/BspTxt.kt:27-28` diz que "não existe").
- **Parâmetros:** `KEY_I_FRAME_INTERVAL=2`, `KEY_PRIORITY=0`, `KEY_LATENCY=0`, `max-bframes=0` e `PREPEND_HEADER_TO_SYNC_FRAMES` em API 29+ (`bsp/BspVideoEncoder.kt:83-95`). CBR com recuo para VBR (`:60-68`). Não define `KEY_PROFILE`/`KEY_LEVEL` nem intra-refresh: o perfil fica a critério do aparelho.
- **Bitrate fixo:** `10 Mbps × área/1080p`, limitado a 4–25 Mbps, calculado uma vez no start (`domain/BspManager.kt:102-105,297`).
- **Resolução/fps:** `BspSettings` tem padrão FHD@30 (`SettingsRepositoryImpl.kt:121-122`), mas `setBspResolution`/`setBspFps` **não têm chamador** [NÃO CHAMADO]. O quadro sai sempre em 1920×1080 ou 1080×1920. "30 fps" é só o valor **nominal** (KEY_FRAME_RATE, WELCOME, TXT e pacing). A cadência real segue a captura (24, 30 ou 60 fps), porque o `GlesEngine` desenha o passe BSP a cada quadro, sem decimação.
- **Consumo:** o passe BSP é desenhado e codificado **mesmo sem receptor** (`cpp/GlesEngine.cpp:644-645`); o NDI, ao contrário, é pulado sem receptor (`:650`).

### 2.4 Áudio

- **Fonte:** `AudioRecord` do `AudioCaptureService`. Pede 48 kHz e entrega sempre 2 canais (`cap/domain/AudioCaptureService.kt:74,240,398,424`). Caminho: `MediaGraph.audioSink` (`domain/MediaGraph.kt:240-246`) → `BspManager.feedAudio` → `BspAudioEncoder.feed`, que não bloqueia.
- **Codec:** AAC-LC, 48 kHz, estéreo, 96 kbps (`bsp/AacRtpPacketizer.kt:6-10`; `bsp/BspAudioEncoder.kt:44-45`). A ASC `11 90` vai em base64 no WELCOME. Se o encoder AAC falhar, o BSP segue só com vídeo (`bsp/BspMediaPipeline.kt:111-120`). **Opus: [SÓ DOC]**.
- **Empacotamento:** RFC 3640 AAC-hbr, AU-header de 13+3 bits, 1 AU por pacote, marker em todo pacote, PT 97 (`bsp/AacRtpPacketizer.kt:61-71`).
- **Restrição:** se o `AudioRecord` não entregar 48 kHz/2 canais, o áudio BSP é **descartado em silêncio**, sem resample (`bsp/BspMediaPipeline.kt:228-234`).

### 2.5 RTP

- **Vídeo:** RFC 6184, `packetization-mode=1`. NAL único até 1200 B, FU-A acima disso e STAP-A para SPS+PPS antes de cada IDR (`bsp/H264RtpPacketizer.kt:33-46,117-129,191-210,237-263`). Sem STAP-B, MTAP nem FU-B.
- **Tamanhos:** payload máximo de 1200 B; datagrama máximo com AEAD de 12+1200+16 = 1228 B (`bsp/H264RtpPacketizer.kt:57-58`). O campo `mtu` do WELCOME leva 1200.
- **Cabeçalho:** 12 B fixos, V=2, X=0, sem extensão (`:17-20`). Marker no último pacote do AU.
- **SSRC, PT e timestamps:** SSRC de vídeo e de áudio aleatórios por execução, iguais para todas as sessões. PT 96 (vídeo) e 97 (áudio). Seq e base de timestamp aleatórias (`bsp/BspMediaPipeline.kt:41-42,92-93,101`).
- **Relógio comum:** os dois fluxos derivam de `System.nanoTime`. O PTS de vídeo é convertido de BOOTTIME para monotônico (`bsp/BspClock.kt:30-74`) e o RTP do áudio é suavizado. O atraso de priming do AAC (cerca de 21 ms) **não é compensado** (`.docs/BSP_ESPECIFICACAO.md` §0.1 item 13).

### 2.6 Criptografia (AES-128-GCM)

- **Prova do HELLO:** `Kt = SHA-256(token)`. O hash é exatamente o que o `LinkAuthManager` guarda (`net/auth/LinkAuthManager.kt:163,211-216`). A prova é `HMAC-SHA256(Kt, nonceR‖"BSP-HELLO")`, comparada em tempo constante (`bsp/BspControlServer.kt:451-457`).
- **Chave de sessão:** HKDF-SHA256 com `ikm=Kt`, `salt=nonceR‖nonceS` e `info="BSP v2 key"‖sessionId(u32 BE)`, gerando 20 B: 16 de chave AES e 4 de `salt32` (`bsp/BspCrypto.kt:106-117`; `bsp/BspControlServer.kt:480-482`).
- **Por pacote:** o cabeçalho RTP vai em claro como AAD, só o payload é cifrado e a tag de 16 B fica no fim. Nonce = `salt32‖SSRC‖índice32`, com índice = rollover×65536+seq (`bsp/BspCrypto.kt:214-257`). Um sealer por fluxo e por sessão; a cifra acontece na thread de envio (`bsp/BspSender.kt:144-147`).
- **Prova mútua:** o WELCOME leva `auth.proof = HMAC(Kt, nonceR‖nonceS‖"BSP-WELCOME")` (`bsp/BspProtocol.kt:275`).
- **AEAD opcional:** quem pede é o receptor (`caps.aead`). A fonte só aceita `aead=false` com "Permitir sem criptografia" ligado (`bsp/BspControlServer.kt:476-477`; `fs/BspScreen.kt:345-351`).

### 2.7 Transporte e pacing

- **Destino:** UDP unicast para o **IP observado no TCP** + `udpPort` do READY (ou do HELLO) (`bsp/BspControlServer.kt:111,588`).
- **Sockets:** dois `DatagramSocket` efêmeros: vídeo com TOS `0x88` (AF41) e áudio com `0xB8` (EF) (`bsp/BspSender.kt:38-39,64-65`). Sem ajuste de `SO_SNDBUF`.
- **Pacing:** o primeiro pacote do quadro sai na hora e os demais se espalham em 1/3 do intervalo do quadro (`bsp/PacedPacketQueue.kt:85-99`). Filas de 1024 slots (vídeo) e 128 (áudio). Atraso acima de 2 quadros ou falta de slot descarta os quadros não-IDR e pede IDR (`bsp/BspMediaPipeline.kt:32-33,89-90,210-214`). O áudio tem prioridade (`bsp/BspSender.kt:119-125`).
- **WifiLock:** `FULL_HIGH_PERF` enquanto houver sessão pronta (`domain/BspManager.kt:227,238,419`).

### 2.8 Anúncio e negociação

**mDNS** [CHAMADO]
- Serviço `_bsp._tcp` via `NsdManager` (`bsp/BspTxt.kt:17`; `bsp/BspDiscovery.kt:50,103`).
- Nome da instância: `"BDSM (<nome>)"`, com até 63 B.
- TXT: `v=2`, `id` (UUID em prefs `bdsm_bsp`), `name`, `vc=h264`, `ac=aac` (só com áudio), `res=LxA@fps`, `auth=link`, `link=8080`, `st=idle|live` (`bsp/BspTxt.kt:41-49`).
- O anúncio é refeito quando `st` muda.
- Falha de registro não é refeita até a próxima mudança (`bsp/BspDiscovery.kt:71-77`).

**Canal de controle** [CHAMADO]
- TCP puro, um JSON por linha, no máximo 8 KiB por linha. Não é WebSocket nem HTTP (`bsp/BspSessionPolicy.kt:6`; `BL:core/bsp_proto.hpp:15`).
- Porta 7070, com recuo para uma porta livre se estiver ocupada; a porta real vai no SRV (`bsp/BspControlServer.kt:167,199-212`).
- Versão 2 fixa, sem fallback (`bsp/BspProtocol.kt:136,171-174`).
- Sequência:
  1. Receptor conecta e envia `HELLO`.
  2. Fonte responde `WELCOME`.
  3. Receptor responde `READY{udpPort}`.
  4. Fonte inicia a mídia, `STOP` se a câmera não estiver fluindo, e `META`.
  5. Depois: `HEARTBEAT`/`HEARTBEAT_ACK` a 1 Hz, `SR` a cada cerca de 1 s, `META`, `START`/`STOP`, `BYE` e `ERROR`.
- Tipos reais: `HELLO`, `WELCOME`, `READY`, `START`, `STOP`, `BYE`, `ERROR`, `HEARTBEAT`, `HEARTBEAT_ACK`, `META` e `SR`. `TALLY` e `FORMAT` são só do BL (`BL:core/bsp_proto.hpp:129-143`).
- Não existem mensagens offer/answer/bitrate. O pedido de keyframe é o **PLI binário via UDP**.

**Retorno UDP** [CHAMADO]
- Porta 7071, com recuo para porta livre; a porta vai em `WELCOME.net.feedbackPort` (`bsp/BspFeedbackReceiver.kt:42,62-63`).
- Formato `'B','F'`, versão 2, tipo, `len u16 LE`: REPORT com 16 B, NACK com 8 B, PLI com 4 B.
- Só aceita datagramas de IP de sessão pronta. Não há autenticação por pacote.

**Portas (resumo)**

| Porta | Uso | Onde |
|---|---|---|
| TCP 7070 (ou efêmera) | Controle BSP | `bsp/BspControlServer.kt:167,206-211`; `BL:core/bsp_proto.hpp:17` |
| UDP 7071 (ou efêmera) | Retorno PLI/REPORT | `bsp/BspFeedbackReceiver.kt:42,62-63` |
| UDP efêmera do receptor | Mídia (destino); a fonte envia de 2 portas efêmeras | `BL:src/bsp_media_worker.cpp:139-142`; `bsp/BspSender.kt:64-65` |
| TCP 8080 (fixa, sem recuo) | Link HTTP/WS (`/api/pair/*`, `/ws/link`) | `net/LinkServer.kt:45,102-108`; `BL:core/util.hpp:10` |
| UDP 5353, 224.0.0.251 | mDNS (`_bdsm._tcp` e `_bsp._tcp`) | `BL:core/mdns.hpp:14-15` |

**Sessões**
- No máximo 2 sessões autenticadas e 4 conexões TCP; acima disso, `ERROR BUSY` (`bsp/BspSessionPolicy.kt:12,15,18`).
- Limites por conexão: 20 mensagens/s e 4 s para autenticar.
- Reconexão do mesmo `clientId` **substitui** a sessão antiga (`REPLACE_SAME_CLIENT`, `bsp/BspSessionPolicy.kt:80-84`).
- Cada sessão tem chave própria.

### 2.9 Relação com o link do celular (LinkModule), pergunta-chave

**Conclusão:** o BSP reaproveita a credencial do link do celular. Não existe pareamento nem token próprio do BSP. Os canais de rede, porém, são independentes.

**Pareamento** (o mesmo do Link)
1. O plugin, ou o app desktop, faz `POST /api/pair/request`.
2. O celular mostra um código de 4 dígitos e uma notificação Permitir/Recusar (`net/LinkModule.kt:117-138`; `net/auth/LinkAuthManager.kt:135`).
3. Na aprovação, o celular gera um token de 32 bytes aleatórios em hex (`LinkAuthManager.kt:160`).
4. O token é entregue **uma vez** em `GET /api/pair/status/{id}` (`net/LinkModule.kt:140-152`).
5. Não há QR nem digitação.

**Armazenamento**
- **Android:** guarda só `sha256(token)` em SharedPreferences `bdsm_link_auth`, chave `clients`, em texto, `MODE_PRIVATE` (`LinkAuthManager.kt:59-65,259-273`). Esse hash é o próprio `Kt`: quem lê as prefs autentica no BSP (o código reconhece isso em `:203-209`).
- **Windows:** `bdsm_link.json` como `dpapi:<base64>` (`BL:core/secret_store.cpp:43,67-71`). Fora do Windows o formato é `plain:` (stub).

**Uso pelo BSP**
- **BDSM:** `BspManager` recebe o mesmo `LinkAuthManager` por injeção (`domain/BspManager.kt:87-90,174-177`).
- **BL:** `BspSession` pede a credencial ao `DeviceManager` do Link (`BL:src/device_manager.cpp:192-226`, por IP do anúncio e, se falhar, por nome). O `clientId` do HELLO é o mesmo `obs-<uuid>` do pareamento HTTP (`BL:src/device_manager.cpp:223`; `BL:src/link_connection.cpp:131`).

**Dependência em tempo de execução**
- Depois de pareado, o BSP **não precisa** do HTTP/WS do Link no ar: `BspManager.start` não consulta o `LinkServer`, e o `LinkAuthManager` carrega os pareamentos das prefs no construtor.
- O pareamento inicial exige o HTTP 8080.

**Revogação**
- Revogar o pareamento no celular derruba as sessões BSP daquele cliente (`domain/BspManager.kt:335-341`).
- Um 401 no WS do Link apaga o token no plugin, mas não derruba uma sessão BSP já de pé (o `Kt` já está em memória). A próxima reconexão dá `NoCredentials`.

**O que continua só no Link (WebSocket `/ws/link?token=`):** tally (`TALLY_UPDATE`), telemetria `LinkState` (bateria, REC, nome NDI, Wi-Fi), alerta de bateria e bateria do dock (`BL:src/link_connection.cpp:258-260,360`). O META do BSP traz a bateria, mas o dock não a usa (`BL:src/bsp_stream_session.cpp:348-350`; `BL:src/bdsm_dock.cpp:405`).

**App desktop Electron (`D:\Projetos\Braga Digital Studio`):** não usa nada do BSP (o grep por `_bsp`, `7070`, `BSP-HELLO` não encontra nada). Mas, como pareia no mesmo `LinkAuthManager`, **também tem `Kt` válido para o BSP**.

### 2.10 Recursos de robustez: estado real

| Recurso | BDSM (emissor) | Evidência |
|---|---|---|
| PLI → IDR | [CHAMADO], no máximo 1 a cada 500 ms. Também há IDR sem limitador quando entra receptor, quando ele retoma e depois de mais de 1 s sem quadros. | `domain/BspManager.kt:248-250`; `bsp/BspMediaPipeline.kt:168-170`; `bsp/BspVideoEncoder.kt:102` |
| Keepalive/timeout | [CHAMADO]: HEARTBEAT de 1 s, queda após 5 s sem mensagem, `TCP_NODELAY` e `SO_KEEPALIVE`. | `bsp/BspControlServer.kt:339-340,566-577`; `bsp/BspSessionPolicy.kt:20-21` |
| Reconexão | [CHAMADO] do jeito de um servidor: a fonte não reconecta; o mesmo `clientId` substitui a sessão. | `bsp/BspControlServer.kt:499-518` |
| SR (NTP↔RTP) | [CHAMADO] em JSON pelo TCP a cada cerca de 1 s. Não há RTCP binário. | `domain/BspManager.kt:389,403,408-411`; `bsp/BspProtocol.kt:299-303` |
| NACK/retransmissão | [STUB]: o parser lê e despacha para `onNack` vazio. **Não há buffer de retransmissão** (o slot é liberado no envio). O WELCOME diz `nack=false`. | `bsp/BspFeedbackReceiver.kt:21-25,100`; `domain/BspManager.kt:205` |
| FEC | [SÓ DOC]: só `fecK=0` no WELCOME; nenhum PT 98 nem paridade. | `domain/BspManager.kt:204`; `.docs/BSP_ESPECIFICACAO.md:159-163` |
| Bitrate adaptativo | [SÓ DOC]: o REPORT só alimenta as estatísticas da tela; nenhum `PARAMETER_KEY_VIDEO_BITRATE`. | `domain/BspManager.kt:243-246,400-402`; spec §7 |
| Estado térmico → teto | [PARCIAL]: só informado no META. | `domain/BspManager.kt:253-255,264` |
| SR_ECHO / RTT pelo UDP | [STUB]: lido e ignorado. O RTT vem do heartbeat TCP. | `bsp/BspFeedbackReceiver.kt:21-25` |
| FORMAT (troca de formato ao vivo) | [NÃO EXISTE] no emissor ("FORMAT" é só código de erro). | `bsp/BspProtocol.kt:16` |
| TALLY via BSP | Ignorado. | `bsp/BspControlServer.kt:622` |
| Troca de rede do celular | [NÃO EXISTE] tratamento explícito: a sessão cai por heartbeat ou E/S. | grep `NetworkCallback` em `core-media`: vazio |
| Re-handshake/troca de chave | [NÃO EXISTE]; cada reconexão gera chaves novas. | `bsp/BspControlServer.kt:480-482` |

### 2.11 Defeitos e riscos no emissor (por leitura do código; nenhum reproduzido)

| # | Severidade | Achado | Evidência |
|---|---|---|---|
| E-1 | alta | **Corrida na `PacedPacketQueue`.** O `beginFrame` guarda `frameFirstRingPos = size`, uma posição relativa à cabeça da fila. Se a `bsp-sender` consumir k pacotes antigos durante o empacotamento do quadro, o `endFrame` grava os horários deslocados em k. Os k primeiros pacotes do quadro ficam com `dueNs=Long.MAX_VALUE` e **travam a cabeça da fila**. A checagem de atraso não detecta isso, e só um overflow destrava. Se o quadro for um IDR, o `dropNonKeyFrames` o preserva e o travamento persiste. **No áudio** (todo pacote conta como "chave" e `maxLagNs` é enorme), o travamento é permanente até parar o BSP. Só acontece com a fila atrasada (Wi-Fi congestionado), e os testes são de thread única. | `bsp/PacedPacketQueue.kt:54-58,73-74,85-99,124-128`; `bsp/BspMediaPipeline.kt:90,249-251` |
| E-2 | média | **META com `battery=-1` derruba a sessão no receptor.** Em caso de exceção, `batteryPercent()` devolve `-1`; o BL aceita só 0..100, invalida a linha inteira e cai em `fail(Protocol)`. Como o META sai antes da primeira mídia, o backoff não zera e vira um ciclo de reconexão a cada 15 s. | `domain/BspManager.kt:258-262`; `BL:core/bsp_proto.cpp:94-95,280` |
| E-3 | média | **fps anunciado ≠ fps real**: WELCOME, TXT e pacing dizem 30, mas a cadência segue a captura (24/30/60). | `domain/BspManager.kt:188`; `cpp/GlesEngine.cpp:644-645` |
| E-4 | média | **Áudio anunciado e nunca enviado** quando o `AudioRecord` não está em 48 kHz/2 canais: WELCOME e TXT continuam dizendo AAC. | `bsp/BspMediaPipeline.kt:129,228-234`; `bsp/BspTxt.kt:45` |
| E-5 | média | **Replay de HELLO derruba o receptor legítimo**: a prova cobre só `nonceR`, não há cache de nonces, e o mesmo `clientId` vira `REPLACE_SAME_CLIENT`, que manda BYE para a sessão legítima. O TCP vai em claro na LAN. | `bsp/BspCrypto.kt:84`; `bsp/BspControlServer.kt:451-457,499-518` |
| E-6 | baixa | O `awaitingKeyFrame` é global: quando entra um segundo receptor ou alguém retoma, a mídia é cortada para **todos** até o próximo IDR. | `bsp/BspMediaPipeline.kt:68,144-148,154-165` |
| E-7 | baixa | Se o limitador de 500 ms recusar o IDR depois de um overflow, o vídeo congela até o IDR natural do GOP (2 s). | `bsp/BspMediaPipeline.kt:168-170,210-214` |
| E-8 | baixa | O retorno UDP não é autenticado: com IP forjado dá para injetar PLI (limitado) e REPORT falso. | `bsp/BspFeedbackReceiver.kt:33-35,96` |
| E-9 | baixa | O encoder H.264 trabalha mesmo sem receptor (gasto de bateria). | `cpp/GlesEngine.cpp:644-645` |

### 2.12 Testes do emissor

- **Testes JVM:** 9 arquivos em `core-media/src/test/.../bsp/` (lista em 2.1).
- **Não rodei** o Gradle localmente. A cópia de trabalho do BDSM tem mudanças em andamento de outra sessão em `core-media`, e compilar ali misturaria as duas coisas.
- **No CI**, no HEAD `d405489` (run `40811537188`), `assembleDebug lintDebug testDebugUnitTest` passou, com `:core-media:testDebugUnitTest FROM-CACHE`. Ou seja, as mesmas entradas já tinham passado antes.

---

## 3. Braga Link: receptor (plugin OBS)

### 3.1 Arquivos ligados à fonte "BDSM (BSP)"

**`core/`** é C++17 puro (sem OBS e sem Qt). Vira a biblioteca `bdsm-core` (`BL:core/CMakeLists.txt`) e é testado por `bdsm-core-tests`.

| Arquivo | Papel | Status |
|---|---|---|
| `bsp_crypto.{hpp,cpp}` | Interface SHA-256/HMAC/HKDF/GCM, `derive_kt`, provas, chaves de sessão, `make_default_crypto` | [CHAMADO] |
| `bsp_crypto_win.cpp` | Backend CNG (`BCrypt*`), ativo só com `_WIN32` | [CHAMADO] no Windows |
| `bsp_crypto_ref.cpp` | Referência portátil (não otimizada, não resistente a canal lateral) | Usado fora do Windows e nos testes cruzados |
| `bsp_proto.{hpp,cpp}` | Parse e montagem do JSON de controle | [CHAMADO]; `build_tally` [NÃO CHAMADO] (`:381-385`) |
| `bsp_session.{hpp,cpp}` | Máquina de estados, heartbeat, backoff | [CHAMADO] |
| `bsp_link.{hpp,cpp}` | Endpoint mDNS, nomes da fonte, plano de criação, indicador | [CHAMADO] |
| `bsp_rtp.{hpp,cpp}` | Parse RTP, extensão de seq, janela anti-replay, `RtpDecryptor` | [CHAMADO] |
| `bsp_depack.{hpp,cpp}` | Depacotadores H.264, HEVC, AAC e Opus | H.264/AAC [CHAMADO]; HEVC/Opus [PARCIAL] (o emissor não gera) |
| `bsp_jitter.{hpp,cpp}` | Reordenação, jitter, atraso adaptativo, `OffsetTracker`, `MediaSync`, `FrameScheduler`, presets | [CHAMADO] |
| `bsp_pipeline.{hpp,cpp}` | `ReceiverPipeline`: demux → decifra → reordena → depacota → playout; política de PLI/REPORT | [CHAMADO] |
| `bsp_feedback.{hpp,cpp}` | Retorno binário | REPORT/PLI [CHAMADO]; NACK/SR_ECHO [NÃO CHAMADO] (só testes) |

**`src/`** depende de OBS, Qt e FFmpeg.

| Arquivo | Papel | Status |
|---|---|---|
| `plugin-main.cpp:97-111` | `obs_module_load` cria o `BspManager` e registra a fonte | [CHAMADO] |
| `bsp_source.{hpp,cpp}` | `obs_source_info` `bdsm_bsp_source` (`ASYNC_VIDEO\|AUDIO\|DO_NOT_DUPLICATE`), propriedades, saída para o OBS | [CHAMADO] |
| `bsp_manager.{hpp,cpp}` | Cria as sessões e liga ao `DeviceManager` (credenciais) | [CHAMADO] |
| `bsp_stream_session.{hpp,cpp}` | Controle por `QTcpSocket` na thread da UI; executa a máquina de estados; configura o worker | [CHAMADO] |
| `bsp_media_worker.{hpp,cpp}` | `QThread` com `QUdpSocket`, pipeline, decodificadores, envio de PLI/REPORT | [CHAMADO] |
| `bsp_decoder.{hpp,cpp}` | FFmpeg (libavcodec/libavutil/libswscale) com delay-load | [CHAMADO] |
| `bsp_browser.{hpp,cpp}` | Navegador mDNS `_bsp._tcp.local` (consulta a cada 5 s, cache de 45 s) | [CHAMADO] |
| `obs_bsp_integration.{hpp,cpp}`, `bdsm_dock.cpp:793-815` | Botão "Adicionar fonte BSP" do dock | [CHAMADO] |

### 3.2 Registro e cadeia de chamada

- **Registro:** `obs_module_load` → `register_bsp_source()` → `obs_register_source` (`BL:src/plugin-main.cpp:103-106`; `BL:src/bsp_source.cpp:307-321`). `obs_module_load` sempre devolve `true`.
- **Propriedades** (`BL:src/bsp_source.cpp:263-301`):
  - `device`: lista de celulares achados por mDNS;
  - `manual`: `IP` ou `IP:porta`, com porta padrão 7070;
  - `latency`: 0/1/2, padrão 1;
  - botão `reconnect` e texto `status`;
  - `last_host`, gravado pelo dock e sem campo na tela.

  Não há campo de token.
- **Cadeia de chamada:**
  1. `create()` → `create_session_on_ui` → `BspManager::createSession` → `BspSession::start` → `ConnectTcp` (`BL:src/bsp_source.cpp:205-214`; `BL:src/bsp_manager.cpp:46-54`).
  2. `openTcp` busca a credencial, sobe o worker UDP e chama `connectToHost`.
  3. Na sequência: `SendHello` → WELCOME → `worker_->configure` → `SendReady` (`BL:src/bsp_stream_session.cpp:149-157`).
- **Ordem de procura do celular:** endereço manual, depois mDNS pelo nome, depois `last_host:7070`.

### 3.3 Recepção, decifra, depacotamento e decodificação

- **UDP:** `QUdpSocket` numa `QThread` de alta prioridade, com bind em `AnyIPv4:0`, `SO_RCVBUF` de 4 MiB, laço `waitForReadyRead` de até 20 ms e no máximo 512 datagramas por volta (`BL:src/bsp_media_worker.cpp:39,139-142,203-226`). Winsock puro só aparece na ferramenta de teste.
- **Demux:** RTCP pelo PT 192..223 e depois pelo SSRC do WELCOME (`BL:core/bsp_pipeline.cpp:100-110`). Com AEAD, o RTCP em claro é ignorado e só vale o SR do canal de controle (`:80-91`).
- **AEAD:** mesmo esquema do emissor (HKDF de 20 B, nonce `salt32‖ssrc‖extseq`, AAD de 12 B, tag de 16 B) (`BL:core/bsp_crypto.cpp:98-127`). Escolha do backend em runtime: CNG no Windows, referência nos demais (`BL:core/bsp_crypto.cpp:129-134`).
- **Anti-replay:** janela de 1024 índices por SSRC, que só avança depois da tag conferida (`BL:core/bsp_rtp.cpp:165-221`).
- **Política de AEAD e prova:** o receptor sempre pede `aead=true`. Se a fonte responder `false`, aceita com um aviso (`BL:src/bsp_stream_session.cpp:270,384-386`). A prova mútua do WELCOME é conferida quando vem (`:374-383`).
- **H.264:** NAL único (1..23), STAP-A (24) e FU-A (28). O AU fecha pelo marker ou pela mudança de timestamp. SPS/PPS do WELCOME são injetados antes de um IDR que não os traga. Saída em Annex-B (`BL:core/bsp_depack.cpp:292-302,345-349,370-416,471-472`).
- **Perda:** um buraco de seq marca o AU como corrompido, que é descartado. Os quadros P são ignorados até o próximo IDR, e o pipeline pede PLI (`BL:core/bsp_depack.cpp:272-307,331-363`; `BL:core/bsp_pipeline.cpp:199-200`).
- **AAC:** RFC 3640 AAC-hbr com vários AUs por pacote. AU fragmentado é descartado. **Não há PLC**: `take_lost()` não tem chamador.
- **HEVC e Opus:** os depacotadores existem (`BL:core/bsp_depack.cpp:417-469,577-633`) e o decodificador abre `AV_CODEC_ID_HEVC`, mas o emissor só gera H.264/AAC. Ficam [PARCIAL], exercitados só por testes unitários.
- **Decodificação:**
  - Só software: `AV_CODEC_FLAG_LOW_DELAY`, `FLAG2_FAST`, 2 threads por fatia. Não há `hwaccel` (`BL:src/bsp_decoder.cpp:133-138`).
  - Saída I420, NV12 ou I444; os demais formatos passam por `swscale` para I420. Matriz BT.709/601 conforme o quadro (`BL:src/bsp_decoder.cpp:174-227`).
  - O AU é decodificado **depois** do playout, na mesma thread, então o tempo de decodificação soma à latência (`BL:src/bsp_media_worker.cpp:243-273`).
- **Entrega ao OBS:**
  - Vídeo: `obs_source_output_video2` com `timestamp = os_gettime_ns()` na saída, ignorando o PTS (`BL:src/bsp_source.cpp:56,65`).
  - Áudio: `obs_source_output_audio` em float planar, numa linha do tempo contínua própria, reancorada se derivar mais de 100 ms (`:106-113`).
- **Orientação, `net.mtu`, `fecK` e `nack` do WELCOME:** lidos e **ignorados**. O receptor não gira a imagem.

### 3.4 Jitter buffer (como está hoje)

- **Reordenação:**
  - `ReorderBuffer` por SSRC, com janela de 64 pacotes (`BL:core/bsp_pipeline.cpp:57-58`).
  - Espera por um buraco: `clamp(atraso/2, 15 ms, 60 ms)`, ou até o intervalo pendente chegar a 64 pacotes. O que chega depois é contado como atrasado e descartado. Um salto de seq acima de 3000 reinicia o buffer (`BL:core/bsp_jitter.cpp:34,60-76`; `BL:core/bsp_pipeline.cpp:171-175`).
- **Jitter:** RFC 3550 §6.4.1 (ganho 1/16). No vídeo conta um ponto por quadro; no áudio, por pacote. Vale o maior dos dois (`BL:core/bsp_jitter.cpp:111-122`; `BL:core/bsp_pipeline.cpp:147-151,224`).
- **Atraso adaptativo** (não é fixo):
  - `alvo = clamp(max(mínimo_do_preset, 2·jitter + 5 ms), 40, 250)`.
  - Sobe na hora e desce no máximo 10 ms/s.
  - `atraso = max(alvo, latencyMs do WELCOME)` (`BL:core/bsp_jitter.hpp:87-110`; `BL:core/bsp_jitter.cpp:137-155`).
- **Instante de playout:**
  - Fórmula: `tempo_de_mídia + menor trânsito observado (mínimo em janelas de 1 s × 10) + atraso`.
  - Sem referência, ou com o valor mais de 1 s à frente, usa `chegada + atraso`.
  - O `FrameScheduler` não deixa o instante recuar e força a saída com mais de 120 itens (vídeo) ou 400 (áudio) (`BL:core/bsp_jitter.cpp:200-219,251-259`; `BL:core/bsp_jitter.hpp:182-196`).

### 3.5 Sincronia A/V

- **No pipeline [CHAMADO]:** o `MediaSync` funciona em dois modos (`BL:core/bsp_jitter.hpp:155-176`; `BL:core/bsp_jitter.cpp:227-259`; `BL:src/bsp_stream_session.cpp:336-339`).
  - Quando vídeo **e** áudio já receberam SR (vindo em JSON pelo TCP), os dois usam o relógio do celular e **um único offset**, ou seja, ficam alinhados pelo instante de captura.
  - Sem SR, cada fluxo tem o próprio offset, alinhado pela chegada.
- **Na entrega ao OBS [PARCIAL]:** não há relógio comum. O vídeo recebe `os_gettime_ns()` e o áudio, a linha do tempo própria. Não há `obs_source_set_async_unbuffered` nem medição de A/V. O próprio README admite que nada foi medido (`BL:README.md:397`).

### 3.6 Presets de latência 40/80/150 ms

- **Existem exatamente três:**
  - definição: `enum LatencyPreset { Low=0, Balanced=1, Stable=2 }` com mínimos de 40/80/150 ms (`BL:core/bsp_jitter.hpp:67-69`; `BL:core/bsp_jitter.cpp:89-109`);
  - escolha: propriedade `latency` da fonte (`BL:src/bsp_source.cpp:290-295`), padrão 1, valores fora da faixa viram 1 (`:141-143`);
  - rótulos: "Baixa latência (mínimo 40 ms)", "Equilibrado (80 ms)" e "Estável (150 ms)";
  - o dock não tem esse controle.
- **O que o preset muda:** só o **mínimo** do `AdaptiveDelay` e, por consequência, a espera de reordenação. Janela de 64, filas 120/400 e NACK (sempre `false`) não mudam. O HELLO não leva latência (`BL:core/bsp_jitter.cpp:130-135`; `BL:core/bsp_pipeline.hpp:73`).
- **Troca ao vivo** [CHAMADO]: `update()` → `applyConfig` → `worker_->setPreset` (`BL:src/bsp_stream_session.cpp:79-80`).
- **Na prática, "Baixa latência" vale 80 ms.** O `latencyMs` do WELCOME é piso (`BL:core/bsp_jitter.hpp:98`), e o BDSM manda `LATENCY_MS = 80` (`domain/BspManager.kt:94,203`). O teste do projeto confirma: `AdaptiveDelay(Low, 80).delay_ms() == 80` (`BL:tests/test_bsp_jitter.cpp:191-196`).

### 3.7 Retorno ao emissor

- **PLI** [CHAMADO]:
  - Limites: no máximo 1 a cada 500 ms, e não é enviado se o próximo IDR agendado estiver a menos de 300 ms (`BL:core/bsp_pipeline.hpp:22-25`; `BL:core/bsp_pipeline.cpp:254-272`).
  - Tolerância no início: 300 ms sem IDR antes de pedir um.
  - Envio pelo mesmo socket UDP, para `WELCOME.net.feedbackPort` (`BL:src/bsp_media_worker.cpp:277-282`).
  - **Tem efeito real no emissor** (IDR).
- **REPORT a cada 250 ms** [CHAMADO]: perda de V/A, jitter, buffer e kbps. `delay_grad_us` vai sempre 0 ("Fase 2") (`BL:core/bsp_pipeline.cpp:274-292`). O emissor só usa o REPORT para estatística.
- **NACK:** builder existe, só os testes o chamam, e o HELLO diz `nack=false` (`BL:core/bsp_feedback.cpp:47-54`; `BL:src/bsp_stream_session.cpp:268`). [NÃO CHAMADO]
- **FEC:** [NÃO EXISTE].
- **RTT:** medido pelo HEARTBEAT/ACK, suavizado com peso 1/8, mostrado no status e no dock; não é enviado ao celular (`BL:core/bsp_session.cpp:233-269`).

### 3.8 Reconexão e estados

- **Estados:** `Idle`, `Discovering`, `Connecting`, `Authenticating`, `Ready`, `Receiving`, `NoSignal` e `Reconnecting`. O tick é de 250 ms (`BL:core/bsp_session.hpp:18-27`).
- **Timeouts** (`BL:core/bsp_session.hpp:68-74`):
  - TCP: 5 s;
  - WELCOME: 4 s;
  - primeira mídia: 5 s;
  - 2 s sem quadros: `NoSignal`;
  - 8 s de silêncio sem STOP da fonte: reconexão;
  - 5 s sem `HEARTBEAT_ACK`: queda.
- **Backoff:** 1, 2, 4 e 8 s, depois 15 s fixos. AUTH, NoCredentials, VERSION e CODEC vão direto a 15 s. O backoff zera quando a mídia volta, e o botão "Reconectar agora" também o zera (`BL:core/bsp_session.hpp:78`; `BL:core/bsp_session.cpp:157-190`).
- **O que muda na reconexão:** a thread e a porta UDP continuam; o pipeline e os decodificadores são recriados; o HELLO sai com nonce novo, logo chave nova (`BL:src/bsp_stream_session.cpp:160-163,205-214`).
- **Indicação na UI:**
  - No dock, o estado BSP é só um item desabilitado no menu do cartão do celular, remontado quando o menu abre (`BL:src/bdsm_dock.cpp:275,296-299,480-498`).
  - O estado detalhado fica no texto `status` das propriedades, sem atualização ao vivo.

### 3.9 Defeitos e riscos no receptor

| # | Severidade | Achado | Evidência |
|---|---|---|---|
| R-1 | alta | **Crash do OBS com FFmpeg de outra versão principal.** As 3 DLLs são delay-load, e o `ffmpeg_available()` usa `LoadLibraryExW`. Mas `VideoDecoder::open` e `AudioDecoder::open` chamam `close()` **antes** do teste, e `release()` chama `av_frame_free`, `av_packet_free` e `avcodec_free_context` sempre, mesmo com ponteiro nulo. O worker cria e destrói os decodificadores em `Run` (antes do WELCOME e ao parar). Não há `__pfnDliFailureHook2`. Num OBS sem `avcodec-62`/`avutil-60`, a exceção de delay-load (`0xC06D007E`) deve derrubar o OBS ao parar ou remover uma fonte BSP. No OBS 32.2 e no 33.0.3 local, as DLLs existem. Conferido por mim no código. | `BL:src/bsp_decoder.cpp:86-97,105,113-116,247-253,267-270`; `BL:src/bsp_media_worker.cpp:101-102,115-116,152,164-165` |
| R-2 | média | **O último quadro fica congelado.** `on_no_signal()`, que limpa a fonte, só roda quando a transição para `NoSignal`/`Reconnecting` acontece dentro de `onTick`. TCP fechado, BYE, ERROR e "Reconectar agora" mudam o estado fora do tick. | `BL:src/bsp_stream_session.cpp:84,100,222-232,308-313,326-327,463-464`; `BL:src/bsp_source.cpp:116-122` |
| R-3 | média | **Pausa velha depois da reconexão.** `fail`, `on_reconnect_due` e `begin_connect` não zeram `paused_`, e o BDSM não manda START no READY. Se a sessão anterior terminou pausada, a nova fica "Pausado" e a reconexão por silêncio é desativada. | `BL:core/bsp_session.cpp:103,124,157-170,192-197,222-224`; `domain/BspManager.kt:228,275-281` |
| R-4 | média | **O preset de 40 ms não tem efeito** com o BDSM atual (vale 80 ms). | 3.6 |
| R-5 | média | **Os nomes divergem.** O BDSM anuncia `BDSM (<nome NDI>)` (fallback `Build.MODEL`). O dock grava `device = BDSM (<LinkState.deviceName>)` (`DEVICE_NAME` ou fabricante+modelo). O `findByName` não casa e a sessão cai em `last_host:7070`, que falha se o BDSM tiver saído da porta 7070. Quando o IP muda, a busca da credencial por nome também falha. O sufixo `(2)` do NSD em caso de conflito quebra o `normalize_device_name`. | `domain/MediaGraph.kt:1321`; `BDSM:core/.../domain/NdiNaming.kt:28`; `net/sharing/DeviceNames.kt:14-17`; `BL:src/bsp_stream_session.cpp:115-133,195`; `BL:src/device_manager.cpp:195-215`; `BL:core/bsp_link.cpp:137-138` |
| R-6 | média | **Duas fontes BSP do mesmo celular no mesmo OBS se derrubam** (mesmo `clientId`, `REPLACE_SAME_CLIENT`). `DO_NOT_DUPLICATE` só reduz o risco. | `BL:src/device_manager.cpp:223`; `bsp/BspSessionPolicy.kt:80-84` |
| R-7 | baixa | O log diz "compilado sem FFmpeg" também quando só faltam as DLLs. | `BL:src/plugin-main.cpp:106`; `BL:src/bsp_stream_session.cpp:366` |
| R-8 | baixa | Não há PLC de áudio; `VideoDecoder::flush` por timeout não tem chamador. | `BL:core/bsp_depack.hpp:136`; `BL:core/bsp_depack.cpp:320-325` |

### 3.10 Build Windows (MSVC, CMake, Actions, `Build-Windows.ps1`, `buildspec.json`)

**Versões fixadas** (`BL:buildspec.json`):
- obs-studio **32.2.2** (fonte; libobs e obs-frontend-api são compilados no configure);
- obs-deps **2026-07-15** (FFmpeg n8.1.2: `avcodec-62`, `avutil-60`, `swscale-9`);
- Qt6 **2026-07-15** (6.11.1, segundo `BL:README.md:66`; o log do CI não imprime a versão);
- nome `bdsm-link`, versão 1.0.0.

**Toolchain:**
- Runner `windows-2022`, fixado de propósito, porque o `windows-latest` traz o VS 2026 (`BL:.github/workflows/build.yml:38-40`).
- Gerador "Visual Studio 17 2022", SDK `10.0.22621` (`BL:CMakePresets.json:28-29`).
- Compilador no CI: MSVC 19.44.35229.
- C++17, `/W3 /utf-8 /permissive- /Zc:__cplusplus /Zc:preprocessor`; fora de Debug, `/GL /LTCG` (`BL:cmake/windows/compilerconfig.cmake:22-63`). Não há `NOMINMAX` global.

**Dependências:**
- Qt: Core, Widgets e Network. O Qt WebSockets **não** é usado (o WS é feito à mão em `core/ws_codec`).
- FFmpeg: `find_library` no prefixo do obs-deps, com `/DELAYLOAD` nas 3 DLLs (`BL:CMakeLists.txt:87-114`).
- `crypt32` e `bcrypt`: só no WIN32 (`BL:core/CMakeLists.txt:47-49`).
- **Não liga NDI.** O DistroAV é detectado em runtime.
- O plugin **não empacota DLLs do Qt**. O antigo `msvc_compat.h` e o empacotamento de Qt6WebSockets foram removidos em `7824a37`.

**Fontes compiladas:**
- Plugin: 15 `.cpp` de `src/`.
- `bdsm-core`: 20 `.cpp` de `core/`.
- `bdsm-core-tests`: 13 `.cpp`, compilado também no build completo (`BDSM_BUILD_TESTS=ON`).
- Todos os arquivos versionados estão no CMake; só `tools/bsp_core_client.cpp` fica de fora, de propósito.

**Estado do CI** (`gh run list -R MauroBragaFilho/Braga_Link`; repositório privado):

| Run | Commit | Resultado |
|---|---|---|
| `39049439357` | `77a1254` (adiciona o BSP) | **sucesso**: 0 warnings, 0 erros, CTest 100% |
| `40809421457`, `40811544579` | `beabfd8`, `415fb76` (HEAD) | **falha só no passo "Artefato - ZIP"**: *Artifact storage quota has been hit*. Compilar, dumpbin, CTest, ZIP, Inno Setup e o teste de fumaça do instalador passaram. |

Log do run `40811544579`:
- `-- BSP: FFmpeg encontrado: .../obs-deps-2026-07-15-x64/...`
- `bdsm-link.vcxproj -> ...\bdsm-link.dll`
- `Build succeeded. 0 Warning(s) 0 Error(s)`
- `100% tests passed`

Dependências pelo dumpbin:
- diretas: `obs.dll`, `obs-frontend-api.dll`, `Qt6Core/Widgets/Network/Gui.dll`, `CRYPT32.dll`, `bcrypt.dll` e o runtime MSVC (`MSVCP140`, `VCRUNTIME140(_1)`);
- delay-load: `avcodec-62.dll`, `avutil-60.dll`, `swscale-9.dll`.

Não há release nem tag. Os artefatos do run com BSP foram apagados (a API de artefatos devolve 0), então **não existe hoje uma DLL com BSP disponível para baixar**.

**O que pode falhar na primeira compilação local** (o CI já passa, então os riscos são de ambiente):
- **Windows SDK:** o preset exige `10.0.22621`, mas nesta máquina só há `10.0.26100.0`. O configure local deve falhar até instalar esse SDK ou ajustar o preset.
- **PowerShell 7.2+:** está ausente. O `Build-Windows.ps1` exige pwsh 7.2+ e `$env:CI` (`BL:.github/scripts/Build-Windows.ps1:16-27`) e sai com código 2.
- **Inno Setup:** ausente. O VS Build Tools 2022 17.14 (MSVC 14.44) está instalado e bate com o CI.
- **`/WX` no preset local:** o preset `windows-x64` não desliga `CMAKE_COMPILE_WARNING_AS_ERROR`, então compila com `/WX` (o de CI usa `false`). Como o CI tem 0 warnings, o risco é baixo.
- **Primeiro configure demorado:** baixa e compila o OBS 32.2.2 (`obs-frontend-api` em Debug e Release).
- **Pontos frágeis do script:** `${ProductName}` indefinido no log; o configure usa o preset `windows-ci-x64` e o build usa `windows-x64` (funciona porque compartilham `build_x64`); `Package-Windows.ps1` não é chamado por ninguém.
- **Cliente e2e no MSVC:** `tools/bsp_core_client.cpp` **não compila no MSVC sem `NOMINMAX`**. Ele inclui `winsock2.h` (`:17-18`) antes de `bsp_jitter.hpp`/`util.hpp`, que usam `std::max`/`std::min` (`BL:core/bsp_jitter.hpp:98,184`; `BL:core/util.hpp:21`). Isso não afeta o plugin: as 3 TUs do plugin que incluem `windows.h` definem `NOMINMAX` antes.

**Carregamento no OBS 32 / 33:**
- O OBS desta máquina é o **33.0.3**, com Qt 6.11.1 e as mesmas DLLs do FFmpeg (`avcodec-62`, `avutil-60`, `swscale-9`). O DistroAV 6.2.0 com NDI 6.3.2 está carregado.
- Uma DLL compilada contra o 32.2.2 carregou no 33.0.3. Era a versão pré-BSP, com "plugin carregado" e "dock registrado" no log.
- **Num OBS 32.0 ou 32.1 com Qt ou FFmpeg mais antigos, não foi verificado.** O Qt mais novo pode faltar símbolos; um FFmpeg de outra versão principal cai no risco R-1.
- Layout de instalação: `%ProgramData%\obs-studio\plugins\bdsm-link\bin\64bit\bdsm-link.dll` + `data\locale\*.ini` (`BL:cmake/windows/helpers.cmake:25,78`; `BL:installer/bdsm-link.iss:33`).
- **Há uma segunda cópia idêntica em `%APPDATA%\obs-studio\plugins\bdsm-link`.** Uma instalação nova precisa substituir as duas, ou o OBS pode continuar carregando a antiga.
- O runtime do MSVC vem do VC++ Redistributable do sistema (14.51 aqui). Num PC com redist mais antigo que 14.40, um binário do 14.44 pode falhar.

### 3.11 Testes do receptor

Ver a seção 6 (todos rodados de verdade). Pontos de cobertura:
- **`core/`:** 168 testes cobrindo cripto (vetores NIST/RFC e **vetor cruzado com o app Android**, `bsp_crypto_cross_vector_with_the_android_app`), JSON de controle, RTP/anti-replay, depacotadores, jitter, pipeline com capturas reais (`BL:tests/data/*.bin`), máquina de estados, retorno e fuzz.
- **`src/`:** não tem teste nenhum. A camada OBS/Qt/FFmpeg só foi compilada (CI); nunca foi executada.
- **e2e:** cliente só com `core/` contra `scripts-python/bsp_source_sim.py`. **Não envolve o emissor Kotlin real nem o OBS.**

---

## 4. Compatibilidade emissor ↔ receptor

| Item | Situação |
|---|---|
| Serviço mDNS `_bsp._tcp` | Bate (`bsp/BspTxt.kt:17` ↔ `BL:core/bsp_link.hpp:21`). O BL lê `link` do TXT; `v`, `auth`, `id`, `res`, `vc` e `ac` são lidos e ignorados. |
| Porta 7070, linha JSON de 8 KiB, versão 2 | Bate. |
| HELLO | Campos batem. O BL anuncia `hevc` e `opus`, e `nack`/`fec=false`; o BDSM responde h264/aac. Sem `aac` nas caps, o BDSM admite só vídeo. |
| WELCOME | Compatível (mtu de 200 a 1452, sps/pps opcionais). `orientation`, `mtu`, `fecK` e `nack` são ignorados no BL. |
| `Kt`, provas, HKDF, nonce, AAD, tag | Idênticos; há teste de vetor cruzado. |
| Retorno `'B','F'` v2 (REPORT 16 B, PLI 4 B) | Bate. |
| SR (JSON `ntpSec`/`ntpFrac`) | Bate e é aplicado. |
| HEARTBEAT/ACK | Bate (os dois respondem). |
| **META.battery** | **Incompatível nas bordas**: `-1` derruba a sessão (E-2). |
| FORMAT | O BL aplica; o BDSM nunca envia. |
| START/STOP do receptor | O BDSM trata; o BL nunca envia. |
| TALLY via BSP | Nenhum dos dois usa (o tally vai pelo `/ws/link`). |
| `latencyMs` | O BDSM manda 80 fixo, o que anula o preset Low do BL. |

---

## 5. Mapeamento do NDI (para remoção futura)

### 5.1 BDSM

**Não há módulo Gradle próprio do NDI.** O NDI está espalhado em `core-media` (C++ + jniLibs + Kotlin), `core`, `core-network`, `feature-settings`, `feature-preview`, `feature-home`, `common` e `app`. Não há flag de build nem feature flag: só a preferência `ndi_enabled` e a propriedade Gradle `bdsm.abis`, que filtra ABIs para todo o nativo.

**Nativo**

| Item | Detalhe | Evidência |
|---|---|---|
| `libbdsm-media.so` | **Uma única** biblioteca com `GlesEngine.cpp` (usado também pelo BSP e pelo REC), `NdiEngine.cpp` (184 l., NDI Send) e `NdiNetwork.cpp` (307 l., Find/Recv). Liga contra `libndi.so` importado (`NEEDED libndi.so` no `.so` gerado). | `cpp/CMakeLists.txt:8-11,15-21,48-50` |
| NDI 6 SDK | 17 headers em `cpp/ndi/Include/`. `Processing.NDI.DynamicLoad.h` entra por `Processing.NDI.Lib.h:166`, mas nenhuma função `NDIlib_v*_load` é usada; não há `dlopen`. | `cpp/ndi/Include/` |
| `libndi.so` | 4 ABIs versionadas no Git, 43 MB no total (x86_64 27,7 MB). Por padrão vão `arm64-v8a` e `armeabi-v7a`; o CI usa só arm64. Os `.txt` de licença do NDI não entram no APK. | `BDSM:core-media/src/main/jniLibs/*/`; `BDSM:app/build.gradle.kts:75-80,96-98`; `BDSM:core-media/build.gradle.kts:14-21,32-34` |
| Carga | `NdiManager` faz `loadLibrary("ndi")` e `("bdsm-media")` dentro de `catch (e: Exception)`, **que não pega `UnsatisfiedLinkError`**. `NativeRenderer` faz `loadLibrary("bdsm-media")` **sem try**. `NdiNative` usa `catch (Throwable)`. **Apagar o `libndi.so` sem tirar o NDI do CMake derruba o app já na Home** (falha a injeção do `MediaGraph`). | `domain/NdiManager.kt:104-116`; `BDSM:core-media/.../graphics/NativeRenderer.kt:38-40`; `ndi/NdiNative.kt:11-18` |
| JNI do NDI no renderer | Slot `ndiSurface`/`ndiHasReceivers` no `GlesEngine`; `nativeSetNdiSurface` (`GlesEngine.cpp:967-972`); `nativeSetNdiFrameRate` fica em `NdiEngine.cpp:179-184`. Tirar o `NdiEngine.cpp` do CMake sem limpar o `NativeRenderer` causa `UnsatisfiedLinkError`. | `cpp/GlesEngine.cpp:648-651`; `cpp/GlesEngine.h:100-102,133-134` |

**Kotlin: lógica** (cerca de 3.500 linhas somando o NDI de Kotlin e C++)
- `domain/NdiManager.kt` (352 l.): sender [CHAMADO]. Cadeia: `NdiScreen` → `NdiSetupViewModel.setNdiEnabled` → coletor `ndiSettings` (`domain/MediaGraph.kt:1291-1313`) → `startNdiLocked` (`:779-843`) → `initNDI`.
- `ndi/NdiDiscovery.kt`, `NdiReceiver.kt`, `NdiSource.kt`, `NdiProbe.kt`, `NdiNative.kt`: Find/Recv do radar e do preview [CHAMADO].
- `BDSM:core/.../domain/NdiNaming.kt`: **usado fora do NDI** (nome do aparelho na Home e em Ajustes, e `MACHINE_NAME` da instância BSP). Precisa ser renomeado ou movido, não apagado (`HomeViewModel.kt:37`; `SettingsViewModel.kt:164`; `domain/BspManager.kt:313`).
- `domain/StreamOutput.kt`: interface comum `[ndiManager, bspManager]` (`domain/MediaGraph.kt:105`).
- Preferências `ndi_enabled`, `ndi_name`, `ndi_audio_enabled` e `ndi_resolution` (`BDSM:core/.../data/SettingsRepositoryImpl.kt:67-70,108-114`).

**UI**
- Módulo `NdiModule` na **barra inferior e no cartão da Home** (`fs/SettingsModules.kt:43-51`). Rotas `ndi_setup`, `NDI_ADVANCED` e `ndi_preview` (`BDSM:common/.../module/BdsmModule.kt:146-148`).
- Telas: `fs/NdiScreen.kt`, `NdiSetupScreen.kt`, `NdiNetworkScreen.kt`, **`NdiRadar.kt` (Radar NDI)**, `NdiPreviewScreen.kt` e seus ViewModels e `NdiNetworkLogic.kt`.
- HUD do Monitor: chip "NDI" e toggle (`BDSM:feature-preview/.../HudInfoStrip.kt:209`; `PreviewViewModel.kt:529-534`).
- Painel web do Link mostra o nome NDI (`net/LinkDashboard.kt:409`).
- **O BSP não tem nada disso.** Está escondido em Ajustes > Módulos (`placement MORE`, `fs/SettingsModules.kt:86-87`), "enquanto o receptor do OBS não existe", premissa que já não vale.

**Outros pontos**
- **Strings:** 136 strings NDI (app 3, `strings.xml` 56, `strings_ndi_network.xml` 45, `strings_v3.xml` 32). Não há traduções.
- **Manifesto:** `CHANGE_WIFI_MULTICAST_STATE` no app e no `core-media`. Só o NDI usa `MulticastLock`; o BSP e o Link usam NSD. O efeito na descoberta Sony (SSDP) não foi testado.
- **ProGuard:** `-keep NdiManager` em `BDSM:app/proguard-rules.pro:20` e `BDSM:core-media/consumer-rules.pro:7`.
- **Licenças:** entrada "NDI SDK" em `fs/OpenSourceLicenses.kt:154-157` (+ teste).
- **Testes:** `NdiSourceTest`, `NdiNamingTest`, `NdiNetworkLogicTest`.
- **Docs:** `.docs/PLANO_NDI_RADAR.md`.

**Acoplamentos com o BSP a desfazer antes de apagar o NDI**
1. **O nome da fonte BSP vem do NDI**: `combine(bspSettings, ndiSettings.map { normalizedNdiName(it.cameraName) })` (`domain/MediaGraph.kt:1318-1322`; `fs/BspViewModel.kt:59-62`). A única tela que renomeia é a do NDI Avançado (`fs/NdiSetupViewModel.kt:183`). `BspSettings.cameraName`/`setBspCameraName` existem e estão [NÃO CHAMADO].
2. `libbdsm-media.so` precisa continuar existindo, só com o `GlesEngine`, porque o BSP depende do slot EGL.
3. **Telemetria:** `linkTelemetry.setNdi(...)` publica `ndiStreamName` no `LinkState` (`domain/MediaGraph.kt:837,849`; `net/LinkState.kt:20-21`). É disso que o **tally automático** e o estado "Disponível" do dock dependem (5.2). Nada publica o nome da fonte BSP.
4. Áudio, sessão e telemetria:
   - **áudio:** o PCM vai ao NDI condicionado ao "Mudo" do NDI e ao BSP sem condição (`domain/MediaGraph.kt:240-247,1161-1162`);
   - **sessão:** `SessionConsumers.from(rec, ndi, bsp)` (`domain/CaptureSessionPolicy.kt:33`) e `stopAllOutputs` (`domain/MediaGraph.kt:230-234`);
   - **telemetria de fps:** o coletor `telemetryFps` configura o NDI mesmo desligado (`domain/MediaGraph.kt:1191-1196,1208`).

### 5.2 Braga Link

O plugin **não liga o SDK NDI**. Depende do **DistroAV** só em runtime: tipo de fonte `ndi_source` e chave `ndi_source_name` (`BL:src/obs_scene_graph.hpp:15-16`), detectado por `obs_enum_source_types` (`BL:src/obs_ndi_integration.cpp:80-88`). O dumpbin do CI não mostra DLL NDI.

| Item | Status | Evidência |
|---|---|---|
| `core/ndi_link.{hpp,cpp}` (145 l.) | [CHAMADO]. **O BSP usa `friendly_source_name` e `unique_source_name` daqui**, que precisam ir para um arquivo neutro. | `BL:core/bsp_link.cpp:7,158-162,199` |
| `src/obs_ndi_integration.{hpp,cpp}` | [CHAMADO]: o dock cria `ndi_source` com `ndi_source_name = "BDSM (<ndiStreamName>)"` e **grava o mapeamento de tally de forma incondicional**. | `BL:src/bdsm_dock.cpp:839,851` |
| `src/obs_scene_graph.*` | `ndi_name_of` para o tally; `list_ndi_sources()` [NÃO CHAMADO]. | `BL:src/obs_scene_graph.cpp:145-152` |
| `core/tally.cpp` | Casamento automático só por nome NDI (20 menções). | `BL:core/tally.cpp:115-130,163-173` |
| `core/link_state.*` | Lê `ndiStreamName` do JSON do `/ws/link`; `ndi_source_name()` só em testes. | `BL:core/link_state.cpp:54-59,85-87` |
| `src/bdsm_dock.cpp` (63 menções) | O cartão só fica "Disponível" com o NDI ligado. Com o BSP ativo e o NDI desligado, mostra "NDI desligado" em âmbar. O botão principal é "Adicionar ao OBS (NDI via DistroAV)", e há link para instalar o DistroAV. | `BL:src/bdsm_dock.cpp:40,353,360-366,443-466` |
| Testes | `tests/test_ndi_link.cpp` mais os testes de tally por NDI (`tally_ndi_off_never_matches` etc.). | `BL:tests/CMakeLists.txt:2` |
| Instalador | Trata DistroAV/NDI como pré-requisito de vídeo (33 menções); só avisa, não bloqueia. | `BL:installer/bdsm-link.iss:72-73,157-181,215-219` |
| Locale | 17 chaves NDI/DistroAV em cada idioma (pt-BR e en-US). | `BL:data/locale/pt-BR.ini` |
| Notas de release no CI | Citam NDI e DistroAV. | `BL:.github/workflows/build.yml:220` |
| `scripts-python/` (legado) | Reimplementam o tally por `ndi_source`. | `BL:scripts-python/bdsm_link_obs.py:38-39,146-152` |

**Remover o NDI afeta o tally? Sim, o automático.**
- **Caminho:** evento do frontend do OBS → `TallyController::requestRecompute` (debounce de 30 ms e varredura a cada 1 s) → `compute_tally(ObsSceneGraph, tallyTargets)` → `matches()` → `DeviceManager::applyTally` → `LinkConnection::setTally` → `TALLY_UPDATE` pelo `/ws/link` → `LinkModule.kt` → `LinkTelemetry.setTally` (`BL:src/tally_controller.cpp:18-38,80-86`; `BL:core/tally.cpp:165-168`).
- **Sem `ndiStreamName`:** todo celular sem mapeamento manual fica sem tally.
- **Fontes BSP hoje:**
  - só participam por **mapeamento manual**;
  - o botão "Adicionar fonte BSP" grava o mapeamento sozinho, mas só se o celular ainda não tiver um (`BL:src/bdsm_dock.cpp:813-815`);
  - "Adicionar NDI" sobrescreve sempre;
  - uma fonte BSP criada pelo painel do OBS fica sem tally até alguém mapear.
- **O que falta:** casamento automático por `bdsm_bsp_source` usando o setting `device` (`BL:core/bsp_link.hpp:24`). Hoje não existe.

**Remover o NDI afeta o pareamento? Não.** Não há NDI em `link_connection`, `pairing_proto`, `mdns_discovery` nem `bsp_browser`. O BSP casa a credencial por IP e por nome do aparelho (`BL:src/device_manager.cpp:192-225`).

### 5.3 Bônus de licença: Elgato HD60 S (GPL-2.0)

**Onde está**

| Arquivo (em `BDSM:core-capture/src/main/cpp/`) | Linhas | Licença |
|---|---|---|
| `Hd60sPortMstar.cpp` | 1.698 | `SPDX-License-Identifier: GPL-2.0`, derivado de `github.com/dougg3/hd60s-linux-driver` |
| `Hd60sPortModes.cpp` | 724 | GPL-2.0 |
| `Hd60sPortTypes.h` | 307 | GPL-2.0 |
| `Hd60sMstarFrontEnd.cpp` | 283 | GPL-2.0 |
| **Subtotal GPL** | **3.012** | |
| 14 outros arquivos `Hd60s*.cpp/.h` (JNI, USB, sessão, parser, conversão, descritores) | 1.658 | sem cabeçalho de licença |
| `LICENSE-HD60S-GPL2.txt` | 338 | texto da GPL |
| `tests/Hd60sHostTest.cpp` | 292 | fora de qualquer build (compilado à mão, só com arquivos não-GPL) |
| Kotlin: `cap/device/Hd60sCapture.kt`, `Hd60sNative.kt`, `Hd60sStatusMapper.kt`, `cap/domain/Hd60sState.kt` | 298 | próprio |

**Como entra no binário**
- **Uma única `libbdsm-hd60s.so`** junta os 10 `.cpp`, GPL e próprios (`BDSM:core-capture/src/main/cpp/CMakeLists.txt:8-21`). As revisões 1 a 3 usam o front-end GPL (`Hd60sFrontEnd.cpp:50-57`). A revisão 4 (PID `0x0076`) é [STUB] (`:25-46,58-59`).
- **Sempre empacotada:** o `externalNativeBuild` do `core-capture` é incondicional, e não há flavors nem dynamic features (`BDSM:core-capture/build.gradle.kts:20-34`; `BDSM:app/build.gradle.kts:166`).

**Cadeia de chamada [CHAMADO]:** fonte de vídeo USB → `uvcCaptureDevice` (`domain/MediaGraph.kt:1232-1233`) → `UvcCaptureDevice.isUvcCandidate`/`openHd60s` (`cap/device/UvcCaptureDevice.kt:110-112,146-147,174-178`) → `Hd60sNative` (`loadLibrary("bdsm-hd60s")`) → JNI.

**Exposição de licença (fatos, sem avaliação jurídica)**
- Não há aviso da GPL-2.0 na tela de licenças (`fs/OpenSourceLicenses.kt:27-29`, só LGPL da libusb), e o `LICENSE` raiz é proprietário.
- O commit `6a59c20`, que adiciona a HD60 S, é exatamente a tag **`v1.2.0`**, publicada como **release "Latest" em 2026-10-20 com `app-release.apk` e `app-release.aab`**, num repositório **público** (`MauroBragaFilho/Braga_Digital_Studio_Mobile`).
- O próprio `.docs/HD60S_NAO_UVC.md:19-33` registra esse risco como "em aberto".

**Esforço estimado**
- **Remover:** 0,5 a 1 dia. Pontos de acoplamento:
  - `UvcCaptureDevice.kt:11,96,112,146-147,174-178,267-270,316,335-336`;
  - `NO_SIGNAL`/`FRONT_END_MISSING` em `:47,50`;
  - `BDSM:feature-preview/.../UsbSourceMessages.kt:15,29` e o teste correspondente;
  - `strings.xml:68`;
  - o bloco nativo do `core-capture/build.gradle.kts`, que existe só para a HD60 S.
- **Isolar:** 1 a 2 dias, num módulo `:core-capture-hd60s` ligado por interface/Hilt e incluído só num flavor sem distribuição pública. Uma feature dinâmica não resolve: o código continua sendo distribuído.

---

## 6. Testes e compilações executados (saída real)

Para não sobrescrever nada em `BL:build_core_tests/`, rodei **cópias** de `tools/run-core-tests.sh` e `tools/run-bsp-e2e.sh`. Elas mudam só `ROOT`/`OUT` para gravar na pasta temporária e mantêm os mesmos comandos de compilação e execução.

**6.1 `run-core-tests.sh`** com g++ 15.2.0 (MSYS2 UCRT64), `-std=c++17 -Wall -Wextra -Wpedantic -O1`:
```
[ OK ] sha1_known_vectors
...
[ OK ] bsp_crypto_cross_vector_with_the_android_app
[ OK ] bsp_crypto_reference_matches_system
168 testes, 0 com falha        (EXIT_CORE=0)
```
O `BL:README.md:33,390` ainda fala em 166 testes.

**6.2 Os mesmos testes com MSVC.** Build Tools 2022 17.14, `cl` 19.44, flags do template do OBS: `/std:c++17 /EHsc /W3 /utf-8 /permissive- /Zc:__cplusplus /Zc:preprocessor /O2 /DUNICODE /D_UNICODE /D_CRT_SECURE_NO_WARNINGS`, mais `ws2_32 bcrypt crypt32`. Resultado: **0 warnings** e `168 testes, 0 com falha`.

O `vcvars64.bat` só funcionou com PATH limpo. O PATH do usuário tem uma entrada com aspas soltas (`C:\Program Files\Tailscale"`), o que quebra o `vcvars`. Vale corrigir antes de compilar localmente.

**6.3 `run-bsp-e2e.sh`** com g++, cliente só com `core/` contra `bsp_source_sim.py` (Python 3.12, ffmpeg 9.0.2), 6 s por cenário, crypto `windows-cng`:

| Cenário | Resultado (linha `RESULTADO:` real) |
|---|---|
| `aead_limpo` | quadros=178 (chaves=3), audio=278, perdidos=0, jitter=4.8ms, atraso=80ms, kbps=1645, rtt=48.2ms, maior_intervalo=47ms, relogio_comum=1 → OK |
| `sem_aead` | quadros=178, audio=278, perdidos=0, jitter=0.7ms, atraso=80ms → OK |
| `perda_e_reordenacao` (perda 3%, reorder 5%, jitter 15 ms, 800 kbps) | **quadros=45** (chaves=9), audio=264, video_perdidos=27, corrompidos=33, **plis=12**, fps=6, **maior_intervalo=1167ms** → OK (o critério do teste é não quebrar) |
| `duplicados` (5%, `--rtcp-sr`) | quadros=178, replays=74 descartados, perdidos=0 → OK |

Saída: `TODOS OS CENARIOS OK` (EXIT_E2E=0).

**Leitura do cenário com perda:** com 3% de perda de pacotes, **só cerca de 25% dos quadros chegaram** e houve buracos de mais de 1 s. Sem NACK nem FEC, toda perda descarta o quadro e todos os P seguintes até o próximo IDR, que é pedido por PLI e limitado a 1 a cada 500 ms. É a medida prática do custo da Fase 2 ausente.

**6.4 Cliente e2e compilado com MSVC**
- Sem `NOMINMAX`: falha com `error C2589` em `BL:core/bsp_jitter.hpp:98,184` e `BL:core/util.hpp:21`.
- Com `/DNOMINMAX`: compila sem warnings, e 2 cenários rodaram: `aead_limpo` com 178 quadros (OK) e `perda_e_reordenacao` com 65 quadros, plis=11 e maior intervalo de 1331 ms (OK).

**6.5 CI:** ver 3.10 (Braga Link) e 2.12 (BDSM).

**6.6 O que não rodei, e por quê**
- **Build completo do plugin com o template do OBS:** baixa o OBS e o obs-deps (centenas de MB), e falta localmente o SDK 10.0.22621 e o pwsh 7. O CI já cobre esse caminho.
- **Testes Gradle do BDSM:** há trabalho em andamento de outra sessão em `core-media`.
- **Teste celular ↔ OBS:** exige aparelho e o OBS com a DLL nova.

---

## 7. Divergências entre documentação e código

| Documento | Diz | Código mostra |
|---|---|---|
| `BDSM:.docs/BSP_ESPECIFICACAO.md:7,14` e `fs/SettingsModules.kt:86-87` | "receptor do OBS pendente / não existe" | O receptor existe no BL desde `77a1254` (2026-10-17). |
| `BL:README.md:26,36,388-390` | "o código ainda NÃO foi compilado"; camada `src/` "nunca compilada" | O CI compila com MSVC (0 warnings) desde `77a1254`. Nunca foi **executado** no OBS. |
| `BL:README.md:86-92` | CI com `Package-Windows.ps1` e job de release | O ZIP é feito inline, o `Package-Windows.ps1` não é chamado e o job de release foi removido em `415fb76`. |
| `BL:installer/bdsm-link.iss:72-73,215-219` | DistroAV é necessário para receber vídeo | O BSP não precisa do DistroAV. |
| `BDSM:README.md:17` vs `strings.xml:68` | HD60 S "não funciona" vs "suporte experimental" | Suporte experimental (revisões 1 a 3). |
| `BDSM:README.md:33` | A sessão continua com a tela apagada quando NDI ou BSP estão ativos | Só o REC segura a sessão (`domain/CaptureSessionPolicy.kt:10-13,26`). |
| `BDSM:core-capture/src/main/cpp/Hd60sFrontEnd.h:58-62` | "nenhuma revisão tem a inicialização" | As revisões 1 a 3 têm (GPL). |
| Spec §0.1 item 18 | BSP escondido até existir receptor | Ainda escondido. |

---

## 8. Lacunas (não verificado)

- **Comportamento real em rede e aparelho:** latência vidro a vidro, A/V medido, perda real em Wi-Fi, perfil H.264 efetivo, CBR aceito, `AudioRecord` a 48 kHz em todos os aparelhos.
- **Defeitos não reproduzidos:** E-1, E-2, R-1, R-2 e R-3 saíram da leitura do código. R-1 foi conferido linha a linha, mas não executado.
- **Compatibilidade com OBS 32.0/32.1:** não verificada com Qt ou FFmpeg mais antigos.
- **DLL com BSP:** não foi possível inspecionar a gerada pelo CI (os artefatos foram apagados).
- **Cópia carregada:** não dá para saber qual das duas cópias instaladas do `bdsm-link.dll` (ProgramData ou AppData) o OBS 33 carrega.
- **Permissão de multicast:** não sei se remover `CHANGE_WIFI_MULTICAST_STATE` afeta a descoberta Sony (SSDP).
- **Licenças:** nenhuma avaliação jurídica sobre a GPL-2.0 da HD60 S nem sobre redistribuir o SDK NDI. Só registrei fatos técnicos.
