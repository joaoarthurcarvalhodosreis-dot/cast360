// Cast360 v1.1.0 -- instalacao do XEX baixado (thread principal):
// grava .novo, confere, backup do atual em .bak, troca com
// fallbacks e rollback do backup se falhar. Desenho do Free City.
// TU separada: cstdio colide com o timeval do net.h do main.cpp.
#include <cstdio>
#include <cerrno>
#include <cstdint>
#include <cstring>

static char *g_err;
static int g_errcap;
static void fail_stage(const char *stage) {
    snprintf(g_err, (size_t)g_errcap, "%s (erro %d)", stage, errno);
}
static bool write_file(const char *path, const uint8_t *data, int len) {
    FILE *f = fopen(path, "wb");
    if (!f) return false;
    bool ok = fwrite(data, 1, (size_t)len, f) == (size_t)len;
    if (fclose(f) != 0) ok = false;
    return ok;
}
static bool verify_file(const char *path, const uint8_t *data, int len) {
    FILE *f = fopen(path, "rb");
    if (!f) return false;
    static uint8_t chunk[32768];
    int off = 0;
    size_t n;
    bool ok = true;
    while ((n = fread(chunk, 1, sizeof(chunk), f)) > 0) {
        if (off + (int)n > len || memcmp(chunk, data + off, n) != 0) {
            ok = false;
            break;
        }
        off += (int)n;
    }
    fclose(f);
    return ok && off == len;
}
static bool copy_file(const char *from, const char *to) {
    FILE *in = fopen(from, "rb");
    FILE *out = in ? fopen(to, "wb") : nullptr;
    if (!in || !out) {
        if (in) fclose(in);
        if (out) fclose(out);
        return false;
    }
    static uint8_t chunk[32768];
    size_t n;
    bool ok = true;
    while ((n = fread(chunk, 1, sizeof(chunk), in)) > 0)
        if (fwrite(chunk, 1, n, out) != n) { ok = false; break; }
    fclose(in);
    if (fclose(out) != 0) ok = false;
    return ok;
}

extern "C" bool cupd_install_xex_mem(const uint8_t *xex, int len,
                                     char *err, int errcap) {
    g_err = err;
    g_errcap = errcap;
    if (errcap > 0) err[0] = 0;
    const char *atual = "game:/default.xex";
    const char *bak = "game:/default.xex.bak";
    const char *tmp = "game:/default.xex.novo";
    const char *old = "game:/default.xex.velho";
    if (!write_file(tmp, xex, len)) {
        fail_stage("GRAVAR NOVO"); remove(tmp); return false;
    }
    if (!verify_file(tmp, xex, len)) {
        fail_stage("CONFERIR NOVO"); remove(tmp); return false;
    }
    if (!copy_file(atual, bak)) {
        fail_stage("BACKUP ATUAL"); remove(tmp); return false;
    }
    if (rename(tmp, atual) == 0 && verify_file(atual, xex, len))
        return true;
    int rename_errno = errno;
    remove(old);
    if (rename(atual, old) == 0) {
        if (rename(tmp, atual) == 0 && verify_file(atual, xex, len)) {
            remove(old);
            return true;
        }
        rename(old, atual);
    }
    if (write_file(atual, xex, len) && verify_file(atual, xex, len)) {
        remove(tmp);
        return true;
    }
    if (copy_file(bak, atual)) {
        snprintf(err, (size_t)errcap, "TROCAR XEX (rename erro %d)",
                 rename_errno);
    } else {
        snprintf(err, (size_t)errcap,
                 "TROCAR E RESTAURAR (rename erro %d)", rename_errno);
    }
    remove(tmp);
    return false;
}
