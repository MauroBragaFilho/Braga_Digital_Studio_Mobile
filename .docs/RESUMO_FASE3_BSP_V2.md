# BSP v2, Fase 3: BSP sem depender do NDI (2026-12-07)

Objetivo: tirar toda dependência do BSP em relação ao NDI, sem remover o NDI (isso fica para a Fase 4). Referência: `CONTEXTO_BSP_E_NDI.md`, seções 5.1 ("Acoplamentos com o BSP a desfazer") e 5.2. Nada foi commitado.

## BDSM (celular)

**Nome da fonte BSP**
- `NdiNaming` virou `DeviceNaming` (`core/.../domain/DeviceNaming.kt`): `MACHINE_NAME`, nome do aparelho e saneamento do nome.
- No `NdiNaming` ficou só o `configJson` do NDI, que sai na Fase 4.
- O BSP usa o próprio `BspSettings.cameraName`. O `MediaGraph`, o `BspViewModel` e o `BspManager` não leem mais o `ndiSettings`.
- **Continuidade:** enquanto o usuário não renomeia o BSP, o nome dele é o que ele já usava (o do NDI), para as fontes já criadas no OBS continuarem achando o celular. Na primeira vez que alguém renomeia o NDI, o nome atual do BSP fica gravado. Assim, renomear o NDI nunca renomeia o BSP.
- `setBspCameraName` passou a ser usado: a tela do BSP tem a linha "Nome da fonte", que abre um diálogo.
  - Com o BSP no ar, a fonte reinicia com o nome novo.
  - O OBS reencontra o celular pelo último IP conhecido.

**LinkState**
- Campo novo `bspStreamName`: o nome da fonte quando o BSP está no ar, `null` quando está desligado.
- Quem publica é o `BspManager` (pelo `LinkTelemetry.setBsp`), ao subir e ao parar a fonte. Não depende do NDI.
- O painel web do Link também mostra "BSP: nome".

**UI**
- O BSP saiu de Ajustes > Módulos e foi para a **barra inferior** (Início | NDI | BSP | Mídia | Ajustes) e para o **cartão da Home**, igual ao NDI.
- No HUD do Monitor há um chip **BSP**, que desliga com um toque, e a linha BSP ON/OFF no menu ⋮, no mesmo padrão do NDI.
- A tela do BSP mostra, durante a transmissão, o bloco **"Transmissão agora"**: bitrate atual do vídeo, pedidos de reenvio (NACK) e o FEC ligado, com quantos receptores.
- Os detalhes também mostram:
  - pacotes reenviados;
  - pedidos barrados pelo limite de 15%.

## Braga Link (plugin do OBS)

- **Nomes neutros:** `friendly_source_name` e `unique_source_name` foram para `core/source_naming.{hpp,cpp}`. O `bsp_link.cpp` não inclui mais o `ndi_link.hpp`.
- **Tally automático das fontes BSP** (`core/tally.*`). O mapeamento manual continua com precedência e o tally do NDI não mudou. A fonte `bdsm_bsp_source` casa assim:
  - **pela chave:** a fonte tem `link_key` gravada pelo dock (com `link_device == device`) e ela é igual à chave do celular ("host:porta"). Não depende do app novo;
  - **pelo nome**, se não houver chave válida: o nome do `device` é igual ao `bspStreamName` do celular, e só um celular anuncia esse nome.
  - Cena aninhada, grupo, item oculto, Modo Estúdio e transição funcionam como no NDI.
- **LinkState:** o plugin lê o `bspStreamName`. O cartão do dock fica **"Disponível"** com o BSP ou o NDI no ar. Antes, com o BSP ligado e o NDI desligado, mostrava "NDI desligado" em âmbar.
- **Dock:**
  - O botão principal "Adicionar ao OBS" agora cria a **fonte BSP** e não exige DistroAV.
  - O NDI virou o botão secundário "+ NDI". O aviso do DistroAV ficou só nele.
- **Fora do pedido:** o teste `bsp_crypto_reference_matches_system` lia além do fim do buffer (777 bytes para 1200) e falhava às vezes no MSVC. Foi corrigido.

## Validação
- **BDSM:** `testDebugUnitTest` em todos os módulos, **752 testes, 0 falhas**; `ktlintCheck` limpo. O Hilt do app compilou com o `BspManager` novo.
  - Testes novos: `DeviceNamingTest`, `LinkStateBspTest`, `BspViewModelTest` (o nome vem do BSP e não do NDI; renomear só grava quando muda) e regras novas no `BspScreenLogicTest`.
  - O baseline do ktlint do `feature-preview` só teve a linha ajustada (58 → 59), porque um import novo deslocou uma violação antiga.
- **Braga Link:** núcleo com **197 testes (14 novos), 0 falhas e 0 warnings**, em g++ e em MSVC 19.44.

## Limites e pendências
- **O `src/` do plugin (dock, grafo de cenas, gerenciador) não compila nesta máquina**: o primeiro compilador dele vai ser o CI.
- Nada foi testado em aparelho nem no OBS.
- Com três botões, o cartão do dock fica cerca de 60 px mais largo no mínimo. Ainda não foi visto na tela.
- **Para a Fase 4:**
  - Os dois botões do dock ainda gravam o mapeamento manual de tally. O do NDI grava sempre; o do BSP, se não houver um.
  - Com mapeamento, o tally segue o nome da fonte no OBS, e não a chave. Sugestão: parar de gravar o mapeamento.
  - O dock grava `device = "BDSM (<nome do aparelho>)"`; o certo agora seria o `bspStreamName`.
  - Celular listado duas vezes depois de trocar de IP: a fonte fica presa à chave antiga.
  - Bug antigo: a mensagem "Adicionado" do NDI usa um texto sem `%1`/`%2`.
- Continua do NDI, sem afetar o BSP: o `libbdsm-media.so` com o `NdiEngine`, o áudio do NDI condicionado ao "Mudo" e a telemetria de fps.

## Para o commit
- **Braga Link:** tudo o que está modificado é da Fase 3.
- **BDSM:** o working tree ainda tem trabalho de outra sessão (LUT, banco v5, `core-network/sharing`), que não entra.
  - Os arquivos da Fase 3 estão listados acima.
  - Só o `MediaGraph.kt` mistura as duas sessões. Para colocar no stage só a parte do BSP, use o patch `fase3_mediagraph_so_bsp.patch` (pasta de notas da sessão) com `git apply --cached`.
