// Cast360 v1.1.0 -- receptor unificado para Xbox 360 (RGH): espelhar a
// tela do celular E receber video de link, num homebrew so (Arthur,
// 2026-12-31: Espelho360 v0.7 reprovada no console -- taxa de quadros
// baixa e barra embaixo da TV sumida -- e pedido de embutir o Cast360
// com o espelhamento, nome do projeto so Cast360).
//
// Base do espelhamento = Espelho360 v0.6 PROVADA (Fluidez perfeito/
// instantaneo, bom para jogos), pipeline intacto: decode JPEG em
// thread em outro nucleo dormindo 1 ms entre jobs, drenagem de rede
// ate 512 KB, buffer de recepcao de 256 KB, escala vizinho-mais-
// proximo hibrida da v0.6, audio com prioridade e buffer de jitter.
// NADA da v0.7 entrou (bilinear, degraus alem do teto, thread girando
// sem dormir, rcvbuf de 64 KB, despacho no meio da drenagem): a v0.7
// caiu de fps no console do Arthur e foi descartada inteira.
// Modo video: celular baixa/decodifica e transmite JPEG+PCM
// (H.264 direto sem XDK nao e viavel). v1.1.0: o app aceita link
// direto OU pagina com player (resolve o stream no celular, HLS
// incluido) e manda a fonte no pacote tipo 11 p/ a TV mostrar.
// Menu ganha PROCURAR ATUALIZACAO (GitHub, so quando escolhido;
// nada de rede/TLS automatico ao abrir).
//
// Barra/HUD do espelhamento: desenhada por ultimo, incondicional, em
// TODA apresentacao da tela espelhada, e a tela e reapresentada 2x/s
// mesmo sem quadro novo (tela parada/estatica) -- a barra nao depende
// de quadro novo para aparecer nem para atualizar fps/kbps.
//
// Protocolo unificado (rede local, sem criptografia -- so na sua rede):
//   UDP 47920: app manda "CAST360-PROCURA", Xbox responde
//              "CAST360|Xbox 360|47921" e anuncia a cada 2 s.
//   TCP 47921: pacotes [ 'C' '3' tipo:u8 tamanho:u32be ][payload]
//     App -> Xbox: 10 = modo da sessao, texto "ESPELHAR" ou "VIDEO",
//                  11 = fonte do video ("PLAYER <host>"/"DIRETO"/
//                       "HLS [AO VIVO] <host>"; app antigo nao manda,
//                       XEX antigo ignora),
//                       (primeiro pacote; troca de modo limpa a sessao),
//                  3 = espelhando: apresentacao "CELULAR <modelo>";
//                      video: titulo do video,
//                  4 = ping (espelhamento), 6 = pedaco de JPEG
//                      [seq:u32be offset:u32be total:u32be dados]
//                      (audio intercalado entre os pedacos),
//                  7 = audio PCM s16le stereo 48 kHz com [seq:u32be],
//                  9 = video: "POS <seg> DUR <seg> ESTADO <...>".
//     Xbox -> App: 5 = ACK texto 1x/s com estatisticas (o app de
//                      espelhamento adapta qualidade/fps por ele),
//                  8 = comando do controle: PAUSE/PLAY/STOP/SEEK+-10.
//   Sem pacote de modo (app Cast360 v0.1 antigo) = modo video.
//   Um celular por vez: conexao nova substitui a velha.
//
// Controles: menu A seleciona/B volta. Espelhando: B volta ao menu
// sem matar a sessao. Video: A pausa/continua, B para, LB/RB +-10 s,
// D-pad volume. Back+Start sai do homebrew.
// Atualizar XEX e APK juntos (app antigo do espelhamento nao acha
// mais este receptor: descoberta e magic mudaram p/ os do Cast360).
//
// net.h antes de qualquer header do newlib (fd_set/timeval colidem)
#ifndef _Static_assert
#define _Static_assert static_assert
#endif
#include <xbox360/xam/net.h>
#include <xbox360/xboxkrnl.h>  // ExCreateThread (v0.6)
#include <cstdint>
extern "C" int sprintf(char *, const char *, ...);
extern "C" void *memset(void *, int, __SIZE_TYPE__);
extern "C" void *memcpy(void *, const void *, __SIZE_TYPE__);
extern "C" void *memmove(void *, const void *, __SIZE_TYPE__);
extern "C" __SIZE_TYPE__ strlen(const char *);
extern "C" char *strcpy(char *, const char *);
extern "C" char *strstr(const char *, const char *);
#include "xex_runtime.h"
#include "xex_video.h"
#include "xex_input.h"
#include "xex_audio.h"

// Arena do decodificador (v0.6): dois slots de 8 MB, bump allocator.
// A thread de decodificacao e crua (sem TLS/CRT), entao o stb_image nao
// pode usar malloc/free nela; cada decode zera o slot e aloca em sequencia.
static uint8_t dec_arena[2][8 << 20];
static int dec_arena_off[2];
static volatile int dec_arena_slot = 0;
static void *arena_alloc(__SIZE_TYPE__ n) {
    int s = dec_arena_slot;
    n = (n + 15) & ~(__SIZE_TYPE__)15;
    if ((__SIZE_TYPE__)dec_arena_off[s] + n > sizeof(dec_arena[s]))
        return NULL;
    void *p = dec_arena[s] + dec_arena_off[s];
    dec_arena_off[s] += (int)n;
    return p;
}
static void *arena_realloc_sized(void *old, __SIZE_TYPE__ oldsz,
                                 __SIZE_TYPE__ newsz) {
    void *p = arena_alloc(newsz);
    if (p && old) memcpy(p, old, oldsz < newsz ? oldsz : newsz);
    return p;
}
#define STBI_MALLOC(sz) arena_alloc(sz)
#define STBI_REALLOC_SIZED(p, oldsz, newsz) arena_realloc_sized(p, oldsz, newsz)
#define STBI_FREE(p) ((void)(p))
// thread crua de decode nao tem TLS: stb sem thread-locals (so um decode
// por vez, na thread ou no fallback inline -- nunca os dois juntos)
#define STBI_NO_THREAD_LOCALS
#define STB_IMAGE_IMPLEMENTATION
#define STBI_ONLY_JPEG
#define STBI_NO_STDIO
#include "stb_image.h"
#include "fonte_ui.h"
#include "cast_fonte.h"  // interface da funcao CAST (fonte desacoplada)
// cstdio colide com o timeval do net.h: declara o minimo a mao
// (instalacao com fopen/rename fica em src/cast_upd_install.cpp)
extern "C" int snprintf(char *, __SIZE_TYPE__, const char *, ...);
extern "C" int memcmp(const void *, const void *, __SIZE_TYPE__);
extern "C" int strcmp(const char *, const char *);
#include "cast_upd.h"  // v1.1.0 PROCURAR ATUALIZACAO (so pelo menu)

static const int UDP_PORT = 47920;
static const int TCP_PORT = 47921;
static const char *NOME = "XBOX 360";

// ---------- fonte 5x7 (mesma do Free City, ASCII sem acento) ----------
struct Glyph { char ch; const char *rows; };
static const Glyph FONT[] = {
    {'A', ".###./#...#/#...#/#####/#...#/#...#/#...#"},
    {'B', "####./#...#/#...#/####./#...#/#...#/####."},
    {'C', ".####/#..../#..../#..../#..../#..../.####"},
    {'D', "####./#...#/#...#/#...#/#...#/#...#/####."},
    {'E', "#####/#..../#..../####./#..../#..../#####"},
    {'F', "#####/#..../#..../####./#..../#..../#...."},
    {'G', ".####/#..../#..../#.###/#...#/#...#/.###."},
    {'H', "#...#/#...#/#...#/#####/#...#/#...#/#...#"},
    {'I', ".###./..#../..#../..#../..#../..#../.###."},
    {'J', "..###/...#./...#./...#./...#./#..#./.##.."},
    {'K', "#...#/#..#./#.#../##.../#.#../#..#./#...#"},
    {'L', "#..../#..../#..../#..../#..../#..../#####"},
    {'M', "#...#/##.##/#.#.#/#.#.#/#...#/#...#/#...#"},
    {'N', "#...#/##..#/#.#.#/#..##/#...#/#...#/#...#"},
    {'O', ".###./#...#/#...#/#...#/#...#/#...#/.###."},
    {'P', "####./#...#/#...#/####./#..../#..../#...."},
    {'Q', ".###./#...#/#...#/#...#/#.#.#/#..#./.##.#"},
    {'R', "####./#...#/#...#/####./#.#../#..#./#...#"},
    {'S', ".####/#..../#..../.###./....#/....#/####."},
    {'T', "#####/..#../..#../..#../..#../..#../..#.."},
    {'U', "#...#/#...#/#...#/#...#/#...#/#...#/.###."},
    {'V', "#...#/#...#/#...#/#...#/#...#/.#.#./..#.."},
    {'W', "#...#/#...#/#...#/#.#.#/#.#.#/##.##/#...#"},
    {'X', "#...#/.#.#./..#../..#../..#../.#.#./#...#"},
    {'Y', "#...#/#...#/.#.#./..#../..#../..#../..#.."},
    {'Z', "#####/....#/...#./..#../.#.../#..../#####"},
    {'0', ".###./#..##/#.#.#/##..#/#...#/#...#/.###."},
    {'1', "..#../.##../..#../..#../..#../..#../.###."},
    {'2', ".###./#...#/....#/...#./..#../.#.../#####"},
    {'3', "#####/...#./..#../...#./....#/#...#/.###."},
    {'4', "...#./..##./.#.#./#..#./#####/...#./...#."},
    {'5', "#####/#..../####./....#/....#/#...#/.###."},
    {'6', "..#../.#.../#..../####./#...#/#...#/.###."},
    {'7', "#####/....#/..#../..#../.#.../.#.../.#..."},
    {'8', ".###./#...#/#...#/.###./#...#/#...#/.###."},
    {'9', ".###./#...#/#...#/.####/....#/...#./..#.."},
    {' ', "...../...../...../...../...../...../....."},
    {'.', "...../...../...../...../...../.##../.##.."},
    {',', "...../...../...../...../.##../.##../.#..."},
    {':', "...../.##../.##../...../.##../.##../....."},
    {'!', "..#../..#../..#../..#../..#../...../..#.."},
    {'?', ".###./#...#/....#/...#./..#../...../..#.."},
    {'/', "....#/....#/..#../..#../.#.../#..../#...."},
    {'-', "...../...../...../#####/...../...../....."},
    {'+', "...../..#../..#../#####/..#../..#../....."},
    {'%', "##..#/##.#./...#./..#../.#.../#.##./#..##"},
    {'(', "...#./..#../.#.../.#.../.#.../..#../...#."},
    {')', ".#.../..#../...#./...#./...#./..#../.#..."},
    {'>', "#..../.#.../..#../...#./..#../.#.../#...."},
    {'<', "....#/..#../.#.../#..../.#.../..#../....#"},
    {'=', "...../...../#####/...../#####/...../....."},
    {'_', "...../...../...../...../...../...../#####"},
    {'|', "..#../..#../..#../..#../..#../..#../..#.."},
};
static const char *glyph_rows(char ch) {
    static const char *table[128];
    static bool built = false;
    if (!built) {
        built = true;
        for (int i = 0; i < 128; i++) table[i] = FONT[36].rows;
        for (unsigned i = 0; i < sizeof(FONT) / sizeof(FONT[0]); i++)
            table[(unsigned char)FONT[i].ch] = FONT[i].rows;
    }
    if (ch >= 'a' && ch <= 'z') ch = (char)(ch - 'a' + 'A');
    return table[(unsigned char)ch & 127];
}

// ---------- desenho no framebuffer tiled ----------
static xex_frame F;
static void px(int x, int y, uint32_t c) {
    if (x < 0 || y < 0 || x >= F.window_width || y >= F.window_height) return;
    F.pixels[xex_video_tiled_index(F.window_x + x, F.window_y + y, F.pitch)] = c;
}
static void rect(int x, int y, int w, int h, uint32_t c) {
    for (int j = y; j < y + h; j++)
        for (int i = x; i < x + w; i++) px(i, j, c);
}
// Retangulo grande sem checar limite pixel a pixel (v0.3): recorta uma vez
// e escreve direto no indice tiled decomposto (conferido contra a formula
// original: indice = A(y) + (B(x) ^ ((y & 8) << 2))).
static int tiled_b(int x) {
    return ((x >> 5) << 10) + (x & 3) + (((x & 31) >> 2) << 3);
}
static int tiled_a(int y, int pitch) {
    return (y >> 5) * 32 * pitch + ((y & 1) << 2) + (((y & 31) >> 1) << 6);
}
static void rect_fast(int x, int y, int w, int h, uint32_t c) {
    if (x < 0) { w += x; x = 0; }
    if (y < 0) { h += y; y = 0; }
    if (x + w > F.window_width) w = F.window_width - x;
    if (y + h > F.window_height) h = F.window_height - y;
    if (w <= 0 || h <= 0) return;
    for (int j = 0; j < h; j++) {
        int ay = F.window_y + y + j;
        int base = tiled_a(ay, F.pitch);
        int yx = (ay & 8) << 2;
        for (int i = 0; i < w; i++)
            F.pixels[base + (tiled_b(F.window_x + x + i) ^ yx)] = c;
    }
}
static int text_w(const char *s, int scale) {
    return (int)strlen(s) * 6 * scale - scale;
}
static void text(int x, int y, const char *s, uint32_t c, int scale) {
    for (int i = 0; s[i]; i++) {
        const char *rows = glyph_rows(s[i]);
        for (int r = 0; r < 7; r++)
            for (int col = 0; col < 5; col++)
                if (rows[r * 6 + col] == '#')
                    rect(x + i * 6 * scale + col * scale, y + r * scale,
                         scale, scale, c);
    }
}
static void text_c(int y, const char *s, uint32_t c, int scale) {
    text((F.window_width - text_w(s, scale)) / 2, y, s, c, scale);
}

// ---------- interface estilo Xbox 360 (v0.4, foto do Arthur) ----------
static uint32_t ui_verde()  { return xex_video_rgb(82, 224, 0); }
static uint32_t ui_branco() { return xex_video_rgb(245, 245, 245); }
static uint32_t ui_preto()  { return xex_video_rgb(5, 5, 5); }
static uint32_t ui_cinza()  { return xex_video_rgb(170, 175, 180); }
static uint32_t ui_vermelho() { return xex_video_rgb(220, 30, 30); }

static const UiGlyph *ui_glyph(char ch) {
    if (ch >= 'a' && ch <= 'z') ch = (char)(ch - 'a' + 'A');
    for (unsigned i = 0; i < sizeof(UI_FONT) / sizeof(UI_FONT[0]); i++)
        if (UI_FONT[i].ch == ch) return &UI_FONT[i];
    return &UI_FONT[36];  // espaco
}
// largura do texto com altura de caixa alta = cap px
static int ui_text_w(const char *s, int cap) {
    int w = 0;
    for (int i = 0; s[i]; i++) w += ui_glyph(s[i])->adv;
    return w * cap / UI_CAP_H;
}
// desenha com a linha de base em y, misturando o alfa sobre o fundo
static void ui_text(int x, int y, const char *s, uint32_t c, int cap) {
    int pen = x;
    for (int i = 0; s[i]; i++) {
        const UiGlyph *g = ui_glyph(s[i]);
        if (g->data && g->w && g->h) {
            int dw = g->w * cap / UI_CAP_H, dh = g->h * cap / UI_CAP_H;
            int dx = pen + g->xoff * cap / UI_CAP_H;
            int dy = y + g->yoff * cap / UI_CAP_H;
            if (dw < 1) dw = 1;
            if (dh < 1) dh = 1;
            for (int j = 0; j < dh; j++) {
                int sy = j * g->h / dh;
                for (int k = 0; k < dw; k++) {
                    int sx = k * g->w / dw;
                    int a = g->data[sy * g->w + sx];
                    if (!a) continue;
                    int X = dx + k, Y = dy + j;
                    if (X < 0 || Y < 0 || X >= F.window_width ||
                        Y >= F.window_height) continue;
                    uint32_t *dst = &F.pixels[xex_video_tiled_index(
                        F.window_x + X, F.window_y + Y, F.pitch)];
                    if (a == 255) { *dst = c; continue; }
                    // mistura por canal (xex_video_rgb: b<<24|g<<16|r<<8|ff)
                    uint32_t bg = *dst;
                    int r = (int)(((c >> 8) & 255) * a +
                                  ((bg >> 8) & 255) * (255 - a)) / 255;
                    int gg = (int)(((c >> 16) & 255) * a +
                                   ((bg >> 16) & 255) * (255 - a)) / 255;
                    int b = (int)(((c >> 24) & 255) * a +
                                  ((bg >> 24) & 255) * (255 - a)) / 255;
                    *dst = xex_video_rgb(r, gg, b);
                }
            }
        }
        pen += g->adv * cap / UI_CAP_H;
    }
}
static void ui_text_c(int y, const char *s, uint32_t c, int cap) {
    ui_text((F.window_width - ui_text_w(s, cap)) / 2, y, s, c, cap);
}
static void ui_round_rect(int x, int y, int w, int h, int r, uint32_t c) {
    for (int j = 0; j < h; j++) {
        int inset = 0;
        int dy = j < r ? r - j : (j >= h - r ? j - (h - r - 1) : 0);
        if (dy > 0) {
            int v = r * r - dy * dy;
            int sq = 0;
            while ((sq + 1) * (sq + 1) <= v) sq++;
            inset = r - sq;
        }
        rect_fast(x + inset, y + j, w - 2 * inset, 1, c);
    }
}
static void ui_disc(int cx, int cy, int r, uint32_t c) {
    for (int j = -r; j <= r; j++) {
        int v = r * r - j * j, sq = 0;
        while ((sq + 1) * (sq + 1) <= v) sq++;
        rect_fast(cx - sq, cy + j, 2 * sq + 1, 1, c);
    }
}
// cabecalho igual ao da foto: CAST360 branco + versao verde + linha
// verde. Versao vem de UPD_CURRENT (update.h), a mesma que o
// atualizador compara com a tag do GitHub.
static void ui_header() {
    int W = F.window_width;
    rect_fast(0, 0, W, F.window_height, ui_preto());
    int cap = 54;
    int w1 = ui_text_w("CAST360", cap);
    int w2 = ui_text_w(" v" UPD_CURRENT, 40);
    int x = (W - w1 - w2) / 2;
    ui_text(x, 128, "CAST360", ui_branco(), cap);
    ui_text(x + w1, 128, " v" UPD_CURRENT, ui_verde(), 40);
    rect_fast(140, 168, W - 280, 3, ui_verde());
}
// rodape igual ao da foto: icone Xbox + SELECIONAR | B vermelho + VOLTAR
static void ui_footer(bool selecionar) {
    int W = F.window_width, H = F.window_height;
    rect_fast(60, H - 96, W - 120, 3, ui_verde());
    int cy = H - 52;
    if (selecionar) {
        ui_disc(108, cy - 8, 17, ui_verde());
        // X recortado em preto sobre a esfera
        for (int i = -11; i <= 11; i++) {
            rect_fast(108 + i - 2, cy - 8 + i - 2, 5, 5, ui_preto());
            rect_fast(108 + i - 2, cy - 8 - i - 2, 5, 5, ui_preto());
        }
        ui_text(140, cy, "SELECIONAR", ui_branco(), 24);
    }
    int bx = W - 250;
    ui_disc(bx, cy - 8, 17, ui_preto());
    for (int j = -17; j <= 17; j++)
        for (int i = -17; i <= 17; i++) {
            int d = i * i + j * j;
            if (d <= 17 * 17 && d >= 13 * 13)
                px(bx + i, cy - 8 + j, ui_vermelho());
        }
    ui_text(bx - ui_text_w("B", 22) / 2, cy, "B", ui_vermelho(), 22);
    ui_text(bx + 30, cy, "VOLTAR", ui_branco(), 24);
}

// ---------- rede (NetDll, mesmo caminho provado no Free City) ----------
static void fill_addr(sockaddr_in &a, uint32_t ip, uint16_t port) {
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    uint8_t *p = (uint8_t *)&a.sin_port;
    p[0] = (uint8_t)(port >> 8); p[1] = (uint8_t)port;
    uint8_t *b = (uint8_t *)&a.sin_addr.s_addr;
    b[0] = (uint8_t)(ip >> 24); b[1] = (uint8_t)(ip >> 16);
    b[2] = (uint8_t)(ip >> 8);  b[3] = (uint8_t)ip;
}
static void read_addr(const sockaddr_in &a, uint32_t &ip, uint16_t &port) {
    const uint8_t *p = (const uint8_t *)&a.sin_port;
    port = (uint16_t)(((uint16_t)p[0] << 8) | p[1]);
    const uint8_t *b = (const uint8_t *)&a.sin_addr.s_addr;
    ip = ((uint32_t)b[0] << 24) | ((uint32_t)b[1] << 16) |
         ((uint32_t)b[2] << 8) | b[3];
}
static void ip_str(uint32_t ip, char *buf) {
    sprintf(buf, "%u.%u.%u.%u", (ip >> 24) & 255, (ip >> 16) & 255,
            (ip >> 8) & 255, ip & 255);
}
static SOCKET mk_sock(int type, int proto, uint16_t port, bool broadcast) {
    SOCKET s = NetDll_socket(XNCALLER_TITLE, AF_INET, type, proto);
    if (s == INVALID_SOCKET) return s;
    int one = 1;
    if (broadcast)
        NetDll_setsockopt(XNCALLER_TITLE, s, SOL_SOCKET, SO_BROADCAST,
                          (PCSTR)&one, sizeof(one));
    NetDll_setsockopt(XNCALLER_TITLE, s, SOL_SOCKET, SO_INSECURE,
                      (PCSTR)&one, sizeof(one));
    NetDll_setsockopt(XNCALLER_TITLE, s, SOL_SOCKET, SO_LAN_ONLY,
                      (PCSTR)&one, sizeof(one));
    sockaddr_in a; fill_addr(a, 0, port);
    if (NetDll_bind(XNCALLER_TITLE, s, (const sockaddr *)&a, sizeof(a)) != 0) {
        NetDll_closesocket(XNCALLER_TITLE, s);
        return INVALID_SOCKET;
    }
    ULONG nb = 1;
    NetDll_ioctlsocket(XNCALLER_TITLE, s, FIONBIO, &nb);
    return s;
}
static uint32_t local_ip() {
    XNADDR xn; memset(&xn, 0, sizeof(xn));
    NetDll_XNetGetTitleXnAddr(XNCALLER_TITLE, &xn);
    const uint8_t *b = (const uint8_t *)&xn.ina.s_addr;
    return ((uint32_t)b[0] << 24) | ((uint32_t)b[1] << 16) |
           ((uint32_t)b[2] << 8) | b[3];
}
static uint64_t now_ms() {
    return xex_timebase() * 1000 / xex_timebase_freq();
}

// ---------- estado da sessao ----------
static unsigned char *img = NULL;      // RGB decodificado
static int img_w = 0, img_h = 0;
static bool img_new = false;
static char peer_name[64] = "";        // "CELULAR <modelo>" (espelhar)
static uint32_t peer_ip = 0;
// modo da sessao (pacote tipo 10): 0 = ainda nao dito (app antigo de
// video), 1 = espelhar a tela, 2 = video de link. tela_pedida: o
// processar_pacotes pede a troca de tela e o loop principal aplica
// (0 menu, 1 espelhar, 2 assistir, -1 nada).
static int sessao_modo = CAST_MODO_NENHUM;
static int cast_fonte = CAST_FONTE_APP_PROPRIO;  // ver cast_fonte.h
static int tela_pedida = -1;
static long frames_total = 0, bytes_total = 0;
static long sess_frames = 0, last_sess_frames = 0;
static int sessoes = 0, jpeg_ruins = 0;
static long quadros_pulados = 0;       // velhos descartados sem decodificar
static long audio_faltas = 0;          // buracos na sequencia do audio
static int decode_ms = 0, escala_ms = 0, present_ms = 0;
static char last_reason[128] = "";
static int fps_show = 0, kbps_show = 0;
// Cast360: estado do video vindo do app (tipos 3 e 9) + volume local
static char video_title[128] = "";
static char fonte_txt[96] = "";  // tipo 11: PLAYER/DIRETO/HLS + host
static int pos_seg = 0, dur_seg = 0;   // segundos (DUR 0 = desconhecida)
static bool tocando = true;            // ESTADO do app / otimismo local
static bool video_ativo = false;       // titulo ou quadro ja chegou
static bool hud_dirty = false;         // titulo/estado/volume mudou
static int volume = 100;               // 0..100, so neste Xbox

// ---------- audio com buffer de jitter (v0.3) ----------
// PCM stereo 48 kHz = 192000 bytes/s. Anel de bytes de ~1,36 s; so comeca
// a tocar com ~140 ms guardados e mantem o driver ~64 ms adiantado (12
// quadros de 5,33 ms; na v0.2 eram 6 = 32 ms, qualquer soluco da rede ou
// da decodificacao virava engasgo). Nunca enfileira silencio: se faltar
// PCM, o driver toca silencio sozinho e a gente reconstroi o pre-buffer
// em vez de inserir buraco no meio do audio.
static const int PCM_CAP = 262144;             // potencia de 2
static const int PCM_MASK = PCM_CAP - 1;
static const int PCM_BYTES_POR_MS = 192;
static const int AUDIO_PREBUFFER_MS = 110; // v1.1.2: menos atraso (faltas=0)
static const int AUDIO_DRIVER_QUADROS = 10;    // v1.1.2: ~53 ms no driver
static uint8_t pcm[PCM_CAP];
static int pcm_r = 0, pcm_w = 0, pcm_len = 0;
static bool audio_tocando = false;
static uint64_t audio_ultimo_pacote = 0;
static long audio_descartado = 0;              // bytes velhos jogados fora
static int pcm_ms() { return pcm_len / PCM_BYTES_POR_MS; }
static void pcm_push(const uint8_t *data, int len) {
    if (len <= 0) return;
    if (len >= PCM_CAP) { data += len - PCM_CAP; len = PCM_CAP; }
    if (pcm_len + len > PCM_CAP) {             // cheio: descarta o mais velho
        int drop = pcm_len + len - PCM_CAP;
        pcm_r = (pcm_r + drop) & PCM_MASK;
        pcm_len -= drop;
        audio_descartado += drop;
    }
    int first = PCM_CAP - pcm_w;
    if (first > len) first = len;
    memcpy(pcm + pcm_w, data, first);
    if (len > first) memcpy(pcm, data + first, len - first);
    pcm_w = (pcm_w + len) & PCM_MASK;
    pcm_len += len;
    audio_ultimo_pacote = now_ms();
}
static void audio_reset() {
    pcm_r = pcm_w = pcm_len = 0;
    audio_tocando = false;
}
static void audio_pump() {
    const int frame_bytes = XEX_AUDIO_FRAME_SAMPLES * 4;  // stereo s16
    if (!audio_tocando) {
        bool prebuffer_ok = pcm_ms() >= AUDIO_PREBUFFER_MS;
        bool fonte_parou = pcm_ms() >= 40 &&
                           now_ms() - audio_ultimo_pacote > 300;
        if (!prebuffer_ok && !fonte_parou) return;
        audio_tocando = true;
    }
    while ((int)xex_audio_queued() < AUDIO_DRIVER_QUADROS &&
           pcm_len >= frame_bytes) {
        float *fr = xex_audio_next();
        if (!fr) break;
        float ganho = volume / 100.0f;
        for (int i = 0; i < XEX_AUDIO_FRAME_SAMPLES; i++) {
            int16_t l = (int16_t)(pcm[pcm_r] | (pcm[(pcm_r + 1) & PCM_MASK] << 8));
            int16_t r = (int16_t)(pcm[(pcm_r + 2) & PCM_MASK] |
                                  (pcm[(pcm_r + 3) & PCM_MASK] << 8));
            pcm_r = (pcm_r + 4) & PCM_MASK;
            fr[i] = l / 32768.0f * ganho;
            fr[XEX_AUDIO_FRAME_SAMPLES + i] = r / 32768.0f * ganho;
        }
        pcm_len -= frame_bytes;
        xex_audio_queue();
    }
    // secou de vez: volta ao pre-buffer p/ nao tocar picado
    if (pcm_len < frame_bytes && xex_audio_queued() == 0 &&
        now_ms() - audio_ultimo_pacote > 500)
        audio_tocando = false;
}


// ---------- sessao / recepcao (v0.3: audio primeiro, quadro velho fora) ----------
static SOCKET cli_sock = INVALID_SOCKET;
static uint8_t rx_buf[1 << 20];
static int rx_len = 0, rx_off = 0;
static const int FRAME_CAP = 768 * 1024;
static uint8_t jpeg_buf[2][FRAME_CAP];  // montando um, decodificando outro
static int asm_buf = 0;
static uint8_t *frame_buf = jpeg_buf[0];
// thread de decodificacao (v0.6): 0 livre, 1 job, 2 resultado pronto
static volatile int dec_state = 0, dec_thread_ok = 0;
static volatile int dec_job_buf = 0, dec_job_len = 0, dec_job_slot = 0;
static volatile int dec_job_gen = 0, dec_res_gen = -1;
static volatile int dec_res_ok = 0, dec_res_w = 0, dec_res_h = 0;
static volatile int dec_res_ms = 0;
static unsigned char *dec_res_ptr = NULL;
static int img_slot = 0, sess_gen = 0;
static void dec_barrier() { __sync_synchronize(); }
extern "C" void dec_thread_main(void *) {
    dec_thread_ok = 1;
    for (;;) {
        if (dec_state != 1) { xex_sleep_ms(1); continue; }
        dec_barrier();
        int slot = dec_job_slot;
        dec_arena_slot = slot;
        dec_arena_off[slot] = 0;
        uint64_t t0 = now_ms();
        int w = 0, h = 0, comp = 0;
        unsigned char *d = stbi_load_from_memory(
            jpeg_buf[dec_job_buf], dec_job_len, &w, &h, &comp, 3);
        dec_res_ptr = d;
        dec_res_w = w; dec_res_h = h;
        dec_res_ok = d != NULL;
        dec_res_ms = (int)(now_ms() - t0);
        dec_res_gen = dec_job_gen;
        dec_barrier();
        dec_state = 2;
    }
}
extern "C" void dec_thread_entry(void *);
// Mesmo wrapper de ABI do console das threads do Free City (r14-r31).
asm(".section .text.dec_thread_entry,\"ax\",@progbits\n"
    ".globl dec_thread_entry\n"
    ".type dec_thread_entry,@function\n"
    ".balign 4\n"
    "dec_thread_entry:\n"
    "\tstwu 1,-0xe0(1)\n"
    "\tmflr 0\n"
    "\tstw 0,0x8(1)\n"
    "\tstd 14,0x50(1)\n\tstd 15,0x58(1)\n\tstd 16,0x60(1)\n"
    "\tstd 17,0x68(1)\n\tstd 18,0x70(1)\n\tstd 19,0x78(1)\n"
    "\tstd 20,0x80(1)\n\tstd 21,0x88(1)\n\tstd 22,0x90(1)\n"
    "\tstd 23,0x98(1)\n\tstd 24,0xa0(1)\n\tstd 25,0xa8(1)\n"
    "\tstd 26,0xb0(1)\n\tstd 27,0xb8(1)\n\tstd 28,0xc0(1)\n"
    "\tstd 29,0xc8(1)\n\tstd 30,0xd0(1)\n\tstd 31,0xd8(1)\n"
    "\tbl dec_thread_main\n"
    "\tld 14,0x50(1)\n\tld 15,0x58(1)\n\tld 16,0x60(1)\n"
    "\tld 17,0x68(1)\n\tld 18,0x70(1)\n\tld 19,0x78(1)\n"
    "\tld 20,0x80(1)\n\tld 21,0x88(1)\n\tld 22,0x90(1)\n"
    "\tld 23,0x98(1)\n\tld 24,0xa0(1)\n\tld 25,0xa8(1)\n"
    "\tld 26,0xb0(1)\n\tld 27,0xb8(1)\n\tld 28,0xc0(1)\n"
    "\tld 29,0xc8(1)\n\tld 30,0xd0(1)\n\tld 31,0xd8(1)\n"
    "\tlwz 0,0x8(1)\n"
    "\tmtlr 0\n"
    "\taddi 1,1,0xe0\n"
    "\tblr\n"
    ".size dec_thread_entry,.-dec_thread_entry\n");

// ---------- escala em dois nucleos (v1.1.2) ----------
// No teste do Arthur (v1.1.1, filme): decode 35 ms + escala 29 ms.
// O decode ja roda em thread; a escala (escrever 1280x720 no FB
// tiled) era o gargalo do loop principal. Agora metade das linhas
// vai p/ uma thread no processador 4 e metade fica no loop: as
// faixas sao disjuntas, img e mapas sao so leitura. Sem a thread,
// escala inteira no loop como antes.
static int sx_map[1920], col_map[2][1920];
static uint32_t packed_row[2][2048];
struct EscJob {
    const unsigned char *img;
    uint32_t *pixels;
    int img_w, img_h, dw, dh, ox, oy, vx0, vy0, vw, vh;
    int pitch, window_x, window_y;
    bool amplia;
};
static EscJob esc_job;
static volatile int esc_state = 0, esc_thread_ok = 0;  // 0 livre 1 job 2 pronto
static void escala_faixa(int metade) {  // metade -1 = tudo
    const EscJob &J = esc_job;
    int y0 = 0, y1 = J.vh;
    if (metade == 0) y1 = J.vh / 2;
    if (metade == 1) y0 = J.vh / 2;
    uint32_t *packed = packed_row[metade == 1 ? 1 : 0];
    int sy_ant = -1;
    for (int y = y0; y < y1; y++) {
        int sy = (J.vy0 + y) * J.img_h / J.dh;
        int ay = J.window_y + J.oy + J.vy0 + y;
        uint32_t *pix = J.pixels + tiled_a(ay, J.pitch);
        const int *col = col_map[(ay & 8) ? 1 : 0];
        if (J.amplia) {
            if (sy != sy_ant) {
                sy_ant = sy;
                const unsigned char *row = J.img + sy * J.img_w * 3;
                for (int i = 0; i < J.img_w; i++)
                    packed[i] = xex_video_rgb(row[i * 3], row[i * 3 + 1],
                                              row[i * 3 + 2]);
            }
            int x = 0;
            while (x < J.vw) {
                int sx = sx_map[x];
                uint32_t cor = packed[sx];
                int x2 = x + 1;
                while (x2 < J.vw && sx_map[x2] == sx) x2++;
                for (int k = x; k < x2; k++) pix[col[k]] = cor;
                x = x2;
            }
        } else {
            const unsigned char *row = J.img + sy * J.img_w * 3;
            for (int x = 0; x < J.vw; x++) {
                const unsigned char *pp = row + sx_map[x] * 3;
                pix[col[x]] = xex_video_rgb(pp[0], pp[1], pp[2]);
            }
        }
    }
}
extern "C" void esc_thread_main(void *) {
    esc_thread_ok = 1;
    for (;;) {
        if (esc_state != 1) { xex_sleep_ms(1); continue; }
        dec_barrier();
        escala_faixa(1);
        dec_barrier();
        esc_state = 2;
    }
}
extern "C" void esc_thread_entry(void *);
asm(".section .text.esc_thread_entry,\"ax\",@progbits\n"
    ".globl esc_thread_entry\n"
    ".type esc_thread_entry,@function\n"
    ".balign 4\n"
    "esc_thread_entry:\n"
    "\tstwu 1,-0xe0(1)\n"
    "\tmflr 0\n"
    "\tstw 0,0x8(1)\n"
    "\tstd 14,0x50(1)\n\tstd 15,0x58(1)\n\tstd 16,0x60(1)\n"
    "\tstd 17,0x68(1)\n\tstd 18,0x70(1)\n\tstd 19,0x78(1)\n"
    "\tstd 20,0x80(1)\n\tstd 21,0x88(1)\n\tstd 22,0x90(1)\n"
    "\tstd 23,0x98(1)\n\tstd 24,0xa0(1)\n\tstd 25,0xa8(1)\n"
    "\tstd 26,0xb0(1)\n\tstd 27,0xb8(1)\n\tstd 28,0xc0(1)\n"
    "\tstd 29,0xc8(1)\n\tstd 30,0xd0(1)\n\tstd 31,0xd8(1)\n"
    "\tbl esc_thread_main\n"
    "\tld 14,0x50(1)\n\tld 15,0x58(1)\n\tld 16,0x60(1)\n"
    "\tld 17,0x68(1)\n\tld 18,0x70(1)\n\tld 19,0x78(1)\n"
    "\tld 20,0x80(1)\n\tld 21,0x88(1)\n\tld 22,0x90(1)\n"
    "\tld 23,0x98(1)\n\tld 24,0xa0(1)\n\tld 25,0xa8(1)\n"
    "\tld 26,0xb0(1)\n\tld 27,0xb8(1)\n\tld 28,0xc0(1)\n"
    "\tld 29,0xc8(1)\n\tld 30,0xd0(1)\n\tld 31,0xd8(1)\n"
    "\tlwz 0,0x8(1)\n"
    "\tmtlr 0\n"
    "\taddi 1,1,0xe0\n"
    "\tblr\n"
    ".size esc_thread_entry,.-esc_thread_entry\n");
static int frame_len = 0, frame_total = 0;
static uint32_t frame_seq = 0;
static bool frame_receiving = false, frame_pending = false;
static long sess_pulados = 0, sess_faltas = 0;
static uint32_t audio_seq_esperado = 0;
static bool audio_seq_valido = false;
static char status_txt[128] = "AGUARDANDO O CELULAR...";

static uint32_t be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | p[3];
}

// Xbox -> app: ACK (tipo 5) e comandos do controle (tipo 8).
static void enviar_texto(int type, const char *txt) {
    if (cli_sock == INVALID_SOCKET) return;
    int len = (int)strlen(txt);
    if (len > 192) len = 192;
    uint8_t pkt[7 + 192];
    pkt[0] = 'C'; pkt[1] = '3'; pkt[2] = (uint8_t)type;
    pkt[3] = (uint8_t)(len >> 24); pkt[4] = (uint8_t)(len >> 16);
    pkt[5] = (uint8_t)(len >> 8);  pkt[6] = (uint8_t)len;
    memcpy(pkt + 7, txt, len);
    NetDll_send(XNCALLER_TITLE, cli_sock, (PCHAR)pkt, 7 + len, 0);
}

static void sessao_reset() {
    sess_gen++;  // resultado de decode da sessao velha e ignorado
    img = NULL; img_new = false;       // nao mostra quadro da sessao velha
    sessao_modo = CAST_MODO_NENHUM;
    tela_pedida = -1;
    peer_name[0] = 0;
    video_title[0] = 0;
    fonte_txt[0] = 0;
    pos_seg = dur_seg = 0;
    tocando = true;
    video_ativo = false;
    hud_dirty = true;
    if (dec_state == 2) dec_state = 0;  // resultado orfao nao trava a proxima
    rx_len = rx_off = 0;
    frame_len = frame_total = 0;
    frame_receiving = frame_pending = false;
    sess_pulados = 0;
    sess_faltas = 0;
    audio_seq_valido = false;
    audio_reset();
}

static void sessao_fechar(const char *status, const char *motivo) {
    if (cli_sock != INVALID_SOCKET)
        NetDll_closesocket(XNCALLER_TITLE, cli_sock);
    cli_sock = INVALID_SOCKET;
    strcpy(status_txt, status);
    strcpy(last_reason, motivo);
    last_sess_frames = sess_frames;
    sessao_reset();
}

// Titulo (tipo 3): a fonte da UI e ASCII maiuscula. Acentos UTF-8
// comuns (pt-BR) viram a letra sem acento; o resto vira um espaco so.
static char sem_acento(uint8_t b) {  // 2o byte de sequencia C3 xx
    if (b >= 0x80 && b <= 0x85) return 'A';
    if (b == 0x86) return 'A';
    if (b == 0x87) return 'C';
    if (b >= 0x88 && b <= 0x8B) return 'E';
    if (b >= 0x8C && b <= 0x8F) return 'I';
    if (b == 0x90) return 'D';
    if (b == 0x91) return 'N';
    if (b >= 0x92 && b <= 0x96) return 'O';
    if (b == 0x98) return 'O';
    if (b >= 0x99 && b <= 0x9C) return 'U';
    if (b == 0x9D || b == 0xBF) return 'Y';
    if (b == 0x9E) return 'T';
    if (b == 0x9F) return 'S';
    if (b >= 0xA0 && b <= 0xA5) return 'a';
    if (b == 0xA6) return 'a';
    if (b == 0xA7) return 'c';
    if (b >= 0xA8 && b <= 0xAB) return 'e';
    if (b >= 0xAC && b <= 0xAF) return 'i';
    if (b == 0xB0) return 'd';
    if (b == 0xB1) return 'n';
    if (b >= 0xB2 && b <= 0xB6) return 'o';
    if (b == 0xB8) return 'o';
    if (b >= 0xB9 && b <= 0xBC) return 'u';
    if (b == 0xBD) return 'y';
    if (b == 0xBE) return 't';
    return ' ';
}
static void guardar_texto(char *dest, int cap, const uint8_t *pl,
                          int len) {
    int c = 0;
    for (int i = 0; i < len && c < cap - 1; i++) {
        uint8_t ch = pl[i];
        char out;
        if (ch >= 32 && ch < 127) out = (char)ch;
        else if (ch == 0xC3 && i + 1 < len) out = sem_acento(pl[++i]);
        else if (ch >= 0xC0) {  // outra sequencia UTF-8: pula e espaca
            while (i + 1 < len && (pl[i + 1] & 0xC0) == 0x80) i++;
            out = ' ';
        } else continue;  // byte de continuacao/controle solto
        if (out == ' ' && (c == 0 || dest[c - 1] == ' ')) continue;
        dest[c++] = out;
    }
    while (c > 0 && dest[c - 1] == ' ') c--;
    dest[c] = 0;
}
static void guardar_titulo(const uint8_t *pl, int len) {
    guardar_texto(video_title, sizeof(video_title), pl, len);
    strcpy(status_txt, "CARREGANDO O VIDEO...");
    video_ativo = true;
    hud_dirty = true;
}
// Fonte do video (tipo 11, v1.1.0): "PLAYER <host>", "DIRETO
// <host>", "HLS [AO VIVO] <host>", "PROCURANDO PLAYER <host>".
// Mostrada na espera e no HUD; app antigo nao manda (fica vazio).
static void guardar_fonte(const uint8_t *pl, int len) {
    guardar_texto(fonte_txt, sizeof(fonte_txt), pl, len);
    hud_dirty = true;
}
// Numero de segundos do tipo 9: aceita "83", "83.5" e "83,5".
static int parse_seg(const char *p) {
    while (*p == ' ') p++;
    long v = 0;
    bool algum = false;
    while (*p >= '0' && *p <= '9') { v = v * 10 + (*p - '0'); p++; algum = true; }
    if (!algum) return -1;
    if (*p == '.' || *p == ',') {  // fracao: arredonda pelo 1o digito
        p++;
        if (*p >= '5' && *p <= '9') v++;
    }
    return (int)v;
}
// Estado (tipo 9): "POS <seg> DUR <seg> ESTADO <TOCANDO|PAUSADO>".
static void guardar_estado(const uint8_t *pl, int len) {
    char buf[128];
    int c = len < 127 ? len : 127;
    memcpy(buf, pl, c);
    buf[c] = 0;
    const char *p;
    int novo_pos = pos_seg, novo_dur = dur_seg;
    bool novo_tocando = tocando;
    if ((p = strstr(buf, "POS ")) != NULL) {
        int v = parse_seg(p + 4);
        if (v >= 0) novo_pos = v;
    }
    if ((p = strstr(buf, "DUR ")) != NULL) {
        int v = parse_seg(p + 4);
        if (v >= 0) novo_dur = v;
    }
    if (strstr(buf, "PAUSADO")) novo_tocando = false;
    else if (strstr(buf, "TOCANDO")) novo_tocando = true;
    if (novo_pos != pos_seg || novo_dur != dur_seg ||
        novo_tocando != tocando)
        hud_dirty = true;
    pos_seg = novo_pos; dur_seg = novo_dur; tocando = novo_tocando;
}

// Modo da sessao (tipo 10): "ESPELHAR" ou "VIDEO". Trocar de modo no
// meio da conexao limpa quadro/audio/estado do modo anterior e pede a
// tela certa; o outro modo nunca continua tocando por tras.
static void guardar_modo(const uint8_t *pl, int len) {
    char buf[32];
    int c = len < 31 ? len : 31;
    memcpy(buf, pl, c);
    buf[c] = 0;
    int novo = CAST_MODO_NENHUM;
    if (strstr(buf, "ESPELHAR")) novo = CAST_MODO_ESPELHAR;
    else if (strstr(buf, "VIDEO")) novo = CAST_MODO_VIDEO;
    if (!novo || novo == sessao_modo) {
        if (novo) tela_pedida = novo;  // garante a tela do modo
        return;
    }
    sessao_modo = novo;
    if (novo == CAST_MODO_VIDEO) cast_fonte = CAST_FONTE_APP_PROPRIO;
    sess_gen++;  // decode do modo velho e ignorado
    if (dec_state == 2) dec_state = 0;
    img = NULL; img_new = false;
    frame_pending = false;
    frame_receiving = false;
    video_title[0] = 0;
    fonte_txt[0] = 0;
    pos_seg = dur_seg = 0;
    tocando = true;
    video_ativo = false;
    if (novo == CAST_MODO_ESPELHAR) volume = 100;  // espelhar como na v0.6: sem ganho
    audio_reset();
    hud_dirty = true;
    tela_pedida = novo;
}

// Processa os pacotes completos ja recebidos. Audio entra no anel na hora;
// JPEG so e montado aqui -- a decodificacao fica para depois da drenagem,
// entao um quadro grande nunca atrasa o audio que veio atras dele, e se
// um quadro mais novo completar antes, o velho e descartado sem decodificar.
static void processar_pacotes() {
    while (rx_len - rx_off >= 7) {
        const uint8_t *h = rx_buf + rx_off;
        if (h[0] != 'C' || h[1] != '3') { rx_off++; continue; }
        int type = h[2];
        uint32_t len = be32(h + 3);
        if (len > sizeof(rx_buf) - 7) { rx_len = rx_off = 0; break; }
        if (rx_len - rx_off < 7 + (int)len) break;
        const uint8_t *pl = h + 7;
        if (type == 6 && len >= 12) {           // pedaco de JPEG
            uint32_t seq = be32(pl), off = be32(pl + 4), total = be32(pl + 8);
            int data = (int)len - 12;
            if (sessao_modo != CAST_MODO_ESPELHAR) video_ativo = true;
            if (total > 0 && total <= (uint32_t)FRAME_CAP) {
                if (!frame_receiving || seq != frame_seq) {
                    if (frame_pending) { sess_pulados++; quadros_pulados++; }
                    frame_pending = false;
                    frame_seq = seq;
                    frame_total = (int)total;
                    frame_len = 0;
                    frame_receiving = true;
                }
                if (frame_receiving && (int)off == frame_len &&
                    frame_len + data <= frame_total) {
                    memcpy(frame_buf + frame_len, pl + 12, data);
                    frame_len += data;
                    if (frame_len == frame_total) {
                        frame_pending = true;
                        frame_receiving = false;
                    }
                } else if (frame_receiving && (int)off > frame_len) {
                    frame_receiving = false;    // buraco: espera o proximo
                    jpeg_ruins++;
                }
            }
        } else if (type == 7 && len > 4) {      // audio com sequencia
            uint32_t seq = be32(pl);
            if (audio_seq_valido && seq != audio_seq_esperado) {
                uint32_t falta = seq - audio_seq_esperado;
                if (falta < 10000) {
                    sess_faltas += falta;
                    audio_faltas += falta;
                }
            }
            audio_seq_esperado = seq + 1;
            audio_seq_valido = true;
            // espelhando o audio sempre entra (v0.6); no video
            // pausado ele e descartado p/ nao tocar atrasado
            if (sessao_modo == CAST_MODO_ESPELHAR || tocando)
                pcm_push(pl + 4, (int)len - 4);
        } else if (type == 10) {                // modo da sessao
            guardar_modo(pl, (int)len);
        } else if (type == 3) {
            if (sessao_modo == CAST_MODO_ESPELHAR) {             // apresentacao
                int c = len < 63 ? (int)len : 63;
                memcpy(peer_name, pl, c);
                peer_name[c] = 0;
            } else {                            // titulo do video
                guardar_titulo(pl, (int)len);
            }
        } else if (type == 9 && sessao_modo != CAST_MODO_ESPELHAR) {  // POS/DUR/ESTADO
            guardar_estado(pl, (int)len);
        } else if (type == 11 && sessao_modo != CAST_MODO_ESPELHAR) {
            guardar_fonte(pl, (int)len);
        }
        rx_off += 7 + (int)len;
    }
    if (rx_off == rx_len) {
        rx_off = rx_len = 0;
    } else if (rx_off > 262144) {
        memmove(rx_buf, rx_buf + rx_off, rx_len - rx_off);
        rx_len -= rx_off;
        rx_off = 0;
    }
}

static void fmt_tempo(char *buf, int seg) {
    if (seg < 0) { strcpy(buf, "--:--"); return; }
    if (seg >= 3600)
        sprintf(buf, "%d:%02d:%02d", seg / 3600, (seg / 60) % 60, seg % 60);
    else
        sprintf(buf, "%d:%02d", seg / 60, seg % 60);
}

int main(int, char **) {
    xex_video_force_width = 1280;
    xex_video_force_height = 720;
    if (xex_video_init() != 0) {
        xex_notify(xex_video_error());
        xex_sleep_ms(3000);
        return 1;
    }
    xex_audio_open();
    {   // v0.6: decode JPEG em outro nucleo (hw thread 2); se nao criar,
        // o loop decodifica inline como na v0.5
        HANDLE th = NULL; ULONG tid = 0;
        ExCreateThread(&th, 256 * 1024, &tid, NULL,
                       (PKSTART_ROUTINE)dec_thread_entry, NULL,
                       EX_CREATE_FLAG_PROCESSOR2);
        HANDLE th2 = NULL; ULONG tid2 = 0;  // v1.1.2: escala
        ExCreateThread(&th2, 256 * 1024, &tid2, NULL,
                       (PKSTART_ROUTINE)esc_thread_entry, NULL,
                       EX_CREATE_FLAG_PROCESSOR4);
    }

    XNetStartupParams params;
    memset(&params, 0, sizeof(params));
    params.cfgSizeOfStruct = (BYTE)sizeof(params);
    params.cfgFlags = XNET_STARTUP_BYPASS_SECURITY;
    if (NetDll_XNetStartup(XNCALLER_TITLE, &params) != 0)
        NetDll_XNetStartup(XNCALLER_TITLE, NULL);
    WSADATA wsa; memset(&wsa, 0, sizeof(wsa));
    NetDll_WSAStartup(XNCALLER_TITLE, 0x0202, &wsa);

    SOCKET udp = mk_sock(SOCK_DGRAM, IPPROTO_UDP, UDP_PORT, true);
    SOCKET srv = mk_sock(SOCK_STREAM, IPPROTO_TCP, TCP_PORT, false);
    if (srv != INVALID_SOCKET) NetDll_listen(XNCALLER_TITLE, srv, 4);

    uint64_t t_announce = 0, t_stat = now_ms(), t_last_rx = 0, t_ack = 0;
    long stat_frames = 0, stat_bytes = 0;

    // desenho sob demanda (v0.3): nada de redesenhar a tela inteira a cada
    // volta do loop disputando CPU com rede e audio
    bool wait_dirty = true;
    char shown_status[128] = "", shown_reason[128] = "";
    uint32_t shown_ip = 0xFFFFFFFFu;
    // telas da interface
    enum { TELA_MENU, TELA_ESPELHAR, TELA_ASSISTIR, TELA_ATUALIZAR };
    int tela = TELA_MENU, menu_sel = 0;
    uint16_t prev_btn = 0;
    uint64_t t_repeat = 0, t_redraw = 0, t_hud = 0;
    bool mirror_dirty = false;
    int bars_cleared = 0;
    int geo_key[6] = {0, 0, 0, 0, 0, 0};
    int map_key[4] = {0, 0, 0, 0};

    for (;;) {
        xex_pad pad;
        xex_input_get(0, &pad);
        if ((pad.buttons & XEX_PAD_BACK) && (pad.buttons & XEX_PAD_START) &&
            !xex_video_guide_visible())
            break;
        uint64_t t_in = now_ms();
        uint16_t pressed = (uint16_t)(pad.buttons & ~prev_btn);
        prev_btn = pad.buttons;
        // D-pad ou analogico esquerdo, com repeticao ao segurar
        int nav = 0;
        if (pressed & XEX_PAD_UP) nav = -1;
        if (pressed & XEX_PAD_DOWN) nav = 1;
        if (!nav && t_in >= t_repeat) {
            if ((pad.buttons & XEX_PAD_UP) || pad.ly > 16000) nav = -1;
            if ((pad.buttons & XEX_PAD_DOWN) || pad.ly < -16000) nav = 1;
            if (nav) t_repeat = t_in + 180;
        }
        if (pressed & (XEX_PAD_UP | XEX_PAD_DOWN)) t_repeat = t_in + 380;
        if (tela == TELA_MENU) {
            if (pressed & XEX_PAD_B) break;  // VOLTAR no menu: sai
            if (nav) {
                menu_sel = (menu_sel + nav + 3) % 3;
                wait_dirty = true;
            }
            if (pressed & XEX_PAD_A) {
                // duas funcoes + procurar atualizacao (v1.1.0; a
                // procura so comeca aqui, nunca ao abrir)
                if (menu_sel == 0) { tela = TELA_ESPELHAR; mirror_dirty = true; bars_cleared = 0; }
                else if (menu_sel == 1) { tela = TELA_ASSISTIR; mirror_dirty = true; bars_cleared = 0; }
                else {
                    tela = TELA_ATUALIZAR;
                    mirror_dirty = true; bars_cleared = 0;
                    cupd_start_check();
                }
                wait_dirty = true;
            }
        } else if (tela == TELA_ESPELHAR) {
            if (pressed & XEX_PAD_B) {
                // volta ao menu; a sessao continua viva (v0.6)
                tela = TELA_MENU;
                wait_dirty = true;
            }
        } else if (tela == TELA_ASSISTIR) {
            bool no_video = cli_sock != INVALID_SOCKET && video_ativo;
            if ((pressed & XEX_PAD_A) && no_video) {
                if (tocando) {
                    enviar_texto(8, "PAUSE");
                    tocando = false;
                    audio_reset();  // silencia ja, sem tocar o buffer
                } else {
                    enviar_texto(8, "PLAY");
                    tocando = true;
                }
                hud_dirty = true;
            }
            if ((pressed & XEX_PAD_LB) && no_video) {
                enviar_texto(8, "SEEK-10");
                pos_seg = pos_seg > 10 ? pos_seg - 10 : 0;
                audio_reset();
                hud_dirty = true;
            }
            if ((pressed & XEX_PAD_RB) && no_video) {
                enviar_texto(8, "SEEK+10");
                pos_seg += 10;
                if (dur_seg > 0 && pos_seg > dur_seg) pos_seg = dur_seg;
                audio_reset();
                hud_dirty = true;
            }
            if (pressed & XEX_PAD_UP) {
                volume = volume < 90 ? volume + 10 : 100;
                hud_dirty = true;
            }
            if (pressed & XEX_PAD_DOWN) {
                volume = volume > 10 ? volume - 10 : 0;
                hud_dirty = true;
            }
            if (pressed & XEX_PAD_B) {
                if (no_video) {
                    // para o video e volta a espera, sem derrubar a
                    // conexao: o app pode mandar outro video em seguida
                    enviar_texto(8, "STOP");
                    video_ativo = false;
                    img = NULL; img_new = false;
                    video_title[0] = 0;
                    fonte_txt[0] = 0;
                    pos_seg = dur_seg = 0;
                    tocando = true;
                    frame_pending = false;
                    frame_receiving = false;
                    audio_reset();
                    strcpy(status_txt,
                           "PARADO. ESCOLHA OUTRO VIDEO NO APP.");
                    hud_dirty = true;
                    wait_dirty = true;
                } else {
                    tela = TELA_MENU;
                    wait_dirty = true;
                }
            }
        } else if (tela == TELA_ATUALIZAR) {
            if (g_cupd_state == CUPD_AVAILABLE) {
                if (pressed & XEX_PAD_A) {
                    cupd_start_download();
                    wait_dirty = true;
                } else if (pressed & XEX_PAD_B) {
                    tela = TELA_MENU;
                    wait_dirty = true;
                }
            } else if (g_cupd_state == CUPD_CHECKING ||
                       g_cupd_state == CUPD_DOWNLOADING) {
                if (pressed & XEX_PAD_B) {
                    g_cupd_cancel = 1;  // cancela; nada e instalado
                    tela = TELA_MENU;
                    wait_dirty = true;
                }
            } else if (g_cupd_state == CUPD_MSG ||
                       g_cupd_state == CUPD_DONE) {
                if (pressed & XEX_PAD_A) {
                    cupd_start_check();  // tentar de novo
                    wait_dirty = true;
                } else if (pressed & XEX_PAD_B) {
                    tela = TELA_MENU;
                    wait_dirty = true;
                }
            }
            // CUPD_INSTALLING: espera (thread principal instala)
        } else if (pressed & XEX_PAD_B) {
            tela = TELA_MENU;
            wait_dirty = true;
        }

        uint64_t t = now_ms();
        uint32_t my_ip = local_ip();

        // descoberta: responde procura e anuncia de tempos em tempos
        if (udp != INVALID_SOCKET) {
            char buf[256];
            sockaddr_in from; INT fl = sizeof(from);
            int n = NetDll_recvfrom(XNCALLER_TITLE, udp, buf, sizeof(buf) - 1,
                                    0, (sockaddr *)&from, &fl);
            if (n > 0) {
                buf[n] = 0;
                if (strstr(buf, "CAST360-PROCURA")) {
                    char rep[96];
                    int rl = sprintf(rep, "CAST360|Xbox 360|%d", TCP_PORT);
                    NetDll_sendto(XNCALLER_TITLE, udp, rep, rl, 0,
                                  (const sockaddr *)&from, fl);
                }
            }
            if (t - t_announce > 2000) {
                t_announce = t;
                char rep[96];
                int rl = sprintf(rep, "CAST360|Xbox 360|%d", TCP_PORT);
                sockaddr_in bc; fill_addr(bc, 0xFFFFFFFFu, UDP_PORT);
                NetDll_sendto(XNCALLER_TITLE, udp, rep, rl, 0,
                              (const sockaddr *)&bc, sizeof(bc));
            }
        }

        // aceita um celular por vez; conexao nova substitui a velha
        if (srv != INVALID_SOCKET) {
            sockaddr_in from; INT fl = sizeof(from);
            SOCKET c = NetDll_accept(XNCALLER_TITLE, srv,
                                     (sockaddr *)&from, &fl);
            if (c != INVALID_SOCKET) {
                if (cli_sock != INVALID_SOCKET) {
                    strcpy(last_reason, "NOVA CONEXAO SUBSTITUIU A VELHA");
                    last_sess_frames = sess_frames;
                    NetDll_closesocket(XNCALLER_TITLE, cli_sock);
                }
                ULONG nb = 1;
                NetDll_ioctlsocket(XNCALLER_TITLE, c, FIONBIO, &nb);
                int one = 1;
                NetDll_setsockopt(XNCALLER_TITLE, c, SOL_SOCKET, SO_INSECURE,
                                  (PCSTR)&one, sizeof(one));
                int rcvbuf = 262144;
                NetDll_setsockopt(XNCALLER_TITLE, c, SOL_SOCKET, SO_RCVBUF,
                                  (PCSTR)&rcvbuf, sizeof(rcvbuf));
                cli_sock = c;
                sessao_reset();
                sess_frames = 0;
                sessoes++;
                t_last_rx = t; t_ack = t;
                uint16_t pp; read_addr(from, peer_ip, pp);
                char ips[20]; ip_str(peer_ip, ips);
                sprintf(status_txt, "CONECTADO: %s", ips);
                bars_cleared = 0;
                // a tela certa vem com o pacote de modo (tipo 10);
                // app antigo de video cai em ASSISTIR ao mandar titulo
                mirror_dirty = true;
                wait_dirty = true;
            }
        }

        // drena a rede: audio entra primeiro, JPEG decodifica depois
        bool decoded_new = false;
        if (cli_sock != INVALID_SOCKET) {
            int drenado = 0;
            for (;;) {
                if (rx_len >= (int)sizeof(rx_buf)) {
                    processar_pacotes();
                    if (rx_len >= (int)sizeof(rx_buf)) { rx_len = rx_off = 0; }
                }
                int espaco = (int)sizeof(rx_buf) - rx_len;
                if (espaco > 65536) espaco = 65536;
                int n = NetDll_recv(XNCALLER_TITLE, cli_sock,
                                    (PCHAR)rx_buf + rx_len, espaco, 0);
                if (n > 0) {
                    rx_len += n;
                    bytes_total += n;
                    stat_bytes += n;
                    drenado += n;
                    t_last_rx = t;
                    processar_pacotes();
                    audio_pump();
                    if (drenado >= 512 * 1024) break;  // respira: tela/audio
                } else if (n == 0) {
                    sessao_fechar("CELULAR SAIU. AGUARDANDO RECONEXAO...",
                                  "CELULAR FECHOU A CONEXAO");
                    break;
                } else {
                    int err = NetDll_WSAGetLastError(XNCALLER_TITLE);
                    if (err != 10035) {
                        char motivo[128];
                        sprintf(motivo, "ERRO DE REDE NO XBOX (CODIGO %d)", err);
                        sessao_fechar("ERRO DE REDE. AGUARDANDO RECONEXAO...",
                                      motivo);
                    }
                    break;
                }
            }
            // so o quadro mais novo decodifica; os velhos ja foram pulados.
            // v0.6: entrega o JPEG p/ a thread de decode e segue drenando/
            // apresentando; o resultado e colhido quando ficar pronto.
            if (cli_sock != INVALID_SOCKET && frame_pending &&
                dec_state == 0) {
                audio_pump();
                if (dec_thread_ok) {
                    dec_job_buf = asm_buf;
                    dec_job_len = frame_total;
                    dec_job_slot = img_slot ^ 1;
                    dec_job_gen = sess_gen;
                    asm_buf ^= 1;
                    frame_buf = jpeg_buf[asm_buf];
                    frame_pending = false;
                    frame_receiving = false;
                    dec_barrier();
                    dec_state = 1;
                } else {  // fallback inline (thread nao criou)
                    int slot = img_slot ^ 1;
                    dec_arena_slot = slot;
                    dec_arena_off[slot] = 0;
                    uint64_t t0 = now_ms();
                    int w, h, comp;
                    unsigned char *d = stbi_load_from_memory(
                        frame_buf, frame_total, &w, &h, &comp, 3);
                    decode_ms = (int)(now_ms() - t0);
                    frame_pending = false;
                    if (d) {
                        img = d; img_w = w; img_h = h; img_new = true;
                        img_slot = slot;
                        frames_total++; stat_frames++; sess_frames++;
                        decoded_new = true;
                    } else jpeg_ruins++;
                }
                audio_pump();
            }
            if (dec_state == 2) {  // colhe o decode da thread
                dec_barrier();
                if (dec_res_gen == sess_gen && cli_sock != INVALID_SOCKET) {
                    decode_ms = dec_res_ms;
                    if (dec_res_ok) {
                        img = dec_res_ptr;
                        img_w = dec_res_w; img_h = dec_res_h;
                        img_new = true;
                        img_slot = dec_job_slot;
                        frames_total++; stat_frames++; sess_frames++;
                        decoded_new = true;
                    } else jpeg_ruins++;
                }
                dec_state = 0;
            }
        }

        // troca de tela pedida pelo pacote de modo / app antigo
        if (tela_pedida >= 0) {
            tela = tela_pedida == CAST_MODO_ESPELHAR ? TELA_ESPELHAR : TELA_ASSISTIR;
            tela_pedida = -1;
            mirror_dirty = true;
            bars_cleared = 0;
            wait_dirty = true;
        } else if (cli_sock != INVALID_SOCKET && sessao_modo == CAST_MODO_NENHUM &&
                   video_ativo && tela != TELA_ASSISTIR) {
            tela = TELA_ASSISTIR;  // app Cast360 v0.1, sem pacote de modo
            mirror_dirty = true;
            bars_cleared = 0;
            wait_dirty = true;
        }

        // Espelhando mudo ha 6 s (v0.6) ou video tocando e mudo ha 6 s:
        // fecha p/ aceitar a reconexao do app.
        // Pausado ou esperando video a conexao fica aberta (o app pode
        // nao mandar nada por um tempo; conexao nova substitui a velha).
        if (cli_sock != INVALID_SOCKET && t - t_last_rx > 6000 &&
            (sessao_modo == CAST_MODO_ESPELHAR || (video_ativo && tocando)))
            sessao_fechar("SEM DADOS DO CELULAR. AGUARDANDO RECONEXAO...",
                          "SEM DADOS HA 6S (APP PAROU?)");
        // ACK 1x/s com estatisticas p/ o app se adaptar
        if (cli_sock != INVALID_SOCKET && t - t_ack >= 1000) {
            t_ack = t;
            char ack[160];
            int audio_ms = pcm_ms() + (int)xex_audio_queued() * 5;
            int al = sprintf(ack,
                "OK quadros=%ld pulados=%ld audio_ms=%d faltas=%ld decode_ms=%d escala_ms=%d present_ms=%d",
                sess_frames, sess_pulados, audio_ms, sess_faltas, decode_ms,
                escala_ms, present_ms);
            (void)al;
            enviar_texto(5, ack);
        }

        if (t - t_stat >= 1000) {
            fps_show = (int)stat_frames;
            kbps_show = (int)(stat_bytes * 8 / 1000);
            stat_frames = 0; stat_bytes = 0; t_stat = t;
        }

        audio_pump();
        cupd_poll_install();  // so age apos download conferido

        // ---------- tela (so quando muda) ----------
        if (hud_dirty) {
            hud_dirty = false;
            mirror_dirty = true;
            wait_dirty = true;
        }
        bool drew = false;
        bool tela_quadro = tela == TELA_ESPELHAR || tela == TELA_ASSISTIR;
        // barra/HUD garantida: alem de quadro novo, reapresenta 2x/s
        // mesmo com a tela do celular parada (o app nao reenvia quadro
        // igual) -- a barra aparece e atualiza sem depender de quadro
        bool hud_periodico = tela_quadro && img &&
            cli_sock != INVALID_SOCKET && t - t_hud >= 500;
        if (tela_quadro && img && cli_sock != INVALID_SOCKET &&
            (decoded_new || mirror_dirty || hud_periodico)) {
            t_hud = t;
            F = xex_video_begin();
            int W = F.window_width, H = F.window_height;
            // espelhar (v0.5/v0.6): celular deitado preenche a TV
            // inteira sem distorcer (cover, corta o minimo nas bordas);
            // em pe cabe inteiro. Video: contain sempre, faixa preta
            // no que sobra, nunca estica.
            bool paisagem = img_w > img_h;
            float sc = (float)W / img_w;
            float sc_h = (float)H / img_h;
            if (tela == TELA_ESPELHAR) {
                if (paisagem ? (sc_h > sc) : (sc_h < sc)) sc = sc_h;
            } else if (sc_h < sc) sc = sc_h;
            int dw = (int)(img_w * sc + 0.5f), dh = (int)(img_h * sc + 0.5f);
            if (dw < 1) dw = 1;
            if (dh < 1) dh = 1;
            int ox = (W - dw) / 2, oy = (H - dh) / 2;
            // janela visivel dentro da imagem escalada (corte do cover)
            int vx0 = ox < 0 ? -ox : 0, vy0 = oy < 0 ? -oy : 0;
            int vw = dw - vx0; if (vw > W - (ox > 0 ? ox : 0)) vw = W - (ox > 0 ? ox : 0);
            int vh = dh - vy0; if (vh > H - (oy > 0 ? oy : 0)) vh = H - (oy > 0 ? oy : 0);
            if (vw > 1920) vw = 1920;
            int key[6] = {img_w, img_h, dw, dh, ox, oy};
            bool geo_mudou = false;
            for (int i = 0; i < 6; i++)
                if (key[i] != geo_key[i]) geo_mudou = true;
            if (geo_mudou) {
                for (int i = 0; i < 6; i++) geo_key[i] = key[i];
                bars_cleared = 0;
            }
            // faixas laterais: limpa so nos 2 buffers apos mudar a geometria
            if (bars_cleared < 2) {
                rect_fast(0, 0, W, H, xex_video_rgb(8, 12, 24));
                bars_cleared++;
            }
            int mk[4] = {img_w, dw, ox, F.window_x};
            bool map_mudou = false;
            for (int i = 0; i < 4; i++)
                if (mk[i] != map_key[i]) map_mudou = true;
            if (map_mudou) {
                for (int i = 0; i < 4; i++) map_key[i] = mk[i];
                for (int x = 0; x < vw; x++) {
                    sx_map[x] = (vx0 + x) * img_w / dw;
                    int b = tiled_b(F.window_x + ox + vx0 + x);
                    col_map[0][x] = b;
                    col_map[1][x] = b ^ 32;  // (y & 8) << 2
                }
            }
            // v0.6 escala hibrida (bench no PC): ampliando, empacota a
            // linha fonte 1x e preenche spans de pixel repetido; reduzindo
            // ou 1:1, direto por pixel sai mais barato.
            uint64_t t_esc = now_ms();
            bool amplia = vw >= img_w * 5 / 4 && img_w <= 2048;
            esc_job.img = img; esc_job.pixels = F.pixels;
            esc_job.img_w = img_w; esc_job.img_h = img_h;
            esc_job.dw = dw; esc_job.dh = dh;
            esc_job.ox = ox; esc_job.oy = oy;
            esc_job.vx0 = vx0; esc_job.vy0 = vy0;
            esc_job.vw = vw; esc_job.vh = vh;
            esc_job.pitch = F.pitch;
            esc_job.window_x = F.window_x; esc_job.window_y = F.window_y;
            esc_job.amplia = amplia;
            if (esc_thread_ok && vh >= 120) {
                dec_barrier();
                esc_state = 1;
                escala_faixa(0);
                while (esc_state != 2) { /* espera a outra metade */ }
                dec_barrier();
                esc_state = 0;
            } else {
                escala_faixa(-1);
            }
            escala_ms = (int)(now_ms() - t_esc);
            // HUD/barra embaixo, desenhada por ultimo e sempre:
            if (tela == TELA_ESPELHAR) {
                char hud[192];
                sprintf(hud, "%s %dx%d %d FPS %d KBPS AUDIO %dMS DEC %dMS ESC %dMS PUL %ld B: MENU",
                        peer_name[0] ? peer_name : "CELULAR", img_w, img_h,
                        fps_show, kbps_show,
                        pcm_ms() + (int)xex_audio_queued() * 5, decode_ms,
                        escala_ms, sess_pulados);
                rect_fast(0, H - 26, W, 26, xex_video_rgb(0, 0, 0));
                text(12, H - 20, hud, xex_video_rgb(120, 255, 170), 2);
                { uint64_t tp = now_ms(); xex_video_present();
                  present_ms = (int)(now_ms() - tp); }
                img_new = false;
                mirror_dirty = false;
                drew = true;
            } else {
            // video: titulo, posicao/duracao, estado e controles
            rect_fast(0, H - 64, W, 64, xex_video_rgb(0, 0, 0));
            char titulo[104];
            const char *tt = video_title[0] ? video_title : "VIDEO";
            int tc = 0;
            while (tt[tc] && tc < 100) { titulo[tc] = tt[tc]; tc++; }
            titulo[tc] = 0;
            text(12, H - 56, titulo, xex_video_rgb(245, 245, 245), 2);
            if (fonte_txt[0]) {
                int fw = text_w(fonte_txt, 2);
                if (12 + text_w(titulo, 2) + 24 + fw < W)
                    text(W - 12 - fw, H - 56, fonte_txt,
                         xex_video_rgb(120, 255, 170), 2);
            }
            char tpos[16], tdur[16], hud[192];
            fmt_tempo(tpos, pos_seg);
            fmt_tempo(tdur, dur_seg > 0 ? dur_seg : -1);
            sprintf(hud, "%s / %s  %s  VOL %d%%   A: %s  B: PARAR  LB/RB: -10S/+10S  D-PAD: VOLUME",
                    tpos, tdur, tocando ? "TOCANDO" : "PAUSADO", volume,
                    tocando ? "PAUSAR" : "CONTINUAR");
            text(12, H - 28, hud, xex_video_rgb(120, 255, 170), 2);
            { uint64_t tp = now_ms(); xex_video_present();
              present_ms = (int)(now_ms() - tp); }
            img_new = false;
            mirror_dirty = false;
            drew = true;
            }
        } else if (!tela_quadro || cli_sock == INVALID_SOCKET || !img) {
            // redesenha quando muda algo, e 2x/s nas telas de estado
            bool estado_vivo = tela_quadro || tela == TELA_ATUALIZAR;
            if (strcmp(status_txt, shown_status) != 0 ||
                strcmp(last_reason, shown_reason) != 0 || my_ip != shown_ip ||
                (estado_vivo && t - t_redraw >= 500))
                wait_dirty = true;
            if (wait_dirty) {
                strcpy(shown_status, status_txt);
                strcpy(shown_reason, last_reason);
                shown_ip = my_ip;
                wait_dirty = false;
                t_redraw = t;
                F = xex_video_begin();
                int W = F.window_width, H = F.window_height;
                ui_header();
                char line[192], ips[20];
                ip_str(my_ip, ips);
                if (tela == TELA_MENU) {
                    static const char *itens[3] = {
                        "ESPELHAR A TELA", "CAST360",
                        "PROCURAR ATUALIZACAO"};
                    static const char *sub[3] = {
                        "TELA DO CELULAR NA TV (APP CAST360)",
                        "VIDEO: LINK DIRETO OU PAGINA COM PLAYER",
                        "GITHUB: SO QUANDO VOCE PEDIR"};
                    for (int i = 0; i < 3; i++) {
                        int y = 262 + i * 104;
                        if (i == menu_sel) {
                            ui_round_rect(W / 2 - 340, y - 52, 680, 84, 12,
                                          ui_verde());
                            ui_text_c(y, itens[i], ui_preto(), 40);
                            ui_text_c(y + 30, sub[i], ui_preto(), 18);
                        } else {
                            ui_text_c(y, itens[i], ui_branco(), 40);
                            ui_text_c(y + 30, sub[i], ui_cinza(), 18);
                        }
                    }
                    if (cli_sock != INVALID_SOCKET) {
                        sprintf(line, "%s", sessao_modo == CAST_MODO_ESPELHAR
                                ? "ESPELHANDO: ABRA ESPELHAR A TELA"
                                : video_ativo
                                ? "VIDEO RECEBENDO: ABRA CAST360"
                                : "CELULAR CONECTADO");
                        ui_text_c(262 + 3 * 104 + 2, line, ui_verde(), 20);
                    }
                    ui_footer(true);
                } else if (tela == TELA_ESPELHAR) {
                    ui_text_c(250, "ESPELHAR A TELA", ui_branco(), 36);
                    sprintf(line, "ESTE XBOX: %s   IP: %s", NOME,
                            my_ip ? ips : "SEM REDE");
                    ui_text_c(322, line, ui_verde(), 26);
                    ui_text_c(382, "ABRA O APP CAST360 NO CELULAR,",
                              ui_cinza(), 24);
                    ui_text_c(420, "NA MESMA WI-FI, ABA ESPELHAR, TOQUE NO XBOX.",
                              ui_cinza(), 24);
                    ui_text_c(492, status_txt, ui_verde(), 26);
                    if (last_reason[0]) {
                        sprintf(line, "ULTIMA QUEDA: %s (%ld QUADROS, %d SESSOES)",
                                last_reason, last_sess_frames, sessoes);
                        ui_text_c(540, line, xex_video_rgb(255, 180, 120), 18);
                    }
                    if (udp == INVALID_SOCKET || srv == INVALID_SOCKET)
                        ui_text_c(540, "ERRO: NAO ABRIU A PORTA DE REDE",
                                  ui_vermelho(), 24);
                    ui_footer(false);
                } else if (tela == TELA_ASSISTIR) {
                    ui_text_c(250, "CAST360", ui_branco(), 36);
                    sprintf(line, "ESTE XBOX: %s   IP: %s", NOME,
                            my_ip ? ips : "SEM REDE");
                    ui_text_c(322, line, ui_verde(), 26);
                    ui_text_c(382, "ABRA O APP CAST360 NO CELULAR, ABA VIDEO,",
                              ui_cinza(), 24);
                    ui_text_c(420, "COLE O LINK DIRETO OU DA PAGINA COM PLAYER.",
                              ui_cinza(), 24);
                    ui_text_c(492, status_txt, ui_verde(), 26);
                    if (fonte_txt[0])
                        ui_text_c(534, fonte_txt, ui_verde(), 22);
                    sprintf(line, "VOLUME: %d%% (D-PAD CIMA/BAIXO)   PORTAS UDP %d TCP %d",
                            volume, UDP_PORT, TCP_PORT);
                    ui_text_c(596, line, ui_cinza(), 20);
                    if (last_reason[0]) {
                        sprintf(line, "ULTIMA QUEDA: %s (%ld QUADROS, %d SESSOES)",
                                last_reason, last_sess_frames, sessoes);
                        ui_text_c(564, line, xex_video_rgb(255, 180, 120), 18);
                    }
                    if (udp == INVALID_SOCKET || srv == INVALID_SOCKET)
                        ui_text_c(540, "ERRO: NAO ABRIU A PORTA DE REDE",
                                  ui_vermelho(), 24);
                    ui_footer(false);
                } else if (tela == TELA_ATUALIZAR) {
                    ui_text_c(250, "PROCURAR ATUALIZACAO", ui_branco(), 36);
                    sprintf(line, "VERSAO ATUAL: V%s", UPD_CURRENT);
                    ui_text_c(322, line, ui_verde(), 26);
                    if (g_cupd_state == CUPD_CHECKING) {
                        ui_text_c(420, "PROCURANDO NO GITHUB...",
                                  ui_branco(), 26);
                        ui_text_c(492, "B: CANCELAR", ui_cinza(), 22);
                    } else if (g_cupd_state == CUPD_AVAILABLE) {
                        sprintf(line, "NOVA VERSAO: %s", g_cupd_rel.tag);
                        ui_text_c(400, line,
                                  xex_video_rgb(255, 202, 40), 30);
                        if (g_cupd_has_asset) {
                            sprintf(line, "PACOTE XBOX: %d KB",
                                    (int)(g_cupd_asset.size / 1024));
                            ui_text_c(448, line, ui_cinza(), 22);
                        }
                        ui_text_c(512, "A: BAIXAR E INSTALAR",
                                  ui_verde(), 26);
                        ui_text_c(552, "O ANTERIOR FICA EM DEFAULT.XEX.BAK",
                                  ui_cinza(), 20);
                    } else if (g_cupd_state == CUPD_DOWNLOADING ||
                               g_cupd_state == CUPD_INSTALLING) {
                        long long total = g_cupd_has_asset
                                ? g_cupd_asset.size : 0;
                        long long got = g_cupd_progress;
                        int pct = total > 0
                                ? (int)(got * 100 / total) : 0;
                        if (pct > 100) pct = 100;
                        sprintf(line, "%s %s... %d%%",
                                g_cupd_state == CUPD_INSTALLING
                                        ? "INSTALANDO" : "BAIXANDO",
                                g_cupd_rel.tag, pct);
                        ui_text_c(420, line, ui_branco(), 26);
                        int bw = 560;
                        ui_round_rect(W / 2 - bw / 2, 452, bw, 22, 8,
                                      xex_video_rgb(55, 71, 79));
                        if (pct > 0)
                            ui_round_rect(W / 2 - bw / 2, 452,
                                          bw * pct / 100, 22, 8,
                                          ui_verde());
                        ui_text_c(522, "B: CANCELAR (NADA E INSTALADO)",
                                  ui_cinza(), 20);
                    } else {
                        // MSG / DONE: quebra em linhas de ate 52
                        const char *m = g_cupd_msg;
                        int ly = 400;
                        while (*m && ly < 540) {
                            char linha[56];
                            int n = 0;
                            while (m[n] && n < 52) n++;
                            if (m[n]) {
                                while (n > 0 && m[n] != ' ') n--;
                            }
                            if (n == 0) break;
                            memcpy(linha, m, (size_t)n);
                            linha[n] = 0;
                            ui_text_c(ly, linha, ui_branco(), 22);
                            ly += 36;
                            m += n;
                            while (*m == ' ') m++;
                        }
                        ui_text_c(556, "A: PROCURAR DE NOVO",
                                  ui_cinza(), 20);
                    }
                    ui_footer(false);
                }
                (void)H;
                xex_video_present();
                drew = true;
            }
        }
        if (!drew) xex_sleep_ms(1);  // sem quadro novo: nao gira a CPU a toa
    }
    return 0;
}
