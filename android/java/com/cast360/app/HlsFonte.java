package com.cast360.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

// Cast360 v1.1 -- fonte HLS p/ o MediaExtractor (Java puro, testavel
// no PC): baixa a playlist (master -> variante <=720p), baixa os
// segmentos em segundo plano (TS ou fMP4 com EXT-X-MAP), descriptografa
// AES-128 (EXT-X-KEY, IV explicito ou pela sequencia) e entrega os
// bytes concatenados via lerEm(pos), que bloqueia esperando o
// download -- o mesmo contrato do MediaDataSource do Android, que o
// CastService embrulha em HlsDataSource.
//
// Janela de memoria: guarda no maximo ~64 MB de segmentos (descarta
// os ja lidos), entao filme longo nao enche o celular. Seek em VOD
// nao e por posicao de byte: o CastService reabre a fonte no
// segmento do tempo alvo (iniciarEmSegundos). Ao vivo recarrega a
// playlist e segue os segmentos novos; seek ao vivo nao existe.
public final class HlsFonte {
    public interface Ouvinte {
        void etapa(String texto);
    }

    public static final class ErroHls extends Exception {
        ErroHls(String m) { super(m); }
    }

    private static final long JANELA_BYTES = 64L * 1024 * 1024;
    private static final int MAX_SEGMENTO = 32 * 1024 * 1024;

    // Transporte de bytes injetavel (teste no PC sem rede; no app
    // e o HTTP real abaixo, com headers do player propagados).
    public interface Transporte {
        byte[] baixar(String url, Map<String, String> headers,
                long faixaInicio, long faixaTam) throws Exception;
    }

    private final String urlPlaylist;
    private final Map<String, String> headers;
    private final Ouvinte ouvinte;
    private final Transporte transporte;

    private HlsPlaylist playlist;       // media playlist atual
    private String urlMedia;
    public boolean aoVivo;
    public double duracaoSeg;           // 0 = ao vivo/desconhecida
    public String varianteInfo = "";
    public double tempoInicialSeg;      // inicio do 1o segmento baixado

    private final Object trava = new Object();
    // segmentos baixados em ordem: [inicioByte, bytes]
    private final List<long[]> indices = new ArrayList<>();
    private final List<byte[]> dados = new ArrayList<>();
    private long bytesBaixados;         // fim absoluto do ultimo byte
    private long bytesDescartados;      // inicio absoluto guardado
    private long maiorLeitura;
    private boolean fimDownload;
    private volatile boolean fechada;
    private volatile String erro = "";
    private Thread baixador;
    private int segmentoInicial;
    private final Map<String, byte[]> chaves = new HashMap<>();

    public HlsFonte(String urlPlaylist, Map<String, String> headers,
            Ouvinte ouvinte) {
        this(urlPlaylist, headers, ouvinte, null);
    }

    public HlsFonte(String urlPlaylist, Map<String, String> headers,
            Ouvinte ouvinte, Transporte transporte) {
        this.urlPlaylist = urlPlaylist;
        this.headers = headers != null ? headers
                : new HashMap<String, String>();
        this.ouvinte = ouvinte;
        this.transporte = transporte;
    }

    private void etapa(String txt) {
        if (ouvinte != null) ouvinte.etapa(txt);
    }

    public String erro() {
        return erro;
    }

    // Busca playlist(s) e prepara; nao baixa segmento ainda.
    public void abrir() throws ErroHls {
        etapa("abrindo o stream HLS...");
        String texto = baixarTexto(urlPlaylist);
        if (!HlsPlaylist.ehPlaylist(texto))
            throw new ErroHls("Esse link .m3u8 nao devolveu uma "
                    + "playlist HLS (pode ter expirado ou pedir login).");
        HlsPlaylist p = HlsPlaylist.parse(texto, urlPlaylist);
        urlMedia = urlPlaylist;
        if (p.master) {
            HlsPlaylist.Variante v = p.escolherVariante();
            if (v == null)
                throw new ErroHls("A playlist HLS nao tem variante "
                        + "de video que o celular decodifica.");
            varianteInfo = v.altura > 0 ? v.altura + "p"
                    : v.banda > 0 ? (v.banda / 1000) + " kbps" : "";
            etapa("achei o player HLS"
                    + (varianteInfo.isEmpty() ? ""
                            : " (" + varianteInfo + ")")
                    + ", abrindo...");
            urlMedia = v.url;
            texto = baixarTexto(urlMedia);
            if (!HlsPlaylist.ehPlaylist(texto))
                throw new ErroHls("A variante HLS escolhida nao "
                        + "devolveu playlist.");
            p = HlsPlaylist.parse(texto, urlMedia);
        }
        if (p.segmentos.isEmpty())
            throw new ErroHls("A playlist HLS esta vazia (sem "
                    + "segmentos de video).");
        for (HlsPlaylist.Segmento s : p.segmentos) {
            if (s.chaveMetodo != null && !s.chaveMetodo.isEmpty()
                    && !s.chaveMetodo.equals("NONE")
                    && !s.chaveMetodo.equals("AES-128"))
                throw new ErroHls("Esse HLS usa criptografia "
                        + s.chaveMetodo + " (protegido/DRM), que o "
                        + "Cast360 nao abre.");
        }
        playlist = p;
        aoVivo = p.aoVivo;
        duracaoSeg = aoVivo ? 0 : p.duracaoTotal;
        if (aoVivo) etapa("stream HLS ao vivo, abrindo...");
    }

    // Seek VOD: comecar a baixar do segmento do tempo alvo. Chamar
    // antes de comecar(). Retorna o tempo real do segmento.
    public double iniciarEmSegundos(double alvoSeg) {
        if (playlist == null || aoVivo) return 0;
        segmentoInicial = playlist.segmentoNoTempo(alvoSeg);
        tempoInicialSeg = playlist.segmentos.get(segmentoInicial)
                .inicioSeg;
        return tempoInicialSeg;
    }

    public void comecar() {
        baixador = new Thread(new Runnable() {
            @Override public void run() {
                baixarTudo();
            }
        }, "cast360-hls");
        baixador.setDaemon(true);
        baixador.start();
    }

    public void fechar() {
        fechada = true;
        synchronized (trava) {
            trava.notifyAll();
        }
        if (baixador != null) baixador.interrupt();
    }

    // Contrato MediaDataSource.readAt: bloqueia ate ter byte ou fim.
    public int lerEm(long pos, byte[] buffer, int offset, int tamanho) {
        if (tamanho <= 0) return 0;
        long limite = System.currentTimeMillis() + 45000;
        synchronized (trava) {
            while (true) {
                if (fechada) return -1;
                if (pos < bytesDescartados) return -1; // ja descartado
                if (pos < bytesBaixados) {
                    int n = copiar(pos, buffer, offset, tamanho);
                    if (pos + n > maiorLeitura) maiorLeitura = pos + n;
                    descartarVelhos();
                    trava.notifyAll(); // libera o baixador (janela)
                    return n;
                }
                if (fimDownload) return -1;
                long falta = limite - System.currentTimeMillis();
                if (falta <= 0) {
                    if (erro.isEmpty())
                        erro = "O stream HLS parou de baixar "
                                + "(rede ou servidor lento).";
                    return -1;
                }
                try {
                    trava.wait(Math.min(falta, 1000));
                } catch (InterruptedException e) {
                    return -1;
                }
            }
        }
    }

    public long tamanho() {
        synchronized (trava) {
            return fimDownload && erro.isEmpty() ? bytesBaixados : -1;
        }
    }

    private int copiar(long pos, byte[] buffer, int offset, int tamanho) {
        for (int i = 0; i < indices.size(); i++) {
            long ini = indices.get(i)[0];
            byte[] d = dados.get(i);
            if (pos >= ini && pos < ini + d.length) {
                int dentro = (int) (pos - ini);
                int n = Math.min(tamanho, d.length - dentro);
                System.arraycopy(d, dentro, buffer, offset, n);
                return n;
            }
        }
        return -1;
    }

    private void descartarVelhos() {
        while (indices.size() > 1
                && bytesBaixados - bytesDescartados > JANELA_BYTES) {
            long ini = indices.get(0)[0];
            int tam = dados.get(0).length;
            if (ini + tam > maiorLeitura - 8L * 1024 * 1024) break;
            indices.remove(0);
            dados.remove(0);
            bytesDescartados = ini + tam;
        }
    }

    private void entregar(byte[] bytes) throws InterruptedException {
        synchronized (trava) {
            // nao baixar muito na frente da leitura (pausa longa /
            // filme inteiro na memoria)
            while (!fechada
                    && bytesBaixados - maiorLeitura > JANELA_BYTES)
                trava.wait(1000);
            if (fechada) return;
            indices.add(new long[]{bytesBaixados});
            dados.add(bytes);
            bytesBaixados += bytes.length;
            trava.notifyAll();
        }
    }

    private void baixarTudo() {
        try {
            if (playlist.mapaUrl != null) {
                byte[] init = baixarBytes(playlist.mapaUrl,
                        playlist.mapaFaixaInicio, playlist.mapaFaixaTam);
                entregar(init);
            }
            List<HlsPlaylist.Segmento> segs =
                    new ArrayList<>(playlist.segmentos);
            int idx = segmentoInicial;
            long ultimaSeq = -1;
            while (!fechada) {
                while (idx < segs.size() && !fechada) {
                    HlsPlaylist.Segmento s = segs.get(idx++);
                    ultimaSeq = s.sequencia;
                    byte[] bytes = baixarSegmentoComRetry(s);
                    if (bytes == null) return; // erro ja registrado
                    entregar(descriptografar(s, bytes));
                }
                if (!aoVivo || fechada) break;
                // ao vivo: espera e recarrega a playlist
                long espera = (long) Math.max(1000,
                        playlist.alvoDuracao * 500);
                Thread.sleep(espera);
                String texto = baixarTexto(urlMedia);
                if (!HlsPlaylist.ehPlaylist(texto)) {
                    erro = "A playlist ao vivo parou de responder.";
                    break;
                }
                HlsPlaylist nova = HlsPlaylist.parse(texto, urlMedia);
                playlist = nova;
                segs = new ArrayList<>();
                for (HlsPlaylist.Segmento s : nova.segmentos)
                    if (s.sequencia > ultimaSeq) segs.add(s);
                idx = 0;
                if (!nova.aoVivo && segs.isEmpty()) break; // acabou
                if (segs.isEmpty()) continue;
                // pulou segmento (pausa longa): segue do que tem
            }
        } catch (ErroHls e) {
            if (erro.isEmpty()) erro = e.getMessage();
        } catch (InterruptedException e) {
            // fechada
        } catch (Exception e) {
            if (!fechada && erro.isEmpty())
                erro = "Falha baixando o HLS: "
                        + e.getClass().getSimpleName()
                        + (e.getMessage() != null
                                ? ": " + e.getMessage() : "");
        } finally {
            synchronized (trava) {
                fimDownload = true;
                trava.notifyAll();
            }
        }
    }

    private byte[] baixarSegmentoComRetry(HlsPlaylist.Segmento s)
            throws Exception {
        Exception ultimo = null;
        for (int tentativa = 0; tentativa < 3 && !fechada; tentativa++) {
            try {
                return baixarBytes(s.url, s.faixaInicio, s.faixaTam);
            } catch (Exception e) {
                ultimo = e;
                Thread.sleep(700L * (tentativa + 1));
            }
        }
        if (!fechada)
            erro = "Nao consegui baixar um pedaco do video HLS ("
                    + PlayerResolver.hostDe(s.url) + "): "
                    + (ultimo != null ? ultimo.getMessage() : "");
        return null;
    }

    private byte[] descriptografar(HlsPlaylist.Segmento s, byte[] bytes)
            throws Exception {
        if (s.chaveUrl == null || s.chaveMetodo == null
                || !s.chaveMetodo.equals("AES-128")) return bytes;
        byte[] chave = chaves.get(s.chaveUrl);
        if (chave == null) {
            chave = baixarBytes(s.chaveUrl, -1, -1);
            if (chave.length != 16)
                throw new ErroHls("A chave AES-128 do HLS veio com "
                        + "tamanho errado (" + chave.length + " bytes).");
            chaves.put(s.chaveUrl, chave);
        }
        byte[] iv = s.iv != null ? s.iv
                : HlsPlaylist.ivDaSequencia(s.sequencia);
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(chave, "AES"),
                new IvParameterSpec(iv));
        return c.doFinal(bytes);
    }

    // ---------------- HTTP (headers do player propagados) ----------------

    private String baixarTexto(String url) throws ErroHls {
        try {
            byte[] b = baixarBytes(url, -1, -1);
            return new String(b, Charset.forName("UTF-8"));
        } catch (ErroHls e) {
            throw e;
        } catch (Exception e) {
            throw new ErroHls("Nao consegui abrir a playlist HLS em "
                    + PlayerResolver.hostDe(url) + ": " + e.getMessage());
        }
    }

    byte[] baixarBytes(String url, long faixaInicio, long faixaTam)
            throws Exception {
        if (transporte != null)
            return transporte.baixar(url, headers, faixaInicio,
                    faixaTam);
        String atual = url;
        for (int salto = 0; salto < 6; salto++) {
            HttpURLConnection c = (HttpURLConnection)
                    new URL(atual).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            for (Map.Entry<String, String> h : headers.entrySet())
                c.setRequestProperty(h.getKey(), h.getValue());
            if (faixaInicio >= 0 && faixaTam > 0)
                c.setRequestProperty("Range", "bytes=" + faixaInicio
                        + "-" + (faixaInicio + faixaTam - 1));
            int codigo = c.getResponseCode();
            String location = c.getHeaderField("Location");
            if (codigo >= 300 && codigo < 400 && location != null) {
                String prox = PlayerResolver.absolutizar(location, atual);
                c.disconnect();
                if (prox == null) break;
                atual = prox;
                continue;
            }
            if (codigo != 200 && codigo != 206) {
                c.disconnect();
                throw new ErroHls("servidor respondeu " + codigo);
            }
            InputStream in = c.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_SEGMENTO)
                        throw new ErroHls("segmento HLS grande demais");
                    if (faixaTam > 0 && out.size() >= faixaTam) break;
                }
                byte[] bytes = out.toByteArray();
                if (faixaTam > 0 && codigo == 200
                        && faixaInicio > 0 && bytes.length > faixaTam) {
                    // servidor ignorou o Range: corta aqui
                    byte[] corte = new byte[(int) faixaTam];
                    System.arraycopy(bytes, (int) faixaInicio, corte, 0,
                            (int) faixaTam);
                    return corte;
                }
                return bytes;
            } finally {
                try { in.close(); } catch (Exception ignored) {}
                c.disconnect();
            }
        }
        throw new ErroHls("redirect demais no HLS");
    }
}
