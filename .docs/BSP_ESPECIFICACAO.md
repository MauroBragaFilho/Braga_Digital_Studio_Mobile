# BSP — Braga Stream Protocol v2 (especificação, rascunho 1)

Status: **RASCUNHO** (2026-10-07). Documento normativo para o desenvolvimento do BSP como protocolo próprio de transmissão de vídeo e áudio do celular para o computador (OBS), em substituição ao NDI. Tudo que está marcado **[ESTIMATIVA]** é um alvo de projeto, ainda **sem medição**. Tudo que está marcado **[DECISÃO]** pode ser revisto com a primeira medição real.

Palavras-chave **DEVE**, **NÃO DEVE**, **DEVERIA**, **PODE** têm o sentido usual de especificações (RFC 2119).

## 0. Estado atual (2026-12-07): Fases 1 e 2 implementadas na fonte e no receptor do OBS

**O que existe no app** (módulo `core-media/.../bsp/`, `domain/BspManager.kt`, tela "BSP" em `feature-settings`; ver `ARQUITETURA.md`, seção "BSP v2"):
- O celular é **servidor descobrível** (v2): anuncia `_bsp._tcp` (NSD) com os registros TXT da seção 3 **somente com o BSP habilitado**; escuta o controle TCP (porta 7070; se ocupada, uma porta livre, anunciada no mDNS); autentica por **HELLO com prova HMAC do `Kt`** do pareamento do BDSM Link (4 s para provar, máx. 2 sessões, 20 mensagens/s, linha de até 8 KiB); responde `WELCOME`, espera `READY` e então envia a mídia por UDP para `IP do TCP : udpPort`.
- Vídeo: `MediaCodec` H.265 (HEVC, padrão com encoder por hardware) ou H.264 (High/Main) por `Surface` no fps real da captura (0.3; VBR com CBR de reserva e, com 35/50 Mbps no Android 12+, teto de QP, 0.4; sem B-frames, GOP de 2 s), RTP com AP/FU da RFC 7798 no HEVC ou, no H.264, STAP-A (SPS+PPS antes de cada IDR), FU-A, payload <= 1200 B. Áudio: AAC-LC 48 kHz estéreo 96 kbps (RFC 3640 AAC-hbr, PT 97) alimentado pelo mesmo PCM do `AudioRecord` e pelo mesmo relógio de captura do vídeo; SR (NTP <-> RTP) a cada 1 s pelo controle. Criptografia **AES-128-GCM** (HKDF-SHA256) com janela anti-repetição; pacing em até 1/3 do intervalo do quadro; DSCP por `setTrafficClass`; fila limitada com descarte de quadros não-IDR.
- Retorno UDP na `feedbackPort` (padrão 7071): **PLI** (IDR, no máximo 1 por 500 ms), **REPORT** e **NACK**.
- **Fase 2 (2026-12-07; regras na 0.2):** retransmissão por NACK (anel de 250 ms por sessão, teto de 15%: `BspRetransmit.kt`), FEC XOR sob demanda (PT 98, SSRC próprio: `BspFec.kt`) e bitrate adaptativo com teto térmico (`BspBitrateController.kt`, via `MediaCodec.setParameters`). No receptor (Braga Link, `core/bsp_recovery.*`): NACK por prazo, reconstrução pela FEC e `delayGradUs` real no REPORT. No simulador da fonte (`bsp_source_sim.py`), com 3% de perda, 5% de reordenação e jitter de 15 ms, a entrega de quadros subiu de 21–42% (sem recuperação) para 90–99% (NACK + FEC), em 5 sementes.
- O v1 (cliente TCP que o usuário apontava para um IP) foi **removido**; nunca teve receptor.
- Receptor: fonte **BDSM (BSP)** do plugin do OBS (Braga Link v1.1.0 em diante); receptor de teste em Python: `Braga Link/scripts-python/bsp_receiver_sim.py`.

**Ciclo de vida (inalterado):** o BSP NÃO segura câmera nem microfone. Os quadros (e o PCM) só existem enquanto a sessão de captura estiver de pé: Monitor visível ou REC, como no NDI. Com o BSP habilitado e o Monitor fechado o serviço fica no ar (anúncio, controle, sessões), mas não há vídeo; os receptores recebem `STOP {reason:"monitor_closed"}` e, ao abrir o Monitor, `START` e um IDR.

**NÃO verificado em aparelho** (ver o relatório da implementação): transmissão ponta a ponta com um receptor autenticado (exige o token do pareamento), latência, consumo, perda real em Wi-Fi. A Fase 2 só foi medida contra o simulador em loopback: o comportamento do NACK, da FEC e do controlador de bitrate em Wi-Fi real e o efeito de `setParameters` em cada codificador ainda precisam de teste em aparelho.

### 0.1 Esclarecimentos e desvios desta implementação (nada foi mudado em silêncio)

A especificação deixa pontos em aberto ou inconsistentes; as escolhas abaixo valem para a fonte e DEVEM ser seguidas pelo receptor:

1. **Prova do HELLO.** O exemplo de 4.1 diz `HMAC-SHA256(Kt, nonceR||"BSP-HELLO")`, mas o texto normativo diz `HMAC-SHA256(Kt, nonceR || "BSP-HELLO")` com `Kt = SHA-256(token)`. Vale o texto normativo. `nonceR` são os **16 bytes decodificados** (não o texto base64). `Kt` = SHA-256 dos bytes UTF-8 do texto do token (64 caracteres hexadecimais).
2. **`sessionId` no HKDF.** `info = "BSP v2 key" || sessionId` com o `sessionId` em **4 bytes big-endian**. O HKDF-Expand produz 20 bytes: os 16 primeiros são a chave AES-128 `K` (idêntica ao pedido de só 16 bytes) e os 4 últimos o `salt32` do nonce GCM. Nonce = `salt32 || ssrc (4, BE) || índice32 (4, BE)`, com `índice32 = rollover*65536 + seq` estimado como na RFC 3711 (3.3.1); o primeiro pacote autenticado define o rollover 0.
3. **Prova da fonte (extensão).** O WELCOME traz `auth.proof = HMAC-SHA256(Kt, nonceR || nonceS || "BSP-WELCOME")` (campo opcional, 12): o receptor pode conferir que a fonte conhece `Kt`.
4. **Retorno binário, campo `len`** (6.1): não tinha largura definida; é `u16` little-endian com o **tamanho do corpo** em bytes (sem os 6 do cabeçalho `'B','F',versão,tipo,len`). REPORT tem corpo de 16 bytes, NACK 8, PLI 4.
5. **SR (6.1)** pelo controle, JSON: `{"type":"SR","ntpSec":N,"ntpFrac":N,"video":{"ssrc":N,"rtp":N,"packets":N,"octets":N},"audio":{...}}`; `ntpSec/ntpFrac` = NTP de 64 bits (segundos desde 1900 e fração de 2^-32 s) e `rtp` = o timestamp RTP que o fluxo teria nesse instante.
6. **HEARTBEAT.** A fonte envia `HEARTBEAT {id,ts}` a cada 1 s e mede o RTT no `HEARTBEAT_ACK`; também responde ao `HEARTBEAT` do receptor com um ACK que ecoa `id` e `ts`. Queda após 5 s sem **nenhuma** mensagem do receptor.
7. **START/STOP** valem nos dois sentidos: a fonte avisa a pausa/retomada (`STOP {reason:"monitor_closed"}` / `START`); o receptor pode enviar `STOP`/`START` para pausar/retomar a mídia só para ele.
8. **Anúncio.** O TXT só diz o que existe: `vc=h264`, ou `vc=h264,hevc` quando o aparelho tem encoder HEVC por hardware para o modo atual (0.3), e `ac=aac` (Opus é previsto, não implementado); `st=idle|live` muda quando entra/sai receptor pronto (re-registro do NSD).
9. **WELCOME na Fase 1:** `net.nack=false`, `net.fecK=0` (na Fase 2, conforme o `caps` do HELLO: 0.2 item 1); `video.sps/pps` são **omitidos** se o encoder ainda não os produziu (sem quadros, p.ex. Monitor fechado). O receptor os obtém no fluxo: STAP-A antes de cada IDR (5.2).
10. **Mídia sem criptografia.** `caps.aead=false` é recusado com `ERROR FORMAT` salvo se o usuário ligar "Permitir sem criptografia" nos detalhes da tela BSP (padrão desligado). Motivo: o HELLO só prova `nonceR`; sem esta trava, quem repetisse um HELLO capturado e pedisse `aead=false` receberia vídeo em claro.
11. **Sessões.** SSRC de vídeo/áudio e o espaço de `seq` são os mesmos para todas as sessões (um por execução); cada sessão tem **chave própria**, então não há reuso de nonce. **Sessão pausada pelo receptor (STOP):** ela não recebe pacotes, mas o índice do nonce dela acompanha o fluxo: a fonte registra o `seq` de cada pacote que não enviou a ela (corrigido em 2026-12-07; antes, uma pausa de mais de 32768 pacotes com outra sessão transmitindo fazia o rollover estimado voltar e **repetia nonces do GCM**). Consequência para o receptor que pede STOP: ao pedir START, o índice pode ter saltado mais de 32768 pacotes; se a mídia não autenticar, ele deve tentar os rollovers seguintes ou reconectar. O plugin do OBS e o receptor de teste em Python não usam STOP. Um cliente que reconecta **substitui** a sessão antiga dele (a queda pode não ter sido percebida), em vez de ocupar uma segunda vaga. No máximo 4 conexões TCP abertas ao mesmo tempo (2 sessões + 2 em autenticação).
12. **Pacing.** O primeiro pacote do quadro sai na hora e os demais se distribuem linearmente em 1/3 do intervalo do quadro (fps); fila de 2048 pacotes de vídeo (1024 até a 0.4); se o mais antigo atrasar mais de 2 quadros, descartam-se os quadros não-IDR em espera e pede-se um IDR. Vídeo e áudio usam **dois sockets** (DSCP AF41 e EF) com portas de origem diferentes e o mesmo destino `udpPort`.
13. **Relógio A/V.** Os timestamps RTP de vídeo (90 kHz) e áudio (48 kHz) saem do mesmo eixo de captura (`System.nanoTime`); o PTS do codec de vídeo é convertido se vier do relógio BOOTTIME. O atraso de priming do encoder AAC (~21 ms) **não é compensado** (medir na Fase 2).
14. **Quando há quadros.** A regra da spec ("só com o Monitor visível") é herdada do ciclo de vida do app: há quadros enquanto a sessão de captura estiver viva (Monitor, REC, ou o preview de Ajustes/LUT, que abre a câmera mas nunca o microfone). O áudio só existe com Monitor visível ou REC.
15. **Bitrate:** automático pela área e pelo fps (0.3): 12 Mbps em 1080p30, 18 Mbps em 1080p60, limitado a 4 a 25 Mbps; ou o máximo escolhido na tela (10, 15, 20, 25, 35 ou 50 Mbps; 35 e 50 para LAN 5 GHz/6E, 0.4). Esse valor é o **teto** do controlador adaptativo (0.2 item 7); o WELCOME o informa em `bitrateKbps`.
16. **v1 removido** (12 pedia mantê-lo atrás de um interruptor até o v2 ter receptor): custo de manter dois controles > benefício, pois o v1 nunca teve receptor e usava outro papel (cliente).
17. **Retorno sem autenticação** (limite honesto): só se aceitam datagramas de IPs de sessões prontas; PLI é limitado a 1 por 500 ms. **Repetição de HELLO:** a prova cobre só `nonceR`; repetir um HELLO capturado abre uma sessão cuja mídia é cifrada com chave derivada de `nonceS` novo (ilegível para o atacante) mas gasta uma vaga e banda. Mitigação sugerida para a Fase 2: desafio do servidor antes da prova (nonce da fonte primeiro).
18. **Tela:** o módulo "BSP" fica em Ajustes > Módulos (placement `MORE`), fora da barra e do Início, enquanto o receptor do OBS não existe.

### 0.2 Fase 2: decisões de protocolo para NACK, FEC e bitrate (2026-12-07)

Pontos que as seções 6 e 7 deixavam em aberto. Fonte (BDSM) e receptor (Braga Link) seguem exatamente estas regras.

1. **Negociação.**
   - O receptor declara `caps.nack` e `caps.fec` no HELLO. Se o campo não vier, vale `false`.
   - A fonte responde no WELCOME:
     - `net.nack = caps.nack`;
     - `net.fecK = 10` se `caps.fec`, senão 0;
     - com `fecK > 0`, também `net.fecSsrc` (u32) e `net.fecPt = 98`.
   - O `fecK` do WELCOME diz o tamanho de grupo **quando o FEC estiver ativo**. O FEC só é enviado sob demanda (item 5).
2. **Fluxo de FEC.**
   - **SSRC próprio** (`fecSsrc`): é aleatório por execução, como o de vídeo e o de áudio, e comum a todas as sessões. Tem **numeração `seq` própria** e PT 98.
   - O AEAD é o mesmo dos outros fluxos. O nonce usa o `fecSsrc`, então nunca colide com o vídeo.
   - Motivo: dividir o `seq` do vídeo com o FEC criaria lacunas falsas na numeração do vídeo. Usar o mesmo SSRC com outra numeração repetiria nonces do GCM.
   - No pacote FEC, o `timestamp` RTP é o do último pacote protegido e M = 0.
   - A numeração `seq` do FEC é **por sessão**: cada sessão vê uma sequência contínua, mesmo com o FEC ligado e desligado em momentos diferentes em cada uma. Um salto de mais de 32768 faria o estimador de rollover (5.3) errar o índice do nonce.
   - O datagrama FEC pode ter até 1238 bytes (12 de RTP + 10 de cabeçalho + 1200 de paridade + 16 de tag), acima do `net.mtu` mas dentro dos 1252 da seção 5.1.
3. **Payload do FEC** (texto claro antes do AEAD, **big-endian**, como o RTP). Cabeçalho de 10 bytes:
   - `baseSeq u16`;
   - `K u8` (1..16): os protegidos são os vídeos `baseSeq .. baseSeq+K-1`, com volta em 65536;
   - `lengthRecovery u16`: XOR dos tamanhos dos payloads RTP em claro;
   - `tsRecovery u32`: XOR dos timestamps;
   - `mRecovery u8`: XOR dos bits M, no bit 0.
   - Depois vem a paridade: o XOR dos K payloads em claro, cada um completado com zeros até o maior. O tamanho da paridade é o do maior payload.
   - **Grupo:** só pacotes de vídeo originais (PT 96, nunca retransmissões). O grupo fecha ao juntar `fecK` pacotes **ou no fim de um quadro** (M = 1), o que vier antes. Assim a recuperação nunca espera o quadro seguinte, e o `K` do cabeçalho pode ser menor que o `fecK`.
   - O pacote FEC sai logo depois do último pacote do grupo.
   - **Recuperação** (exatamente 1 faltando no grupo):
     - payload = paridade XOR os outros, cortado em `lengthRecovery` XOR os outros tamanhos;
     - `ts` e M são recuperados da mesma forma;
     - PT 96 e SSRC de vídeo.
   - **Vetor de referência (os dois lados testam):**
     - Entrada (seq, ts, M, payload):
       - 65534, `0x11223344`, 1, `010203`;
       - 65535, `0x55667788`, 0, `0a0b0c0d0e`;
       - 0, `0x55667788`, 1, `ff`.
     - Payload FEC esperado: `fffe0300071122334400f4090f0d0e`.
4. **NACK.**
   - Formato de 6.1, tipo 2: `ssrc u32`, `baseSeq u16` e `bitmask u16`, todos little-endian como o resto do retorno. O bit i do `bitmask` = `baseSeq+i+1` também perdido (RTCP Generic NACK, PID+BLP).
   - Vale para os SSRC de vídeo e de áudio, nunca para o de FEC.
   - **Fonte:**
     - Guarda, por sessão, os datagramas **já cifrados** dos últimos 250 ms (vídeo e áudio).
     - O NACK reenvia o datagrama idêntico. Se o pacote já saiu do anel, ignora.
     - As retransmissões de uma sessão ficam em no máximo **15% dos bytes enviados a ela no último 1 s** (mídia, FEC e as próprias retransmissões). Acima disso, ignora o NACK (o resto dele também).
     - Se o teto barrar NACKs por mais de 500 ms seguidos, pede um IDR ao codificador, respeitando o limite do PLI (1 por 500 ms).
   - **Receptor:**
     - O "instante de reprodução" de um pacote faltante é o instante em que o receptor **desiste da lacuna**: chegada do 1º pacote depois dela + espera de reordenação. Depois disso, o pacote já não serve.
     - Só manda NACK se `prazo − agora > RTT/2 + 5 ms`, com no máximo 2 NACKs por pacote, intervalo mínimo de `RTT + 10 ms` e teto de 200 pacotes/s.
     - O RTT é o suavizado do HEARTBEAT; vale 10 ms até a primeira medida.
     - Com `net.nack`, a janela de reordenação do vídeo passa de 64 para 512 pacotes. Quem limita é o tempo de espera; com 64, a 10–25 Mbps a janela estourava antes de a retransmissão chegar.
5. **FEC sob demanda (fonte, por sessão).**
   - Liga quando um REPORT traz `lossFracV > 1%` (≥ 3/255).
   - Desliga depois de 10 s seguidos de REPORTs com `lossFracV < 0,5%` (≤ 1/255).
   - O gerador de paridade é um só, compartilhado; o pacote FEC só vai às sessões com o FEC ligado.
   - Usa todos os REPORTs, inclusive os sem mídia (`recvKbps == 0`).
6. **REPORT (6.1), semântica na Fase 2.**
   - **`lossFracV`/`lossFracA`:** perda **antes da recuperação** no intervalo de 250 ms, ou seja, pacotes que faltavam quando a lacuna foi vista. Isso soma os perdidos de vez e os recuperados por NACK ou FEC.
     - Motivo: o FEC e o controlador de bitrate precisam da perda do canal. A perda depois da recuperação faria o FEC liga-desliga oscilar.
     - Sem NACK nem FEC, o valor é igual ao da Fase 1.
   - **`delayGradUs` (i16):** tendência do atraso relativo de chegada.
     - Atraso relativo = chegada − tempo RTP do **1º pacote de cada quadro de vídeo**.
     - Valor = diferença entre a média desta janela de 250 ms e a da anterior, suavizada (EWMA 1/2), em µs.
     - Zona morta: abaixo de ±1000 µs, vai 0. Limite: ±32767.
     - Positivo = fila crescendo. Sem quadros na janela, vai 0 e a referência reinicia.
7. **Bitrate adaptativo (fonte).** Segue a seção 7 com estas precisões:
   - **Piso:** 2 Mbps a 1080p, proporcional à área como o padrão (mínimo de 1 Mbps).
   - **Teto:** o bitrate configurado da sessão de vídeo (padrão da Fase 1).
   - **Redução:** `lossFracV > 5%` (≥ 13/255), ou `delayGradUs > 0` em 2 REPORTs seguidos, ou `bufferMs < 20`.
   - **Aumento:** 12 REPORTs seguidos com `lossFracV == 0` e `delayGradUs ≤ 0`.
   - **Codificador compartilhado:** reduz se **qualquer** sessão pedir; aumenta só se **todas** as sessões prontas permitirem.
   - **REPORT sem mídia** (`recvKbps == 0`, sessão pausada): é ignorado pelo controlador.
   - **Térmico:** `MODERATE` faz teto × 0,7; `SEVERE` ou pior, × 0,5. O estado vai no campo `thermal` do META.
   - **IDR por redução brusca:** se as reduções **por rede** passarem de 30% numa janela de 5 s, pede um IDR (limite do PLI). Reduções térmicas não contam.
   - **Ritmo do aumento:** a contagem de 12 REPORTs limpos não zera depois de um aumento; com o canal limpo, sobe 5% por segundo (limite de 1 mudança por segundo). Uma sessão sem REPORT válido há mais de 2 s não impede o aumento.

### 0.3 Qualidade a 60 fps e HEVC (2026-12-08)

1. **fps real.** O encoder, o WELCOME (`video.fps`), o TXT (`res=WxH@fps`) e o pacing usam o fps efetivo da captura (24, 30 ou 60), não mais 30 fixo. Se o usuário trocar o fps da câmera com o BSP ligado, a fonte reinicia o fluxo depois de 1 s estável (os receptores reconectam); a variação do fps efetivo na exposição manual não reinicia nada.
2. **Perfil.** H.264 tenta **High** (menos artefato no mesmo bitrate), depois Main, depois o padrão do encoder; cada um com o menor nível que comporta resolução, fps e bitrate, VBR e depois CBR (0.4). Sem B-frames e com baixa latência sempre.
3. **Bitrate por fps** (0.1 item 15) e **seletor de qualidade** na tela BSP (Automático, 10, 15, 20, 25 Mbps; 35 e 50 desde a 0.4), aplicado ao vivo como novo teto do controlador, sem reconectar.
4. **Controlador.** `bufferMs < 20` só reduz no **2º REPORT seguido** ou com perda real no mesmo REPORT (no preset de 40 ms um buffer baixo isolado é comum); um buffer baixo nunca conta como REPORT limpo.
5. **HEVC (H.265).**
   - **Padrão quando o aparelho tem encoder HEVC por hardware** para o modo (`video/hevc`, entrada por `Surface`, sem B-frames, baixa latência, VPS/SPS/PPS repetidos em todo IRAP). Seletor na tela: H.265 (HEVC) ou H.264 (compatibilidade). Sem hardware, ou se o `configure` falhar em todas as tentativas, a fonte usa H.264 sozinha.
   - **RTP (RFC 7798, sem DONL):** NAL de até 1200 B num pacote; AP (tipo 48) com VPS+SPS+PPS antes de cada IRAP (16 a 23), com os guardados reinjetados se o quadro vier sem eles; FU (tipo 49) com o cabeçalho de payload `(F|LayerId|TID do NAL) + tipo 49` e o cabeçalho FU `S|E|tipo`; marker só no último pacote do quadro.
   - **Negociação:** WELCOME com `video.codec:"hevc"` e `video.vps` (base64). Um receptor cujo `caps.video` não tem `hevc` (ou `h265`), ou que não declara `caps.video`, recebe `ERROR CODEC` e a fonte **reinicia em H.264** (um encoder para todos os receptores); o receptor entra na reconexão seguinte. A preferência volta ao HEVC quando o BSP é desligado ou o codec muda na tela.
   - **Vetores cruzados:** `core-media/src/test/resources/bsp/hevc_cross_vectors.txt` (gerados pelo `HevcRtpPacketizer`) é o mesmo arquivo de `Braga Link/tests/data/hevc_bdsm_vectors.txt`, onde o `bsp_depack.cpp` remonta cada quadro byte a byte.

### 0.4 Detalhe em movimento rápido e opções para LAN 5 GHz/6E (2026-12-09)

1. **VBR primeiro.** Cada perfil tenta `BITRATE_MODE_VBR` e só depois `BITRATE_MODE_CBR` (H.264 e HEVC). No VBR o encoder gasta mais bits nos quadros de movimento rápido, onde o CBR esmagava o detalhe; o bitrate pedido é a média. O controlador adaptativo (0.2 item 7) continua mudando esse alvo com `PARAMETER_KEY_VIDEO_BITRATE`.
2. **Teto de QP (Android 12+, só com 35 ou 50 Mbps escolhidos).** `KEY_VIDEO_QP_MAX = 34` em todos os tipos de quadro, apenas quando o máximo escolhido na tela é 35 ou 50 Mbps (decisão do usuário em 2026-12-09); no automático e de 10 a 25 Mbps não há teto, como antes. Trocar o máximo ao vivo atravessando os 35 Mbps (ex.: 25 -> 35, 50 -> automático) **reinicia a fonte**, porque o teto só vale no `configure`. Cada modo tenta primeiro com a chave e, se o `configure`, o `createInputSurface` ou o `start` falharem, logo depois sem ela; abaixo do Android 12 a chave não é enviada. O rótulo do perfil na tela mostra `QP≤34` quando a tentativa com a chave subiu, mas um encoder pode aceitá-la e ignorá-la (no Codec2, parâmetro não suportado é ignorado em silêncio). **Custo (por isso só em 35/50, para LAN):** em movimento brusco o encoder não pode subir o QP além de 34, então o bitrate real passa do alvo, e baixar o alvo (controlador por perda, teto térmico) deixa de baixar a taxa real nesses trechos; os IDRs também ficam maiores.
3. **35 e 50 Mbps no seletor.** O teto absoluto sobe de 25 para 50 Mbps (`BspManager.MAX_BITRATE_BPS`); o automático continua limitado a 25 Mbps e com o mesmo nível de antes. O bitrate da partida é limitado ao `bitrateRange.upper` que o encoder declara. O nível continua sendo o do teto da partida, limitado ao maior que o encoder declara, como antes. Trocar ao vivo para 35 ou 50 Mbps além do que esse nível comporta (ex.: do automático para 50 Mbps em HEVC 1080p60, nível 4.1 = 20 Mbps) **reinicia a fonte** com o nível do teto novo, e os receptores reconectam. De 10 a 25 Mbps a troca vale na hora, como antes, mesmo que o nível da partida seja menor (ex.: HEVC 1080p30 no automático, nível 4 = 12 Mbps, para 25 Mbps), salvo a troca do teto de QP (item 2). A decisão de aplicar as preferências (ligar, desligar, reiniciar ou trocar o máximo na hora) é tomada sob a trava do ciclo de vida, e um reinício interno (fps, receptor sem HEVC) usa as preferências mais novas, lidas com a trava, e não religa uma fonte que o usuário desligou enquanto ele esperava. Se o encoder recusou a chave de QP e roda sem teto, trocar o máximo para fora ou de volta para 35/50 Mbps não reinicia por causa do QP.
4. **Filas para 50 Mbps na fonte.** A fila de pacing do vídeo e o anel de retransmissão passam de 1024 para 2048 pacotes (~2,4 MB cada; o anel é por sessão): a 50 Mbps um IDR grande cabia por pouco em 1024, e o anel cobria ~200 ms em vez dos 250 ms da 0.2.
5. **Limites do receptor a 35–50 Mbps (Braga Link, sem mudança nesta etapa).** O buffer UDP de 4 MB e o campo `recvKbps` (saturado em 65535) comportam 50 Mbps. Mas:
   - com NACK, a janela de reordenação do vídeo é de **512 pacotes** (`bsp_pipeline.cpp`): quando 512 pacotes mais novos chegam, a lacuna é dada como perdida. Um IDR a 35–50 Mbps passa de 512 pacotes e sai em poucos ms, então um pacote perdido no começo dele é descartado antes de a retransmissão chegar (quadro perdido, PLI, outro IDR grande);
   - o orçamento de NACK é de 200 pacotes/s: a 50 Mbps (~5200 pacotes/s) ele cobre ~3,8% de perda, abaixo dos 5% a partir dos quais o controlador reduz o bitrate;
   - a janela anti-repetição e o histórico da FEC (1024 pacotes) cobrem ~200 ms a 50 Mbps.

   Para 35–50 Mbps em rede com perda, a janela de reordenação (e o orçamento de NACK) do receptor precisam crescer com a taxa; até lá, essas opções são para LAN limpa.

## 1. Objetivos e não objetivos

Objetivos:
1. Substituir o NDI no caso de uso "celular → OBS" na mesma rede local, com **bitrate de 6 a 20 Mbps** em 1080p (contra mais de 100 Mbps do NDI completo) **[ESTIMATIVA]**.
2. **Baixo consumo no celular:** entrada por `Surface` direto no codificador de hardware, sem cópia pela CPU; um único thread de envio; sem timers frequentes.
3. **Bom comportamento em Wi-Fi:** tolerar perda em rajada e variação de capacidade com retransmissão seletiva (NACK), FEC leve e bitrate adaptativo.
4. **Latência ponta a ponta de 60 a 150 ms** com jitter buffer pequeno **[ESTIMATIVA]**, configurável (modo baixa latência x modo estável).
5. **Fonte descobrível** na rede (mDNS) e **autenticada** (reuso do pareamento do BDSM Link).
6. Áudio sincronizado (AAC-LC por padrão, Opus opcional).

Não objetivos (v2.0): internet/NAT traversal; vários receptores simultâneos além de 2; multicast; HDR 10 bits; DRM; interoperar com receptores genéricos (isso fica para uma saída de compatibilidade RTSP/SRT na Fase 3).

## 2. Arquitetura

Papéis:
- **Fonte (Source):** o celular com o app BDSM. É SERVIDOR: anuncia-se por mDNS, aceita conexão de controle TCP e envia a mídia por UDP.
- **Receptor (Receiver):** o plugin do OBS (Braga Link) ou, no futuro, outro cliente. É CLIENTE: descobre a fonte, conecta, recebe e decodifica.

Planos:
| Plano | Transporte | Conteúdo |
|---|---|---|
| Descoberta | mDNS/DNS-SD (UDP 5353) | anúncio `_bsp._tcp` |
| Controle | TCP, uma conexão por receptor, JSON de uma linha | sessão, parâmetros, estatísticas lentas, metadados |
| Mídia | UDP, fonte → receptor | vídeo, áudio, FEC |
| Retorno | UDP, receptor → fonte (porta de retorno da fonte) | NACK, relatórios, pedido de keyframe |

Fluxo resumido: descobrir → conectar controle → autenticar (HELLO/WELCOME) → receptor abre a porta UDP e confirma (READY) → fonte inicia a mídia → retorno contínuo → BYE ou queda.

## 3. Descoberta (mDNS)

- Serviço `_bsp._tcp.local.`, nome de instância = nome de exibição do aparelho (o mesmo de `NdiNaming`, p.ex. `BDSM (Scorpio)`), porta de controle (padrão 7070, pode mudar).
- Registros TXT (todos opcionais para o receptor, obrigatórios para a fonte publicar): `v=2`, `id=<uuid do aparelho>`, `name=<nome>`, `vc=h264,hevc` (vídeo suportado), `ac=aac,opus`, `res=1920x1080@30` (modo atual), `auth=link` (exige pareamento), `link=8080` (porta do BDSM Link), `st=idle|live`.
- A fonte só se anuncia **enquanto o BSP estiver habilitado**; sai da rede (retira o anúncio) ao desabilitar.
- Alternativa manual: `IP:porta` informado pelo usuário. O dock mostra apenas o nome da fonte, nunca o IP (mesma regra do NDI).

## 4. Canal de controle

TCP na porta anunciada. Mensagens: um objeto JSON por linha (`\n`), UTF-8, tamanho máximo **8 KiB** por linha (acima disso: erro e fechamento). Todo objeto tem `type`. Campos desconhecidos DEVEM ser ignorados (extensível).

### 4.1 Sessão e autenticação
`HELLO` (receptor → fonte):
```json
{"type":"HELLO","protocolVersion":2,"clientId":"obs-<uuid>","clientName":"OBS (PC)","nonce":"<16 bytes b64>",
 "caps":{"video":["h264","hevc"],"audio":["aac","opus"],"nack":true,"fec":true,"aead":true},
 "udpPort":50123,"auth":{"scheme":"link-token","proof":"<b64 HMAC-SHA256(Kt, nonceR||'BSP-HELLO')>"}}
```
- A autenticação reutiliza o **token de pareamento do BDSM Link** (o receptor já o tem, protegido por DPAPI no plugin). A fonte guarda **apenas `SHA-256(token)`** (é assim que o `LinkAuthManager` armazena), então a chave comum é `Kt = SHA-256(token)`: o receptor a calcula do token, a fonte a lê do armazenamento do cliente pareado. `proof = HMAC-SHA256(Kt, nonceR || "BSP-HELLO")`. O token **NÃO DEVE** trafegar nem ser registrado em log; `Kt` também não. A fonte localiza o cliente pelo `clientId` do HELLO e compara a prova em tempo constante.
- Sem `proof` válido: `ERROR {code:"AUTH"}` e fechamento (uma conexão sem autenticar vive no máximo 4 s). Máximo de **2 sessões** simultâneas; a terceira recebe `ERROR {code:"BUSY"}`.
- Pareamento inicial continua sendo o do Link (duplo consentimento no celular e no OBS). O BSP não cria outro fluxo de pareamento.

`WELCOME` (fonte → receptor), escolha final dos parâmetros:
```json
{"type":"WELCOME","protocolVersion":2,"sessionId":305419896,"deviceName":"Scorpio","nonce":"<16 bytes b64>",
 "video":{"codec":"h264","width":1920,"height":1080,"fps":30,"bitrateKbps":10000,"ssrc":1111,"pt":96,"sps":"<b64>","pps":"<b64>","orientation":0},
 "audio":{"codec":"aac","rate":48000,"channels":2,"ssrc":2222,"pt":97,"config":"<b64 AudioSpecificConfig>"},
 "net":{"mtu":1200,"latencyMs":80,"fecK":0,"nack":true,"feedbackPort":7071,"aead":true},
 "keyframeIntervalMs":2000}
```
`READY` (receptor → fonte): `{"type":"READY","udpPort":50123}` — a fonte começa a enviar para `IP_do_receptor:udpPort` (IP observado na conexão TCP).
Outras: `START`/`STOP` (a fonte pode pausar sem encerrar a sessão, p.ex. Monitor fechado), `BYE`, `ERROR {code,message}`, `HEARTBEAT {id,ts}` / `HEARTBEAT_ACK {id,ts}` (1 por segundo; queda após 5 s sem resposta; RTT = tempo até o ACK).

### 4.2 Metadados (opcionais)
- Fonte → receptor `META`: `{"type":"META","orientation":90,"lens":"1x","battery":73,"rec":false,"thermal":0}` quando mudam (no máximo 2 por segundo).
- Receptor → fonte `TALLY`: `{"type":"TALLY","state":"PROGRAM|PREVIEW|OFF"}`. O tally principal continua pelo BDSM Link; este é um atalho para uso sem o Link.
- Mudança de formato (resolução, codec, orientação com quadro novo): `FORMAT` (mesmos campos de `video`/`audio` do WELCOME) + novo SPS/PPS; o receptor DEVE reinicializar o decodificador.

### 4.3 Códigos de erro
`AUTH`, `BUSY`, `VERSION` (versão não suportada; a mensagem lista as suportadas), `CODEC` (sem codec em comum), `FORMAT`, `INTERNAL`, `RATE` (receptor excedeu o limite de mensagens).

## 5. Transporte de mídia (UDP)

### 5.1 Pacote
Cabeçalho **RTP padrão (RFC 3550), 12 bytes**, para que ferramentas existentes (Wireshark, FFmpeg com SDP) possam inspecionar: V=2, P=0, X=0, CC=0, M (último pacote do quadro), PT dinâmico, `seq` 16 bits por SSRC, `timestamp` (vídeo 90 kHz; áudio = taxa de amostragem), SSRC (vídeo e áudio distintos). Em seguida o payload.

- Tamanho máximo do datagrama UDP: **1252 bytes** (12 de RTP + 1200 de payload + 16 da tag AEAD, quando houver) para evitar fragmentação IP no Wi-Fi.
- Sem extensão de cabeçalho no v2.0.
- Pacotes de vídeo e áudio usam portas de destino iguais (`udpPort`) e SSRC diferentes (demultiplexação por SSRC).

### 5.2 Empacotamento
- **H.264:** RFC 6184, modo não entrelaçado (packetization-mode=1): NAL único, **STAP-A** para SPS+PPS, **FU-A** para NAL grandes. SPS/PPS DEVEM ser reenviados antes de cada IDR (a fonte já faz com `PREPEND_HEADER_TO_SYNC_FRAMES`).
- **HEVC:** RFC 7798 (NAL único, AP, FU). VPS/SPS/PPS antes de cada IRAP.
- **Áudio AAC-LC:** RFC 3640, modo `AAC-hbr` (`sizeLength=13; indexLength=3; indexDeltaLength=3`), 1024 amostras por quadro, 1 quadro por pacote. O `AudioSpecificConfig` vai no WELCOME.
- **Áudio Opus (opcional):** RFC 7587, quadros de 20 ms. Só se ambos declararem `opus` e o aparelho tiver codificador Opus por hardware/sistema.
- **FEC:** payload type próprio (ver 6.2).

### 5.3 Criptografia (AEAD)
- Quando `aead=true` (padrão se houver pareamento): payload cifrado com **AES-128-GCM**; o cabeçalho RTP (12 bytes) é o **AAD**; a tag de 16 bytes vai ao final.
- Chave por sessão: `K = HKDF-SHA256(ikm = Kt, salt = nonceR || nonceS, info = "BSP v2 key" || sessionId)` → 16 bytes. Nonce GCM de 12 bytes: `salt32(4 bytes derivados do HKDF) || ssrc(4) || seq(4 = rollover*65536 + seq)`.
- Proteção contra repetição: janela deslizante de 1024 pacotes por SSRC; rollover de 32 bits derivado do `seq` crescente.
- A criptografia é **opcional** e pode ser desligada (`aead=false`) para depuração; sem ela, a autenticação do controle continua exigida.
- Limites honestos: não há sigilo futuro (forward secrecy), pois a chave deriva de `Kt` compartilhado (e quem ler o armazenamento do celular conhece `Kt`); o modelo de ameaça é a LAN doméstica/de estúdio.

### 5.4 Envio espaçado (pacing) e prioridade
- Os pacotes de um quadro NÃO DEVEM sair em rajada única: distribuir ao longo de no máximo **1/3 do intervalo do quadro** (p.ex. ~11 ms a 30 fps).
- `DatagramSocket.setTrafficClass` com DSCP **AF41** (vídeo interativo) e **EF** (áudio); o efeito depende do roteador e do WMM do ponto de acesso **[não garantido]**.
- Buffer de envio limitado: se o envio travar por mais de 2 quadros, descartar quadros não-IDR antigos e pedir IDR (a fila NÃO DEVE crescer sem limite).

## 6. Recuperação de perda

### 6.1 Retorno (receptor → fonte, UDP para `feedbackPort`)
Pacote binário little-endian (cabeçalho comum `magic 'B','F'`, `version 2`, `type`, `len`):
| type | nome | corpo |
|---|---|---|
| 1 | REPORT | `ts_ms u32`, `highestSeqV u16`, `lossFracV u8 (0-255)`, `jitterMs u16`, `delayGradUs i16` (tendência do atraso de chegada), `bufferMs u16`, `recvKbps u16`, `lossFracA u8` (a cada **250 ms**) |
| 2 | NACK | `ssrc u32`, `baseSeq u16`, `bitmask u16` (RTCP Generic NACK) |
| 3 | PLI | `ssrc u32` (pede IDR) |
| 4 | SR_ECHO | eco do relatório de remetente da fonte para medir RTT/sincronismo |

A fonte envia, a cada 1 s, um **SR** no controle ou na própria mídia (mapeamento `NTP ↔ timestamp RTP` de vídeo e de áudio) para o receptor sincronizar A/V.

### 6.2 NACK (retransmissão seletiva)
- A fonte mantém um **anel de retransmissão** com os últimos **250 ms** de pacotes de vídeo (≈ 300 pacotes a 10 Mbps) e de áudio.
- Retransmissão = o MESMO datagrama (mesmo `seq`, mesmo AEAD) reenviado. Duplicatas são descartadas pelo receptor.
- O receptor DEVE enviar NACK **somente se o pacote ainda pode ser usado**: `tempo restante até o instante de reprodução > RTT/2 + 5 ms`. No máximo **2 NACK por pacote**, intervalo mínimo de **RTT + 10 ms**, e no máximo **200 pacotes/s** de NACK.
- A fonte limita retransmissões a **15% do bitrate** de saída (excedido: ignora NACK e pede IDR ao encoder se a perda persistir).

### 6.3 FEC (paridade XOR)
- Grupos de **K pacotes de vídeo consecutivos** (padrão **K=10**, faixa 4–16, ajustável pela fonte; 0 = desligado) geram **1 pacote de paridade** (XOR dos payloads, tamanhos normalizados) com PT próprio (98). Recupera **1 perda por grupo**; sobrecarga 1/K.
- Cabeçalho do pacote FEC (no início do payload): `baseSeq u16`, `K u8`, `lengthRecovery u16`, `tsRecovery u32`, `mRecovery u8`.
- Perdas em rajada: opcional **entrelaçamento de profundidade D=2** (dois grupos intercalados). **[DECISÃO]** validar com medição.
- A fonte liga o FEC **somente** quando a perda recente passa de **1%** e desliga após 10 s abaixo de 0,5% (para não gastar banda e bateria à toa).

### 6.4 Quadro-chave (IDR)
- Intervalo padrão de **2 s** (`keyframeIntervalMs`).
- `PLI` do receptor força IDR, no máximo **1 por 500 ms** (limite na fonte). O receptor só pede PLI quando um quadro não pôde ser reconstruído e o próximo IDR agendado está a mais de 300 ms.
- Intra-refresh periódico (sem IDR grande) **PODE** ser usado no futuro se o codificador suportar.

## 7. Adaptação de bitrate (na fonte)

Entrada: REPORT a cada 250 ms (perda, jitter, tendência de atraso, bufferMs), RTT do heartbeat. Saída: `MediaCodec.setParameters(PARAMETER_KEY_VIDEO_BITRATE)`.

Algoritmo (constantes iniciais, a calibrar **[DECISÃO]**):
1. `piso = 2 Mbps` (1080p) e `teto = bitrate escolhido pelo usuário` (padrão 10 Mbps).
2. **Redução multiplicativa:** se `lossFrac > 5%` **ou** `delayGrad > 0` por 2 relatórios seguidos **ou** `bufferMs` do receptor < 20 ms: `bitrate = max(piso, 0,85 × bitrate)`.
3. **Aumento:** se 12 relatórios seguidos (3 s) sem perda e sem tendência de atraso: `bitrate = min(teto, 1,05 × bitrate)`.
4. Mudanças no máximo **1 por segundo**; ao reduzir mais de 30% em 5 s, enviar um IDR.
5. **Estado térmico:** se `PowerManager.currentThermalStatus ≥ MODERATE`, reduz o teto em 30%; `≥ SEVERE`: 50%, e avisa o receptor via `META`.
6. Resolução/fps adaptativos (reduzir o quadro) ficam para depois da v2.0.

## 8. Áudio e sincronismo
- Padrão **AAC-LC 48 kHz estéreo, 96 kbps** (codificador do sistema, universal). **Opus** quando disponível e negociado.
- A fonte captura o áudio do `AudioRecord` (já existe, com seleção de dispositivo) e usa o mesmo relógio de tempo do vídeo (PTS em nanossegundos monotônicos → timestamps RTP).
- Receptor: alinha vídeo e áudio pelo SR (NTP↔RTP) e reproduz com **um atraso de reprodução comum** (o `latencyMs` do WELCOME ou o do jitter buffer adaptativo, o maior).

## 9. Receptor (requisitos mínimos)
- **Jitter buffer** adaptativo: alvo `max(minDelay, 2 × jitter + 5 ms)` limitado a [40, 250] ms. Presets: *baixa latência* (mín. 40 ms), *equilibrado* (80 ms, padrão), *estável* (150 ms).
- Reordenação: janela de **64 pacotes**; pacote atrasado além do instante de reprodução é descartado.
- Decodificação: libavcodec (H.264/HEVC por software ou aceleração do sistema) e AAC/Opus; troca de SPS/PPS ou `FORMAT` reinicializa o decodificador sem fechar a sessão.
- Entrega ao OBS: como **fonte assíncrona de vídeo e áudio** (`obs_source_output_video/audio`) com timestamps derivados do relógio da sessão; sem quadros por mais de 2 s: mostra "sem sinal" e tenta reconectar com recuo exponencial (1 s a 15 s).
- A fonte NÃO DEVE reiniciar a sessão ao girar o aparelho: a regra de orientação do app (quadro fixo com barras, `OutputOrientation`) vale também para o BSP; mudanças que alterem o tamanho do quadro usam `FORMAT`.

## 10. Segurança (resumo)
- Controle só com autenticação por prova HMAC do token de pareamento; 4 s para autenticar; até 2 sessões; limite de 20 mensagens/s por conexão.
- Mídia criptografada por padrão com AEAD; janela anti-repetição.
- O servidor NÃO DEVE responder a nenhuma mensagem de controle antes de autenticar, exceto `ERROR`.
- Entradas externas (JSON, binário de retorno, RTP) DEVEM passar por parsers com limites de tamanho e testes de fuzz.
- Registro (log) NUNCA contém token, chave ou IP completo do receptor.

## 11. Consumo e CPU (diretrizes para a fonte)
- Fluxo de vídeo: câmera → GL → `Surface` do `MediaCodec`; empacotamento em buffers reutilizados (sem alocação por pacote); 1 thread de envio; 1 thread de retorno.
- `WifiLock` em modo de alto desempenho **apenas** enquanto houver transmissão ativa; liberar ao parar.
- Estatísticas e relatórios a cada 250 ms em uma corrotina única; sem `Handler` por pacote.
- Prioridade: HEVC reduz a banda (menos tempo de rádio) à custa de um pouco mais de energia no codificador; **comparar por medição** (`dumpsys batterystats`, `dumpsys thermalservice`) antes de tornar HEVC o padrão.
- Metas **[ESTIMATIVA]**: ≤ 10% a mais de CPU do app do que a gravação 1080p30; bateria equivalente a uma gravação 1080p30 em HEVC.

## 12. Compatibilidade e versões
- `protocolVersion=2`. A fonte DEVE rejeitar `HELLO` de outra versão com `ERROR {code:"VERSION", supported:[2]}`.
- O v1 (push, cliente TCP) foi removido do código (ver 0.1, item 16).
- Extensões futuras entram como campos opcionais em `caps`/`WELCOME` e novos `type` (ignorados por quem não os conhece).

## 13. Métricas e plano de testes
Medições obrigatórias antes de declarar a Fase 2 concluída:
1. **Latência ponta a ponta** (vidro a vidro): cronômetro/LED na cena filmada, captura de tela no OBS; repetir em 5 GHz e 2,4 GHz, parado e andando pela casa.
2. **Perda e recuperação:** emular perda (1%, 3%, 10%, rajadas de 5 pacotes) com um emulador de rede no PC ou no roteador; medir quadros decodificados corretamente com NACK desligado, NACK, NACK + FEC.
3. **Adaptação:** degradar o canal (afastar do roteador, saturar com outro download) e registrar o tempo para reduzir o bitrate e voltar.
4. **Consumo:** `dumpsys batterystats --reset`, 30 min de transmissão 1080p30, comparar com a gravação; temperatura.
5. **Estabilidade:** 2 h contínuas; reconexão após queda do Wi-Fi; rotação do aparelho durante a transmissão.
6. **Segurança:** conexão sem prova, prova errada, repetição de pacote, JSON malformado (fuzz).
Testes automáticos: empacotador/desempacotador (H.264, HEVC, AAC) com vetores, FEC (recuperação de 1 perda por grupo em todas as posições), anel de retransmissão, política de NACK por prazo, controlador de bitrate (série sintética de relatórios), parser de controle e de retorno (fuzz), anti-repetição AEAD.

## 14. Fases e entregas
**Fase 1 — fazer funcionar** (FONTE implementada em 2026-10-07; receptor do OBS pendente)
- Fonte (app): servidor de controle (substitui o cliente v1), anúncio mDNS, autenticação por token do Link, WELCOME/READY, vídeo H.264 em RTP (reaproveitando o empacotador), áudio AAC, STAP-A para SPS/PPS, AEAD, tela do módulo "BSP" (ligar/desligar, estado, receptores conectados) no mesmo estilo da tela NDI.
- Receptor (OBS): fonte "BDSM (BSP)" no plugin Braga Link: descoberta, autenticação com o token já pareado, jitter buffer, decodificação (libavcodec), áudio, sincronismo, "sem sinal"/reconexão, botão no dock para criar a fonte na cena atual (como o botão da fonte NDI) e indicador de estado.
- Testes unitários dos blocos puros; teste de integração com um receptor simulado (Python) na pasta `scripts-python/` do Braga Link.
**Fase 2 — otimizar o Wi-Fi:** retorno binário, NACK, FEC, bitrate adaptativo, pacing, DSCP, estado térmico, HEVC opcional, métricas na tela, medições da seção 13.
**Fase 3 — compatibilidade (opcional):** saída RTSP ou SRT a partir do mesmo codificador para players sem o plugin.

## 15. Decisões em aberto
1. Opus por padrão em vez de AAC? (depende do codificador Opus nos aparelhos-alvo; padrão AAC-LC até medir.)
2. Entrelaçamento do FEC (D=2) vale o atraso extra? (medir.)
3. HEVC como padrão? (medir bateria e decodificação no PC; OBS/FFmpeg decodificam HEVC.)
4. Janela de retransmissão (250 ms) e limite de 15% do bitrate (calibrar.)
5. Porta de controle fixa (7070) ou dinâmica anunciada pelo mDNS? (v2.0: fixa por padrão, anunciada no mDNS.)
6. Receptor também como app de desktop independente do OBS? (fora do escopo até a Fase 3.)
