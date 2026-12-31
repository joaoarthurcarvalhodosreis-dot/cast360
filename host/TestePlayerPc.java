import com.cast360.app.Atualizacao;
import com.cast360.app.HlsFonte;
import com.cast360.app.HlsPlaylist;
import com.cast360.app.PlayerResolver;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

// Teste no PC (sem celular/console) do Cast360 v1.1.0:
// PlayerResolver (fixtures de pagina/player), HlsPlaylist,
// HlsFonte contra servidor HTTP local (master, AES-128, ao vivo,
// seek por segmento, Referer/cookies) e Atualizacao (JSON falso
// maior = obrigatoria, igual = abre normal).
// Uso: ver host/teste_player_pc.sh
public class TestePlayerPc {
    static int ok = 0, falhas = 0;

    static void checa(String nome, boolean cond) {
        if (cond) { ok++; System.out.println("  ok  " + nome); }
        else { falhas++; System.out.println("FALHA " + nome); }
    }

    public static void main(String[] args) throws Exception {
        testesExtracao();
        testesResolverComRedeFalsa();
        testesHlsParse();
        testesHlsFonteLocal();
        testesAtualizacao();
        System.out.println("\n" + ok + " ok, " + falhas + " falhas");
        if (falhas > 0) System.exit(1);
    }

    // extrairDeHtml e package-private; testamos via Buscador falso
    static PlayerResolver.Resultado resolverHtml(String url, String html) {
        PlayerResolver.Buscador falso = new PlayerResolver.Buscador() {
            public PlayerResolver.Resposta buscar(String u, String ref) {
                PlayerResolver.Resposta r = new PlayerResolver.Resposta();
                r.codigo = 200;
                r.urlFinal = u;
                r.contentType = "text/html; charset=utf-8";
                r.corpo = html.getBytes(StandardCharsets.UTF_8);
                return r;
            }
            public Map<String, String> cookies() {
                Map<String, String> c = new HashMap<>();
                c.put("sessao", "abc123");
                return c;
            }
        };
        return new PlayerResolver(falso, null).resolver(url);
    }

    static void testesExtracao() {
        System.out.println("== PlayerResolver: fixtures ==");
        // og:video + titulo
        PlayerResolver.Resultado r = resolverHtml(
                "https://site.exemplo/assistir/123",
                "<html><head><meta property=\"og:title\" "
                + "content=\"Meu Filme &amp; Cia\">"
                + "<meta property=\"og:video:secure_url\" "
                + "content=\"https://cdn.exemplo/filme-720p.mp4?tok=1\">"
                + "</head><body>player</body></html>");
        checa("og:video achado", r.melhor() != null
                && r.melhor().url.contains("filme-720p.mp4"));
        checa("titulo og:title", r.titulo.equals("Meu Filme & Cia"));
        checa("viaPlayer", r.viaPlayer);
        checa("cookie propagado", r.headersPara(r.melhor())
                .getOrDefault("Cookie", "").contains("sessao=abc123"));
        checa("referer propagado", r.headersPara(r.melhor())
                .getOrDefault("Referer", "").contains("site.exemplo"));

        // <video><source> relativo + base
        r = resolverHtml("https://site.exemplo/pagina/",
                "<html><head><base href=\"https://cdn.exemplo/v/\">"
                + "<title>Video X</title></head><body>"
                + "<video controls><source src=\"x.webm\"></video>"
                + "</body></html>");
        checa("video/source relativo com base", r.melhor() != null
                && r.melhor().url.equals("https://cdn.exemplo/v/x.webm"));
        checa("titulo <title>", r.titulo.equals("Video X"));

        // JWPlayer file + qualidade: 720 ganha de 4K
        r = resolverHtml("https://site.exemplo/jw",
                "<script>jwplayer('p').setup({sources:["
                + "{file:\"https://cdn.exemplo/f-2160p.mp4\"},"
                + "{file:\"https://cdn.exemplo/f-720p.mp4\"},"
                + "{file:\"https://cdn.exemplo/f-360p.mp4\"}]});</script>");
        checa("JW file, 720p preferido", r.melhor() != null
                && r.melhor().url.contains("720p"));

        // m3u8 escapado em JSON (\/ e \u0026)
        r = resolverHtml("https://site.exemplo/hls",
                "<script>var cfg={\"hlsUrl\":\"https:\\/\\/cdn.exemplo"
                + "\\/live\\/master.m3u8?tok=a\\u0026b=2\"};</script>");
        checa("m3u8 escapado em JSON", r.melhor() != null
                && r.melhor().tipo == PlayerResolver.Tipo.HLS
                && r.melhor().url.contains("master.m3u8?tok=a&b=2"));

        // hls.js loadSource relativo
        r = resolverHtml("https://site.exemplo/player/",
                "<script>hls.loadSource('stream/index.m3u8');</script>");
        checa("hls.js loadSource relativo", r.melhor() != null
                && r.melhor().url.equals(
                        "https://site.exemplo/player/stream/index.m3u8"));

        // JSON-LD contentUrl
        r = resolverHtml("https://site.exemplo/ld",
                "<script type=\"application/ld+json\">{\"@type\":"
                + "\"VideoObject\",\"contentUrl\":"
                + "\"https://cdn.exemplo/ld.mp4\"}</script>");
        checa("JSON-LD contentUrl", r.melhor() != null
                && r.melhor().url.contains("ld.mp4"));

        // YouTube: muxado 22 ganha do adaptativo 137; cifrado marca
        r = resolverHtml("https://www.youtube.com/watch?v=abc",
                "<script>var ytInitialPlayerResponse={\"streamingData\":"
                + "{\"formats\":[{\"itag\":137,\"url\":"
                + "\"https://rr.googlevideo.com/videoplayback?itag=137\"},"
                + "{\"itag\":22,\"url\":"
                + "\"https://rr.googlevideo.com/videoplayback?itag=22\"},"
                + "{\"itag\":140,\"url\":"
                + "\"https://rr.googlevideo.com/videoplayback?itag=140\"}"
                + "]},\"videoDetails\":{\"title\":\"Video YT\"}};</script>");
        checa("YouTube muxado 22 preferido", r.melhor() != null
                && r.melhor().url.contains("itag=22"));
        checa("YouTube titulo", r.titulo.equals("Video YT"));

        // TikTok playAddr sem extensao
        r = resolverHtml("https://www.tiktok.com/@x/video/1",
                "<script>{\"playAddr\":\"https://v.tiktokcdn.exemplo"
                + "/video/tos/abc/?a=1\\u0026b=2\"}</script>");
        checa("TikTok playAddr", r.melhor() != null
                && r.melhor().url.contains("tiktokcdn"));

        // Facebook playable_url_quality_hd
        r = resolverHtml("https://www.facebook.com/watch/?v=1",
                "<script>{\"playable_url_quality_hd\":"
                + "\"https://video.fbcdn.exemplo/hd.mp4\"}</script>");
        checa("Facebook playable_url", r.melhor() != null
                && r.melhor().url.contains("hd.mp4"));

        // DASH sozinho fica por ultimo / tipo DASH
        r = resolverHtml("https://site.exemplo/dash",
                "<script>var u=\"https://cdn.exemplo/manifest.mpd\";"
                + "var v=\"https://cdn.exemplo/video.mp4\";</script>");
        checa("mp4 ganha de mpd", r.melhor() != null
                && r.melhor().tipo == PlayerResolver.Tipo.DIRETO);

        // DRM/login sem candidato: flags p/ erro honesto
        r = resolverHtml("https://site.exemplo/protegido",
                "<html><body>widevine licenseUrl sign in to continue"
                + "</body></html>");
        checa("DRM detectado", r.protegido);
        checa("login detectado", r.login);
        checa("sem candidato protegido", r.melhor() == null);

        // ruido: preview/thumb nao ganha do filme
        r = resolverHtml("https://site.exemplo/ruido",
                "<meta property=\"og:video\" "
                + "content=\"https://cdn.exemplo/filme.mp4\">"
                + "<script>var p=\"https://cdn.exemplo/preview.mp4\";"
                + "</script>");
        checa("preview nao ganha", r.melhor() != null
                && r.melhor().url.contains("filme.mp4"));

        // classificacao do link colado
        checa("parecePagina youtube",
                PlayerResolver.parecePagina(
                        "https://youtube.com/watch?v=1"));
        checa("parecePagina token sem extensao",
                PlayerResolver.parecePagina(
                        "https://cdn.exemplo/ixeat158K68DPnyrUjFily"));
        checa("direto mp4 nao e pagina",
                !PlayerResolver.parecePagina(
                        "https://cdn.exemplo/filme.mp4?tok=1"));
        checa("tipo m3u8", PlayerResolver.tipoDaUrl(
                "https://cdn.exemplo/a.m3u8?x=1")
                == PlayerResolver.Tipo.HLS);
    }

    static void testesResolverComRedeFalsa() {
        System.out.println("== PlayerResolver: iframe/sniff ==");
        Map<String, String> paginas = new HashMap<>();
        paginas.put("https://site.exemplo/assistir",
                "<html><head><meta property=\"og:title\" "
                + "content=\"Filme do Iframe\"></head><body>"
                + "<iframe src=\"https://player.exemplo/embed/42\">"
                + "</iframe><iframe src=\"https://ads.exemplo/banner\">"
                + "</iframe></body></html>");
        paginas.put("https://player.exemplo/embed/42",
                "<script>jwplayer('p').setup({file:"
                + "\"https://cdn.exemplo/embed-720p.m3u8\"});</script>");
        PlayerResolver.Buscador falso = new PlayerResolver.Buscador() {
            public PlayerResolver.Resposta buscar(String u, String ref) {
                PlayerResolver.Resposta r = new PlayerResolver.Resposta();
                r.codigo = 200;
                r.urlFinal = u;
                r.contentType = "text/html";
                String html = paginas.get(u);
                r.corpo = html != null
                        ? html.getBytes(StandardCharsets.UTF_8)
                        : new byte[0];
                return r;
            }
            public Map<String, String> cookies() {
                return new HashMap<>();
            }
        };
        PlayerResolver.Resultado r = new PlayerResolver(falso, null)
                .resolver("https://site.exemplo/assistir");
        checa("iframe embed seguido", r.melhor() != null
                && r.melhor().url.contains("embed-720p.m3u8"));
        checa("titulo da pagina mae", r.titulo.equals("Filme do Iframe"));
        checa("referer do iframe", r.melhor() != null
                && r.headersPara(r.melhor()).getOrDefault("Referer", "")
                        .contains("player.exemplo"));

        // sniff: link com token que ja e stream (content-type)
        PlayerResolver.Buscador sniff = new PlayerResolver.Buscador() {
            public PlayerResolver.Resposta buscar(String u, String ref) {
                PlayerResolver.Resposta r = new PlayerResolver.Resposta();
                r.codigo = 200;
                r.urlFinal = u;
                r.contentType = "video/mp4";
                r.tipoStream = PlayerResolver.Tipo.DIRETO;
                return r;
            }
            public Map<String, String> cookies() {
                return new HashMap<>();
            }
        };
        r = new PlayerResolver(sniff, null)
                .resolver("https://cdn.exemplo/token-sem-extensao");
        checa("sniff content-type direto", r.melhor() != null
                && r.melhor().tipo == PlayerResolver.Tipo.DIRETO
                && !r.viaPlayer);
    }

    static void testesHlsParse() {
        System.out.println("== HlsPlaylist ==");
        String master = "#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=8000000,"
                + "RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\"\n"
                + "1080/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2500000,"
                + "RESOLUTION=1280x720,CODECS=\"avc1.64001f,mp4a.40.2\"\n"
                + "720/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=800000,"
                + "RESOLUTION=640x360,CODECS=\"avc1.64001e,mp4a.40.2\"\n"
                + "360/index.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=4000000,"
                + "RESOLUTION=1280x720,CODECS=\"hvc1.1.6,mp4a.40.2\"\n"
                + "720-hevc/index.m3u8\n";
        HlsPlaylist p = HlsPlaylist.parse(master,
                "https://cdn.exemplo/master.m3u8");
        checa("master parse", p.master && p.variantes.size() == 4);
        checa("variante 720p h264 escolhida",
                p.escolherVariante().url.contains("/720/"));

        String media = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n"
                + "#EXT-X-MEDIA-SEQUENCE:42\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"chave.bin\","
                + "IV=0x0000000000000000000000000000002a\n"
                + "#EXTINF:6.0,\nseg42.ts\n"
                + "#EXTINF:5.5,\nseg43.ts\n"
                + "#EXT-X-KEY:METHOD=NONE\n"
                + "#EXTINF:6.0,\nseg44.ts\n"
                + "#EXT-X-ENDLIST\n";
        p = HlsPlaylist.parse(media, "https://cdn.exemplo/v/index.m3u8");
        checa("media VOD", !p.aoVivo && p.segmentos.size() == 3);
        checa("duracao total", Math.abs(p.duracaoTotal - 17.5) < 0.01);
        checa("sequencia", p.segmentos.get(0).sequencia == 42);
        checa("chave AES-128 + IV", p.segmentos.get(0).chaveUrl
                .endsWith("chave.bin") && p.segmentos.get(0).iv != null
                && p.segmentos.get(0).iv[15] == 42);
        checa("chave NONE limpa", p.segmentos.get(2).chaveUrl == null);
        checa("segmentoNoTempo", p.segmentoNoTempo(7) == 1
                && p.segmentoNoTempo(0) == 0
                && p.segmentoNoTempo(999) == 2);

        String live = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n"
                + "#EXT-X-MEDIA-SEQUENCE:100\n"
                + "#EXTINF:4,\na.ts\n#EXTINF:4,\nb.ts\n";
        p = HlsPlaylist.parse(live, "https://cdn.exemplo/live.m3u8");
        checa("ao vivo sem ENDLIST", p.aoVivo);

        String fmp4 = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\","
                + "BYTERANGE=\"800@0\"\n"
                + "#EXTINF:6,\n#EXT-X-BYTERANGE:1000@800\nfilme.mp4\n"
                + "#EXTINF:6,\n#EXT-X-BYTERANGE:1000\nfilme.mp4\n"
                + "#EXT-X-ENDLIST\n";
        p = HlsPlaylist.parse(fmp4, "https://cdn.exemplo/f/index.m3u8");
        checa("EXT-X-MAP fMP4", p.mapaUrl.endsWith("init.mp4")
                && p.mapaFaixaTam == 800);
        checa("byterange sequencial",
                p.segmentos.get(1).faixaInicio == 1800);
    }

    static byte[] padrao(int n, int semente) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) ((i * 31 + semente) & 255);
        return b;
    }

    // Transporte falso: o sandbox bloqueia TCP do Java; a logica
    // (playlist/AES/janela/seek/ao vivo/headers) e a mesma, so o
    // HttpURLConnection real fica p/ o celular confirmar.
    static class TransporteFalso implements HlsFonte.Transporte {
        final Map<String, byte[]> arquivos = new HashMap<>();
        final Map<String, String> ultimoHeader = new HashMap<>();
        final List<String> pedidos = new ArrayList<>();
        // ao vivo: playlist muda a cada pedido
        String[] playlistsLive;
        int pedidosLive;

        public byte[] baixar(String url, Map<String, String> headers,
                long faixaInicio, long faixaTam) throws Exception {
            synchronized (pedidos) { pedidos.add(url); }
            ultimoHeader.putAll(headers);
            String path = new java.net.URI(url).getPath();
            byte[] corpo;
            if (path.equals("/live.m3u8") && playlistsLive != null) {
                int i = Math.min(pedidosLive++,
                        playlistsLive.length - 1);
                corpo = playlistsLive[i].getBytes(StandardCharsets.UTF_8);
            } else {
                corpo = arquivos.get(path);
            }
            if (corpo == null) throw new Exception("404 " + path);
            if (faixaInicio >= 0 && faixaTam > 0) {
                byte[] corte = new byte[(int) faixaTam];
                System.arraycopy(corpo, (int) faixaInicio, corte, 0,
                        (int) faixaTam);
                return corte;
            }
            return corpo;
        }
    }

    static void testesHlsFonteLocal() throws Exception {
        System.out.println("== HlsFonte: transporte falso ==");
        byte[] seg0 = padrao(5000, 1), seg1 = padrao(4000, 2);
        byte[] seg2Claro = padrao(3000, 3);
        byte[] chave = padrao(16, 7);
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        byte[] iv = new byte[16]; iv[15] = 2;
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(chave, "AES"),
                new IvParameterSpec(iv));
        byte[] seg2Cifrado = c.doFinal(seg2Claro);

        TransporteFalso tr = new TransporteFalso();
        tr.arquivos.put("/master.m3u8", ("#EXTM3U\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=8000000,"
                + "RESOLUTION=1920x1080\n1080.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2000000,"
                + "RESOLUTION=1280x720\n720.m3u8\n")
                .getBytes(StandardCharsets.UTF_8));
        tr.arquivos.put("/720.m3u8", ("#EXTM3U\n"
                + "#EXT-X-TARGETDURATION:6\n"
                + "#EXTINF:6,\nseg0.ts\n"
                + "#EXTINF:6,\nseg1.ts\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"chave.bin\"\n"
                + "#EXTINF:6,\nseg2.ts\n"
                + "#EXT-X-ENDLIST\n").getBytes(StandardCharsets.UTF_8));
        tr.arquivos.put("/seg0.ts", seg0);
        tr.arquivos.put("/seg1.ts", seg1);
        tr.arquivos.put("/seg2.ts", seg2Cifrado);
        tr.arquivos.put("/chave.bin", chave);

        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", PlayerResolver.UA);
        headers.put("Referer", "https://player.exemplo/embed/42");
        headers.put("Cookie", "sessao=abc123");
        HlsFonte fonte = new HlsFonte(
                "https://cdn.exemplo/master.m3u8", headers, null, tr);
        fonte.abrir();
        checa("HLS variante 720", fonte.varianteInfo.equals("720p"));
        checa("HLS duracao VOD", Math.abs(fonte.duracaoSeg - 18) < 0.1);
        fonte.comecar();
        byte[] tudo = lerTudo(fonte);
        checa("segmentos concatenados + AES-128 decifrado",
                Arrays.equals(tudo, concatenar(seg0, seg1, seg2Claro)));
        checa("referer nos segmentos", tr.ultimoHeader
                .getOrDefault("Referer", "").contains("player.exemplo"));
        checa("cookie nos segmentos", tr.ultimoHeader
                .getOrDefault("Cookie", "").contains("sessao=abc123"));
        fonte.fechar();

        // seek VOD: comecar no segmento dos 13s (seg2)
        HlsFonte fonte2 = new HlsFonte(
                "https://cdn.exemplo/720.m3u8", headers, null, tr);
        fonte2.abrir();
        double ini = fonte2.iniciarEmSegundos(13);
        checa("seek cai no segmento certo", Math.abs(ini - 12) < 0.1);
        fonte2.comecar();
        checa("seek le so do segmento em diante",
                Arrays.equals(lerTudo(fonte2), seg2Claro));
        fonte2.fechar();

        // SAMPLE-AES: erro claro de protegido
        TransporteFalso trDrm = new TransporteFalso();
        trDrm.arquivos.put("/drm.m3u8", ("#EXTM3U\n"
                + "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n"
                + "#EXTINF:6,\nseg.ts\n#EXT-X-ENDLIST\n")
                .getBytes(StandardCharsets.UTF_8));
        boolean erroDrm = false;
        try {
            new HlsFonte("https://cdn.exemplo/drm.m3u8", headers,
                    null, trDrm).abrir();
        } catch (HlsFonte.ErroHls e) {
            erroDrm = e.getMessage().contains("SAMPLE-AES");
        }
        checa("SAMPLE-AES recusado com erro claro", erroDrm);
        testesHlsAoVivo(headers);
    }

    static void testesHlsAoVivo(Map<String, String> headers)
            throws Exception {
        byte[] a = padrao(2000, 11), b = padrao(2000, 12);
        byte[] cc = padrao(2000, 13);
        TransporteFalso tr = new TransporteFalso();
        tr.playlistsLive = new String[]{
                "#EXTM3U\n#EXT-X-TARGETDURATION:1\n"
                        + "#EXT-X-MEDIA-SEQUENCE:0\n"
                        + "#EXTINF:1,\na.ts\n#EXTINF:1,\nb.ts\n",
                "#EXTM3U\n#EXT-X-TARGETDURATION:1\n"
                        + "#EXT-X-MEDIA-SEQUENCE:1\n"
                        + "#EXTINF:1,\nb.ts\n#EXTINF:1,\nc.ts\n"
                        + "#EXT-X-ENDLIST\n"};
        tr.arquivos.put("/a.ts", a);
        tr.arquivos.put("/b.ts", b);
        tr.arquivos.put("/c.ts", cc);
        HlsFonte fonte = new HlsFonte("https://cdn.exemplo/live.m3u8",
                headers, null, tr);
        fonte.abrir();
        checa("ao vivo detectado", fonte.aoVivo);
        fonte.comecar();
        checa("ao vivo recarrega e segue segmentos novos",
                Arrays.equals(lerTudo(fonte), concatenar(a, b, cc)));
        fonte.fechar();
    }

    static byte[] lerTudo(HlsFonte fonte) {
        java.io.ByteArrayOutputStream out =
                new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long pos = 0;
        int n;
        while ((n = fonte.lerEm(pos, buf, 0, buf.length)) > 0) {
            out.write(buf, 0, n);
            pos += n;
        }
        return out.toByteArray();
    }

    static byte[] concatenar(byte[]... partes) {
        java.io.ByteArrayOutputStream out =
                new java.io.ByteArrayOutputStream();
        for (byte[] p : partes) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    static String jsonRelease(String tag, boolean prerelease,
            boolean comApk) {
        String sha = "a".repeat(64);
        return "{\"tag_name\":\"" + tag + "\",\"draft\":false,"
                + "\"prerelease\":" + prerelease + ","
                + "\"body\":\"Notas da versao\",\"assets\":["
                + (comApk
                        ? "{\"name\":\"cast360-" + tag + "-xbox.zip\","
                                + "\"size\":700000,\"digest\":\"sha256:"
                                + sha + "\",\"browser_download_url\":"
                                + "\"https://github.com/x/y/releases/"
                                + "download/" + tag
                                + "/cast360-" + tag + "-xbox.zip\"},"
                                + "{\"name\":\"Cast360-"
                                + tag.substring(1) + ".apk\","
                                + "\"size\":80000,\"digest\":\"sha256:"
                                + sha + "\",\"browser_download_url\":"
                                + "\"https://github.com/x/y/releases/"
                                + "download/" + tag + "/Cast360-"
                                + tag.substring(1) + ".apk\"}"
                        : "")
                + "]}";
    }

    static void testesAtualizacao() {
        System.out.println("== Atualizacao obrigatoria ==");
        Atualizacao.Resultado r = Atualizacao.decidir(
                jsonRelease("v1.2.0", false, true), "1.1.0");
        checa("versao maior = ATUALIZAR (tela obrigatoria)",
                r.decisao == Atualizacao.Decisao.ATUALIZAR);
        checa("asset APK escolhido", r.release.apkNome
                .equals("Cast360-1.2.0.apk"));
        checa("digest sha256 lido", r.release.apkSha256.length() == 64);
        checa("tamanho lido", r.release.apkTamanho == 80000);
        r = Atualizacao.decidir(jsonRelease("v1.1.0", false, true),
                "1.1.0");
        checa("versao igual = EM_DIA (abre normal)",
                r.decisao == Atualizacao.Decisao.EM_DIA);
        r = Atualizacao.decidir(jsonRelease("v1.0.2", false, true),
                "1.1.0");
        checa("versao menor = EM_DIA",
                r.decisao == Atualizacao.Decisao.EM_DIA);
        r = Atualizacao.decidir(jsonRelease("v9.9.9", true, true),
                "1.1.0");
        checa("prerelease ignorada",
                r.decisao == Atualizacao.Decisao.FALHOU);
        r = Atualizacao.decidir(jsonRelease("v1.2.0", false, false),
                "1.1.0");
        checa("sem APK nao bloqueia",
                r.decisao == Atualizacao.Decisao.FALHOU);
        r = Atualizacao.decidir("nao e json", "1.1.0");
        checa("lixo = FALHOU (abre normal)",
                r.decisao == Atualizacao.Decisao.FALHOU);
        checa("comparacao 1.10 > 1.9",
                Atualizacao.maisNova("1.10.0", "1.9.9"));
        checa("beta nao e estavel",
                Atualizacao.parseVersao("1.2.0-beta") == null);
    }
}
