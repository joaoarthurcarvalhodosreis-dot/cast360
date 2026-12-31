// Teste no PC do atualizador do Xbox (v1.1.0): update.h (parse da
// release do GitHub, comparacao, escolha do asset Xbox), sha256.h
// e o autoteste TLS do BearSSL (upd_selftest, sem rede).
// Uso: host/teste_update_pc.sh
#include <cstdio>
#include <cstring>
#include "../src/update.h"
#include "../src/upd_transport.h"
#include "../src/sha256.h"

static int ok = 0, falhas = 0;
static void checa(const char *nome, bool cond) {
    if (cond) { ok++; printf("  ok  %s\n", nome); }
    else { falhas++; printf("FALHA %s\n", nome); }
}

int main() {
    printf("== update.h (Xbox) ==\n");
    checa("versao atual 1.1.0", strcmp(UPD_CURRENT, "1.1.0") == 0);
    checa("repo cast360 na API",
          strstr(UPD_REPO_API, "joaoarthurcarvalhodosreis-dot/cast360")
                  != nullptr);
    char sha[65];
    memset(sha, 'b', 64);
    sha[64] = 0;
    char json[4096];
    snprintf(json, sizeof(json),
             "{\"tag_name\":\"v1.2.0\",\"draft\":false,"
             "\"prerelease\":false,\"body\":\"Notas\",\"assets\":["
             "{\"name\":\"Cast360-1.2.0.apk\",\"size\":80000,"
             "\"digest\":\"sha256:%s\",\"browser_download_url\":"
             "\"https://github.com/x/y/Cast360-1.2.0.apk\"},"
             "{\"name\":\"cast360-v1.2.0-xbox.zip\",\"size\":700000,"
             "\"digest\":\"sha256:%s\",\"browser_download_url\":"
             "\"https://github.com/x/y/cast360-v1.2.0-xbox.zip\"}]}",
             sha, sha);
    UpdRelease rel;
    checa("parse release", upd_parse_release(json, rel));
    checa("tag v1.2.0", strcmp(rel.tag, "v1.2.0") == 0);
    checa("mais nova que 1.1.0", upd_is_newer(rel));
    checa("nao mais nova que 1.2.0",
          !upd_is_newer_than(rel, "1.2.0"));
    const UpdAsset *xbox = upd_pick_asset(rel, false);
    checa("asset Xbox escolhido", xbox != nullptr
          && strcmp(xbox->name, "cast360-v1.2.0-xbox.zip") == 0);
    checa("asset tamanho", xbox != nullptr && xbox->size == 700000);
    checa("asset sha256", xbox != nullptr
          && strcmp(xbox->sha256, sha) == 0);
    const UpdAsset *apk = upd_pick_asset(rel, true);
    checa("asset APK escolhido", apk != nullptr
          && strcmp(apk->name, "Cast360-1.2.0.apk") == 0);
    UpdVersion v;
    checa("beta rejeitada", !upd_parse_version("1.2.0-beta", v));
    checa("1.10 > 1.9", upd_is_newer_than(rel, "1.1.9"));

    printf("== sha256.h ==\n");
    ClSha256 s;
    s.init();
    s.update((const uint8_t *)"abc", 3);
    char hex[65];
    s.finish_hex(hex);
    checa("sha256(abc)",
          strcmp(hex, "ba7816bf8f01cfea414140de5dae2223b00361a396177a"
                      "9cb410ff61f20015ad") == 0);

    printf("== BearSSL autoteste (sem rede) ==\n");
    char out[256] = "";
    bool self = upd_selftest(out, sizeof(out));
    printf("  %s\n", out);
    checa("upd_selftest", self);

    printf("\n%d ok, %d falhas\n", ok, falhas);
    return falhas ? 1 : 0;
}
