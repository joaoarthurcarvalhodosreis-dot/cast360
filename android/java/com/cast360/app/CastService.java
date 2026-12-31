package com.cast360.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

// Cast360 v1.1.0 -- modo VIDEO do app unificado. Novidade: aceita
// link direto OU pagina com player (PlayerResolver acha o stream na
// pagina/iframe, HlsFonte toca HLS .m3u8 com AES-128/ao vivo) e
// manda o pacote tipo 11 com a fonte ("PLAYER <host>"/"DIRETO"/
// "HLS") p/ a TV mostrar; XEX antigo ignora o tipo 11.
// Motor do emissor de video.
// Baixa e decodifica o video no celular (MediaExtractor +
// MediaCodec, porque o homebrew do Xbox 360 nao decodifica H.264),
// converte para JPEG (max 960x540, qualidade ~70, max ~30fps) + PCM
// s16le estereo 48kHz e transmite ao Xbox por TCP 47921 no protocolo:
//   pacotes ['C','3',tipo:u8,tamanho:u32be][payload]
//   app->Xbox: 3=titulo, 6=pedaco de JPEG [seq offset total dados]
//              (~16KB, audio intercalado), 7=audio [seq]+PCM,
//              9="POS <seg> DUR <seg> ESTADO <TOCANDO|PAUSADO>" 1x/s
//   Xbox->app: 5=ACK (estatisticas), 8=comando PAUSE/PLAY/STOP/SEEK+-10
// Ritmo pelo PTS dos codecs (relogio compartilhado audio/video); pausa
// segura o envio, seek usa extractor.seekTo + flush dos codecs.
// Servico em primeiro plano (mediaPlayback) + wake/wifi lock: continua
// com a tela apagada e com o app em segundo plano.
public class CastService extends Service {
    // estado lido pela MainActivity
    public static volatile boolean ativo = false;
    public static volatile String estado = "";
    public static volatile String ultimoErro = "";
    public static volatile String ackXbox = "";
    public static volatile String tituloAtual = "";
    public static volatile long posSeg = 0;
    public static volatile long durSeg = 0;
    public static volatile boolean pausado = false;
    public static volatile long quadrosEnviados = 0;
    public static volatile long descartados = 0;

    private static volatile CastService instancia;

    // v1.1.2: 832x468 (era 960x540). No teste da v1.1.1 o Xbox
    // gastava decode 35ms + escala 29ms por quadro e pulava 99 de
    // 421; quadro menor decodifica bem mais rapido e a TV amplia.
    private static final int MAX_W = 832, MAX_H = 468;
    private static final int QUALIDADE_JPEG = 64; // v1.1.2: base, adapta pelo ACK
    private static final long INTERVALO_MIN_US = 1000000L / 25; // v1.1.2: filme e 24/25fps
    private static final int PEDACO_JPEG = 65536; // v1.1.1: menos pacotes
    private static final int PACOTE_AUDIO = 4096; // ~21ms de PCM 48k estereo
    private static final int ADIANTO_VIDEO_MS = 40;
    private static final int ADIANTO_AUDIO_MS = 140; // v1.1.2: era 250 (audio_ms=517)

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private volatile Sessao sessaoAtual;

    // Comandos da tela do app (os do controle do Xbox chegam pelo socket
    // e caem no mesmo caminho).
    public static void comando(String cmd) {
        CastService s = instancia;
        if (s == null || s.sessaoAtual == null) {
            if ("STOP".equals(cmd)) { estado = "parado"; pausado = false; }
            return;
        }
        s.aplicarComando(s.sessaoAtual, cmd);
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instancia = this;
        garantirCanal();
        try {
            startForeground(1, notification("Preparando..."),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } catch (Exception e) {
            ultimoErro = "Android recusou o servico de video: "
                    + e.getMessage();
            estado = "erro";
            stopSelf();
            return START_NOT_STICKY;
        }

        if (intent != null && intent.getBooleanExtra("stop", false)) {
            if (sessaoAtual != null) aplicarComando(sessaoAtual, "STOP");
            else { estado = "parado"; stopSelf(); }
            return START_NOT_STICKY;
        }
        String ip = intent != null ? intent.getStringExtra("ip") : null;
        int port = intent != null ? intent.getIntExtra("port", 47921) : 47921;
        String url = intent != null ? intent.getStringExtra("url") : null;
        String titulo = intent != null ? intent.getStringExtra("titulo") : null;
        if (ip == null || url == null) {
            ultimoErro = "Faltou o Xbox ou o link do video.";
            estado = "erro";
            stopSelf();
            return START_NOT_STICKY;
        }

        // sessao nova substitui a anterior (trocar de video sem parar antes)
        Sessao velha = sessaoAtual;
        if (velha != null) velha.cancelar();
        Sessao sessao = new Sessao(ip, port, url.trim(),
                titulo != null ? titulo.trim() : "");
        sessaoAtual = sessao;
        ativo = true;
        pausado = false;
        posSeg = 0;
        durSeg = 0;
        quadrosEnviados = 0;
        descartados = 0;
        ackXbox = "";
        ultimoErro = "";
        tituloAtual = "";
        estado = "conectando ao Xbox...";
        adquirirLocks();
        new Thread(() -> motor(sessao), "cast360-motor").start();
        return START_NOT_STICKY;
    }

    private void adquirirLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "Cast360:video");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
        } catch (Exception ignored) {
        }
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(WIFI_SERVICE);
                wifiLock = wm.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Cast360");
                wifiLock.setReferenceCounted(false);
            }
            if (!wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception ignored) {
        }
    }

    // v1.0.1: canal criado e canal da notificacao sempre o mesmo
    // ("cast360"); divergencia derruba o processo no startForeground
    // (foi o crash da v1.0 no servico de espelhamento).
    private void garantirCanal() {
        try {
            NotificationManager nm =
                    getSystemService(NotificationManager.class);
            if (nm.getNotificationChannel("cast360") == null)
                nm.createNotificationChannel(new NotificationChannel(
                        "cast360", "Cast360",
                        NotificationManager.IMPORTANCE_LOW));
        } catch (Exception ignored) {
        }
    }

    private Notification notification(String text) {
        garantirCanal();
        Intent abrir = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, abrir,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "cast360")
                .setContentTitle("Cast360")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pi)
                .build();
    }

    private void notificar(String text) {
        try {
            getSystemService(NotificationManager.class)
                    .notify(1, notification(text));
        } catch (Exception ignored) {
        }
    }

    // ---------------- sessao / protocolo ----------------

    private class Sessao {
        final String ip;
        final int port;
        final String url;
        final String tituloPedido;
        volatile boolean cancelada = false;
        volatile boolean pararPedido = false;
        volatile boolean pausada = false;
        volatile double seekAlvoSeg = -1;
        volatile boolean umQuadroAposSeek = false;
        volatile Socket socket;
        volatile HlsFonte fonteHls;
        final ArrayBlockingQueue<byte[]> filaControle =
                new ArrayBlockingQueue<>(16);
        final ArrayBlockingQueue<byte[]> filaAudio =
                new ArrayBlockingQueue<>(96);
        final AtomicReference<byte[]> videoPendente = new AtomicReference<>();
        volatile long videoSeq = 0;
        volatile int qualidade = QUALIDADE_JPEG; // v1.1.2: adapta pelo decode_ms do ACK
        volatile long audioSeq = 0;
        // relogio de reproducao: PTS -> hora de parede
        volatile long basePtsUs = Long.MIN_VALUE;
        volatile long baseWallMs = 0;

        Sessao(String ip, int port, String url, String tituloPedido) {
            this.ip = ip;
            this.port = port;
            this.url = url;
            this.tituloPedido = tituloPedido;
        }

        void cancelar() {
            cancelada = true;
            try { if (fonteHls != null) fonteHls.fechar(); }
            catch (Exception ignored) {}
            try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        }

        boolean atual() {
            return sessaoAtual == this && !cancelada;
        }
    }

    private void setEstado(Sessao s, String txt) {
        if (s.atual()) estado = txt;
    }

    private void setErro(Sessao s, String txt) {
        if (sessaoAtual == s) ultimoErro = txt;
    }

    private static byte[] pacote(int type, byte[] payload) {
        byte[] pkt = new byte[7 + payload.length];
        pkt[0] = 'C';
        pkt[1] = '3';
        pkt[2] = (byte) type;
        pkt[3] = (byte) (payload.length >> 24);
        pkt[4] = (byte) (payload.length >> 16);
        pkt[5] = (byte) (payload.length >> 8);
        pkt[6] = (byte) payload.length;
        System.arraycopy(payload, 0, pkt, 7, payload.length);
        return pkt;
    }

    private static void be32(byte[] b, int off, long v) {
        b[off] = (byte) (v >> 24);
        b[off + 1] = (byte) (v >> 16);
        b[off + 2] = (byte) (v >> 8);
        b[off + 3] = (byte) v;
    }

    private void aplicarComando(Sessao s, String cmdBruto) {
        if (cmdBruto == null) return;
        String cmd = cmdBruto.trim().toUpperCase();
        switch (cmd) {
            case "PAUSE":
                if (!s.pausada) {
                    s.pausada = true;
                    if (s.atual()) pausado = true;
                    // segura o envio: nada de audio/video velho na fila
                    s.filaAudio.clear();
                    s.videoPendente.set(null);
                    setEstado(s, "pausado");
                }
                break;
            case "PLAY":
                if (s.pausada) {
                    s.pausada = false;
                    if (s.atual()) pausado = false;
                    setEstado(s, "tocando no Xbox");
                }
                break;
            case "STOP":
                s.pararPedido = true;
                s.cancelar();
                if (sessaoAtual == s) {
                    estado = "parado";
                    pausado = false;
                }
                break;
            case "SEEK+10":
            case "SEEK-10": {
                double delta = cmd.equals("SEEK+10") ? 10 : -10;
                double base = s.seekAlvoSeg >= 0 ? s.seekAlvoSeg : posSeg;
                double alvo = Math.max(0, base + delta);
                if (durSeg > 0) alvo = Math.min(alvo, Math.max(0, durSeg - 1));
                s.seekAlvoSeg = alvo;
                break;
            }
            default:
                // comando desconhecido do Xbox: ignora
                break;
        }
    }

    // Unico escritor do socket: controle, depois TODO o audio pendente,
    // depois o video em pedacos de ~16KB intercalando audio/controle.
    private void emissor(Sessao s, Socket sock) {
        try {
            OutputStream out = sock.getOutputStream();
            while (!s.cancelada && s.socket == sock) {
                byte[] ctrl = s.filaControle.poll();
                if (ctrl != null) {
                    out.write(ctrl);
                    continue;
                }
                // v1.1.2: quadro pendente sai antes de esperar audio;
                // antes o video so ia quando a fila de audio esvaziava
                // por 5ms, o que atrasava/engasgava o filme.
                byte[] jpg = s.videoPendente.getAndSet(null);
                if (jpg == null) {
                    byte[] aud = s.filaAudio.poll(2,
                            TimeUnit.MILLISECONDS);
                    if (aud != null) out.write(aud);
                    continue;
                }
                long seq = ++s.videoSeq;
                int total = jpg.length;
                for (int off = 0; off < total && !s.cancelada; ) {
                    if (off > 0 && s.videoPendente.get() != null) break; // quadro velho: pula pro novo
                    int n = Math.min(PEDACO_JPEG, total - off);
                    byte[] payload = new byte[12 + n];
                    be32(payload, 0, seq);
                    be32(payload, 4, off);
                    be32(payload, 8, total);
                    System.arraycopy(jpg, off, payload, 12, n);
                    out.write(pacote(6, payload));
                    off += n;
                    byte[] a;
                    int intercalados = 0;
                    while (intercalados < 4
                            && (a = s.filaAudio.poll()) != null) {
                        out.write(a);
                        intercalados++;
                    }
                    byte[] c;
                    while ((c = s.filaControle.poll()) != null) out.write(c);
                }
                if (s.atual()) quadrosEnviados++;
            }
        } catch (Exception e) {
            if (!s.cancelada && !s.pararPedido) {
                setErro(s, "Conexao com o Xbox caiu no envio: "
                        + e.getMessage());
                s.cancelar();
            }
        }
    }

    // Le ACK (tipo 5) e comandos do controle do Xbox (tipo 8).
    private void leitor(Sessao s, Socket sock) {
        try {
            InputStream in = sock.getInputStream();
            byte[] head = new byte[7];
            while (!s.cancelada && s.socket == sock) {
                if (!readFully(in, head)) break;
                if (head[0] != 'C' || head[1] != '3') break;
                int type = head[2] & 255;
                int len = ((head[3] & 255) << 24) | ((head[4] & 255) << 16)
                        | ((head[5] & 255) << 8) | (head[6] & 255);
                if (len < 0 || len > 65536) break;
                byte[] payload = new byte[len];
                if (!readFully(in, payload)) break;
                if (type == 5) {
                    String txt = new String(payload, "UTF-8").trim();
                    // v1.1.2: qualidade segue o decode_ms do Xbox
                    int di = txt.indexOf("decode_ms=");
                    if (di >= 0) {
                        try {
                            int fim = di + 10;
                            while (fim < txt.length()
                                    && Character.isDigit(txt.charAt(fim)))
                                fim++;
                            int dec = Integer.parseInt(
                                    txt.substring(di + 10, fim));
                            if (dec > 30 && s.qualidade > 48)
                                s.qualidade = Math.max(48, s.qualidade - 6);
                            else if (dec > 0 && dec < 18
                                    && s.qualidade < 70)
                                s.qualidade = Math.min(70, s.qualidade + 4);
                        } catch (Exception ignored) {}
                    }
                    if (s.atual())
                        ackXbox = txt.length() > 200
                                ? txt.substring(0, 200) : txt;
                } else if (type == 8) {
                    aplicarComando(s, new String(payload, "UTF-8"));
                }
            }
        } catch (Exception ignored) {
        }
        if (!s.cancelada && !s.pararPedido && s.socket == sock) {
            setErro(s, "O Xbox fechou a conexao.");
            s.cancelar();
        }
    }

    private boolean readFully(InputStream in, byte[] buf) throws Exception {
        int got = 0;
        while (got < buf.length) {
            int n = in.read(buf, got, buf.length - got);
            if (n < 0) return false;
            got += n;
        }
        return true;
    }

    // Posicao 1x/s (tipo 9), mesmo pausado; notificacao de vez em quando.
    private void relogioPosicao(Sessao s) {
        int ticks = 0;
        while (!s.cancelada) {
            String txt = "POS " + posSeg + " DUR " + durSeg + " ESTADO "
                    + (s.pausada ? "PAUSADO" : "TOCANDO");
            try {
                s.filaControle.offer(pacote(9, txt.getBytes("UTF-8")));
            } catch (Exception ignored) {
            }
            if (s.atual() && ++ticks % 5 == 0)
                notificar((s.pausada ? "Pausado: " : "Tocando no Xbox: ")
                        + tituloAtual + "  " + posSeg + "s"
                        + (durSeg > 0 ? "/" + durSeg + "s" : ""));
            try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
        }
    }

    // ---------------- validacao do link ----------------

    private static class ErroAmigavel extends Exception {
        ErroAmigavel(String m) { super(m); }
    }

    // v1.1: so o esquema e barrado. Pagina com player, .html,
    // YouTube/Instagram/TikTok e HLS nao sao mais recusados aqui:
    // o PlayerResolver tenta achar o stream e o HlsFonte toca HLS.
    private static void validarUrl(String url) throws ErroAmigavel {
        URI uri;
        try {
            uri = new URI(url);
        } catch (Exception e) {
            throw new ErroAmigavel("Link invalido. Cole o link completo "
                    + "do video ou da pagina com player, comecando com "
                    + "http:// ou https://.");
        }
        String scheme = uri.getScheme() != null
                ? uri.getScheme().toLowerCase() : "";
        if (!scheme.equals("http") && !scheme.equals("https"))
            throw new ErroAmigavel("So funciona link http:// ou "
                    + "https:// (direto ou pagina com player).");
        if (uri.getHost() == null)
            throw new ErroAmigavel("Link invalido: nao achei o site "
                    + "nele. Cole o link completo.");
    }

    private static String tituloDaUrl(String url, String pedido) {
        if (pedido != null && !pedido.isEmpty()
                && !pedido.startsWith("http"))
            return pedido.length() > 120 ? pedido.substring(0, 120) : pedido;
        try {
            String path = new URI(url).getPath();
            if (path != null && path.length() > 1) {
                String nome = path.substring(path.lastIndexOf('/') + 1);
                nome = URLDecoder.decode(nome, "UTF-8");
                int ponto = nome.lastIndexOf('.');
                if (ponto > 0) nome = nome.substring(0, ponto);
                nome = nome.replace('_', ' ').replace('-', ' ').trim();
                if (!nome.isEmpty())
                    return nome.length() > 120 ? nome.substring(0, 120) : nome;
            }
            String host = new URI(url).getHost();
            if (host != null) return "Video de " + host;
        } catch (Exception ignored) {
        }
        return "Video";
    }

    // ---------------- descoberta do stream (v1.1) ----------------

    private static class Tentativa {
        String url;
        PlayerResolver.Tipo tipo;
        Map<String, String> headers;
        String rotulo;      // p/ erro e tipo 11: DIRETO/PLAYER/HLS
        String titulo = "";
        boolean original;
    }

    private static class Aberto {
        MediaExtractor extractor;
        HlsFonte fonte;
        int trilhaVideo = -1, trilhaAudio = -1;
        MediaFormat fmtVideo, fmtAudio;
        long durUs;
        boolean aoVivo;
        double tempoInicialSeg;
    }

    private void enviarFonte(Sessao s, String txt) {
        try {
            s.filaControle.offer(pacote(11, txt.getBytes("UTF-8")));
        } catch (Exception ignored) {
        }
    }

    private Tentativa tentativaOriginal(Sessao s) {
        Tentativa t = new Tentativa();
        t.url = s.url;
        PlayerResolver.Tipo tipo = PlayerResolver.tipoDaUrl(s.url);
        t.tipo = tipo != null ? tipo : PlayerResolver.Tipo.DIRETO;
        t.headers = new HashMap<>();
        t.headers.put("User-Agent", PlayerResolver.UA);
        t.headers.put("Accept", "*/*");
        t.rotulo = t.tipo == PlayerResolver.Tipo.HLS ? "HLS" : "DIRETO";
        t.original = true;
        return t;
    }

    // Resolve a pagina/player e enfileira os candidatos achados.
    private void resolverPagina(Sessao s, List<Tentativa> fila,
            List<String> registro, boolean[] flags) {
        String host = PlayerResolver.hostDe(s.url);
        enviarFonte(s, "PROCURANDO PLAYER " + host);
        PlayerResolver resolvedor = new PlayerResolver(
                txt -> setEstado(s, txt));
        PlayerResolver.Resultado r = resolvedor.resolver(s.url);
        registro.addAll(r.tentativas);
        flags[0] |= r.protegido;
        flags[1] |= r.login;
        for (PlayerResolver.Candidato c : r.candidatos) {
            if (c.url.equals(s.url) && !fila.isEmpty()) continue;
            Tentativa t = new Tentativa();
            t.url = c.url;
            t.tipo = c.tipo;
            t.headers = r.headersPara(c);
            t.rotulo = c.tipo == PlayerResolver.Tipo.HLS ? "HLS"
                    : r.viaPlayer ? "PLAYER" : "DIRETO";
            t.titulo = r.titulo;
            fila.add(t);
        }
        if (!r.candidatos.isEmpty())
            setEstado(s, "achei o player, abrindo...");
    }

    private Aberto abrirTentativa(Sessao s, Tentativa t, double seekAlvoSeg)
            throws ErroAmigavel {
        if (t.tipo == PlayerResolver.Tipo.DASH)
            throw new ErroAmigavel("stream DASH (.mpd) nao e suportado "
                    + "nesta versao (so link direto e HLS .m3u8)");
        Aberto a = new Aberto();
        a.extractor = new MediaExtractor();
        try {
            if (t.tipo == PlayerResolver.Tipo.HLS) {
                enviarFonte(s, "HLS " + PlayerResolver.hostDe(t.url));
                a.fonte = new HlsFonte(t.url, t.headers,
                        txt -> setEstado(s, txt));
                a.fonte.abrir();
                a.aoVivo = a.fonte.aoVivo;
                if (seekAlvoSeg > 0)
                    a.tempoInicialSeg =
                            a.fonte.iniciarEmSegundos(seekAlvoSeg);
                s.fonteHls = a.fonte;
                a.fonte.comecar();
                a.extractor.setDataSource(new HlsDataSource(a.fonte));
                if (a.fonte.duracaoSeg > 0)
                    a.durUs = (long) (a.fonte.duracaoSeg * 1000000.0);
                if (a.aoVivo)
                    enviarFonte(s, "HLS AO VIVO "
                            + PlayerResolver.hostDe(t.url));
            } else {
                a.extractor.setDataSource(t.url, t.headers);
            }
        } catch (HlsFonte.ErroHls e) {
            fecharAberto(s, a);
            throw new ErroAmigavel(e.getMessage());
        } catch (Exception e) {
            String detalheFonte = a.fonte != null
                    && !a.fonte.erro().isEmpty()
                    ? " " + a.fonte.erro() : "";
            fecharAberto(s, a);
            throw new ErroAmigavel("nao abriu (" + detalhe(e) + ")"
                    + detalheFonte);
        }
        for (int i = 0; i < a.extractor.getTrackCount(); i++) {
            MediaFormat f = a.extractor.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime == null) continue;
            if (f.containsKey(MediaFormat.KEY_DURATION))
                a.durUs = Math.max(a.durUs,
                        f.getLong(MediaFormat.KEY_DURATION));
            if (mime.startsWith("video/") && a.trilhaVideo < 0) {
                a.trilhaVideo = i;
                a.fmtVideo = f;
            } else if (mime.startsWith("audio/") && a.trilhaAudio < 0) {
                a.trilhaAudio = i;
                a.fmtAudio = f;
            }
        }
        if (a.trilhaVideo < 0) {
            boolean soAudio = a.trilhaAudio >= 0;
            fecharAberto(s, a);
            throw new ErroAmigavel(soAudio
                    ? "so tem audio, sem video"
                    : "sem video que o Android reconheca");
        }
        return a;
    }

    private void fecharAberto(Sessao s, Aberto a) {
        if (a == null) return;
        try { if (a.extractor != null) a.extractor.release(); }
        catch (Exception ignored) {}
        try { if (a.fonte != null) a.fonte.fechar(); }
        catch (Exception ignored) {}
        if (s.fonteHls == a.fonte) s.fonteHls = null;
    }

    // ---------------- motor de decodificacao ----------------

    private void motor(Sessao s) {
        boolean terminou = false;
        try {
            validarUrl(s.url);
            Socket sock = new Socket();
            sock.connect(new InetSocketAddress(s.ip, s.port), 4000);
            sock.setTcpNoDelay(true);
            sock.setSendBufferSize(262144); // v1.1.1
            s.socket = sock;
            if (s.cancelada) return;
            new Thread(() -> emissor(s, sock), "cast360-envio").start();
            new Thread(() -> leitor(s, sock), "cast360-leitura").start();
            new Thread(() -> relogioPosicao(s), "cast360-posicao").start();
            s.filaControle.offer(pacote(10, "VIDEO".getBytes("UTF-8")));

            // Fila de tentativas em camadas (v1.1):
            //  link com cara de direto/HLS: tenta ele; se o extractor
            //  falhar (o erro da foto), resolve como pagina/player.
            //  pagina/sem extensao: resolve primeiro; se nao achar
            //  nada, tenta o link original como direto (token).
            List<Tentativa> fila = new ArrayList<>();
            List<String> registro = new ArrayList<>();
            boolean[] flags = new boolean[2]; // protegido, login
            boolean resolveu = false;
            if (!PlayerResolver.parecePagina(s.url)) {
                fila.add(tentativaOriginal(s));
            } else {
                resolverPagina(s, fila, registro, flags);
                resolveu = true;
                fila.add(tentativaOriginal(s));
            }

            Tentativa vencedora = null;
            Aberto aberto = null;
            int tentadas = 0;
            while (!fila.isEmpty() && tentadas < 5 && !s.cancelada) {
                Tentativa t = fila.remove(0);
                tentadas++;
                setEstado(s, t.original && !resolveu
                        ? "abrindo o video do link..."
                        : "achei o player, abrindo...");
                enviarFonte(s, t.rotulo + " "
                        + PlayerResolver.hostDe(t.url));
                try {
                    aberto = abrirTentativa(s, t, 0);
                    vencedora = t;
                    break;
                } catch (ErroAmigavel e) {
                    registro.add(t.rotulo + " "
                            + PlayerResolver.hostDe(t.url) + ": "
                            + e.getMessage());
                    if (!resolveu && !s.cancelada) {
                        // direto falhou: pode ser pagina/player
                        resolverPagina(s, fila, registro, flags);
                        resolveu = true;
                    }
                }
            }
            if (vencedora == null) {
                if (s.cancelada) return;
                StringBuilder sb = new StringBuilder(
                        "Nao consegui tocar esse link. Tentei: ");
                int mostradas = 0;
                for (String r : registro) {
                    if (mostradas++ >= 4) break;
                    if (mostradas > 1) sb.append(" | ");
                    sb.append(r);
                }
                sb.append(". ");
                if (flags[0])
                    sb.append("A pagina parece protegida (DRM ou "
                            + "assinatura cifrada, ex.: YouTube "
                            + "protegido), e o Cast360 nao quebra "
                            + "protecao. ");
                if (flags[1])
                    sb.append("A pagina pede login/senha, e o "
                            + "Cast360 nao entra em conta. ");
                sb.append("Funciona: link direto publico "
                        + "(.mp4/.mkv/.webm/.mov), HLS .m3u8 publico e "
                        + "pagina com player publico que expoe o "
                        + "stream. Tire foto desta tela se quiser que "
                        + "eu investigue esse site.");
                throw new ErroAmigavel(sb.toString());
            }

            String titulo = !s.tituloPedido.isEmpty()
                    && !s.tituloPedido.startsWith("http")
                    ? tituloDaUrl(vencedora.url, s.tituloPedido)
                    : !vencedora.titulo.isEmpty() ? vencedora.titulo
                    : tituloDaUrl(vencedora.url, s.tituloPedido);
            if (s.atual()) tituloAtual = titulo;
            s.filaControle.offer(pacote(3, titulo.getBytes("UTF-8")));
            enviarFonte(s, (aberto.aoVivo ? "HLS AO VIVO "
                    : vencedora.rotulo + " ")
                    + PlayerResolver.hostDe(vencedora.url));

            // Laco de reproducao; seek em HLS VOD reabre a fonte no
            // segmento do alvo (reproduzir devolve o alvo >= 0).
            double seekReabrir = -1;
            while (true) {
                if (aberto == null)
                    aberto = abrirTentativa(s, vencedora,
                            Math.max(0, seekReabrir));
                if (s.atual())
                    durSeg = aberto.durUs / 1000000L;
                double resultado = tocarAberto(s, aberto, titulo);
                fecharAberto(s, aberto);
                aberto = null;
                if (resultado == -2) { terminou = true; break; }
                if (resultado < 0 || s.cancelada) break;
                seekReabrir = resultado;
                setEstado(s, "pulando no video...");
            }
            if (terminou && s.atual()) {
                estado = "video terminou";
                pausado = false;
                s.filaControle.offer(pacote(9, ("POS " + posSeg + " DUR "
                        + durSeg + " ESTADO PAUSADO").getBytes("UTF-8")));
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
            }
        } catch (ErroAmigavel e) {
            setErro(s, e.getMessage());
            if (s.atual()) estado = "erro";
        } catch (Exception e) {
            if (!s.cancelada && !s.pararPedido) {
                setErro(s, "Erro inesperado: " + detalhe(e));
                if (s.atual()) estado = "erro";
            }
        } finally {
            s.cancelada = true;
            try { if (s.fonteHls != null) s.fonteHls.fechar(); }
            catch (Exception ignored) {}
            try { if (s.socket != null) s.socket.close(); }
            catch (Exception ignored) {}
            if (sessaoAtual == s) {
                ativo = false;
                pausado = false;
                if (!terminou && !estado.equals("erro")
                        && !estado.equals("parado"))
                    estado = s.pararPedido ? "parado" : estado;
                stopSelf();
            }
        }
    }

    // Monta codecs p/ o stream aberto e reproduz. Devolve -2 fim,
    // -1 parado, ou o alvo de seek HLS p/ reabrir.
    private double tocarAberto(Sessao s, Aberto a, String titulo)
            throws Exception {
        MediaCodec videoCodec = null;
        MediaCodec audioCodec = null;
        ImageReader reader = null;
        HandlerThread jpegThread = null;
        try {
            int srcW = a.fmtVideo.containsKey(MediaFormat.KEY_WIDTH)
                    ? a.fmtVideo.getInteger(MediaFormat.KEY_WIDTH) : 0;
            int srcH = a.fmtVideo.containsKey(MediaFormat.KEY_HEIGHT)
                    ? a.fmtVideo.getInteger(MediaFormat.KEY_HEIGHT) : 0;
            if (srcW <= 0 || srcH <= 0)
                throw new ErroAmigavel("Nao consegui ler o tamanho do "
                        + "video desse link.");
            double escala = Math.min(1.0, Math.min(
                    (double) MAX_W / srcW, (double) MAX_H / srcH));
            int dstW = Math.max(2, (int) Math.round(srcW * escala)) & ~1;
            int dstH = Math.max(2, (int) Math.round(srcH * escala)) & ~1;

            jpegThread = new HandlerThread("cast360-jpeg");
            jpegThread.start();
            Handler jpegHandler = new Handler(jpegThread.getLooper());
            reader = ImageReader.newInstance(Math.max(2, srcW & ~1),
                    Math.max(2, srcH & ~1), ImageFormat.YUV_420_888, 3);
            ConversorJpeg conversor = new ConversorJpeg(s, dstW, dstH);
            reader.setOnImageAvailableListener(conversor, jpegHandler);

            String mimeVideo = a.fmtVideo.getString(MediaFormat.KEY_MIME);
            try {
                videoCodec = MediaCodec.createDecoderByType(mimeVideo);
                videoCodec.configure(a.fmtVideo, reader.getSurface(),
                        null, 0);
                videoCodec.start();
            } catch (Exception e) {
                throw new ErroAmigavel("O Android nao consegue "
                        + "decodificar esse video (codec " + mimeVideo
                        + "). Pode ser formato sem decodificador no "
                        + "celular (ex.: HEVC/AV1 em aparelho sem "
                        + "suporte) ou video protegido (DRM). Detalhe: "
                        + detalhe(e));
            }
            a.extractor.selectTrack(a.trilhaVideo);

            Reamostrador reamostrador = null;
            if (a.trilhaAudio >= 0 && a.fmtAudio != null) {
                String mimeAudio =
                        a.fmtAudio.getString(MediaFormat.KEY_MIME);
                try {
                    audioCodec = MediaCodec.createDecoderByType(mimeAudio);
                    audioCodec.configure(a.fmtAudio, null, null, 0);
                    audioCodec.start();
                    a.extractor.selectTrack(a.trilhaAudio);
                    reamostrador = new Reamostrador();
                    atualizarFormatoAudio(reamostrador, a.fmtAudio);
                } catch (Exception e) {
                    setErro(s, "Sem audio: o Android nao decodifica o "
                            + "audio desse video (" + mimeAudio + "). O "
                            + "video continua sem som.");
                    if (audioCodec != null) {
                        try { audioCodec.release(); }
                        catch (Exception ignored) {}
                        audioCodec = null;
                    }
                    reamostrador = null;
                }
            } else {
                setErro(s, "Esse video nao tem trilha de audio; vai "
                        + "sem som.");
            }

            setEstado(s, a.aoVivo ? "tocando ao vivo no Xbox"
                    : "tocando no Xbox");
            notificar("Tocando no Xbox: " + titulo);
            return reproduzir(s, a, videoCodec, audioCodec,
                    reamostrador);
        } finally {
            try { if (videoCodec != null) { videoCodec.stop(); videoCodec.release(); } }
            catch (Exception ignored) {}
            try { if (audioCodec != null) { audioCodec.stop(); audioCodec.release(); } }
            catch (Exception ignored) {}
            try { if (reader != null) reader.close(); }
            catch (Exception ignored) {}
            try { if (jpegThread != null) jpegThread.quitSafely(); }
            catch (Exception ignored) {}
        }
    }

    private static String detalhe(Exception e) {
        String m = e.getMessage();
        String d = e.getClass().getSimpleName()
                + (m != null && !m.isEmpty() ? ": " + m : "");
        return d.length() > 180 ? d.substring(0, 180) : d;
    }

    private void atualizarFormatoAudio(Reamostrador r, MediaFormat f) {
        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE))
            r.taxaEntrada = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
            r.canais = Math.max(1, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
        if (f.containsKey(MediaFormat.KEY_PCM_ENCODING))
            r.codificacao = f.getInteger(MediaFormat.KEY_PCM_ENCODING);
    }

    // Laco principal: alimenta os codecs com amostras do extractor e
    // drena as saidas no ritmo do PTS. Retorna -2 se o video acabou,
    // -1 se parou, ou o alvo (>=0) de seek HLS p/ reabrir a fonte.
    private double reproduzir(Sessao s, Aberto a,
                               MediaCodec videoCodec, MediaCodec audioCodec,
                               Reamostrador reamostrador) throws Exception {
        MediaExtractor extractor = a.extractor;
        int trilhaVideo = a.trilhaVideo, trilhaAudio = a.trilhaAudio;
        long primeiroPtsUs = Long.MIN_VALUE;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean entradaFim = false;
        boolean videoEosEnviado = false, audioEosEnviado = audioCodec == null;
        long ultimoVideoPtsUs = Long.MIN_VALUE;

        while (!s.cancelada && !s.pararPedido) {
            // seek (tela ou controle do Xbox)
            if (s.seekAlvoSeg >= 0) {
                double alvo = s.seekAlvoSeg;
                s.seekAlvoSeg = -1;
                if (a.fonte != null && a.aoVivo) {
                    setEstado(s, "ao vivo: nao da pra voltar/avancar");
                    continue;
                }
                if (a.fonte != null) {
                    // HLS VOD: reabre no segmento do alvo (motor)
                    s.filaAudio.clear();
                    s.videoPendente.set(null);
                    s.basePtsUs = Long.MIN_VALUE;
                    if (s.atual()) posSeg = (long) alvo;
                    return alvo;
                }
                extractor.seekTo((long) (alvo * 1000000.0),
                        MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                videoCodec.flush();
                if (audioCodec != null) audioCodec.flush();
                if (reamostrador != null) reamostrador.reset();
                s.filaAudio.clear();
                s.videoPendente.set(null);
                s.basePtsUs = Long.MIN_VALUE;
                ultimoVideoPtsUs = Long.MIN_VALUE;
                entradaFim = false;
                videoEosEnviado = false;
                audioEosEnviado = audioCodec == null;
                if (s.atual()) posSeg = (long) alvo;
                // pausado: decodifica 1 quadro pra TV mostrar onde parou
                s.umQuadroAposSeek = s.pausada;
                setEstado(s, s.pausada ? "pausado" : "tocando no Xbox");
                continue;
            }
            if (s.pausada && !s.umQuadroAposSeek) {
                Thread.sleep(50);
                continue;
            }

            boolean progresso = false;

            // alimenta os codecs (1 amostra por vez, na trilha dela)
            for (int i = 0; i < 4 && !entradaFim; i++) {
                int trilha = extractor.getSampleTrackIndex();
                if (trilha < 0) {
                    entradaFim = true;
                    break;
                }
                MediaCodec codec = trilha == trilhaVideo ? videoCodec
                        : trilha == trilhaAudio ? audioCodec : null;
                if (codec == null) { // trilha nao selecionada: pula
                    extractor.advance();
                    progresso = true;
                    continue;
                }
                int idx = codec.dequeueInputBuffer(0);
                if (idx < 0) break; // codec cheio: drena saida primeiro
                ByteBuffer buf = codec.getInputBuffer(idx);
                int n = buf != null ? extractor.readSampleData(buf, 0) : -1;
                long pts = extractor.getSampleTime();
                if (n < 0) {
                    codec.queueInputBuffer(idx, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    if (codec == videoCodec) videoEosEnviado = true;
                    else audioEosEnviado = true;
                    entradaFim = true;
                } else {
                    codec.queueInputBuffer(idx, 0, n, Math.max(0, pts), 0);
                    extractor.advance();
                }
                progresso = true;
            }
            if (entradaFim) {
                if (!videoEosEnviado) {
                    int idx = videoCodec.dequeueInputBuffer(0);
                    if (idx >= 0) {
                        videoCodec.queueInputBuffer(idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        videoEosEnviado = true;
                        progresso = true;
                    }
                }
                if (!audioEosEnviado && audioCodec != null) {
                    int idx = audioCodec.dequeueInputBuffer(0);
                    if (idx >= 0) {
                        audioCodec.queueInputBuffer(idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        audioEosEnviado = true;
                        progresso = true;
                    }
                }
            }

            // drena video (max 2 por volta; ritmo pelo PTS, teto ~30fps)
            for (int i = 0; i < 2; i++) {
                int idx = videoCodec.dequeueOutputBuffer(info, 2000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                        || idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)
                        progresso = true;
                    break;
                }
                if (idx < 0) break;
                progresso = true;
                boolean eos = (info.flags
                        & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                long pts = info.presentationTimeUs;
                boolean mostrar = info.size > 0 || !eos;
                if (mostrar && ultimoVideoPtsUs != Long.MIN_VALUE
                        && pts - ultimoVideoPtsUs < INTERVALO_MIN_US
                        && pts >= ultimoVideoPtsUs)
                    mostrar = false; // acima de 30fps: pula o quadro
                if (mostrar) {
                    if (!s.umQuadroAposSeek
                            && !esperarRitmo(s, pts, ADIANTO_VIDEO_MS)) {
                        videoCodec.releaseOutputBuffer(idx, false);
                        break; // seek/stop no meio da espera: laco trata
                    }
                    ultimoVideoPtsUs = pts;
                    if (primeiroPtsUs == Long.MIN_VALUE)
                        primeiroPtsUs = pts;
                    if (s.atual())
                        posSeg = (long) (a.tempoInicialSeg
                                + Math.max(0, pts - primeiroPtsUs)
                                        / 1000000.0);
                    videoCodec.releaseOutputBuffer(idx, true);
                    if (s.umQuadroAposSeek) s.umQuadroAposSeek = false;
                } else {
                    videoCodec.releaseOutputBuffer(idx, false);
                }
                if (eos) {
                    if (a.fonte != null && !a.fonte.erro().isEmpty()
                            && (durSeg == 0 || posSeg < durSeg - 3))
                        throw new ErroAmigavel(a.fonte.erro()
                                + " Parou em " + posSeg + "s"
                                + (durSeg > 0 ? " de " + durSeg + "s"
                                        : "") + ".");
                    return -2;
                }
                if (s.pausada && !s.umQuadroAposSeek) break;
            }

            // drena audio (PCM -> 48kHz estereo s16le, pacotes tipo 7)
            if (audioCodec != null && reamostrador != null) {
                for (int i = 0; i < 8; i++) {
                    int idx = audioCodec.dequeueOutputBuffer(info, 0);
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        atualizarFormatoAudio(reamostrador,
                                audioCodec.getOutputFormat());
                        progresso = true;
                        continue;
                    }
                    if (idx < 0) break;
                    progresso = true;
                    boolean eos = (info.flags
                            & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0 && !s.pausada) {
                        ByteBuffer buf = audioCodec.getOutputBuffer(idx);
                        if (buf != null) {
                            buf.order(ByteOrder.LITTLE_ENDIAN);
                            buf.position(info.offset);
                            buf.limit(info.offset + info.size);
                            byte[] pcm = reamostrador.converter(buf);
                            if (pcm.length > 0) {
                                if (!esperarRitmo(s, info.presentationTimeUs,
                                        ADIANTO_AUDIO_MS)) {
                                    audioCodec.releaseOutputBuffer(idx, false);
                                    break;
                                }
                                enfileirarAudio(s, pcm);
                            }
                        }
                    }
                    audioCodec.releaseOutputBuffer(idx, false);
                    if (eos) break;
                }
            }

            if (!progresso) Thread.sleep(3);
        }
        return -1;
    }

    // Espera a hora do PTS (menos o adianto). Pausa no meio empurra o
    // relogio junto; seek/stop/cancelamento abortam a espera (false).
    private boolean esperarRitmo(Sessao s, long ptsUs, int adiantoMs)
            throws InterruptedException {
        if (s.basePtsUs == Long.MIN_VALUE) {
            s.basePtsUs = ptsUs;
            s.baseWallMs = System.currentTimeMillis();
        }
        long devido = s.baseWallMs + (ptsUs - s.basePtsUs) / 1000 - adiantoMs;
        long agora = System.currentTimeMillis();
        // muito atrasado (rede/decode travou): reancora em vez de
        // disparar uma rajada de quadros velhos pra "alcancar"
        if (devido < agora - 1500 || devido > agora + 3000) {
            // atraso grande ou salto de PTS p/ frente
            // (descontinuidade de HLS/anuncio): reancora o relogio
            s.baseWallMs += agora - devido;
            devido = agora;
        }
        while (true) {
            if (s.cancelada || s.pararPedido || s.seekAlvoSeg >= 0)
                return false;
            agora = System.currentTimeMillis();
            if (s.pausada && !s.umQuadroAposSeek) {
                Thread.sleep(50);
                long depois = System.currentTimeMillis();
                s.baseWallMs += depois - agora;
                devido += depois - agora;
                continue;
            }
            long falta = devido - agora;
            if (falta <= 0) return true;
            Thread.sleep(Math.min(20, falta));
        }
    }

    private void enfileirarAudio(Sessao s, byte[] pcm) {
        for (int off = 0; off < pcm.length; off += PACOTE_AUDIO) {
            int n = Math.min(PACOTE_AUDIO, pcm.length - off);
            byte[] payload = new byte[4 + n];
            be32(payload, 0, ++s.audioSeq);
            System.arraycopy(pcm, off, payload, 4, n);
            byte[] pkt = pacote(7, payload);
            if (!s.filaAudio.offer(pkt)) {
                s.filaAudio.poll(); // rede lenta: joga o audio velho fora
                s.filaAudio.offer(pkt);
            }
        }
    }

    // YUV_420_888 (tamanho da fonte) -> NV21 reduzido p/ <=960x540 ->
    // JPEG qualidade ~70. So o quadro mais novo espera envio.
    private class ConversorJpeg implements ImageReader.OnImageAvailableListener {
        private final Sessao s;
        private final int dstW, dstH;
        private byte[] nv21;
        private final ByteArrayOutputStream jpg = new ByteArrayOutputStream();
        private int[] mapaX, mapaY, mapaCx, mapaCy;
        private int mapaSrcW = -1, mapaSrcH = -1;

        ConversorJpeg(Sessao s, int dstW, int dstH) {
            this.s = s;
            this.dstW = dstW;
            this.dstH = dstH;
            this.nv21 = new byte[dstW * dstH * 3 / 2];
        }

        @Override
        public void onImageAvailable(ImageReader r) {
            Image img = null;
            try {
                img = r.acquireLatestImage();
                if (img == null) return;
                if (s.cancelada) return;
                if (s.videoPendente.get() != null) return; // rede atrasada: nao gasta CPU
                converter(img);
                jpg.reset();
                YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21,
                        dstW, dstH, null);
                int q = s.qualidade;
                yuv.compressToJpeg(new Rect(0, 0, dstW, dstH), q, jpg);
                if (s.videoPendente.getAndSet(jpg.toByteArray()) != null
                        && s.atual())
                    descartados++;
            } catch (Exception e) {
                setErro(s, "Erro convertendo quadro: " + detalhe(e));
            } finally {
                if (img != null) img.close();
            }
        }

        private void converter(Image img) {
            int srcW = img.getWidth(), srcH = img.getHeight();
            Rect crop = img.getCropRect();
            int offX = crop != null ? crop.left : 0;
            int offY = crop != null ? crop.top : 0;
            if (crop != null && crop.width() > 0) {
                srcW = crop.width();
                srcH = crop.height();
            }
            if (srcW != mapaSrcW || srcH != mapaSrcH) {
                mapaSrcW = srcW;
                mapaSrcH = srcH;
                mapaX = mapa(dstW, srcW);
                mapaY = mapa(dstH, srcH);
                mapaCx = mapa(dstW / 2, Math.max(1, srcW / 2));
                mapaCy = mapa(dstH / 2, Math.max(1, srcH / 2));
            }
            Image.Plane[] planos = img.getPlanes();
            // Y
            ByteBuffer yBuf = planos[0].getBuffer();
            int yRow = planos[0].getRowStride();
            int yPix = planos[0].getPixelStride();
            for (int dy = 0; dy < dstH; dy++) {
                int linhaSrc = (offY + mapaY[dy]) * yRow + offX * yPix;
                int linhaDst = dy * dstW;
                if (yPix == 1 && srcW == dstW) {
                    yBuf.position(linhaSrc);
                    yBuf.get(nv21, linhaDst, dstW);
                } else {
                    for (int dx = 0; dx < dstW; dx++)
                        nv21[linhaDst + dx] =
                                yBuf.get(linhaSrc + mapaX[dx] * yPix);
                }
            }
            // VU intercalado (NV21)
            ByteBuffer uBuf = planos[1].getBuffer();
            ByteBuffer vBuf = planos[2].getBuffer();
            int uRow = planos[1].getRowStride();
            int vRow = planos[2].getRowStride();
            int uPix = planos[1].getPixelStride();
            int vPix = planos[2].getPixelStride();
            int base = dstW * dstH;
            for (int dy = 0; dy < dstH / 2; dy++) {
                int uLinha = (offY / 2 + mapaCy[dy]) * uRow
                        + (offX / 2) * uPix;
                int vLinha = (offY / 2 + mapaCy[dy]) * vRow
                        + (offX / 2) * vPix;
                int linhaDst = base + dy * dstW;
                for (int dx = 0; dx < dstW / 2; dx++) {
                    nv21[linhaDst + dx * 2] =
                            vBuf.get(vLinha + mapaCx[dx] * vPix);
                    nv21[linhaDst + dx * 2 + 1] =
                            uBuf.get(uLinha + mapaCx[dx] * uPix);
                }
            }
        }

        private int[] mapa(int dst, int src) {
            int[] m = new int[dst];
            for (int i = 0; i < dst; i++)
                m[i] = Math.min(src - 1, (int) ((long) i * src / dst));
            return m;
        }
    }

    // PCM do codec (16bit/8bit/float, 1..N canais, qualquer taxa) ->
    // s16le estereo 48kHz, reamostragem linear com estado entre buffers.
    private static class Reamostrador {
        int taxaEntrada = 48000;
        int canais = 2;
        int codificacao = 2; // ENCODING_PCM_16BIT
        private double cursor = 0; // posicao de leitura (quadros de entrada)
        private int prevL = 0, prevR = 0;
        private boolean temPrev = false;

        void reset() {
            cursor = 0;
            temPrev = false;
        }

        byte[] converter(ByteBuffer buf) {
            int bytesPorAmostra = codificacao == 3 ? 1
                    : codificacao == 4 ? 4 : 2;
            int totalAmostras = buf.remaining() / bytesPorAmostra;
            int quadros = totalAmostras / Math.max(1, canais);
            if (quadros <= 0) return new byte[0];
            int[] esquerda = new int[quadros];
            int[] direita = new int[quadros];
            for (int i = 0; i < quadros; i++) {
                int[] canaisVal = new int[Math.max(1, canais)];
                for (int c = 0; c < canais; c++)
                    canaisVal[c] = lerAmostra(buf);
                int l = canaisVal[0];
                int r = canais >= 2 ? canaisVal[1] : canaisVal[0];
                if (canais >= 3) { // centro (dialogo) nos dois lados
                    l = (int) ((l + 0.6 * canaisVal[2]) / 1.6);
                    r = (int) ((r + 0.6 * canaisVal[2]) / 1.6);
                }
                esquerda[i] = l;
                direita[i] = r;
            }
            double passo = (double) Math.max(8000, taxaEntrada) / 48000.0;
            ByteArrayOutputStream out = new ByteArrayOutputStream(
                    (int) (quadros / passo) * 4 + 8);
            while (cursor < quadros - 1) {
                int i = (int) Math.floor(cursor);
                double frac = cursor - i;
                int l0 = i < 0 ? prevL : esquerda[i];
                int r0 = i < 0 ? prevR : direita[i];
                int l1 = esquerda[i + 1];
                int r1 = direita[i + 1];
                escrever(out, (int) Math.round(l0 + (l1 - l0) * frac));
                escrever(out, (int) Math.round(r0 + (r1 - r0) * frac));
                cursor += passo;
            }
            cursor -= quadros;
            prevL = esquerda[quadros - 1];
            prevR = direita[quadros - 1];
            temPrev = true;
            return out.toByteArray();
        }

        private int lerAmostra(ByteBuffer buf) {
            if (codificacao == 3) // 8bit sem sinal
                return ((buf.get() & 255) - 128) << 8;
            if (codificacao == 4) { // float -1..1
                float f = buf.getFloat();
                if (f > 1f) f = 1f;
                if (f < -1f) f = -1f;
                return (int) (f * 32767f);
            }
            return buf.getShort(); // 16bit (padrao)
        }

        private void escrever(ByteArrayOutputStream out, int v) {
            if (v > 32767) v = 32767;
            if (v < -32768) v = -32768;
            out.write(v & 255);
            out.write((v >> 8) & 255);
        }
    }

    @Override
    public void onDestroy() {
        if (sessaoAtual != null) sessaoAtual.cancelar();
        ativo = false;
        pausado = false;
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        if (instancia == this) instancia = null;
        super.onDestroy();
    }
}
