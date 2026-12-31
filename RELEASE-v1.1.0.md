# Cast360 v1.1.0

Primeira versão neste repositório (só v1.1.0 em diante).

- **Vídeo com player**: a aba Vídeo aceita link direto, HLS
  (.m3u8, ao vivo e AES-128) e página com player — o app procura
  o stream na página/iframe e manda pra TV, que mostra a fonte
  (`PLAYER`/`DIRETO`/`HLS` + site).
- **Atualização pelo GitHub**: o app procura ao abrir e a
  atualização é obrigatória quando há versão nova (offline abre
  normal); no Xbox, opção PROCURAR ATUALIZACAO no menu, com
  conferência de tamanho/SHA-256 e backup do XEX anterior.
- Espelhamento igual ao já provado (Fluidez instantâneo, barra
  sempre visível).

Instalar os dois: `cast360-v1.1.0-xbox.zip` (pasta `Cast360`
com `default.xex`) no Xbox e `Cast360-1.1.0.apk` por cima do
app atual no celular. Limites: sem DRM, sem login, sem DASH.
