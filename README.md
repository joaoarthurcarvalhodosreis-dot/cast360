# Cast360

Espelhar a tela do celular e receber vídeo na TV pelo Xbox 360
(homebrew receptor + app Android), num projeto só.

Este repositório começa na **v1.1.0** (versões anteriores não
estão aqui). A partir dela, app e Xbox se atualizam por este
repositório: o app procura atualização ao abrir (obrigatória
quando há versão nova; offline abre normal) e o Xbox pela opção
PROCURAR ATUALIZACAO do menu.

Na tela do Xbox, três opções:

1. **ESPELHAR A TELA** — nosso APK captura a tela
   (MediaProjection) e transmite JPEG + áudio PCM na rede de
   casa. Modos Fluidez (jogo, resposta instantânea), Equilibrado
   e Qualidade. Celular deitado preenche a TV; barra embaixo com
   fps/kbps/resolução sempre visível.
2. **CAST360** — receber vídeo: aba Vídeo do nosso APK, link
   direto (.mp4/.mkv/.webm/.mov), stream HLS (.m3u8, ao vivo e
   AES-128) ou **página com player** (o app acha o stream na
   página/iframe). O celular baixa/decodifica, converte para
   JPEG (máx. 960×540) + PCM e transmite; controles no controle
   do Xbox (A pausa, LB/RB ±10 s, D-pad volume, B para). A TV
   mostra a fonte (`PLAYER`/`DIRETO`/`HLS` + site).
3. **PROCURAR ATUALIZACAO** — consulta a release mais recente
   deste repositório (HTTPS com validação de certificado),
   confere tamanho e SHA-256 e instala com backup
   (`default.xex.bak`). Só roda quando escolhida.

- Descoberta UDP 47920, stream TCP 47921, Title ID `43415331`,
  pacote Android `com.cast360.app`.
- Xbox: `make` com o xexkit (DEVKITXENON do toolchain libxenon;
  ver `Makefile`).
- Android: `android/build-apk.sh`.
- Testes no PC: `bash host/teste_player_pc.sh`,
  `bash host/teste_update_pc.sh`, `python3 host/teste_pc.py`,
  `python3 host/teste_modos_pc.py`,
  `python3 host/teste_espelho_pc.py`.

Limitações honestas: sem DRM, sem login, sem DASH; player que
cifra o stream (ex.: YouTube protegido) não abre. Detalhes e
teste: `LEIA-ME.md`. Créditos: 1616Arth + Caju.
