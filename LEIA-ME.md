# Cast360 v1.1.2 — vídeo mais fluido + atualização pelo GitHub

Novidades desta versão:

1. **Vídeo com player**: a aba Vídeo aceita link direto
   (.mp4/.mkv/.webm/.mov), stream HLS (.m3u8, inclusive ao vivo e
   com AES-128) **e página com player**: o app procura o vídeo
   dentro da página (og:video, player embutido/iframe, JWPlayer e
   afins) e manda pra TV. Na TV aparece a fonte
   (`PLAYER <site>`, `DIRETO <site>` ou `HLS <site>`).
2. **Atualização pelo GitHub**: o app procura atualização toda vez
   que abre e, havendo versão nova, ela é **obrigatória** (tela de
   atualização, sem "depois"; o toque final em Instalar é seu,
   porque o Android não instala sozinho). Sem internet, o app abre
   normal com um aviso discreto. No Xbox, a opção
   **PROCURAR ATUALIZACAO** no menu faz a mesma procura — só
   quando você escolhe, nada automático ao abrir.
3. Repositório novo e público, só da v1.1.0 em diante:
   `joaoarthurcarvalhodosreis-dot/cast360` no GitHub.

## Instalar (os dois juntos)

1. Xbox: copie a pasta `Cast360` (com `default.xex`, do
   `cast360-v1.1.0-xbox.zip`) para o Xbox, substituindo a antiga,
   e abra pela Aurora/XeXMenu. O menu mostra **CAST360 v1.1.0**
   com três opções: ESPELHAR A TELA, CAST360 e
   PROCURAR ATUALIZACAO.
2. Celular: instale `Cast360-1.1.0.apk` **por cima** do atual
   (mesmo app, mesma assinatura, sem limpar dados).
3. Celular e Xbox na mesma Wi-Fi.

## Testar (nesta ordem)

1. **O mesmo link da foto** (o que deu "Failed to instantiate
   extractor"): abra CAST360 no Xbox, aba Vídeo no app, cole o
   link e ENVIAR PRO XBOX. O estado no app mostra as etapas
   ("procurando o video na pagina...", "achei o player,
   abrindo...") e a TV mostra a fonte. Se falhar, mande **foto do
   estado do app e foto da TV**.
2. Um link direto .mp4 (continua funcionando como antes) e, se
   tiver, uma página com player qualquer e um .m3u8.
3. Espelhamento no Fluidez (não pode ter regredido) com foto da
   barra.
4. No Xbox, PROCURAR ATUALIZACAO: deve dizer que você já está na
   versão mais nova (v1.1.0) — foto da tela. No app, fechar e
   abrir de novo: procura atualização e abre normal.

A prova de verdade da auto-atualização só vem quando existir uma
v1.1.1 (ou maior) e o celular/Xbox atualizarem sozinhos a partir
desta v1.1.0.

## Limites honestos

- Não abre vídeo protegido por **DRM** (Widevine/FairPlay/
  SAMPLE-AES), página que pede **login/senha**, nem player que
  esconde/cifra o stream (ex.: YouTube com assinatura cifrada —
  só toca se houver formato público em claro). DASH (.mpd) ainda
  não é suportado. Nesses casos o app diz o que tentou e qual foi
  o limite.
- HLS ao vivo não tem voltar/avançar. Vídeo máx. 960×540, até
  ~30 fps (o celular converte); sincronia de áudio aproximada.
- Espelhamento: apps que bloqueiam captura aparecem pretos/sem
  áudio (limitação do Android).
- Rede local sem criptografia: só use na sua rede de casa.
- **Candidata a teste**: compilada e testada no PC (resolvedor de
  player com fixtures, HLS/AES-128/ao vivo/seek, lógica de
  atualização, protocolo), mas quem confirma é o seu celular e o
  seu Xbox.

## Rollback

APK 1.0.2 + XEX v1.0, arquivos intactos (nada foi sobrescrito).
App novo com XEX velho e app velho com XEX novo também funcionam
(o pacote novo de fonte é ignorado pelo XEX antigo).

---

## v1.1.1
- Capa Espelho360 na pasta art/ (Aurora GC/BK/GL43415331 + PNGs).
- Icone do app criado da capa (android/res/mipmap-*/ic_launcher.png).
- Video mais fluido: pacotes JPEG de 64 KB, buffer de envio 256 KB,
  quadro velho abandonado no meio do envio quando chega um novo e
  conversao pulada quando a rede esta atrasada.

## v1.1.2
- Fluidez do filme: no teste da v1.1.1 o Xbox gastava decode 35 ms +
  escala 29 ms por quadro e pulou 99 de 421 quadros.
- Xbox: escala dividida entre dois nucleos (metade das linhas em
  thread propria), buffer de audio menor e present_ms novo no ACK.
- Celular: quadro 832x468 (era 960x540), teto de 25 fps (filme),
  qualidade JPEG adaptativa pelo decode_ms do Xbox, quadro sai
  antes de esperar o audio e adianto de audio menor.
- Instale os dois juntos: APK por cima do atual e pasta Cast360
  substituindo a antiga. Rollback: v1.1.1.
