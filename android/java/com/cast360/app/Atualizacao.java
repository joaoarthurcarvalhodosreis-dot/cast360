package com.cast360.app;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Cast360 v1.1.0 -- auto-atualizacao pelo GitHub (logica pura,
// testavel no PC; desenho igual ao do Free City). O app consulta a
// release Latest do repo joaoarthurcarvalhodosreis-dot/cast360
// (publico, so v1.1.0 em diante) toda vez que abre: havendo versao
// estavel maior com APK, a tela de atualizacao e obrigatoria (sem
// "depois"); sem internet/GitHub fora, o app abre normal com aviso
// discreto (espelhamento e rede local, nao pode brickar).
public final class Atualizacao {
    public static final String VERSAO = "1.1.1";
    public static final String API =
            "https://api.github.com/repos/"
                    + "joaoarthurcarvalhodosreis-dot/cast360"
                    + "/releases/latest";

    public enum Decisao { ATUALIZAR, EM_DIA, FALHOU }

    public static final class Release {
        public String tag = "";
        public String versao = "";
        public String apkNome = "";
        public String apkUrl = "";
        public String apkSha256 = "";
        public long apkTamanho;
        public String notas = "";
    }

    public static final class Resultado {
        public Decisao decisao;
        public Release release;
        public String erro = "";
    }

    // "v1.2.3"/"1.2.3"/"1.2" -> [1,2,3]; null se nao for estavel
    // (sufixo -beta etc. nao conta).
    public static int[] parseVersao(String s) {
        if (s == null) return null;
        String v = s.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        Matcher m = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?$")
                .matcher(v);
        if (!m.matches()) return null;
        return new int[]{Integer.parseInt(m.group(1)),
                Integer.parseInt(m.group(2)),
                m.group(3) != null ? Integer.parseInt(m.group(3)) : 0};
    }

    public static int comparar(String a, String b) {
        int[] va = parseVersao(a), vb = parseVersao(b);
        if (va == null || vb == null) return 0;
        for (int i = 0; i < 3; i++)
            if (va[i] != vb[i]) return va[i] < vb[i] ? -1 : 1;
        return 0;
    }

    public static boolean maisNova(String candidata, String instalada) {
        return parseVersao(candidata) != null
                && parseVersao(instalada) != null
                && comparar(candidata, instalada) > 0;
    }

    // Le o JSON de /releases/latest e decide contra a versao dada.
    public static Resultado decidir(String json, String instalada) {
        Resultado r = new Resultado();
        Release rel = parseRelease(json);
        if (rel == null) {
            r.decisao = Decisao.FALHOU;
            r.erro = "resposta do GitHub nao entendida";
            return r;
        }
        r.release = rel;
        if (!maisNova(rel.versao, instalada)) {
            r.decisao = Decisao.EM_DIA;
            return r;
        }
        if (rel.apkUrl.isEmpty()) {
            // versao nova sem APK na release: nao bloqueia o app
            // por um pacote que nao da pra instalar
            r.decisao = Decisao.FALHOU;
            r.erro = "release " + rel.tag + " sem APK p/ baixar";
            return r;
        }
        r.decisao = Decisao.ATUALIZAR;
        return r;
    }

    public static Release parseRelease(String json) {
        if (json == null || json.isEmpty()) return null;
        if (jsonBool(json, "draft") || jsonBool(json, "prerelease"))
            return null;
        String tag = jsonString(json, "tag_name");
        if (tag == null || parseVersao(tag) == null) return null;
        Release rel = new Release();
        rel.tag = tag;
        rel.versao = tag.startsWith("v") || tag.startsWith("V")
                ? tag.substring(1) : tag;
        String body = jsonString(json, "body");
        rel.notas = body != null ? body : "";
        int assets = json.indexOf("\"assets\"");
        if (assets < 0) return rel;
        // cada asset: name/size/digest/browser_download_url
        Matcher m = Pattern.compile(
                "\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        m.region(assets, json.length());
        String fallbackNome = "", fallbackUrl = "", fallbackSha = "";
        long fallbackTam = 0;
        while (m.find()) {
            String nome = m.group(1);
            int ini = m.end();
            int prox = json.indexOf("\"name\"", ini);
            int fim = prox < 0 ? json.length() : prox;
            String trecho = json.substring(ini, fim);
            String url = jsonString(trecho, "browser_download_url");
            if (url == null) continue;
            String digest = jsonString(trecho, "digest");
            String sha = digest != null && digest.startsWith("sha256:")
                    && digest.length() == 7 + 64
                    ? digest.substring(7) : "";
            long tam = jsonLong(trecho, "size");
            if (nome.startsWith("Cast360-") && nome.endsWith(".apk")) {
                rel.apkNome = nome;
                rel.apkUrl = url;
                rel.apkSha256 = sha;
                rel.apkTamanho = tam;
                return rel;
            }
            if (nome.endsWith(".apk") && fallbackUrl.isEmpty()) {
                fallbackNome = nome;
                fallbackUrl = url;
                fallbackSha = sha;
                fallbackTam = tam;
            }
        }
        rel.apkNome = fallbackNome;
        rel.apkUrl = fallbackUrl;
        rel.apkSha256 = fallbackSha;
        rel.apkTamanho = fallbackTam;
        return rel;
    }

    private static boolean jsonBool(String json, String chave) {
        Matcher m = Pattern.compile("\"" + chave
                + "\"\\s*:\\s*(true|false)").matcher(json);
        return m.find() && m.group(1).equals("true");
    }

    private static long jsonLong(String json, String chave) {
        Matcher m = Pattern.compile("\"" + chave
                + "\"\\s*:\\s*(\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : 0;
    }

    // String JSON com escapes (notas podem ter acento via escape unicode).
    static String jsonString(String json, String chave) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(chave)
                + "\"\\s*:\\s*\"").matcher(json);
        if (!m.find()) return null;
        StringBuilder sb = new StringBuilder();
        int i = m.end();
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (c == '"') return sb.toString();
            if (c == '\\' && i < json.length()) {
                char e = json.charAt(i++);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 'r': break;
                    case 't': sb.append(' '); break;
                    case 'u':
                        if (i + 4 <= json.length()) {
                            try {
                                sb.append((char) Integer.parseInt(
                                        json.substring(i, i + 4), 16));
                            } catch (Exception ignored) {
                            }
                            i += 4;
                        }
                        break;
                    default: sb.append(e); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
