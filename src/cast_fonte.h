// Cast360 -- interface da funcao CAST (receber video) do receptor.
//
// O menu do Xbox tem exatamente duas funcoes:
//   1. ESPELHAR A TELA  (nosso APK, MediaProjection -> JPEG+PCM)
//   2. CAST360          (receber video)
//
// A funcao 2 e desacoplada da fonte do video. Nesta versao (v1.0) a
// fonte e o nosso APK (aba Video: o celular decodifica o link direto
// e transmite JPEG+PCM pelo protocolo C3). O receptor compativel com
// o app oficial Web Video Caster (DLNA/UPnP, trabalho paralelo) entra
// DEPOIS nesta mesma funcao, sem refazer menu nem espelhamento: ele
// vira outra fonte alimentando o mesmo apresentador (quadro JPEG +
// audio PCM + titulo/estado), e os comandos do controle (pausa/seek/
// volume/parar) voltam para a fonte ativa.
//
// Encaixe do modulo WVC (src/wvc_dlna.* quando existir):
//   - wvc_iniciar(eventos) / wvc_parar() / wvc_tick() chamados pelo
//     loop principal quando a tela CAST esta ativa e a fonte e WVC;
//   - ele anuncia o renderer DLNA (SSDP/UPnP AVTransport), recebe a
//     URL do Web Video Caster e entrega quadro/audio pelos eventos
//     abaixo (a decodificacao continua fora do apresentador);
//   - comandos do controle chegam em wvc_comando("PAUSE"/"PLAY"/
//     "STOP"/"SEEK+10"/"SEEK-10"), mesmo vocabulario do tipo 8 atual;
//   - nada disso toca no protocolo de espelhamento (tipo 10 ESPELHAR,
//     modos Fluidez/Equilibrado/Qualidade, barra/HUD).
#ifndef CAST360_CAST_FONTE_H
#define CAST360_CAST_FONTE_H
#include <stdint.h>

// modo da sessao / funcao ativa (pacote tipo 10 no protocolo C3)
enum CastModo {
    CAST_MODO_NENHUM = 0,    // ainda nao dito (app antigo de video)
    CAST_MODO_ESPELHAR = 1,  // funcao 1: espelhar a tela (nosso APK)
    CAST_MODO_VIDEO = 2,     // funcao 2: Cast360 (receber video)
};

// fonte que alimenta a funcao CAST
enum CastFonte {
    CAST_FONTE_NENHUMA = 0,
    CAST_FONTE_APP_PROPRIO = 1,  // v1.0: aba Video do nosso APK (C3)
    CAST_FONTE_WVC_DLNA = 2,     // futuro: Web Video Caster oficial
};

// eventos que qualquer fonte de video entrega ao apresentador.
// quadro: JPEG completo (o apresentador decodifica em outra thread,
// so o mais novo; velho e descartado). audio: PCM s16le stereo
// 48 kHz com sequencia. titulo/estado: texto p/ o HUD do video.
struct CastEventos {
    void (*quadro_jpeg)(const uint8_t *jpeg, int len);
    void (*audio_pcm)(uint32_t seq, const uint8_t *pcm, int len);
    void (*titulo)(const char *txt);
    void (*estado)(int pos_seg, int dur_seg, int tocando);
};

#endif
