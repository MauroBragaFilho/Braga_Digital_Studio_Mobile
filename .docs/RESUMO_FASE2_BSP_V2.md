# BSP v2, Fase 2: NACK, FEC e bitrate adaptativo (2026-12-07)

O contrato entre os dois lados está na seção **0.2** da `BSP_ESPECIFICACAO.md`. Ela fixa:
- a negociação;
- a FEC com SSRC próprio e o vetor de referência;
- as regras do NACK;
- o significado do REPORT;
- o controlador de bitrate.

A seção 0 também foi atualizada. Nada foi commitado.

## O que foi implementado

**BDSM (emissor)**
- **NACK**
  - Cada sessão tem um anel com os datagramas já cifrados dos últimos 250 ms: 1024 pacotes de vídeo e 64 de áudio, com memória fixa.
  - O NACK reenvia o mesmo datagrama, com o mesmo `seq` e a mesma tag.
  - Teto: as retransmissões ficam em até 15% dos bytes enviados à sessão no último 1 s. Se o teto barrar NACKs por mais de 500 ms, a fonte pede um IDR pelo limite do PLI.
  - O WELCOME leva `net.nack=true` quando o receptor declara `caps.nack`.
- **FEC**
  - Paridade XOR com K = 10 e PT 98, num SSRC próprio com `seq` por sessão.
  - O grupo fecha em 10 pacotes ou no fim do quadro.
  - Liga por sessão quando a perda passa de 1% e desliga depois de 10 s abaixo de 0,5%.
  - O vetor de referência da 0.2 bate byte a byte.
- **Bitrate adaptativo** (`MediaCodec.setParameters`)
  - Piso de 2 Mbps a 1080p; teto igual ao bitrate configurado.
  - Reduz × 0,85 se houver perda acima de 5%, `delayGrad > 0` em 2 REPORTs seguidos ou buffer abaixo de 20 ms.
  - Aumenta × 1,05 depois de 12 REPORTs limpos.
  - No máximo 1 mudança por segundo. Pede um IDR se reduzir mais de 30% em 5 s.
  - Térmico: o teto cai 30% em `MODERATE` e 50% em `SEVERE`.
- **Arquivos:**
  - novos: `BspRetransmit.kt`, `BspFec.kt` e `BspBitrateController.kt`, com testes;
  - integrados em `BspSender`, `BspControlServer`, `BspProtocol`, `BspVideoEncoder`, `BspMediaPipeline` e `BspManager`.

**Braga Link (receptor)**
- `caps.nack` e `caps.fec` passam a ir como `true` no HELLO.
- **NACK por prazo**
  - Só pede o pacote se o tempo restante até o receptor desistir dele for maior que RTT/2 + 5 ms.
  - No máximo 2 pedidos por pacote, com intervalo mínimo de RTT + 10 ms, e teto de 200 pacotes/s.
  - Com NACK, a janela de reordenação passa de 64 para 512 pacotes.
- **FEC:** aceita PT 98 e reconstrói 1 perda por grupo antes do desempacotador.
- **REPORT**
  - `delayGradUs` real a cada 250 ms (antes era fixo em 0).
  - A perda informada é a perda antes da recuperação, para a FEC e o bitrate verem o canal.
- **Plugin do OBS:** a thread de mídia envia os NACKs e usa o RTT do heartbeat.
- **Simulador Python:** atende NACK e gera FEC sob demanda. O `run-bsp-e2e.sh` compara as configurações no cenário de 3% de perda.
- **Correções encontradas no caminho:**
  - o total de perdas podia voltar para trás depois de um FORMAT;
  - o jitter contava retransmissões como chegada de quadro.

## Validação
- **BDSM:** 211 testes `bsp` (45 novos), 0 falhas; `ktlintCheck` limpo.
- **Braga Link:**
  - núcleo: 183 testes (13 novos) com g++ e com MSVC 19.44, sem avisos;
  - simulador: 49 testes;
  - `run-bsp-e2e.sh`: 7 cenários OK.

## Cenário de 3% de perda
Condições: 3% de perda, mais 5% de reordenação e jitter de 15 ms, a 800 kbps. São 6 s por execução, cerca de 180 quadros esperados. Rodou em 5 sementes.

| Receptor | Quadros entregues (média) | Faixa | Maior buraco | PLIs |
| :-- | :-- | :-- | :-- | :-- |
| Sem recuperação (Fase 1) | 61 de 180 (34%) | 21–42% | 0,7–2,5 s | 9–12 |
| Só NACK | 176 (98%) | 97–99% | 64–134 ms | 1–2 |
| Só FEC | 170 (94%) | 87–98% | 97–491 ms | 1–3 |
| **NACK + FEC** | **175 (97%)** | **91–99%** | **35–498 ms** | **0–2** |

- **Linha de base:** com a mesma semente do e2e, ela deu 21%, perto dos ~25% medidos antes.
- **NACK + FEC:**
  - em 3 das 5 sementes, nenhum PLI e buraco máximo de 44 ms;
  - os 498 ms vieram de perdas no primeiro segundo, antes de a FEC ligar.
- **Por que NACK + FEC não supera só NACK aqui:** em loopback o RTT é de cerca de 1 ms, então o NACK quase sempre chega a tempo. A FEC deve valer mais com RTT alto ou quando a própria retransmissão se perde. Isso ainda não foi medido.

## Limites e pendências
- **Nada testado em aparelho**, em Wi-Fi real nem no OBS. Os números acima são do simulador.
- O C++ do plugin (`src/`) não compila nesta máquina; só a CI do GitHub o compila. Instalar no OBS exige uma nova versão do Braga Link.
- **Risco da Fase 1 encontrado e corrigido** (BDSM, `BspCrypto.kt` e `BspSender.kt`):
  - acontecia com duas sessões, uma pausada pelo receptor (STOP) enquanto a outra transmitia mais de cerca de 32768 pacotes (uns 33 s a 10 Mbps);
  - o cifrador da sessão pausada estimava o rollover para trás e **reusava nonces do GCM**;
  - agora o índice da sessão pausada acompanha cada `seq` do fluxo. 3 testes novos (211 `bsp` no total); com a correção desligada, os 2 testes do defeito falham;
  - nenhum receptor nosso pede STOP; um receptor futuro que pause a si mesmo precisa tratar o salto de índice ao retomar (regra na 0.1 item 11).
- **Duas sessões do mesmo IP:** NACK, REPORT e o liga/desliga da FEC valem para as duas, como já acontecia com o PLI.
- A tela do app ainda não mostra os novos números (bitrate atual, NACKs, sessões com FEC).
