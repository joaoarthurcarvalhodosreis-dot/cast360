package com.cast360.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// Cast360 v1.1 -- parser de playlist HLS (Java puro, testavel no
// PC): master (variantes), media VOD e ao vivo, EXT-X-KEY AES-128,
// EXT-X-MAP (fMP4), EXT-X-BYTERANGE, EXT-X-MEDIA-SEQUENCE.
// Quem baixa os segmentos e o HlsFonte; aqui e so o texto.
public final class HlsPlaylist {
    public static final class Variante {
        public String url;
        public long banda;      // BANDWIDTH (0 = nao dito)
        public int largura;
        public int altura;
        public String codecs = "";
    }

    public static final class Segmento {
        public String url;
        public double duracao;          // segundos (EXTINF)
        public long sequencia;          // media sequence deste segmento
        public String chaveUrl;         // null = sem criptografia
        public String chaveMetodo = ""; // AES-128, SAMPLE-AES, NONE
        public byte[] iv;               // null = IV pela sequencia
        public long faixaInicio = -1;   // EXT-X-BYTERANGE
        public long faixaTam = -1;
        public double inicioSeg;        // soma das duracoes anteriores
    }

    public boolean master;
    public final List<Variante> variantes = new ArrayList<>();
    public final List<Segmento> segmentos = new ArrayList<>();
    public String mapaUrl;              // EXT-X-MAP (init fMP4)
    public long mapaFaixaInicio = -1;
    public long mapaFaixaTam = -1;
    public boolean aoVivo;              // sem EXT-X-ENDLIST
    public double duracaoTotal;         // soma dos EXTINF
    public double alvoDuracao;          // EXT-X-TARGETDURATION
    public long sequenciaInicial;

    public static boolean ehPlaylist(String texto) {
        return texto != null && texto.trim().startsWith("#EXTM3U");
    }

    public static HlsPlaylist parse(String texto, String urlBase) {
        HlsPlaylist p = new HlsPlaylist();
        if (texto == null) return p;
        String[] linhas = texto.split("\\r?\\n");
        Variante variantePendente = null;
        double durPendente = 0;
        String chaveUrl = null, chaveMetodo = "";
        byte[] iv = null;
        long faixaInicio = -1, faixaTam = -1;
        long proximaFaixaInicio = 0;
        long seq = 0;
        boolean fim = false;
        for (String bruta : linhas) {
            String linha = bruta.trim();
            if (linha.isEmpty()) continue;
            if (!linha.startsWith("#")) {
                String url = PlayerResolver.absolutizar(linha, urlBase);
                if (url == null) continue;
                if (variantePendente != null) {
                    variantePendente.url = url;
                    p.variantes.add(variantePendente);
                    variantePendente = null;
                } else {
                    Segmento s = new Segmento();
                    s.url = url;
                    s.duracao = durPendente;
                    s.sequencia = seq++;
                    s.chaveUrl = chaveUrl;
                    s.chaveMetodo = chaveMetodo;
                    s.iv = iv;
                    s.faixaInicio = faixaInicio;
                    s.faixaTam = faixaTam;
                    s.inicioSeg = p.duracaoTotal;
                    p.duracaoTotal += durPendente;
                    p.segmentos.add(s);
                    if (faixaTam > 0)
                        proximaFaixaInicio = faixaInicio + faixaTam;
                    faixaInicio = -1;
                    faixaTam = -1;
                    durPendente = 0;
                }
                continue;
            }
            if (linha.startsWith("#EXT-X-STREAM-INF")) {
                p.master = true;
                variantePendente = new Variante();
                Map<String, String> a = atributos(linha);
                variantePendente.banda = numeroLongo(a.get("BANDWIDTH"));
                variantePendente.codecs = a.containsKey("CODECS")
                        ? a.get("CODECS") : "";
                String res = a.get("RESOLUTION");
                if (res != null && res.contains("x")) {
                    String[] xy = res.toLowerCase(Locale.US).split("x");
                    variantePendente.largura = (int) numeroLongo(xy[0]);
                    variantePendente.altura = xy.length > 1
                            ? (int) numeroLongo(xy[1]) : 0;
                }
            } else if (linha.startsWith("#EXTINF:")) {
                String v = linha.substring(8).split(",")[0].trim();
                try {
                    durPendente = Double.parseDouble(v);
                } catch (Exception e) {
                    durPendente = 0;
                }
            } else if (linha.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                seq = numeroLongo(linha.substring(22).trim());
                p.sequenciaInicial = seq;
            } else if (linha.startsWith("#EXT-X-TARGETDURATION:")) {
                try {
                    p.alvoDuracao = Double.parseDouble(
                            linha.substring(22).trim());
                } catch (Exception ignored) {
                }
            } else if (linha.startsWith("#EXT-X-KEY:")) {
                Map<String, String> a = atributos(linha);
                chaveMetodo = a.containsKey("METHOD")
                        ? a.get("METHOD").toUpperCase(Locale.US) : "";
                if (chaveMetodo.equals("NONE")) {
                    chaveUrl = null;
                    iv = null;
                } else {
                    chaveUrl = a.containsKey("URI")
                            ? PlayerResolver.absolutizar(a.get("URI"),
                                    urlBase)
                            : null;
                    iv = a.containsKey("IV") ? hexParaBytes(a.get("IV"))
                            : null;
                }
            } else if (linha.startsWith("#EXT-X-MAP:")) {
                Map<String, String> a = atributos(linha);
                if (a.containsKey("URI"))
                    p.mapaUrl = PlayerResolver.absolutizar(a.get("URI"),
                            urlBase);
                long[] faixa = faixaDe(a.get("BYTERANGE"), 0);
                p.mapaFaixaInicio = faixa[0];
                p.mapaFaixaTam = faixa[1];
            } else if (linha.startsWith("#EXT-X-BYTERANGE:")) {
                long[] faixa = faixaDe(linha.substring(17).trim(),
                        proximaFaixaInicio);
                faixaInicio = faixa[0];
                faixaTam = faixa[1];
            } else if (linha.startsWith("#EXT-X-ENDLIST")) {
                fim = true;
            }
        }
        p.aoVivo = !p.master && !fim;
        return p;
    }

    // Variante p/ teto 960x540 da TV: a melhor ate ~720p; se todas
    // forem maiores, a menor banda; sem RESOLUTION, banda perto de
    // 2,5 Mbps (720p tipico) sem passar muito disso.
    public Variante escolherVariante() {
        Variante melhor = null;
        for (Variante v : variantes) {
            if (v.url == null) continue;
            // codec que o celular provavelmente nao decodifica
            String c = v.codecs.toLowerCase(Locale.US);
            if (c.contains("hvc1") || c.contains("hev1")
                    || c.contains("av01") || c.contains("vp09"))
                continue;
            if (melhor == null || pontosVariante(v) > pontosVariante(melhor))
                melhor = v;
        }
        if (melhor == null) {
            for (Variante v : variantes)
                if (v.url != null && (melhor == null
                        || v.banda < melhor.banda)) melhor = v;
        }
        return melhor;
    }

    private static int pontosVariante(Variante v) {
        int pts = 0;
        String c = v.codecs.toLowerCase(Locale.US);
        if (c.contains("mp4a") || c.contains("aac")) pts += 25;
        else if (!c.isEmpty()) pts -= 25; // variante so de video
        if (v.altura > 0) {
            if (v.altura <= 540) pts += 50 + v.altura / 10;
            else if (v.altura <= 720) pts += 110;      // ideal
            else if (v.altura <= 1080) pts += 60;
            else pts += 10;                            // 4K: evita
        } else if (v.banda > 0) {
            long mbps10 = v.banda / 100000;            // decimos de Mbps
            if (mbps10 <= 30) pts += 60 + (int) mbps10;
            else pts += Math.max(0, 90 - (int) (mbps10 - 30));
        }
        return pts;
    }

    // Segmento que contem o tempo alvo (seek VOD); -1 se fora.
    public int segmentoNoTempo(double seg) {
        if (segmentos.isEmpty()) return -1;
        if (seg <= 0) return 0;
        for (int i = 0; i < segmentos.size(); i++) {
            Segmento s = segmentos.get(i);
            if (seg < s.inicioSeg + Math.max(0.1, s.duracao)) return i;
        }
        return segmentos.size() - 1;
    }

    // Atributos HLS: CHAVE=valor,CHAVE="valor com, virgula"
    static Map<String, String> atributos(String linha) {
        Map<String, String> mapa = new LinkedHashMap<>();
        int i = linha.indexOf(':');
        if (i < 0) return mapa;
        String resto = linha.substring(i + 1);
        int pos = 0;
        while (pos < resto.length()) {
            int eq = resto.indexOf('=', pos);
            if (eq < 0) break;
            String chave = resto.substring(pos, eq).trim()
                    .toUpperCase(Locale.US);
            String valor;
            if (eq + 1 < resto.length() && resto.charAt(eq + 1) == '"') {
                int fim = resto.indexOf('"', eq + 2);
                if (fim < 0) fim = resto.length();
                valor = resto.substring(eq + 2, fim);
                pos = fim + 1;
                if (pos < resto.length() && resto.charAt(pos) == ',')
                    pos++;
            } else {
                int fim = resto.indexOf(',', eq + 1);
                if (fim < 0) fim = resto.length();
                valor = resto.substring(eq + 1, fim).trim();
                pos = fim + 1;
            }
            mapa.put(chave, valor);
        }
        return mapa;
    }

    private static long[] faixaDe(String valor, long inicioPadrao) {
        long[] faixa = {-1, -1};
        if (valor == null) return faixa;
        String[] partes = valor.trim().split("@");
        faixa[1] = numeroLongo(partes[0]);
        faixa[0] = partes.length > 1 ? numeroLongo(partes[1])
                : inicioPadrao;
        if (faixa[1] <= 0) faixa[0] = -1;
        return faixa;
    }

    private static long numeroLongo(String v) {
        if (v == null) return 0;
        try {
            return Long.parseLong(v.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    static byte[] hexParaBytes(String hex) {
        if (hex == null) return null;
        String h = hex.trim();
        if (h.startsWith("0x") || h.startsWith("0X")) h = h.substring(2);
        if (h.length() % 2 == 1) h = "0" + h;
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++) {
            try {
                out[i] = (byte) Integer.parseInt(
                        h.substring(i * 2, i * 2 + 2), 16);
            } catch (Exception e) {
                return null;
            }
        }
        // IV de 16 bytes: completa com zeros a esquerda
        if (out.length < 16) {
            byte[] cheio = new byte[16];
            System.arraycopy(out, 0, cheio, 16 - out.length, out.length);
            return cheio;
        }
        if (out.length > 16) {
            byte[] cortado = new byte[16];
            System.arraycopy(out, out.length - 16, cortado, 0, 16);
            return cortado;
        }
        return out;
    }

    // IV padrao do HLS: numero de sequencia em 128 bits big-endian.
    static byte[] ivDaSequencia(long seq) {
        byte[] iv = new byte[16];
        for (int i = 15; i >= 8; i--) {
            iv[i] = (byte) (seq & 255);
            seq >>= 8;
        }
        return iv;
    }
}
