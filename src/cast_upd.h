// Cast360 v1.1.0 -- atualizador do Xbox pelo GitHub (opcao
// PROCURAR ATUALIZACAO do menu). Desenho reaproveitado do Free
// City: HTTPS BearSSL com validacao de cadeia+hostname (sem
// fallback inseguro) numa thread crua do kernel, zip em memoria,
// conferencia de tamanho+SHA-256 do digest da API, extracao do
// Cast360/default.xex e instalacao na thread principal com backup
// (default.xex.bak) e rollback se a troca falhar.
//
// IMPORTANTE: nada disto roda ao abrir. A thread so e criada
// quando o Arthur escolhe a opcao no menu pela primeira vez -- a
// abertura continua igual a v1.0 (historico de freeze no console).
#ifndef CAST360_CAST_UPD_H
#define CAST360_CAST_UPD_H

#include "update.h"
#include "upd_transport.h"
#include "sha256.h"
// miniz_tinfl.h puxa stdio (colide com net.h): declara so o usado
extern "C" __SIZE_TYPE__ tinfl_decompress_mem_to_mem(
    void *pOut_buf, __SIZE_TYPE__ out_buf_len, const void *pSrc_buf,
    __SIZE_TYPE__ src_buf_len, int flags);

enum CastUpdState {
    CUPD_IDLE = 0, CUPD_CHECKING, CUPD_AVAILABLE,
    CUPD_DOWNLOADING, CUPD_INSTALLING, CUPD_DONE, CUPD_MSG
};
static volatile int g_cupd_state = CUPD_IDLE;
static volatile int g_cupd_cancel = 0;
static volatile long long g_cupd_progress = 0;
static UpdRelease g_cupd_rel;
static UpdAsset g_cupd_asset;
static char g_cupd_msg[256] = "";
static char g_cupd_err[192] = "";
static bool g_cupd_has_asset = false;

#define CUPD_ZIP_CAP (4 * 1024 * 1024)
#define CUPD_XEX_CAP (4 * 1024 * 1024)
static uint8_t g_cupd_zip[CUPD_ZIP_CAP];
static uint8_t g_cupd_xex[CUPD_XEX_CAP];
static volatile int g_cupd_xex_len = 0;
struct CupdMemSink : UpdSink {
    uint8_t *buf; int cap; int len; bool overflow;
    CupdMemSink(uint8_t *b, int c, int l, bool o)
        : buf(b), cap(c), len(l), overflow(o) {}
    bool write(const uint8_t *data, int n) override {
        if (len + n > cap) { overflow = true; return false; }
        memcpy(buf + len, data, (size_t)n); len += n; return true;
    }
};
static uint32_t cupd_rd32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}
static uint16_t cupd_rd16(const uint8_t *p) {
    return (uint16_t)(p[0] | (p[1] << 8));
}
// Workers escalares (sem auto-vetorizacao AltiVec, que o VMX128
// nao executa igual): parse/hash/unzip seguros, licao do Free City.
#pragma GCC push_options
#pragma GCC optimize("O2", "-fno-tree-vectorize", "-mno-altivec")
// Acha Cast360/default.xex (ou qualquer */default.xex) no zip em
// memoria e extrai (store ou deflate via tinfl). Retorna tamanho.
static int cupd_extract_xex(const uint8_t *zip, int zip_len) {
    int eocd = -1;
    for (int i = zip_len - 22; i >= 0 && i > zip_len - 66000; i--)
        if (cupd_rd32(zip + i) == 0x06054b50u) { eocd = i; break; }
    if (eocd < 0) return 0;
    int count = cupd_rd16(zip + eocd + 10);
    uint32_t cd = cupd_rd32(zip + eocd + 16);
    for (int i = 0; i < count; i++) {
        if (cd + 46 > (uint32_t)zip_len) return 0;
        const uint8_t *e = zip + cd;
        if (cupd_rd32(e) != 0x02014b50u) return 0;
        int method = cupd_rd16(e + 10);
        uint32_t csize = cupd_rd32(e + 20);
        uint32_t usize = cupd_rd32(e + 24);
        int nlen = cupd_rd16(e + 28), elen = cupd_rd16(e + 30);
        int clen = cupd_rd16(e + 32);
        uint32_t lho = cupd_rd32(e + 42);
        char name[128];
        int nn = nlen < 127 ? nlen : 127;
        memcpy(name, e + 46, (size_t)nn); name[nn] = 0;
        bool is_xex = strcmp(name, "default.xex") == 0 ||
                      upd_ends_with(name, "/default.xex");
        if (is_xex) {
            if (lho + 30 > (uint32_t)zip_len) return 0;
            const uint8_t *lh = zip + lho;
            if (cupd_rd32(lh) != 0x04034b50u) return 0;
            uint32_t data_off = lho + 30 + cupd_rd16(lh + 26) +
                                cupd_rd16(lh + 28);
            if (data_off + csize > (uint32_t)zip_len) return 0;
            if (usize == 0 || usize > CUPD_XEX_CAP) return 0;
            if (method == 0) {
                if (csize != usize) return 0;
                memcpy(g_cupd_xex, zip + data_off, usize);
                return (int)usize;
            }
            if (method == 8) {
                size_t out = tinfl_decompress_mem_to_mem(
                    g_cupd_xex, CUPD_XEX_CAP, zip + data_off, csize, 0);
                return out == usize ? (int)out : 0;
            }
            return 0;
        }
        cd += 46 + nlen + elen + clen;
    }
    return 0;
}
static void cupd_worker_check() {
    static uint8_t json[256 * 1024];
    CupdMemSink sink{json, (int)sizeof(json) - 1, 0, false};
    char err[128]; err[0] = 0;
    bool ok = upd_https_get(UPD_REPO_API, sink, &g_cupd_cancel,
                            nullptr, err, sizeof(err), 20000);
    if (g_cupd_cancel) {
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg), "PROCURA CANCELADA");
        return;
    }
    if (!ok) {
        snprintf(g_cupd_err, sizeof(g_cupd_err), "%s",
                 err[0] ? err : "sem rede");
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                 "NAO DEU P/ PROCURAR: %s", g_cupd_err);
        return;
    }
    json[sink.len] = 0;
    UpdRelease rel;
    if (!upd_parse_release((const char *)json, rel)) {
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                 "RESPOSTA DO GITHUB NAO ENTENDIDA (REPOSITORIO "
                 "CAST360 JA FOI PUBLICADO?)");
        return;
    }
    g_cupd_rel = rel;
    const UpdAsset *a = upd_pick_asset(rel, false);
    g_cupd_has_asset = a != nullptr;
    if (a) g_cupd_asset = *a;
    if (upd_is_newer(rel)) {
        g_cupd_state = CUPD_AVAILABLE;
    } else {
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                 "VOCE JA ESTA NA VERSAO MAIS NOVA (V%s)", UPD_CURRENT);
    }
}
static void cupd_worker_download() {
    if (!g_cupd_has_asset) {
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                 "RELEASE SEM PACOTE XBOX P/ BAIXAR");
        return;
    }
    if (g_cupd_asset.size <= 0 || g_cupd_asset.size > CUPD_ZIP_CAP) {
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg), "PACOTE GRANDE DEMAIS");
        return;
    }
    CupdMemSink sink{g_cupd_zip, CUPD_ZIP_CAP, 0, false};
    char err[128]; err[0] = 0;
    g_cupd_progress = 0;
    bool ok = upd_https_get(g_cupd_asset.url, sink, &g_cupd_cancel,
                            &g_cupd_progress, err, sizeof(err), 180000);
    if (g_cupd_cancel) {
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg), "DOWNLOAD CANCELADO");
        return;
    }
    if (!ok || sink.len != g_cupd_asset.size) {
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                 "DOWNLOAD FALHOU: %s", err[0] ? err : "incompleto");
        return;
    }
    if (g_cupd_asset.sha256[0]) {
        ClSha256 sha; sha.init();
        sha.update(g_cupd_zip, sink.len);
        char hex[65]; sha.finish_hex(hex);
        if (strcmp(hex, g_cupd_asset.sha256) != 0) {
            g_cupd_state = CUPD_MSG;
            snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                     "HASH NAO CONFERE: NADA FOI INSTALADO");
            return;
        }
    }
    int xlen = cupd_extract_xex(g_cupd_zip, sink.len);
    if (xlen < 1024 || memcmp(g_cupd_xex, "XEX2", 4) != 0) {
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                 "PACOTE SEM DEFAULT.XEX VALIDO");
        return;
    }
    g_cupd_xex_len = xlen;
    g_cupd_state = CUPD_INSTALLING; // thread principal instala
}
#pragma GCC pop_options

static volatile int g_cupd_job = 0; // 1 check, 2 download
extern "C" void cast_upd_thread_main(void *) {
    for (;;) {
        int job = g_cupd_job;
        if (job) {
            g_cupd_job = 0;
            if (job == 1) cupd_worker_check();
            else cupd_worker_download();
        }
        xex_sleep_ms(20);
    }
}
extern "C" void cast_upd_thread_entry(void *);
// Mesmo wrapper de ABI do console das outras threads (r14-r31).
asm(".section .text.cast_upd_thread_entry,\"ax\",@progbits\n"
    ".globl cast_upd_thread_entry\n"
    ".type cast_upd_thread_entry,@function\n"
    ".balign 4\n"
    "cast_upd_thread_entry:\n"
    "\tstwu 1,-0xe0(1)\n"
    "\tmflr 0\n"
    "\tstw 0,0x8(1)\n"
    "\tstd 14,0x50(1)\n\tstd 15,0x58(1)\n\tstd 16,0x60(1)\n"
    "\tstd 17,0x68(1)\n\tstd 18,0x70(1)\n\tstd 19,0x78(1)\n"
    "\tstd 20,0x80(1)\n\tstd 21,0x88(1)\n\tstd 22,0x90(1)\n"
    "\tstd 23,0x98(1)\n\tstd 24,0xa0(1)\n\tstd 25,0xa8(1)\n"
    "\tstd 26,0xb0(1)\n\tstd 27,0xb8(1)\n\tstd 28,0xc0(1)\n"
    "\tstd 29,0xc8(1)\n\tstd 30,0xd0(1)\n\tstd 31,0xd8(1)\n"
    "\tbl cast_upd_thread_main\n"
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
    ".size cast_upd_thread_entry,.-cast_upd_thread_entry\n");
static bool g_cupd_thread_started = false;
static bool cupd_start_worker() {
    if (g_cupd_thread_started) return true;
    static HANDLE th = NULL;
    ULONG tid = 0;
    NTSTATUS st = ExCreateThread(
        &th, 512 * 1024, &tid, NULL,
        (PKSTART_ROUTINE)cast_upd_thread_entry, NULL,
        EX_CREATE_FLAG_PROCESSOR3);
    if (st < 0 || !th) return false;
    g_cupd_thread_started = true;
    return true;
}
// So chamado quando o Arthur escolhe a opcao no menu.
static void cupd_start_check() {
    if (g_cupd_state == CUPD_CHECKING ||
        g_cupd_state == CUPD_DOWNLOADING ||
        g_cupd_state == CUPD_INSTALLING)
        return;
    g_cupd_cancel = 0;
    g_cupd_state = CUPD_CHECKING;
    if (!cupd_start_worker()) {
        g_cupd_state = CUPD_MSG;
        snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                 "NAO DEU P/ INICIAR A PROCURA");
        return;
    }
    g_cupd_job = 1;
}
static void cupd_start_download() {
    g_cupd_cancel = 0;
    g_cupd_progress = 0;
    g_cupd_state = CUPD_DOWNLOADING;
    g_cupd_job = 2;
}

// Instalacao (fopen/rename/backup/rollback) em
// src/cast_upd_install.cpp: TU separada porque cstdio colide com
// o timeval do net.h nesta TU. Retorna false com a etapa em err.
extern "C" bool cupd_install_xex_mem(const uint8_t *xex, int len,
                                     char *err, int errcap);
static char g_cupd_install_err[160] = "";

// Chamado no loop principal: instala quando o download conferiu.
static void cupd_poll_install() {
    if (g_cupd_state != CUPD_INSTALLING) return;
    bool ok = cupd_install_xex_mem(g_cupd_xex, g_cupd_xex_len,
                                   g_cupd_install_err,
                                   sizeof(g_cupd_install_err));
    g_cupd_state = CUPD_DONE;
    if (ok) {
        snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                 "ATUALIZADO P/ %s! FECHE E ABRA O CAST360 DE NOVO. "
                 "O ANTERIOR FICOU EM DEFAULT.XEX.BAK",
                 g_cupd_rel.tag);
    } else {
        snprintf(g_cupd_msg, sizeof(g_cupd_msg),
                 "NAO INSTALOU: %s. VERSAO ATUAL INTACTA.",
                 g_cupd_install_err[0] ? g_cupd_install_err : "erro");
    }
}

#endif // CAST360_CAST_UPD_H
