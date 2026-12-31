package com.cast360.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

// Cast360 v1.1 -- resolvedor de pagina com player (Java puro, sem
// Android: testavel no PC com fixtures, ver host/TestePlayerPc.java).
//
// Recebe o link que o Arthur colou -- direto OU pagina com player --
// e devolve candidatos de stream (direto .mp4/.webm/... ou HLS
// .m3u8) pontuados, o titulo da pagina e os headers (Referer,
// User-Agent, cookies da sessao) que muito player exige no stream.
//
// Como acha o stream na pagina:
//   og:video / og:video:secure_url / twitter:player:stream,
//   <video src> / <source src>, JSON-LD contentUrl,
//   config de JWPlayer/video.js/Clappr/Plyr/hls.js
//   (file:/source:/loadSource(...)), chaves JSON conhecidas
//   (playAddr do TikTok, playable_url do Facebook, ...), URLs de
//   midia embutidas em HTML/JSON (desescapando \/, \u0026, &amp;),
//   formatos muxados em claro do ytInitialPlayerResponse (YouTube)
//   e iframe de embed/player seguido recursivamente (profundidade
//   e numero de paginas limitados, sem loop).
// Sem bypass de DRM/login e sem decifrar signatureCipher: pagina
// protegida volta sem candidato e com as flags protegido/login
// para o erro final dizer o limite com honestidade.
public final class PlayerResolver {
    public static final String UA = "Mozilla/5.0 (Linux; Android 13; "
            + "Mobile) AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/120.0.6099.43 Mobile Safari/537.36";

    public enum Tipo { DIRETO, HLS, DASH }

    public static final class Candidato {
        public final String url;
        public final Tipo tipo;
        public final int pontos;
        public final String origem;   // de onde saiu (og:video, jw...)
        public final String referer;  // pagina onde foi achado

        Candidato(String url, Tipo tipo, int pontos, String origem,
                String referer) {
            this.url = url;
            this.tipo = tipo;
            this.pontos = pontos;
            this.origem = origem;
            this.referer = referer;
        }

        @Override public String toString() {
            return tipo + " " + pontos + " " + origem + " " + url;
        }
    }

    public static final class Resultado {
        public final List<Candidato> candidatos = new ArrayList<>();
        public String titulo = "";
        public String paginaFinal = "";
        public boolean viaPlayer = false;
        public boolean protegido = false; // DRM / signatureCipher
        public boolean login = false;     // parede de login
        public final List<String> tentativas = new ArrayList<>();
        private Map<String, String> cookies = new LinkedHashMap<>();

        public Candidato melhor() {
            return candidatos.isEmpty() ? null : candidatos.get(0);
        }

        // Headers p/ abrir o stream: Referer da pagina do player,
        // UA de navegador e cookies coletados na sessao.
        public Map<String, String> headersPara(Candidato c) {
            Map<String, String> h = new LinkedHashMap<>();
            h.put("User-Agent", UA);
            h.put("Accept", "*/*");
            String ref = c != null && c.referer != null
                    && !c.referer.isEmpty() ? c.referer : paginaFinal;
            if (ref != null && !ref.isEmpty()) h.put("Referer", ref);
            if (!cookies.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (Map.Entry<String, String> e : cookies.entrySet()) {
                    if (sb.length() > 0) sb.append("; ");
                    sb.append(e.getKey()).append('=').append(e.getValue());
                }
                h.put("Cookie", sb.toString());
            }
            return h;
        }
    }

    public interface Ouvinte {
        void etapa(String texto);
    }

    // Busca HTTP abstraida p/ teste no PC (fixtures sem rede).
    public interface Buscador {
        Resposta buscar(String url, String referer) throws Exception;
        Map<String, String> cookies();
    }

    public static final class Resposta {
        public int codigo;
        public String urlFinal;
        public String contentType = "";
        public byte[] corpo = new byte[0];
        public Tipo tipoStream; // != null: a URL ja e o stream
    }

    // ---------------- classificacao do link colado ----------------

    private static final String[] EXT_DIRETO = {".mp4", ".mkv", ".webm",
            ".mov", ".m4v", ".3gp", ".ts", ".avi", ".wmv", ".flv", ".mpg",
            ".mpeg"};
    private static final String[] HOSTS_PAGINA = {"youtube.com",
            "youtu.be", "instagram.com", "tiktok.com", "facebook.com",
            "fb.watch", "twitter.com", "x.com", "twitch.tv", "vimeo.com",
            "dailymotion.com", "reddit.com", "netflix.com",
            "primevideo.com", "drive.google.com"};

    public static String caminhoDe(String url) {
        try {
            String p = new URI(url).getPath();
            return p != null ? p.toLowerCase(Locale.US) : "";
        } catch (Exception e) {
            return "";
        }
    }

    public static String hostDe(String url) {
        try {
            String h = new URI(url).getHost();
            return h != null ? h.toLowerCase(Locale.US) : "";
        } catch (Exception e) {
            return "";
        }
    }

    // Tipo pelo caminho (sem rede); null = nao da pra saber so olhando
    // (link com token sem extensao, pagina, embed...).
    public static Tipo tipoDaUrl(String url) {
        String p = caminhoDe(url);
        if (p.endsWith(".m3u8")) return Tipo.HLS;
        if (p.endsWith(".mpd")) return Tipo.DASH;
        for (String ext : EXT_DIRETO)
            if (p.endsWith(ext)) return Tipo.DIRETO;
        return null;
    }

    public static boolean parecePagina(String url) {
        String host = hostDe(url);
        for (String h : HOSTS_PAGINA)
            if (host.equals(h) || host.endsWith("." + h)) return true;
        String p = caminhoDe(url);
        if (p.endsWith(".html") || p.endsWith(".htm") || p.endsWith(".php")
                || p.endsWith(".aspx") || p.endsWith(".jsp")) return true;
        if (p.contains("/embed") || p.contains("/player")
                || p.contains("/watch") || p.contains("/video/")
                || p.contains("/reel") || p.contains("/shorts/"))
            return true;
        return tipoDaUrl(url) == null;
    }

    // ---------------- resolucao (com rede) ----------------

    private final Buscador buscador;
    private final Ouvinte ouvinte;
    private int paginasBuscadas;

    public PlayerResolver(Ouvinte ouvinte) {
        this(new BuscadorHttp(), ouvinte);
    }

    public PlayerResolver(Buscador buscador, Ouvinte ouvinte) {
        this.buscador = buscador;
        this.ouvinte = ouvinte;
    }

    private void etapa(String txt) {
        if (ouvinte != null) ouvinte.etapa(txt);
    }

    public Resultado resolver(String url) {
        Resultado r = new Resultado();
        r.paginaFinal = url;
        paginasBuscadas = 0;
        Set<String> visitadas = new HashSet<>();
        resolverInterno(url, 0, visitadas, r, "");
        r.cookies = new LinkedHashMap<>(buscador.cookies());
        ordenarEDeduplicar(r.candidatos);
        r.viaPlayer = r.melhor() != null
                && !mesmaUrl(r.melhor().url, url);
        return r;
    }

    private void resolverInterno(String url, int profundidade,
            Set<String> visitadas, Resultado r, String referer) {
        if (paginasBuscadas >= 7) return;
        String chave = url.split("#")[0];
        if (!visitadas.add(chave)) return;
        paginasBuscadas++;
        etapa(profundidade == 0
                ? "procurando o video na pagina (" + hostDe(url) + ")..."
                : "achei um player embutido, procurando o video nele...");
        Resposta resp;
        try {
            resp = buscador.buscar(url, referer);
        } catch (Exception e) {
            r.tentativas.add(hostDe(url) + ": nao abriu ("
                    + e.getClass().getSimpleName() + ")");
            return;
        }
        String pagina = resp.urlFinal != null ? resp.urlFinal : url;
        if (profundidade == 0) r.paginaFinal = pagina;
        r.tentativas.add(hostDe(pagina) + " respondeu " + resp.codigo
                + (resp.contentType.isEmpty() ? ""
                        : " (" + resp.contentType.split(";")[0] + ")"));
        if (resp.codigo == 401 || resp.codigo == 403) r.login = true;
        if (resp.tipoStream != null) {
            // O link ja era o stream (content-type/magic): caso do
            // link com token sem extensao que e arquivo direto.
            r.candidatos.add(new Candidato(pagina, resp.tipoStream, 100,
                    "link direto", referer));
            return;
        }
        if (resp.corpo.length == 0) return;
        String html = decodificar(resp.corpo, resp.contentType);
        Extracao ex = extrairDeHtml(html, pagina);
        if (r.titulo.isEmpty() && !ex.titulo.isEmpty())
            r.titulo = ex.titulo;
        r.protegido |= ex.protegido;
        r.login |= ex.login;
        for (Candidato c : ex.candidatos)
            r.candidatos.add(new Candidato(c.url, c.tipo,
                    c.pontos - profundidade * 3, c.origem, pagina));
        // So segue iframe se ainda nao ha candidato bom: pagina com
        // og:video nao precisa descer no embed.
        Candidato melhor = null;
        for (Candidato c : r.candidatos)
            if (melhor == null || c.pontos > melhor.pontos) melhor = c;
        if (melhor != null && melhor.pontos >= 70
                && melhor.tipo != Tipo.DASH) return;
        if (profundidade >= 2) return;
        int seguidos = 0;
        for (String iframe : ex.iframes) {
            if (seguidos >= 3 || paginasBuscadas >= 7) break;
            if (visitadas.contains(iframe.split("#")[0])) continue;
            seguidos++;
            resolverInterno(iframe, profundidade + 1, visitadas, r,
                    pagina);
            Candidato m2 = null;
            for (Candidato c : r.candidatos)
                if (m2 == null || c.pontos > m2.pontos) m2 = c;
            if (m2 != null && m2.pontos >= 80 && m2.tipo != Tipo.DASH)
                break;
        }
    }

    private static boolean mesmaUrl(String a, String b) {
        return a != null && b != null
                && a.split("#")[0].equals(b.split("#")[0]);
    }

    private static void ordenarEDeduplicar(List<Candidato> lista) {
        Map<String, Candidato> porUrl = new LinkedHashMap<>();
        for (Candidato c : lista) {
            Candidato velho = porUrl.get(c.url);
            if (velho == null || c.pontos > velho.pontos)
                porUrl.put(c.url, c);
        }
        lista.clear();
        lista.addAll(porUrl.values());
        Collections.sort(lista, new Comparator<Candidato>() {
            @Override public int compare(Candidato a, Candidato b) {
                return b.pontos - a.pontos;
            }
        });
    }

    // ---------------- extracao de uma pagina (sem rede) ----------------

    static final class Extracao {
        final List<Candidato> candidatos = new ArrayList<>();
        final List<String> iframes = new ArrayList<>();
        String titulo = "";
        boolean protegido;
        boolean login;
    }

    public static Extracao extrairDeHtml(String htmlBruto, String base) {
        Extracao ex = new Extracao();
        if (htmlBruto == null || htmlBruto.isEmpty()) return ex;
        String baseEfetiva = base;
        Matcher mb = Pattern.compile(
                "<base[^>]+href\\s*=\\s*[\"']([^\"']+)[\"']",
                Pattern.CASE_INSENSITIVE).matcher(htmlBruto);
        if (mb.find()) {
            String b = absolutizar(desescapar(mb.group(1)), base);
            if (b != null) baseEfetiva = b;
        }
        // texto desescapado p/ JSON embutido (\/, \u0026, &amp;...)
        String txt = desescapar(htmlBruto);
        String baixo = txt.toLowerCase(Locale.US);
        ex.protegido = baixo.contains("widevine")
                || baixo.contains("fairplay")
                || baixo.contains("playready")
                || baixo.contains("signaturecipher")
                || baixo.contains("licenseurl")
                || baixo.contains("com.widevine.alpha");
        ex.login = baixo.contains("login required")
                || baixo.contains("sign in to continue")
                || baixo.contains("faca login para")
                || baixo.contains("entre para assistir");

        extrairMetas(htmlBruto, baseEfetiva, ex);
        extrairTagsVideo(htmlBruto, baseEfetiva, ex);
        extrairJsonLd(htmlBruto, baseEfetiva, ex);
        extrairYoutube(txt, baseEfetiva, ex);
        extrairChavesJson(txt, baseEfetiva, ex);
        extrairConfigPlayer(txt, baseEfetiva, ex);
        extrairUrlsEmbutidas(txt, baseEfetiva, ex);
        extrairIframes(htmlBruto, txt, baseEfetiva, ex);
        if (ex.titulo.isEmpty()) ex.titulo = tituloDoHtml(htmlBruto, txt);
        ordenarEDeduplicar(ex.candidatos);
        return ex;
    }

    private static void adicionar(Extracao ex, String urlBruta, String base,
            int pontos, String origem) {
        if (urlBruta == null) return;
        String url = absolutizar(desescapar(urlBruta.trim()), base);
        if (url == null) return;
        Tipo tipo = tipoDaUrl(url);
        String p = caminhoDe(url);
        if (tipo == null) {
            // sem extensao conhecida: so aceita se a origem e forte
            // (config de player / chave conhecida / og:video); URL
            // solta sem extensao e ruido (pagina, imagem, api...)
            if (pontos < 75) return;
            tipo = Tipo.DIRETO;
        }
        if (p.endsWith(".mp3") || p.endsWith(".aac") || p.endsWith(".ogg")
                || p.endsWith(".wav") || p.endsWith(".jpg")
                || p.endsWith(".png") || p.endsWith(".gif")
                || p.endsWith(".vtt") || p.endsWith(".srt")
                || p.endsWith(".css") || p.endsWith(".js")) return;
        int pts = pontos + ajusteFormato(p) + ajusteQualidade(url)
                + ajusteRuido(url);
        ex.candidatos.add(new Candidato(url, tipo, pts, origem, base));
    }

    private static int ajusteFormato(String caminho) {
        if (caminho.endsWith(".mp4") || caminho.endsWith(".m4v")) return 8;
        if (caminho.endsWith(".m3u8")) return 6;
        if (caminho.endsWith(".webm") || caminho.endsWith(".mov")) return 4;
        if (caminho.endsWith(".mkv")) return 2;
        if (caminho.endsWith(".ts")) return -12;
        if (caminho.endsWith(".mpd")) return -45; // DASH: ultimo recurso
        return 0;
    }

    // Teto da TV e 960x540: nao baixar 4K se houver 720p.
    private static int ajusteQualidade(String url) {
        String u = url.toLowerCase(Locale.US);
        if (u.contains("2160") || u.contains("4k")) return -18;
        if (u.contains("1440")) return -12;
        if (u.contains("1080")) return -4;
        if (u.contains("720")) return 6;
        if (u.contains("540") || u.contains("480")) return 4;
        if (u.contains("240")) return -4;
        if (u.contains("144")) return -8;
        return 0;
    }

    private static int ajusteRuido(String url) {
        String u = url.toLowerCase(Locale.US);
        int pts = 0;
        if (u.contains("preview") || u.contains("thumb")
                || u.contains("sprite") || u.contains("storyboard"))
            pts -= 35;
        if (u.contains("/ads/") || u.contains("advert")
                || u.contains("doubleclick")) pts -= 35;
        return pts;
    }

    private static final Pattern META_RE = Pattern.compile(
            "<meta\\s+[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATTR_RE = Pattern.compile(
            "(\\w[\\w:-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");

    private static Map<String, String> atributos(String tag) {
        Map<String, String> attrs = new HashMap<>();
        Matcher m = ATTR_RE.matcher(tag);
        while (m.find()) {
            String v = m.group(2) != null ? m.group(2) : m.group(3);
            attrs.put(m.group(1).toLowerCase(Locale.US),
                    v != null ? v : "");
        }
        return attrs;
    }

    private static void extrairMetas(String html, String base,
            Extracao ex) {
        String ogTipo = "";
        Map<String, String> metas = new LinkedHashMap<>();
        Matcher m = META_RE.matcher(html);
        while (m.find()) {
            Map<String, String> a = atributos(m.group());
            String chave = a.containsKey("property") ? a.get("property")
                    : a.get("name");
            if (chave == null || !a.containsKey("content")) continue;
            metas.put(chave.toLowerCase(Locale.US), a.get("content"));
        }
        ogTipo = metas.containsKey("og:video:type")
                ? metas.get("og:video:type").toLowerCase(Locale.US) : "";
        boolean ogEhPagina = ogTipo.contains("text/html");
        if (metas.containsKey("og:video:secure_url"))
            adicionarOuIframe(ex, metas.get("og:video:secure_url"), base,
                    90, "og:video", ogEhPagina);
        if (metas.containsKey("og:video:url"))
            adicionarOuIframe(ex, metas.get("og:video:url"), base, 89,
                    "og:video", ogEhPagina);
        if (metas.containsKey("og:video"))
            adicionarOuIframe(ex, metas.get("og:video"), base, 88,
                    "og:video", ogEhPagina);
        if (metas.containsKey("twitter:player:stream"))
            adicionar(ex, metas.get("twitter:player:stream"), base, 86,
                    "twitter:player:stream");
        if (metas.containsKey("twitter:player")) {
            String u = absolutizar(
                    desescapar(metas.get("twitter:player")), base);
            if (u != null && tipoDaUrl(u) == null) ex.iframes.add(u);
        }
        String titulo = metas.containsKey("og:title")
                ? metas.get("og:title") : metas.get("twitter:title");
        if (titulo != null && !titulo.trim().isEmpty())
            ex.titulo = limparTitulo(titulo);
    }

    private static void adicionarOuIframe(Extracao ex, String url,
            String base, int pontos, String origem, boolean ehPagina) {
        String abs = absolutizar(desescapar(url.trim()), base);
        if (abs == null) return;
        if (ehPagina || (tipoDaUrl(abs) == null
                && parecePagina(abs) && caminhoDe(abs).contains("embed"))) {
            ex.iframes.add(abs);
            return;
        }
        adicionar(ex, url, base, pontos, origem);
    }

    private static void extrairTagsVideo(String html, String base,
            Extracao ex) {
        Matcher mv = Pattern.compile("<video\\b[^>]*>",
                Pattern.CASE_INSENSITIVE).matcher(html);
        while (mv.find()) {
            Map<String, String> a = atributos(mv.group());
            for (String k : new String[]{"src", "data-src", "data-video",
                    "data-file"})
                if (a.containsKey(k))
                    adicionar(ex, a.get(k), base, 84, "<video>");
        }
        Matcher ms = Pattern.compile("<source\\b[^>]*>",
                Pattern.CASE_INSENSITIVE).matcher(html);
        while (ms.find()) {
            Map<String, String> a = atributos(ms.group());
            if (a.containsKey("src"))
                adicionar(ex, a.get("src"), base, 84, "<source>");
        }
        Matcher ma = Pattern.compile(
                "<a\\b[^>]*href\\s*=\\s*[\"']([^\"']+)[\"']",
                Pattern.CASE_INSENSITIVE).matcher(html);
        while (ma.find()) {
            String href = ma.group(1);
            if (tipoDaUrl(href) != null)
                adicionar(ex, href, base, 55, "link na pagina");
        }
    }

    private static void extrairJsonLd(String html, String base,
            Extracao ex) {
        Matcher m = Pattern.compile(
                "\"contentUrl\"\\s*:\\s*\"([^\"]+)\"").matcher(
                desescapar(html));
        while (m.find())
            adicionar(ex, m.group(1), base, 82, "JSON-LD contentUrl");
        Matcher me = Pattern.compile(
                "\"embedUrl\"\\s*:\\s*\"([^\"]+)\"").matcher(
                desescapar(html));
        while (me.find()) {
            String u = absolutizar(desescapar(me.group(1)), base);
            if (u != null && tipoDaUrl(u) == null) ex.iframes.add(u);
            else if (u != null) adicionar(ex, u, base, 70, "embedUrl");
        }
    }

    // YouTube: so formatos muxados com URL em claro no
    // ytInitialPlayerResponse. signatureCipher nao e decifrado.
    private static final Set<Integer> ITAG_MUXADO = new HashSet<>();
    private static final Set<Integer> ITAG_SO_AUDIO = new HashSet<>();
    static {
        for (int i : new int[]{18, 22, 37, 38, 59, 78, 43, 44, 45, 46})
            ITAG_MUXADO.add(i);
        for (int i : new int[]{139, 140, 141, 249, 250, 251, 256, 258})
            ITAG_SO_AUDIO.add(i);
    }

    private static void extrairYoutube(String txt, String base,
            Extracao ex) {
        if (!txt.contains("ytInitialPlayerResponse")
                && !txt.contains("googlevideo")) return;
        Matcher mh = Pattern.compile(
                "\"hlsManifestUrl\"\\s*:\\s*\"([^\"]+)\"").matcher(txt);
        while (mh.find())
            adicionar(ex, mh.group(1), base, 84, "YouTube HLS");
        Matcher m = Pattern.compile(
                "\"itag\"\\s*:\\s*(\\d+)[^}]{0,600}?\"url\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(txt);
        while (m.find()) {
            int itag = Integer.parseInt(m.group(1));
            if (ITAG_SO_AUDIO.contains(itag)) continue;
            int pts = itag == 22 ? 88 : itag == 18 ? 80
                    : ITAG_MUXADO.contains(itag) ? 78 : 45; // adaptativo: sem audio
            adicionar(ex, m.group(2), base, pts, "YouTube itag " + itag);
        }
        Matcher mt = Pattern.compile(
                "\"videoDetails\"\\s*:\\s*\\{[^}]*?\"title\"\\s*:\\s*\"([^\"]+)\"")
                .matcher(txt);
        if (ex.titulo.isEmpty() && mt.find())
            ex.titulo = limparTitulo(mt.group(1));
    }

    // Chaves JSON de players/sites conhecidos (valor pode nao ter
    // extensao: TikTok playAddr, Facebook playable_url...).
    private static final Object[][] CHAVES_JSON = {
            {"playable_url_quality_hd", 82},
            {"browser_native_hd_url", 82},
            {"playable_url", 80},
            {"browser_native_sd_url", 78},
            {"playAddr", 80}, {"play_addr", 80}, {"downloadAddr", 76},
            {"videoUrl", 78}, {"video_url", 78}, {"streamUrl", 78},
            {"hlsUrl", 80}, {"hls_url", 80}, {"m3u8", 80},
            {"hd_src", 78}, {"sd_src", 76}, {"src_no_ratelimit", 78},
            {"content_url", 78}, {"file_url", 76},
    };

    private static void extrairChavesJson(String txt, String base,
            Extracao ex) {
        for (Object[] par : CHAVES_JSON) {
            String chave = (String) par[0];
            int pts = (Integer) par[1];
            Matcher m = Pattern.compile("\"" + Pattern.quote(chave)
                    + "\"\\s*:\\s*\"(https?://[^\"]+)\"").matcher(txt);
            while (m.find()) adicionar(ex, m.group(1), base, pts, chave);
        }
    }

    // Config de player JS: JWPlayer file:/sources, video.js src(),
    // Clappr source:, Plyr src, hls.js loadSource(), Flowplayer clip.
    private static void extrairConfigPlayer(String txt, String base,
            Extracao ex) {
        String[] padroes = {
                "(?:file|source|src|url)\\s*:\\s*[\"']([^\"']+)[\"']",
                "loadSource\\(\\s*[\"']([^\"']+)[\"']\\s*\\)",
                "\\.src\\(\\s*\\{[^}]*?src\\s*:\\s*[\"']([^\"']+)[\"']",
                "setup\\(\\s*\\{[^}]*?file\\s*:\\s*[\"']([^\"']+)[\"']",
        };
        for (String p : padroes) {
            Matcher m = Pattern.compile(p).matcher(txt);
            while (m.find()) {
                String u = m.group(1);
                // config generica so vale p/ midia ou URL longa com
                // cara de stream; "src:" de imagem/script e ruido
                if (tipoDaUrl(u) == null && !u.contains("stream")
                        && !u.contains("video") && !u.contains("play")
                        && !u.contains("m3u8"))
                    continue;
                adicionar(ex, u, base, 80, "player da pagina");
            }
        }
    }

    private static final Pattern URL_MIDIA_RE = Pattern.compile(
            "https?://[^\\s\"'<>\\\\]+?\\.(?:mp4|m4v|webm|mkv|mov|m3u8|mpd)"
                    + "(?:\\?[^\\s\"'<>\\\\]*)?",
            Pattern.CASE_INSENSITIVE);

    private static void extrairUrlsEmbutidas(String txt, String base,
            Extracao ex) {
        Matcher m = URL_MIDIA_RE.matcher(txt);
        int achadas = 0;
        while (m.find() && achadas < 60) {
            achadas++;
            adicionar(ex, m.group(), base, 60, "URL na pagina");
        }
    }

    private static void extrairIframes(String html, String txt,
            String base, Extracao ex) {
        List<String> todos = new ArrayList<>();
        Matcher m = Pattern.compile("<iframe\\b[^>]*>",
                Pattern.CASE_INSENSITIVE).matcher(html);
        while (m.find()) {
            Map<String, String> a = atributos(m.group());
            String src = a.containsKey("src") ? a.get("src")
                    : a.get("data-src");
            if (src == null) continue;
            String u = absolutizar(desescapar(src), base);
            if (u != null && tipoDaUrl(u) == null) todos.add(u);
        }
        // embed/player primeiro; anuncio/social por ultimo
        Collections.sort(todos, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                return pesoIframe(b) - pesoIframe(a);
            }
        });
        for (String u : todos)
            if (!ex.iframes.contains(u)) ex.iframes.add(u);
    }

    private static int pesoIframe(String url) {
        String u = url.toLowerCase(Locale.US);
        int p = 0;
        if (u.contains("embed")) p += 40;
        if (u.contains("player")) p += 35;
        if (u.contains("video")) p += 25;
        if (u.contains("watch")) p += 15;
        if (u.contains("/v/") || u.contains("/e/")) p += 15;
        if (u.contains("ads") || u.contains("doubleclick")
                || u.contains("facebook.com/plugins")
                || u.contains("recaptcha")) p -= 60;
        return p;
    }

    private static String tituloDoHtml(String html, String txt) {
        Matcher m = Pattern.compile("<title[^>]*>([^<]+)</title>",
                Pattern.CASE_INSENSITIVE).matcher(html);
        if (m.find()) return limparTitulo(m.group(1));
        return "";
    }

    static String limparTitulo(String t) {
        String s = desescapar(t).replaceAll("\\s+", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    // ---------------- utilidades de texto/URL ----------------

    // Desescapa o que pagina/JSON fazem com URL: \/ \u0026 &amp;
    // &quot; &#x2F; \" e afins.
    public static String desescapar(String s) {
        if (s == null) return "";
        String r = s.replace("\\/", "/")
                .replace("\\\"", "\"")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#34;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">");
        Matcher m = Pattern.compile("\\\\u([0-9a-fA-F]{4})").matcher(r);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            int cod = Integer.parseInt(m.group(1), 16);
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    String.valueOf((char) cod)));
        }
        m.appendTail(sb);
        r = sb.toString();
        m = Pattern.compile("&#x([0-9a-fA-F]+);").matcher(r);
        sb = new StringBuffer();
        while (m.find()) {
            int cod = Integer.parseInt(m.group(1), 16);
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    String.valueOf((char) cod)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public static String absolutizar(String url, String base) {
        if (url == null) return null;
        String u = url.trim();
        if (u.isEmpty() || u.startsWith("data:") || u.startsWith("blob:")
                || u.startsWith("javascript:") || u.startsWith("#"))
            return null;
        try {
            if (u.startsWith("//")) u = "https:" + u;
            URI uri = new URI(u);
            if (!uri.isAbsolute()) {
                if (base == null) return null;
                uri = new URI(base).resolve(uri);
            }
            String scheme = uri.getScheme() != null
                    ? uri.getScheme().toLowerCase(Locale.US) : "";
            if (!scheme.equals("http") && !scheme.equals("https"))
                return null;
            return uri.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String decodificar(byte[] corpo, String contentType) {
        String charset = "UTF-8";
        if (contentType != null) {
            Matcher m = Pattern.compile("charset=([\\w-]+)",
                    Pattern.CASE_INSENSITIVE).matcher(contentType);
            if (m.find()) charset = m.group(1);
        }
        try {
            return new String(corpo, Charset.forName(charset));
        } catch (Exception e) {
            return new String(corpo, Charset.forName("UTF-8"));
        }
    }

    // ---------------- buscador HTTP real ----------------

    // HttpURLConnection com redirect manual (coleta cookies no
    // caminho), UA de navegador Android, gzip e sniff de
    // Content-Type/magic: se a URL ja e stream, nao baixa o arquivo.
    public static final class BuscadorHttp implements Buscador {
        private final Map<String, String> jar = new LinkedHashMap<>();
        private static final int MAX_CORPO = 6 * 1024 * 1024;

        @Override public Map<String, String> cookies() {
            return new LinkedHashMap<>(jar);
        }

        @Override public Resposta buscar(String url, String referer)
                throws Exception {
            String atual = url;
            String ref = referer;
            for (int salto = 0; salto < 9; salto++) {
                HttpURLConnection c = (HttpURLConnection)
                        new URL(atual).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(8000);
                c.setReadTimeout(12000);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept",
                        "text/html,application/xhtml+xml,application/json,"
                                + "*/*;q=0.8");
                c.setRequestProperty("Accept-Language",
                        "pt-BR,pt;q=0.9,en;q=0.7");
                c.setRequestProperty("Accept-Encoding", "gzip");
                if (ref != null && !ref.isEmpty())
                    c.setRequestProperty("Referer", ref);
                if (!jar.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (Map.Entry<String, String> e : jar.entrySet()) {
                        if (sb.length() > 0) sb.append("; ");
                        sb.append(e.getKey()).append('=')
                                .append(e.getValue());
                    }
                    c.setRequestProperty("Cookie", sb.toString());
                }
                int codigo = c.getResponseCode();
                coletarCookies(c);
                String location = c.getHeaderField("Location");
                if (codigo >= 300 && codigo < 400 && location != null) {
                    String prox = absolutizar(location, atual);
                    c.disconnect();
                    if (prox == null) break;
                    ref = atual;
                    atual = prox;
                    continue;
                }
                Resposta r = new Resposta();
                r.codigo = codigo;
                r.urlFinal = atual;
                String ct = c.getContentType();
                r.contentType = ct != null ? ct.toLowerCase(Locale.US) : "";
                InputStream in = codigo >= 400 ? c.getErrorStream()
                        : c.getInputStream();
                if (in == null) {
                    c.disconnect();
                    return r;
                }
                if ("gzip".equalsIgnoreCase(c.getContentEncoding()))
                    in = new GZIPInputStream(in);
                try {
                    byte[] inicio = lerAte(in, 8192);
                    r.tipoStream = sniff(r.contentType, inicio);
                    if (r.tipoStream != null) {
                        r.corpo = new byte[0];
                        return r;
                    }
                    ByteArrayOutputStream tudo = new ByteArrayOutputStream();
                    tudo.write(inicio);
                    byte[] buf = new byte[32768];
                    int n;
                    while (tudo.size() < MAX_CORPO
                            && (n = in.read(buf)) > 0)
                        tudo.write(buf, 0,
                                Math.min(n, MAX_CORPO - tudo.size()));
                    r.corpo = tudo.toByteArray();
                    return r;
                } finally {
                    try { in.close(); } catch (Exception ignored) {}
                    c.disconnect();
                }
            }
            throw new java.io.IOException("redirect demais");
        }

        private void coletarCookies(HttpURLConnection c) {
            for (Map.Entry<String, List<String>> e
                    : c.getHeaderFields().entrySet()) {
                if (e.getKey() == null
                        || !e.getKey().equalsIgnoreCase("Set-Cookie"))
                    continue;
                for (String v : e.getValue()) {
                    String par = v.split(";")[0].trim();
                    int eq = par.indexOf('=');
                    if (eq > 0)
                        jar.put(par.substring(0, eq).trim(),
                                par.substring(eq + 1).trim());
                }
            }
        }

        private static byte[] lerAte(InputStream in, int max)
                throws Exception {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (out.size() < max) {
                int n = in.read(buf, 0, Math.min(buf.length,
                        max - out.size()));
                if (n < 0) break;
                out.write(buf, 0, n);
                if (n < buf.length && out.size() >= 512) break;
            }
            return out.toByteArray();
        }

        // Content-Type primeiro, magic depois (link com token sem
        // extensao servido como octet-stream).
        static Tipo sniff(String contentType, byte[] inicio) {
            String ct = contentType != null ? contentType : "";
            if (ct.contains("mpegurl") || ct.contains("m3u8"))
                return Tipo.HLS;
            if (ct.contains("dash+xml")) return Tipo.DASH;
            if (ct.startsWith("video/") || ct.contains("mp4")
                    || ct.contains("matroska") || ct.contains("webm")
                    || ct.contains("quicktime") || ct.contains("mp2t"))
                return Tipo.DIRETO;
            if (ct.contains("text/html") || ct.contains("text/plain")
                    || ct.contains("json") || ct.contains("xml"))
                return null;
            if (inicio.length >= 7
                    && new String(inicio, 0, 7,
                            Charset.forName("US-ASCII"))
                            .startsWith("#EXTM3U"))
                return Tipo.HLS;
            if (inicio.length >= 8 && inicio[4] == 'f' && inicio[5] == 't'
                    && inicio[6] == 'y' && inicio[7] == 'p')
                return Tipo.DIRETO;
            if (inicio.length >= 4 && (inicio[0] & 255) == 0x1A
                    && (inicio[1] & 255) == 0x45
                    && (inicio[2] & 255) == 0xDF
                    && (inicio[3] & 255) == 0xA3)
                return Tipo.DIRETO; // EBML (mkv/webm)
            if (inicio.length >= 189 && inicio[0] == 0x47
                    && inicio[188] == 0x47)
                return Tipo.DIRETO; // MPEG-TS
            return null;
        }
    }
}
