package com.cast360.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

// Cast360 v1.0.2 -- so nitidez no modo Qualidade (Arthur testou o
// espelhamento Qualidade instantaneo na TV em 2026-12-31 e pediu so
// mais nitidez): teto JPEG 80 -> 90 comecando em 84 e subindo pelo
// adaptativo, captura ja em 100% (1600x720 deitado, 1:1 na TV) e
// quadro assentado ate q96. Fluidez/Equilibrado intocados, XEX v1.0
// intocado. Deitado a imagem ja era 1:1 no Xbox (cover corta as
// laterais de 1600x720 p/ 1280x720, sem ampliar): a perda era o
// JPEG q80 (croma 4:2:0 do Bitmap.compress, sem controle no Android)
// e os primeiros segundos no degrau de 85%.
//
// Cast360 v1.0 -- modo ESPELHAR do app unificado (Arthur, 2026-12-31:
// Espelho360 v0.7 reprovada no console -- fps baixo e barra sumida -- e
// pedido de embutir o Cast360 no espelhamento com nome unico Cast360).
// Este servico e o EspelhoService da v0.6 PROVADA (Fluidez perfeito/
// instantaneo), sem nenhuma mudanca de pipeline: mesmos modos/tetos
// (Fluidez 888x400 q55/30fps), pacing, sender com poll de audio de
// 5 ms e adaptacao pelo ACK. So mudam pacote/nome e o protocolo
// unificado do Cast360: descoberta UDP 47920, TCP 47921, magic 'C3' e
// pacote tipo 10 "ESPELHAR" no inicio da sessao (o Xbox usa isso p/
// separar espelhamento de video; tipo 3 continua sendo a apresentacao
// "CELULAR <modelo>"). Nada da v0.7 (degraus alem do teto, Adaptador,
// pacing em grade, sender por sinal) entrou aqui.
//
// Captura a tela (MediaProjection) e o audio interno (AudioPlaybackCapture,
// Android 10+) e envia para o Xbox por TCP. O Xbox responde ACK (tipo 5)
// a cada segundo com quadros/pulados/audio_ms/faltas/decode_ms.
//
// v0.3 -- otimizacao (teste do Arthur: funcionava, audio engasgando e
// imagem lenta). Na v0.2 video e audio disputavam a mesma trava de escrita:
// um JPEG grande segurava os pacotes de audio atras dele. Agora:
//  - fila de envio com prioridade: audio sempre na frente do video;
//  - JPEG vai em pedacos de 8 KB (tipo 6) e o audio intercala entre eles;
//  - audio em pacotes menores (2048 bytes = ~10,7 ms) com numero de
//    sequencia (tipo 7), thread de audio com prioridade urgente;
//  - so o quadro mais novo espera envio (o velho e descartado, nao atrasa);
//  - qualidade/fps adaptativos pelo ACK do Xbox (pulados/audio_ms) e modo
//    escolhido no app: Fluidez / Equilibrado / Qualidade.
// A correcao da queda da v0.2 continua: video em HandlerThread propria,
// erro de envio nao mata o servico, reconexao automatica mantendo a captura.
//
// v0.6 -- fluidez com qualidade mais alta (pedido do Arthur): modos
// maiores (Fluidez 400px/30fps, Equilibrado 540px/30fps, Qualidade
// 720px/25fps de lado curto; deitado num 20:9 da 888x400, 1200x540 e
// 1600x720 -- o ultimo ja e a altura cheia da TV, sem ampliar), resolucao
// adaptativa de verdade: o ACK do Xbox traz decode_ms/escala_ms e o app
// sobe/desce o tamanho da captura em degraus (55/70/85/100% do modo)
// alem de qualidade/fps, comecando em 85% e subindo se estiver folgado.
// Tela parada nao reenvia quadro: checksum amostrado igual = pula o envio
// e manda um quadro nitido unico (qualidade +18) quando assenta -- ler
// chat/interface fica nitido sem gastar banda nem CPU dos dois lados.
// No Xbox a decodificacao roda em outro nucleo (v0.6), em paralelo.
//
// v0.5 -- celular deitado preenche a TV: ao girar, a captura e
// redimensionada (VirtualDisplay.resize + novo ImageReader) para quadros
// em paisagem de verdade, sem reconectar nem pedir permissao de novo.
// O lado curto da captura e o teto do modo; o longo acompanha a proporcao,
// entao em pe e deitado tem o mesmo numero de pixels. O Xbox (v0.5)
// preenche a tela cortando o minimo, sem distorcer.
public class EspelhoService extends Service {
    // estado lido pela MainActivity
    public static volatile boolean ativo = false;
    public static volatile String estado = "parado";
    public static volatile String ultimoErro = "";
    public static volatile long quadrosEnviados = 0;
    public static volatile long quadrosConfirmados = 0;
    public static volatile long descartados = 0;
    public static volatile long reconexoes = 0;
    public static volatile long audioDescartados = 0;
    public static volatile String modoNome = "";
    public static volatile int qualidadeAtual = 0;
    public static volatile int fpsAlvo = 0;
    public static volatile int audioMsXbox = -1;
    public static volatile String resolucaoAtual = "";

    // modos: largura maxima da captura, qualidade JPEG inicial/maxima, fps
    private static final int[][] MODOS = {
            {400, 55, 30},   // 0 Fluidez   (deitado 20:9: 888x400)
            {540, 68, 30},   // 1 Equilibrado (deitado: 1200x540)
            {720, 90, 25},   // 2 Qualidade (deitado: 1600x720 = TV cheia)
            // v1.0.2: teto JPEG do Qualidade 80 -> 90 (nitidez; ver abaixo)
    };
    // degraus da resolucao adaptativa, % do teto do modo
    private static final int[] DEGRAUS = {55, 70, 85, 100};
    private static final String[] MODO_NOMES = {"Fluidez", "Equilibrado", "Qualidade"};
    private static final int PEDACO_JPEG = 8192;
    private static final int PACOTE_AUDIO = 2048;

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread videoThread;
    private Handler videoHandler;
    private volatile Socket socket;
    private volatile boolean running;
    private volatile boolean broken;
    private volatile long lastAck;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private int capW, capH;
    private int modo = 1;
    private volatile int qualidade;
    private volatile int intervaloMs;
    private long capturadosNaJanela = 0;
    private long descartadosNaJanela = 0;
    private volatile int degrau = 2;       // comeca em 85%, sobe se folgar
    private int ackFolgadoSeguidos = 0;
    private long ultimoChecksum = Long.MIN_VALUE;
    private long ultimaMudancaMs = 0;
    private long ultimoEnvioMs = 0;
    private boolean nitidoEnviado = false;

    // filas de envio: audio na frente, video so o mais novo
    private final ArrayBlockingQueue<byte[]> filaAudio =
            new ArrayBlockingQueue<>(64);
    private final ArrayBlockingQueue<byte[]> filaControle =
            new ArrayBlockingQueue<>(8);
    private final AtomicReference<byte[]> videoPendente =
            new AtomicReference<>();
    private volatile long videoSeq = 0;
    private volatile long audioSeq = 0;

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getBooleanExtra("stop", false)) {
            estado = "parado";
            stopSelf();
            return START_NOT_STICKY;
        }
        garantirCanal();
        try {
            startForeground(2, notification("Conectando ao Xbox 360..."),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } catch (Exception e) {
            ultimoErro = "Android recusou o servico de espelhamento: "
                    + e.getMessage();
            estado = "erro";
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ativo && projection != null) return START_NOT_STICKY; // ja rodando
        if (intent == null || intent.getStringExtra("ip") == null
                || intent.getParcelableExtra("data") == null) {
            ultimoErro = "Faltou o Xbox ou a permissao de captura.";
            estado = "erro";
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        String ip = intent.getStringExtra("ip");
        int port = intent.getIntExtra("port", 47921);
        int code = intent.getIntExtra("code", 0);
        Intent data = intent.getParcelableExtra("data");
        modo = Math.max(0, Math.min(2, intent.getIntExtra("modo", 1)));
        modoNome = MODO_NOMES[modo];
        // v1.0.2 (so Qualidade, pedido do Arthur apos testar o modo
        // instantaneo na TV e pedir so nitidez): comeca em q84 e o
        // adaptativo sobe +3 por ACK folgado ate o teto q90 (~2 s);
        // se apertar, recua -6 por ACK como sempre. Fluidez/Equilibrado
        // comecam no teto, exatamente como na v0.6 provada.
        qualidade = modo == 2 ? 84 : MODOS[modo][1];
        qualidadeAtual = qualidade;
        fpsAlvo = MODOS[modo][2];
        intervaloMs = 1000 / fpsAlvo;

        ativo = true;
        running = true;
        quadrosEnviados = 0;
        quadrosConfirmados = 0;
        descartados = 0;
        reconexoes = 0;
        audioDescartados = 0;
        audioMsXbox = -1;
        // v1.0.2: Qualidade ja comeca no degrau de 100% (1600x720
        // deitado, 1:1 na TV) em vez de passar os primeiros segundos
        // em 85% (1360x612 ampliado no Xbox = menos nitido). O
        // adaptativo continua descendo de degrau se apertar de
        // verdade. Fluidez/Equilibrado comecam em 85%, como sempre.
        degrau = modo == 2 ? DEGRAUS.length - 1 : 2;
        ackFolgadoSeguidos = 0;
        ultimoChecksum = Long.MIN_VALUE;
        nitidoEnviado = false;
        ultimoErro = "";
        estado = "conectando ao Xbox...";

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Cast360:espelho");
        wakeLock.acquire();
        WifiManager wm = (WifiManager) getApplicationContext()
                .getSystemService(WIFI_SERVICE);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Cast360");
        wifiLock.acquire();

        videoThread = new HandlerThread("espelho-video");
        videoThread.start();
        videoHandler = new Handler(videoThread.getLooper());

        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                ultimoErro = "captura encerrada pelo Android";
                estado = "parado: " + ultimoErro;
                stopSelf();
            }
        }, videoHandler);

        startVideo();
        startAudio();
        new Thread(() -> connectLoop(ip, port), "espelho-conexao").start();
        return START_NOT_STICKY;
    }

    // v1.0.1: o canal criado e o da notificacao tem que ser o MESMO
    // ("cast360"). Na v1.0 o servico criava "cast360" mas montava a
    // notificacao em "espelho" (canal que nao existe neste app): o
    // Android derrubava o processo com RemoteServiceException
    // "invalid channel for service notification" ao espelhar, e as
    // tentativas seguidas viravam "falhas continuas" no aparelho.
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
        return new Notification.Builder(this, "cast360")
                .setContentTitle("Cast360")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .build();
    }

    // Conexao com reconexao automatica: a captura (projection/display)
    // continua viva entre uma conexao e outra. As filas sao limpas a cada
    // queda para nao mandar audio/video velho na reconexao.
    private void connectLoop(String ip, int port) {
        boolean first = true;
        while (running) {
            Thread emissor = null;
            try {
                estado = first ? "conectando ao Xbox..." : "reconectando ao Xbox...";
                Socket s = new Socket();
                s.connect(new InetSocketAddress(ip, port), 3000);
                s.setTcpNoDelay(true);
                s.setSendBufferSize(32768); // sem bufferzao: menos atraso
                socket = s;
                broken = false;
                lastAck = System.currentTimeMillis();
                filaAudio.clear();
                filaControle.clear();
                videoPendente.set(null);
                filaControle.offer(pacote(10,
                        "ESPELHAR".getBytes("UTF-8")));
                filaControle.offer(pacote(3,
                        ("CELULAR " + Build.MODEL).getBytes("UTF-8")));
                emissor = new Thread(() -> senderLoop(s), "espelho-envio");
                emissor.start();
                if (!first) reconexoes++;
                first = false;
                estado = "conectado ao Xbox, espelhando (" + modoNome + ")";
                new Thread(() -> ackReader(s), "espelho-ack").start();
                long lastPing = 0, lastNotif = 0;
                while (running && !broken) {
                    Thread.sleep(250);
                    long now = System.currentTimeMillis();
                    if (now - lastPing >= 1000) {
                        lastPing = now;
                        filaControle.offer(pacote(4, new byte[0]));
                    }
                    if (now - lastAck > 6000) {
                        ultimoErro = "Xbox parou de confirmar (6s sem ACK)";
                        break;
                    }
                    if (now - lastNotif >= 2000) {
                        lastNotif = now;
                        NotificationManager nm =
                                getSystemService(NotificationManager.class);
                        nm.notify(2, notification("Espelhando (" + modoNome + "): "
                                + quadrosEnviados + " quadros, "
                                + quadrosConfirmados + " confirmados pelo Xbox"));
                    }
                }
            } catch (Exception e) {
                if (running) ultimoErro = "conexao: " + e.getMessage();
            } finally {
                broken = true;
                try { if (socket != null) socket.close(); } catch (Exception ignored) {}
                socket = null;
                if (emissor != null) emissor.interrupt();
            }
            if (!running) break;
            estado = "conexao caiu, tentando de novo...";
            try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
        }
        estado = "parado";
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

    // Unico escritor do socket: controle, depois TODO o audio pendente,
    // depois o video em pedacos de 8 KB intercalando audio entre eles.
    private void senderLoop(Socket s) {
        try {
            OutputStream out = s.getOutputStream();
            while (running && !broken && socket == s) {
                byte[] ctrl = filaControle.poll();
                if (ctrl != null) {
                    out.write(ctrl);
                    continue;
                }
                byte[] aud = filaAudio.poll(5, TimeUnit.MILLISECONDS);
                if (aud != null) {
                    out.write(aud);
                    continue;
                }
                byte[] jpg = videoPendente.getAndSet(null);
                if (jpg == null) continue;
                long seq = ++videoSeq;
                int total = jpg.length;
                for (int off = 0; off < total && running && !broken; ) {
                    int n = Math.min(PEDACO_JPEG, total - off);
                    byte[] payload = new byte[12 + n];
                    be32(payload, 0, seq);
                    be32(payload, 4, off);
                    be32(payload, 8, total);
                    System.arraycopy(jpg, off, payload, 12, n);
                    out.write(pacote(6, payload));
                    off += n;
                    // audio que chegou durante o pedaco vai na frente do resto
                    byte[] a;
                    while ((a = filaAudio.poll()) != null) out.write(a);
                    byte[] c;
                    while ((c = filaControle.poll()) != null) out.write(c);
                }
                quadrosEnviados++;
            }
        } catch (Exception e) {
            if (running && socket == s) {
                ultimoErro = "envio: " + e.getMessage();
                broken = true;
                try { s.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void ackReader(Socket s) {
        try {
            InputStream in = s.getInputStream();
            byte[] head = new byte[7];
            while (running && socket == s) {
                if (!readFully(in, head)) break;
                if (head[0] != 'C' || head[1] != '3') break;
                int type = head[2];
                int len = ((head[3] & 255) << 24) | ((head[4] & 255) << 16)
                        | ((head[5] & 255) << 8) | (head[6] & 255);
                if (len < 0 || len > 65536) break;
                byte[] payload = new byte[len];
                if (!readFully(in, payload)) break;
                if (type == 5) {
                    lastAck = System.currentTimeMillis();
                    adaptar(new String(payload, "UTF-8"));
                }
            }
        } catch (Exception ignored) {
        }
        if (socket == s && running) {
            ultimoErro = "Xbox fechou a conexao";
            broken = true;
        }
    }

    // Ajuste adaptativo 1x/s pelo ACK: se o Xbox esta pulando quadro ou o
    // audio esta acumulando, baixa qualidade e fps; se esta folgado, sobe
    // ate o teto do modo escolhido.
    private void adaptar(String ack) {
        long quadros = campo(ack, "quadros=");
        long audioMs = campo(ack, "audio_ms=");
        long decodeMs = campo(ack, "decode_ms=");
        long escalaMs = campo(ack, "escala_ms=");
        if (quadros >= 0) quadrosConfirmados = quadros;
        if (audioMs >= 0) audioMsXbox = (int) audioMs;
        long capturados = capturadosNaJanela;
        long descart = descartadosNaJanela;
        capturadosNaJanela = 0;
        descartadosNaJanela = 0;
        // orcamento por quadro: decode (outro nucleo) e escala+rede
        // (principal) precisam caber no intervalo do fps alvo
        long orcamento = 1000 / Math.max(1, fpsAlvo);
        boolean apertado = (capturados > 5 && descart * 100 / capturados > 25)
                || audioMs > 400
                || (decodeMs >= 0 && decodeMs > orcamento)
                || (escalaMs >= 0 && escalaMs > orcamento / 2);
        boolean folgado = descart == 0 && audioMs >= 0 && audioMs < 260
                && (decodeMs < 0 || decodeMs < orcamento * 2 / 3)
                && (escalaMs < 0 || escalaMs < orcamento / 3);
        int qMax = MODOS[modo][1];
        int fpsMax = MODOS[modo][2];
        if (apertado) {
            ackFolgadoSeguidos = 0;
            qualidade = Math.max(38, qualidade - 6);
            fpsAlvo = Math.max(15, fpsAlvo - 3);
            // apertado de verdade: desce um degrau de resolucao ja
            if (degrau > 0 && (descart * 100 / Math.max(1, capturados) > 40
                    || (decodeMs >= 0 && decodeMs > orcamento * 3 / 2))) {
                degrau--;
                aplicarTamanhoCaptura();
            }
        } else if (folgado) {
            qualidade = Math.min(qMax, qualidade + 3);
            fpsAlvo = Math.min(fpsMax, fpsAlvo + 2);
            // 3 ACKs folgados seguidos com qualidade/fps no teto: sobe a
            // resolucao um degrau (ate o teto do modo)
            if (++ackFolgadoSeguidos >= 3 && qualidade >= qMax
                    && fpsAlvo >= fpsMax && degrau < DEGRAUS.length - 1) {
                degrau++;
                ackFolgadoSeguidos = 0;
                aplicarTamanhoCaptura();
            }
        } else {
            ackFolgadoSeguidos = 0;
        }
        qualidadeAtual = qualidade;
        intervaloMs = 1000 / Math.max(1, fpsAlvo);
    }

    private static long campo(String txt, String chave) {
        int i = txt.indexOf(chave);
        if (i < 0) return -1;
        String resto = txt.substring(i + chave.length()).trim();
        String num = resto.split(" ")[0];
        try { return Long.parseLong(num); } catch (Exception e) { return -1; }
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

    // Tamanho da captura para a orientacao atual: lado curto = teto do
    // modo, lado longo na proporcao da tela. Em pe e deitado dao o mesmo
    // numero de pixels; so troca largura/altura.
    private int[] tamanhoCaptura() {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        Display d = wm.getDefaultDisplay();
        Point real = new Point();
        d.getRealSize(real);
        int curto = Math.min(real.x, real.y);
        int longo = Math.max(real.x, real.y);
        int maxCurto = MODOS[modo][0] * DEGRAUS[degrau] / 100;
        float escala = Math.min(1f, (float) maxCurto / curto);
        int c = Math.max(240, (int) (curto * escala)) & ~1;
        int l = Math.max(320, (int) (longo * escala)) & ~1;
        return real.x > real.y ? new int[]{l, c} : new int[]{c, l};
    }

    private DisplayManager.DisplayListener ouvinteGiro;

    private void startVideo() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int[] tam = tamanhoCaptura();
        capW = tam[0];
        capH = tam[1];
        reader = novoReader(capW, capH);
        resolucaoAtual = capW + "x" + capH;
        display = projection.createVirtualDisplay("Cast360", capW, capH,
                dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, videoHandler);
        // girou o celular: redimensiona a captura sem reconectar
        DisplayManager dman =
                (DisplayManager) getSystemService(DISPLAY_SERVICE);
        ouvinteGiro = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) {}
            @Override public void onDisplayRemoved(int id) {}
            @Override public void onDisplayChanged(int id) {
                aplicarTamanhoCaptura();  // girou o celular
            }
        };
        dman.registerDisplayListener(ouvinteGiro, videoHandler);
    }

    // Redimensiona a captura (giro ou degrau adaptativo) sem reconectar
    // nem pedir permissao de novo. Chamado da thread de video (giro) ou
    // da de ACK (adaptativo): posta p/ a thread de video p/ nao disputar.
    private void aplicarTamanhoCaptura() {
        if (videoHandler == null) return;
        videoHandler.post(() -> {
            if (!running || display == null) return;
            int[] t = tamanhoCaptura();
            if (t[0] == capW && t[1] == capH) return;
            try {
                ImageReader novo = novoReader(t[0], t[1]);
                display.resize(t[0], t[1],
                        getResources().getDisplayMetrics().densityDpi);
                display.setSurface(novo.getSurface());
                ImageReader velho = reader;
                reader = novo;
                capW = t[0];
                capH = t[1];
                resolucaoAtual = capW + "x" + capH;
                videoPendente.set(null); // quadro do tamanho velho fora
                ultimoChecksum = Long.MIN_VALUE;
                nitidoEnviado = false;
                if (velho != null) velho.close();
            } catch (Exception e) {
                ultimoErro = "redimensionar captura: " + e.getMessage();
            }
        });
    }

    private ImageReader novoReader(final int w, final int h) {
        ImageReader r = ImageReader.newInstance(w, h,
                PixelFormat.RGBA_8888, 3);
        final long[] last = {0};
        final Bitmap[] bmpReuso = {null};
        final ByteArrayOutputStream jpgReuso = new ByteArrayOutputStream();
        r.setOnImageAvailableListener(rd -> {
            Image img = rd.acquireLatestImage(); // sempre o mais novo
            if (img == null) return;
            long now = System.currentTimeMillis();
            if (!running || now - last[0] < intervaloMs) {
                img.close();
                return;
            }
            try {
                Image.Plane plane = img.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer();
                // tela parada? checksum de ~4096 pontos amostrados; igual
                // ao anterior = nao reenvia (economiza banda/CPU e deixa a
                // rede livre p/ audio). Ao assentar, manda UM quadro
                // nitido (qualidade +18) e depois so 1 a cada 2 s.
                long cs = checksumAmostrado(buf);
                if (cs == ultimoChecksum) {
                    boolean assento = now - ultimaMudancaMs > 600
                            && !nitidoEnviado;
                    if (!assento && now - ultimoEnvioMs < 2000) {
                        img.close();
                        return;
                    }
                    last[0] = now;
                    // v1.0.2: quadro assentado do Qualidade ate q96
                    // (tela parada nao gasta banda continua); os outros
                    // modos seguem no teto q92 de sempre.
                    enviarQuadro(img, plane, buf, w, h,
                            assento ? Math.min(modo == 2 ? 96 : 92,
                                    qualidade + 18)
                                    : qualidade, bmpReuso, jpgReuso);
                    if (assento) nitidoEnviado = true;
                    ultimoEnvioMs = now;
                    return;
                }
                ultimoChecksum = cs;
                ultimaMudancaMs = now;
                nitidoEnviado = false;
                last[0] = now;
                enviarQuadro(img, plane, buf, w, h, qualidade,
                        bmpReuso, jpgReuso);
                ultimoEnvioMs = now;
            } catch (Exception e) {
                ultimoErro = "quadro: " + e.getMessage();
                descartados++;
            } finally {
                img.close();
            }
        }, videoHandler);
        return r;
    }

    private static long checksumAmostrado(ByteBuffer buf) {
        int n = buf.capacity();
        if (n <= 0) return 0;
        long cs = 1469598103934665603L;
        int passo = Math.max(4, n / 4096) & ~3;
        for (int i = 0; i + 4 <= n; i += passo) {
            cs ^= buf.getInt(i) & 0xFFFFFFFFL;
            cs *= 1099511628211L;
        }
        return cs;
    }

    private void enviarQuadro(Image img, Image.Plane plane, ByteBuffer buf,
                              int w, int h, int q,
                              Bitmap[] bmpReuso, ByteArrayOutputStream jpgReuso)
            throws Exception {
            {
                buf.rewind();
                int rowStride = plane.getRowStride();
                int pixelStride = plane.getPixelStride();
                int bmpW = rowStride / pixelStride;
                if (bmpReuso[0] == null || bmpReuso[0].getWidth() != bmpW
                        || bmpReuso[0].getHeight() != h) {
                    if (bmpReuso[0] != null) bmpReuso[0].recycle();
                    bmpReuso[0] = Bitmap.createBitmap(
                            bmpW, h, Bitmap.Config.ARGB_8888);
                }
                bmpReuso[0].copyPixelsFromBuffer(buf);
                Bitmap bmp = bmpReuso[0];
                if (bmpW != w)
                    bmp = Bitmap.createBitmap(bmp, 0, 0, w, h);
                jpgReuso.reset();
                bmp.compress(Bitmap.CompressFormat.JPEG, q, jpgReuso);
                if (bmp != bmpReuso[0]) bmp.recycle();
                capturadosNaJanela++;
                // so o mais novo espera: se o anterior nao saiu, ele e pulado
                if (videoPendente.getAndSet(jpgReuso.toByteArray()) != null) {
                    descartados++;
                    descartadosNaJanela++;
                }
            }
    }

    private void startAudio() {
        if (Build.VERSION.SDK_INT < 29) return; // captura de audio interno
        new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            AudioRecord rec = null;
            try {
                AudioPlaybackCaptureConfiguration cfg =
                        new AudioPlaybackCaptureConfiguration.Builder(projection)
                                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                                .build();
                int min = AudioRecord.getMinBufferSize(48000,
                        AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                rec = new AudioRecord.Builder()
                        .setAudioPlaybackCaptureConfig(cfg)
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(48000)
                                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                                .build())
                        .setBufferSizeInBytes(Math.max(min, 16384))
                        .build();
                rec.startRecording();
                byte[] buf = new byte[PACOTE_AUDIO]; // ~10,7 ms por pacote
                while (running) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n > 0) {
                        byte[] payload = new byte[4 + n];
                        be32(payload, 0, ++audioSeq);
                        System.arraycopy(buf, 0, payload, 4, n);
                        byte[] pkt = pacote(7, payload);
                        if (!filaAudio.offer(pkt)) {
                            // fila cheia: joga o audio velho fora, nao atrasa
                            filaAudio.poll();
                            audioDescartados++;
                            filaAudio.offer(pkt);
                        }
                    }
                }
            } catch (Exception e) {
                // sem audio (app bloqueou a captura): o video continua
                ultimoErro = "audio indisponivel: " + e.getMessage();
            } finally {
                if (rec != null) {
                    try { rec.stop(); } catch (Exception ignored) {}
                    rec.release();
                }
            }
        }, "espelho-audio").start();
    }

    @Override
    public void onDestroy() {
        running = false;
        ativo = false;
        try {
            if (ouvinteGiro != null) {
                DisplayManager dman =
                        (DisplayManager) getSystemService(DISPLAY_SERVICE);
                dman.unregisterDisplayListener(ouvinteGiro);
            }
        } catch (Exception ignored) {}
        try { if (display != null) display.release(); } catch (Exception ignored) {}
        try { if (reader != null) reader.close(); } catch (Exception ignored) {}
        try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
        try { if (socket != null) socket.close(); } catch (Exception ignored) {}
        try { if (videoThread != null) videoThread.quitSafely(); } catch (Exception ignored) {}
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); }
        catch (Exception ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); }
        catch (Exception ignored) {}
        super.onDestroy();
    }
}
