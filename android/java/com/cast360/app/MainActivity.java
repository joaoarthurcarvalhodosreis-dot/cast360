package com.cast360.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Cast360 v1.1.0 -- app unificado: aba ESPELHAR (tela do celular na
// TV, motor da v0.6 provada, EspelhoService) e aba VIDEO (link
// direto ou pagina com player na TV, CastService). Ao abrir procura
// atualizacao no GitHub e, havendo versao nova, ela e obrigatoria
// (offline abre normal). Um modo por vez. Descoberta: UDP 47920.
public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 7;
    private static final int COR_FUNDO = Color.rgb(11, 18, 12);
    private static final int COR_CARTAO = Color.rgb(22, 34, 24);
    private static final int COR_TEXTO = Color.rgb(232, 245, 233);
    private static final int COR_APAGADO = Color.rgb(160, 190, 165);
    private static final int COR_VERDE = Color.rgb(16, 124, 16);
    private static final int COR_VERDE_CLARO = Color.rgb(82, 176, 67);
    private static final Pattern URL_RE =
            Pattern.compile("https?://[^\\s\"'<>]+", Pattern.CASE_INSENSITIVE);

    // ip -> [nome, porta, ultimoVistoMs]
    private final Map<String, String[]> found = new LinkedHashMap<>();
    private ArrayAdapter<String> adapter;
    private final ArrayList<String> labels = new ArrayList<>();
    private final ArrayList<String> labelIps = new ArrayList<>();
    private String selIp;
    private int selPort = 47921;
    private String tituloCompartilhado = "";

    private boolean abaEspelhar = true;
    private Button abaEspelharBtn;
    private Button abaVideoBtn;
    private LinearLayout painelEspelhar;
    private LinearLayout painelVideo;

    private int modo = 1; // 0 Fluidez, 1 Equilibrado, 2 Qualidade
    private final Button[] modoBotoes = new Button[3];

    private EditText campoLink;
    private TextView status;
    private TextView tituloXbox;
    private Button botaoPausar;
    private volatile boolean procurando;
    private Thread threadProcura;
    private WifiManager.MulticastLock multicastLock;

    private Handler pollHandler;
    private Runnable pollRunnable;

    // v1.0.1: abertura blindada. Qualquer erro inesperado ao montar a
    // tela vira uma tela de erro legivel (para a foto do Arthur virar
    // diagnostico), nunca um loop de "falhas continuas".
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            checarAtualizacaoAoAbrir();
        } catch (Throwable e) {
            mostrarErro(e);
        }
    }

    private void mostrarErro(Throwable e) {
        try {
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(44, 44, 44, 44);
            root.setBackgroundColor(COR_FUNDO);
            root.addView(texto("Cast360 nao conseguiu abrir", 24,
                    COR_TEXTO));
            root.addView(espaco(12));
            root.addView(texto("Erro: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage()
                    + "\n\nTire uma foto desta tela e mande pro Caju. "
                    + "Voce pode tentar limpar os dados salvos do app "
                    + "e abrir de novo:", 15, COR_APAGADO));
            root.addView(espaco(16));
            Button limpar = botao("Limpar dados salvos e tentar de novo",
                    COR_VERDE, Color.WHITE);
            limpar.setOnClickListener(v -> {
                try {
                    getSharedPreferences("cast360", MODE_PRIVATE)
                            .edit().clear().apply();
                } catch (Exception ignored) {
                }
                recreate();
            });
            root.addView(limpar);
            ScrollView scroll = new ScrollView(this);
            scroll.setBackgroundColor(COR_FUNDO);
            scroll.addView(root);
            setContentView(scroll);
        } catch (Throwable ignored) {
            // nem a tela de erro montou: nao ha mais o que fazer aqui
        }
    }

    private void iniciar() {
        // preferencias de versao antiga (instalou por cima): tipo
        // errado ou valor fora da faixa nao pode derrubar a abertura
        try {
            modo = getSharedPreferences("cast360", MODE_PRIVATE)
                    .getInt("modoEspelho", 1);
        } catch (Exception e) {
            modo = 1;
            try {
                getSharedPreferences("cast360", MODE_PRIVATE)
                        .edit().remove("modoEspelho").apply();
            } catch (Exception ignored) {
            }
        }
        if (modo < 0 || modo > 2) modo = 1;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(44, 44, 44, 44);
        root.setBackgroundColor(COR_FUNDO);

        TextView title = texto("Cast360", 34, COR_TEXTO);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        root.addView(texto("v" + Atualizacao.VERSAO
                + " - espelha a tela ou manda um video do celular "
                + "pra TV do Xbox 360.", 15, COR_APAGADO));

        // abas
        root.addView(espaco(16));
        LinearLayout abas = new LinearLayout(this);
        abas.setOrientation(LinearLayout.HORIZONTAL);
        abaEspelharBtn = botao("Espelhar tela", COR_VERDE, Color.WHITE);
        abaEspelharBtn.setTextSize(17);
        abaEspelharBtn.setTypeface(Typeface.DEFAULT_BOLD);
        abaEspelharBtn.setOnClickListener(v -> mostrarAba(true));
        abas.addView(abaEspelharBtn, peso(1));
        abaVideoBtn = botao("Video (link)", COR_CARTAO, COR_TEXTO);
        abaVideoBtn.setTextSize(17);
        abaVideoBtn.setTypeface(Typeface.DEFAULT_BOLD);
        abaVideoBtn.setOnClickListener(v -> mostrarAba(false));
        abas.addView(abaVideoBtn, peso(1));
        root.addView(abas);

        // ---------- painel ESPELHAR ----------
        painelEspelhar = new LinearLayout(this);
        painelEspelhar.setOrientation(LinearLayout.VERTICAL);
        painelEspelhar.addView(espaco(14));
        painelEspelhar.addView(texto("Qualidade da imagem (vale ao "
                + "conectar):", 16, COR_TEXTO));
        LinearLayout modoLinha = new LinearLayout(this);
        modoLinha.setOrientation(LinearLayout.HORIZONTAL);
        String[] nomes = {"Fluidez", "Equilibrado", "Qualidade"};
        for (int i = 0; i < 3; i++) {
            final int m = i;
            Button mb = botao(nomes[i], COR_CARTAO, COR_TEXTO);
            mb.setOnClickListener(v -> {
                modo = m;
                getSharedPreferences("cast360", MODE_PRIVATE)
                        .edit().putInt("modoEspelho", modo).apply();
                pintarModo();
            });
            modoBotoes[i] = mb;
            modoLinha.addView(mb, peso(1));
        }
        painelEspelhar.addView(modoLinha);
        pintarModo();
        painelEspelhar.addView(texto("Fluidez e o modo de jogo: resposta "
                + "instantanea na TV. Deitado, a tela preenche a TV.",
                13, COR_APAGADO));
        painelEspelhar.addView(espaco(12));
        Button espelhar = botao("ESPELHAR NO XBOX", COR_VERDE, Color.WHITE);
        espelhar.setTextSize(19);
        espelhar.setTypeface(Typeface.DEFAULT_BOLD);
        espelhar.setPadding(20, 30, 20, 30);
        espelhar.setOnClickListener(v -> comecarEspelhar());
        painelEspelhar.addView(espelhar);
        Button pararEspelho = botao("Parar espelhamento",
                Color.rgb(70, 26, 26), COR_TEXTO);
        pararEspelho.setOnClickListener(v -> {
            pararEspelho();
            status.setText("Espelhamento parado.");
        });
        painelEspelhar.addView(pararEspelho);
        root.addView(painelEspelhar);

        // ---------- painel VIDEO ----------
        painelVideo = new LinearLayout(this);
        painelVideo.setOrientation(LinearLayout.VERTICAL);
        painelVideo.addView(espaco(14));
        painelVideo.addView(texto("Link do video (direto ou pagina com player):", 16, COR_TEXTO));
        campoLink = new EditText(this);
        campoLink.setHint("https://... (video ou pagina com player)");
        campoLink.setHintTextColor(COR_APAGADO);
        campoLink.setTextColor(COR_TEXTO);
        campoLink.setBackground(cartao());
        campoLink.setPadding(28, 24, 28, 24);
        campoLink.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        campoLink.setSingleLine(false);
        campoLink.setMaxLines(3);
        String ultimo = "";
        try {
            ultimo = getSharedPreferences("cast360", MODE_PRIVATE)
                    .getString("ultimoLink", "");
        } catch (Exception e) {
            try {
                getSharedPreferences("cast360", MODE_PRIVATE)
                        .edit().remove("ultimoLink").apply();
            } catch (Exception ignored) {
            }
        }
        if (ultimo != null && !ultimo.isEmpty()) campoLink.setText(ultimo);
        painelVideo.addView(campoLink);

        LinearLayout linhaColar = new LinearLayout(this);
        linhaColar.setOrientation(LinearLayout.HORIZONTAL);
        Button colar = botao("Colar link", COR_CARTAO, COR_TEXTO);
        colar.setOnClickListener(v -> colarDaArea());
        linhaColar.addView(colar, peso(1));
        Button limpar = botao("Limpar", COR_CARTAO, COR_APAGADO);
        limpar.setOnClickListener(v -> {
            campoLink.setText("");
            tituloCompartilhado = "";
        });
        linhaColar.addView(limpar, peso(1));
        painelVideo.addView(linhaColar);

        painelVideo.addView(espaco(10));
        painelVideo.addView(texto("Funciona com link direto de arquivo "
                + "(.mp4, .mkv, .webm, .mov...), stream HLS (.m3u8) e "
                + "pagina com player: o app procura o video dentro da "
                + "pagina e manda pra TV. Nao abre video protegido por "
                + "DRM nem pagina que pede login. Voce tambem pode "
                + "compartilhar um link de outro app direto pro "
                + "Cast360. A tela do celular pode apagar durante o "
                + "video.", 13, COR_APAGADO));

        painelVideo.addView(espaco(12));
        Button enviar = botao("ENVIAR PRO XBOX", COR_VERDE, Color.WHITE);
        enviar.setTextSize(19);
        enviar.setTypeface(Typeface.DEFAULT_BOLD);
        enviar.setPadding(20, 30, 20, 30);
        enviar.setOnClickListener(v -> enviarVideo());
        painelVideo.addView(enviar);

        painelVideo.addView(espaco(14));
        painelVideo.addView(texto("Controles (tambem funcionam pelo "
                + "controle do Xbox):", 15, COR_TEXTO));
        LinearLayout linhaControles = new LinearLayout(this);
        linhaControles.setOrientation(LinearLayout.HORIZONTAL);
        Button menos = botao("-10s", COR_CARTAO, COR_TEXTO);
        menos.setOnClickListener(v -> CastService.comando("SEEK-10"));
        linhaControles.addView(menos, peso(1));
        botaoPausar = botao("Pausar", COR_CARTAO, COR_TEXTO);
        botaoPausar.setOnClickListener(v -> CastService.comando(
                CastService.pausado ? "PLAY" : "PAUSE"));
        linhaControles.addView(botaoPausar, peso(1.4f));
        Button mais = botao("+10s", COR_CARTAO, COR_TEXTO);
        mais.setOnClickListener(v -> CastService.comando("SEEK+10"));
        linhaControles.addView(mais, peso(1));
        Button parar = botao("Parar", Color.rgb(70, 26, 26), COR_TEXTO);
        parar.setOnClickListener(v -> CastService.comando("STOP"));
        linhaControles.addView(parar, peso(1));
        painelVideo.addView(linhaControles);
        root.addView(painelVideo);

        // ---------- Xbox (compartilhado pelas duas abas) ----------
        root.addView(espaco(18));
        tituloXbox = texto("Procurando o Xbox na rede Wi-Fi...", 16, COR_TEXTO);
        root.addView(tituloXbox);
        root.addView(texto("Abra o Cast360 no Xbox 360 primeiro, na mesma "
                + "rede. Toque no Xbox para selecionar.", 13, COR_APAGADO));

        ListView list = new ListView(this);
        list.setBackground(cartao());
        list.setDividerHeight(2);
        adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_1, labels) {
            @Override
            public View getView(int pos, View convert, ViewGroup parent) {
                TextView tv = (TextView) super.getView(pos, convert, parent);
                boolean sel = labelIps.get(pos).equals(selIp);
                tv.setTextColor(sel ? COR_VERDE_CLARO : COR_TEXTO);
                tv.setTextSize(17);
                tv.setPadding(28, 26, 28, 26);
                tv.setBackgroundColor(sel ? Color.rgb(27, 48, 30)
                        : Color.TRANSPARENT);
                return tv;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> {
            String ip = labelIps.get(pos);
            String[] dados;
            synchronized (found) { dados = found.get(ip); }
            if (dados == null) return;
            selIp = ip;
            try { selPort = Integer.parseInt(dados[1]); }
            catch (Exception e) { selPort = 47921; }
            refresh();
        });
        root.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)));

        Button again = botao("Procurar de novo", COR_CARTAO, COR_TEXTO);
        again.setOnClickListener(v -> procurarAgora());
        root.addView(again);

        root.addView(espaco(16));
        status = texto("", 15, COR_TEXTO);
        status.setBackground(cartao());
        status.setPadding(28, 24, 28, 24);
        root.addView(status);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(COR_FUNDO);
        scroll.addView(root);
        setContentView(scroll);
        mostrarAba(true);

        tratarIntent(getIntent());
        if (compartilhadoPendente != null) {
            String urlPendente = extrairUrl(compartilhadoPendente);
            compartilhadoPendente = null;
            if (urlPendente != null) {
                mostrarAba(false);
                campoLink.setText(urlPendente);
            }
        }
        requestPermissions(new String[]{
                "android.permission.RECORD_AUDIO",
                "android.permission.POST_NOTIFICATIONS"}, 1);
        iniciarProcura();
        pollEstado();
    }

    // ---------- atualizacao obrigatoria (v1.1.0) ----------
    // Toda abertura consulta o GitHub. Versao nova detectada = tela
    // bloqueante, sem "depois", ate baixar e instalar (o toque final
    // em Instalar e do Android/Arthur, nao da pra ser silencioso).
    // Sem internet/GitHub fora = abre normal com aviso discreto:
    // espelhamento e rede local e nao pode brickar offline.
    private String avisoAtualizacao = "";
    private Atualizacao.Release relAtualizacao;
    private TextView updStatus;
    private Button updBotao;
    private boolean updBaixado;
    private boolean updBaixando;
    private boolean updAguardandoPermissao;
    private String compartilhadoPendente;

    private void checarAtualizacaoAoAbrir() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(44, 44, 44, 44);
        root.setBackgroundColor(COR_FUNDO);
        TextView title = texto("Cast360", 34, COR_TEXTO);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        root.addView(texto("v" + Atualizacao.VERSAO, 15, COR_VERDE_CLARO));
        root.addView(espaco(18));
        root.addView(texto("Procurando atualizacao...", 17, COR_TEXTO));
        setContentView(root);
        new Thread(() -> {
            Atualizacao.Resultado r;
            try {
                java.net.HttpURLConnection c =
                        (java.net.HttpURLConnection) new java.net.URL(
                                Atualizacao.API).openConnection();
                c.setConnectTimeout(3500);
                c.setReadTimeout(5000);
                c.setRequestProperty("User-Agent",
                        "Cast360/" + Atualizacao.VERSAO + " (Android)");
                c.setRequestProperty("Accept",
                        "application/vnd.github+json");
                int codigo = c.getResponseCode();
                if (codigo != 200)
                    throw new Exception("GitHub respondeu " + codigo);
                java.io.InputStream in = c.getInputStream();
                java.io.ByteArrayOutputStream out =
                        new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 512 * 1024)
                        throw new Exception("resposta grande demais");
                }
                in.close();
                r = Atualizacao.decidir(out.toString("UTF-8"),
                        Atualizacao.VERSAO);
            } catch (Exception e) {
                r = new Atualizacao.Resultado();
                r.decisao = Atualizacao.Decisao.FALHOU;
                r.erro = String.valueOf(e.getMessage());
            }
            final Atualizacao.Resultado resultado = r;
            runOnUiThread(() -> {
                try {
                    if (resultado.decisao
                            == Atualizacao.Decisao.ATUALIZAR) {
                        relAtualizacao = resultado.release;
                        mostrarAtualizacaoObrigatoria();
                    } else {
                        if (resultado.decisao
                                == Atualizacao.Decisao.FALHOU)
                            avisoAtualizacao = "Nao consegui procurar "
                                    + "atualizacao agora ("
                                    + resultado.erro + "). O app abre "
                                    + "normal; na proxima abertura ele "
                                    + "procura de novo.";
                        iniciar();
                        if (!avisoAtualizacao.isEmpty() && status != null)
                            status.setText(avisoAtualizacao);
                    }
                } catch (Throwable e) {
                    mostrarErro(e);
                }
            });
        }, "cast360-update-check").start();
    }

    private void mostrarAtualizacaoObrigatoria() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(44, 44, 44, 44);
        root.setBackgroundColor(COR_FUNDO);
        TextView title = texto("Atualizacao obrigatoria", 28, COR_TEXTO);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        root.addView(espaco(10));
        root.addView(texto("Saiu o Cast360 v" + relAtualizacao.versao
                + " (voce esta na v" + Atualizacao.VERSAO + "). "
                + "Para continuar usando o app, atualize agora: "
                + "toque em baixar e depois confirme em Instalar "
                + "na tela do Android (o Android nao deixa instalar "
                + "sozinho, o toque final e seu). A nova versao "
                + "instala por cima, sem perder nada.", 16, COR_APAGADO));
        if (!relAtualizacao.notas.trim().isEmpty()) {
            root.addView(espaco(12));
            String notas = relAtualizacao.notas.trim();
            if (notas.length() > 600) notas = notas.substring(0, 600);
            root.addView(texto(notas, 14, COR_TEXTO));
        }
        root.addView(espaco(18));
        updStatus = texto("", 15, COR_TEXTO);
        updStatus.setBackground(cartao());
        updStatus.setPadding(28, 24, 28, 24);
        root.addView(updStatus);
        root.addView(espaco(14));
        updBotao = botao("BAIXAR E ATUALIZAR", COR_VERDE, Color.WHITE);
        updBotao.setTextSize(19);
        updBotao.setTypeface(Typeface.DEFAULT_BOLD);
        updBotao.setPadding(20, 30, 20, 30);
        updBotao.setOnClickListener(v -> {
            if (updBaixando) return;
            if (updBaixado) abrirInstalador();
            else baixarAtualizacao();
        });
        root.addView(updBotao);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(COR_FUNDO);
        scroll.addView(root);
        setContentView(scroll);
    }

    private void baixarAtualizacao() {
        updBaixando = true;
        updBaixado = false;
        updBotao.setText("BAIXANDO...");
        updStatus.setText("Baixando o Cast360 v"
                + relAtualizacao.versao + "...");
        new Thread(() -> {
            String erro = null;
            try {
                java.net.HttpURLConnection c =
                        (java.net.HttpURLConnection) new java.net.URL(
                                relAtualizacao.apkUrl).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(20000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent",
                        "Cast360/" + Atualizacao.VERSAO + " (Android)");
                int codigo = c.getResponseCode();
                if (codigo != 200)
                    throw new Exception("download respondeu " + codigo);
                java.io.File tmp = new java.io.File(getCacheDir(),
                        "update.apk.tmp");
                java.io.File dest = new java.io.File(getCacheDir(),
                        "update.apk");
                java.security.MessageDigest md =
                        java.security.MessageDigest.getInstance("SHA-256");
                java.io.InputStream in = c.getInputStream();
                java.io.FileOutputStream out =
                        new java.io.FileOutputStream(tmp);
                byte[] buf = new byte[32768];
                int n;
                long total = 0, ultimoAviso = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                    total += n;
                    if (relAtualizacao.apkTamanho > 0
                            && total > relAtualizacao.apkTamanho)
                        throw new Exception(
                                "arquivo maior que o esperado");
                    long agora = System.currentTimeMillis();
                    if (agora - ultimoAviso > 300) {
                        ultimoAviso = agora;
                        final long t = total;
                        runOnUiThread(() -> {
                            if (updStatus != null)
                                updStatus.setText("Baixando... "
                                        + (t / 1024) + " KB"
                                        + (relAtualizacao.apkTamanho > 0
                                                ? " de "
                                                + (relAtualizacao
                                                        .apkTamanho / 1024)
                                                + " KB" : ""));
                        });
                    }
                }
                in.close();
                out.close();
                if (relAtualizacao.apkTamanho > 0
                        && total != relAtualizacao.apkTamanho)
                    throw new Exception("tamanho diferente do esperado ("
                            + total + " de "
                            + relAtualizacao.apkTamanho + ")");
                if (!relAtualizacao.apkSha256.isEmpty()) {
                    StringBuilder hex = new StringBuilder();
                    for (byte b : md.digest())
                        hex.append(String.format("%02x", b & 255));
                    if (!hex.toString().equalsIgnoreCase(
                            relAtualizacao.apkSha256))
                        throw new Exception("o arquivo baixado nao "
                                + "confere (SHA-256). Nada foi "
                                + "instalado.");
                }
                if (dest.exists()) dest.delete();
                if (!tmp.renameTo(dest))
                    throw new Exception("nao consegui guardar o APK");
            } catch (Exception e) {
                erro = String.valueOf(e.getMessage());
            }
            final String erroFinal = erro;
            runOnUiThread(() -> {
                updBaixando = false;
                if (erroFinal != null) {
                    updStatus.setText("Nao deu pra baixar: " + erroFinal
                            + "\nConfira a internet e tente de novo. "
                            + "Se repetir, tire foto desta tela.");
                    updBotao.setText("TENTAR DE NOVO");
                } else {
                    updBaixado = true;
                    updStatus.setText("Download pronto e conferido. "
                            + "Toque em INSTALAR e confirme na tela "
                            + "do Android.");
                    updBotao.setText("INSTALAR");
                    abrirInstalador();
                }
            });
        }, "cast360-update-download").start();
    }

    private void abrirInstalador() {
        try {
            if (!getPackageManager().canRequestPackageInstalls()) {
                updAguardandoPermissao = true;
                updStatus.setText("O Android pede permissao p/ o "
                        + "Cast360 instalar a atualizacao. Permita na "
                        + "tela que vai abrir e volte pra ca.");
                updBotao.setText("PERMITIR E INSTALAR");
                startActivity(new Intent(
                        android.provider.Settings
                                .ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse(
                                "package:" + getPackageName())));
                return;
            }
            updAguardandoPermissao = false;
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(android.net.Uri.parse(
                    "content://com.cast360.app.updateprovider"
                            + "/update.apk"),
                    "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            updStatus.setText("Instalador aberto: toque em Instalar "
                    + "p/ atualizar. Se cancelar, toque em INSTALAR "
                    + "de novo aqui.");
            updBotao.setText("INSTALAR");
        } catch (Exception e) {
            updStatus.setText("Nao consegui abrir o instalador: "
                    + e.getMessage()
                    + "\nTire foto desta tela se repetir.");
            updBotao.setText("TENTAR DE NOVO");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (relAtualizacao != null && updBaixado
                && updAguardandoPermissao
                && getPackageManager().canRequestPackageInstalls())
            abrirInstalador();
    }

    private void mostrarAba(boolean espelhar) {
        abaEspelhar = espelhar;
        painelEspelhar.setVisibility(espelhar ? View.VISIBLE : View.GONE);
        painelVideo.setVisibility(espelhar ? View.GONE : View.VISIBLE);
        abaEspelharBtn.setBackground(botaoFundo(
                espelhar ? COR_VERDE : COR_CARTAO));
        abaVideoBtn.setBackground(botaoFundo(
                espelhar ? COR_CARTAO : COR_VERDE));
    }

    private void pintarModo() {
        for (int i = 0; i < 3; i++) {
            if (modoBotoes[i] == null) continue;
            modoBotoes[i].setAlpha(i == modo ? 1f : 0.45f);
        }
    }

    // Um modo por vez: comecar um para o outro antes.
    private void pararVideo() {
        try {
            CastService.comando("STOP");
            stopService(new Intent(this, CastService.class));
        } catch (Exception ignored) {
        }
    }

    private void pararEspelho() {
        try {
            Intent i = new Intent(this, EspelhoService.class);
            i.putExtra("stop", true);
            startService(i);
        } catch (Exception ignored) {
        }
    }

    private void comecarEspelhar() {
        if (selIp == null) {
            status.setText("Nenhum Xbox selecionado. Abra o Cast360 no "
                    + "Xbox 360, na mesma rede Wi-Fi, e espere ele "
                    + "aparecer na lista.");
            procurarAgora();
            return;
        }
        pararVideo();
        MediaProjectionManager mpm = (MediaProjectionManager)
                getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_CAPTURE) return;
        if (res != RESULT_OK || data == null) {
            Toast.makeText(this, "Permissao de captura negada",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Intent svc = new Intent(this, EspelhoService.class);
        svc.putExtra("ip", selIp);
        svc.putExtra("port", selPort);
        svc.putExtra("code", res);
        svc.putExtra("data", data);
        svc.putExtra("modo", modo);
        try {
            startForegroundService(svc);
            status.setText("Conectando em " + selIp + "...");
        } catch (Exception e) {
            status.setText("O Android nao deixou iniciar o "
                    + "espelhamento: " + e.getMessage());
        }
    }

    private void enviarVideo() {
        String bruto = campoLink.getText().toString().trim();
        String url = extrairUrl(bruto);
        if (url == null) {
            status.setText("Cole um link http(s) de video ou pagina com player primeiro.");
            return;
        }
        if (selIp == null) {
            status.setText("Nenhum Xbox selecionado. Abra o Cast360 no "
                    + "Xbox 360, na mesma rede Wi-Fi, e espere ele "
                    + "aparecer na lista.");
            procurarAgora();
            return;
        }
        pararEspelho();
        getSharedPreferences("cast360", MODE_PRIVATE).edit()
                .putString("ultimoLink", url).apply();
        Intent svc = new Intent(this, CastService.class);
        svc.putExtra("ip", selIp);
        svc.putExtra("port", selPort);
        svc.putExtra("url", url);
        svc.putExtra("titulo", tituloCompartilhado);
        try {
            startForegroundService(svc);
            status.setText("Conectando em " + selIp
                    + " e abrindo o video...");
        } catch (Exception e) {
            status.setText("O Android nao deixou iniciar o video: "
                    + e.getMessage());
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        tratarIntent(intent);
    }

    // Compartilhamento de outro app (SEND text/plain): aba video.
    private void tratarIntent(Intent intent) {
        if (intent == null) return;
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return;
        if (campoLink == null) {
            compartilhadoPendente = intent.getStringExtra(
                    Intent.EXTRA_TEXT);
            return;
        }
        String txt = intent.getStringExtra(Intent.EXTRA_TEXT);
        String assunto = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        if (assunto != null) tituloCompartilhado = assunto.trim();
        String url = extrairUrl(txt);
        mostrarAba(false);
        if (url != null) {
            campoLink.setText(url);
            campoLink.setSelection(url.length());
            Toast.makeText(this, "Link recebido. Escolha o Xbox e toque "
                    + "em ENVIAR PRO XBOX.", Toast.LENGTH_LONG).show();
        } else if (txt != null && !txt.trim().isEmpty()) {
            campoLink.setText(txt.trim());
            Toast.makeText(this, "Texto recebido, mas nao achei um link "
                    + "http(s) nele.", Toast.LENGTH_LONG).show();
        }
    }

    static String extrairUrl(String txt) {
        if (txt == null) return null;
        Matcher m = URL_RE.matcher(txt);
        if (!m.find()) return null;
        String url = m.group();
        while (url.length() > 8 && ").,;!?".indexOf(
                url.charAt(url.length() - 1)) >= 0)
            url = url.substring(0, url.length() - 1);
        return url;
    }

    private void colarDaArea() {
        ClipboardManager cm =
                (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        ClipData clip = cm != null ? cm.getPrimaryClip() : null;
        if (clip == null || clip.getItemCount() == 0) {
            Toast.makeText(this, "Area de transferencia vazia.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence t = clip.getItemAt(0).coerceToText(this);
        String url = extrairUrl(t != null ? t.toString() : null);
        if (url != null) {
            campoLink.setText(url);
            campoLink.setSelection(url.length());
        } else if (t != null && !t.toString().trim().isEmpty()) {
            campoLink.setText(t.toString().trim());
            Toast.makeText(this, "Colei o texto, mas nao parece um link "
                    + "http(s).", Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, "Area de transferencia vazia.",
                    Toast.LENGTH_SHORT).show();
        }
    }

    // Descoberta continua enquanto a tela esta aberta (UDP 47920).
    private void iniciarProcura() {
        if (procurando) return;
        procurando = true;
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(WIFI_SERVICE);
            multicastLock = wm.createMulticastLock("cast360-procura");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        } catch (Exception ignored) {
        }
        threadProcura = new Thread(() -> {
            DatagramSocket s = null;
            try {
                s = new DatagramSocket(null);
                s.setReuseAddress(true);
                s.setBroadcast(true);
                s.bind(new java.net.InetSocketAddress(47920));
                s.setSoTimeout(500);
                byte[] msg = "CAST360-PROCURA".getBytes("UTF-8");
                long ultimaProcura = 0;
                while (procurando) {
                    long now = System.currentTimeMillis();
                    if (now - ultimaProcura >= 2000) {
                        ultimaProcura = now;
                        try {
                            s.send(new DatagramPacket(msg, msg.length,
                                    InetAddress.getByName("255.255.255.255"),
                                    47920));
                        } catch (Exception ignored) {
                        }
                    }
                    try {
                        byte[] buf = new byte[256];
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        s.receive(p);
                        String txt = new String(p.getData(), 0,
                                p.getLength(), "UTF-8").trim();
                        if (txt.startsWith("CAST360|")) {
                            String[] parts = txt.split("\\|");
                            String ip = p.getAddress().getHostAddress();
                            synchronized (found) {
                                found.put(ip, new String[]{
                                        parts.length > 1 && !parts[1].isEmpty()
                                                ? parts[1] : "Xbox 360",
                                        parts.length > 2 ? parts[2] : "47921",
                                        String.valueOf(now)});
                            }
                            runOnUiThread(this::refresh);
                        }
                    } catch (Exception ignored) {
                    }
                    boolean mudou = false;
                    synchronized (found) {
                        java.util.Iterator<Map.Entry<String, String[]>> it =
                                found.entrySet().iterator();
                        while (it.hasNext()) {
                            Map.Entry<String, String[]> e = it.next();
                            long visto = 0;
                            try { visto = Long.parseLong(e.getValue()[2]); }
                            catch (Exception ignored) {}
                            if (now - visto > 7000) { it.remove(); mudou = true; }
                        }
                    }
                    if (mudou) runOnUiThread(this::refresh);
                }
            } catch (Exception e) {
                runOnUiThread(() -> tituloXbox.setText(
                        "Erro na procura do Xbox: " + e.getMessage()));
            } finally {
                if (s != null) s.close();
            }
        }, "cast360-procura");
        threadProcura.start();
    }

    private void procurarAgora() {
        if (!procurando) iniciarProcura();
        synchronized (found) { found.clear(); }
        refresh();
    }

    private void refresh() {
        if (adapter == null || tituloXbox == null) return;
        labels.clear();
        labelIps.clear();
        synchronized (found) {
            for (Map.Entry<String, String[]> e : found.entrySet()) {
                labelIps.add(e.getKey());
                labels.add(e.getValue()[0] + "  (" + e.getKey() + ")"
                        + (e.getKey().equals(selIp)
                                ? "  (selecionado)" : ""));
            }
        }
        if (selIp == null && !labelIps.isEmpty()) {
            selIp = labelIps.get(0);
            synchronized (found) {
                String[] d = found.get(selIp);
                if (d != null) {
                    try { selPort = Integer.parseInt(d[1]); }
                    catch (Exception e) { selPort = 47921; }
                }
            }
            refresh();
            return;
        }
        adapter.notifyDataSetChanged();
        tituloXbox.setText(found.isEmpty()
                ? "Procurando o Xbox na rede Wi-Fi..."
                : "Xbox encontrados (toque para selecionar):");
    }

    private void pollEstado() {
        pollHandler = new Handler(Looper.getMainLooper());
        pollRunnable = new Runnable() {
            @Override public void run() {
                if (botaoPausar == null || status == null) return;
                botaoPausar.setText(CastService.pausado
                        ? "Continuar" : "Pausar");
                if (EspelhoService.ativo) {
                    String txt = "Espelhando: " + EspelhoService.estado
                            + "\nQuadros enviados: "
                            + EspelhoService.quadrosEnviados
                            + "  confirmados pelo Xbox: "
                            + EspelhoService.quadrosConfirmados
                            + "\nDescartados: " + EspelhoService.descartados
                            + "  reconexoes: " + EspelhoService.reconexoes
                            + "\nModo " + EspelhoService.modoNome
                            + "  qualidade " + EspelhoService.qualidadeAtual
                            + "  ate " + EspelhoService.fpsAlvo + " fps"
                            + (EspelhoService.resolucaoAtual.isEmpty() ? ""
                                    : "  " + EspelhoService.resolucaoAtual)
                            + (EspelhoService.audioMsXbox >= 0
                                    ? "  audio no Xbox: "
                                            + EspelhoService.audioMsXbox
                                            + " ms"
                                    : "");
                    if (!EspelhoService.ultimoErro.isEmpty())
                        txt += "\nUltimo erro: " + EspelhoService.ultimoErro;
                    status.setText(txt);
                } else if (CastService.ativo
                        || !CastService.estado.isEmpty()) {
                    StringBuilder txt = new StringBuilder();
                    txt.append("Estado: ").append(CastService.estado);
                    if (!CastService.tituloAtual.isEmpty())
                        txt.append("\nVideo: ").append(CastService.tituloAtual);
                    if (CastService.durSeg > 0 || CastService.posSeg > 0)
                        txt.append("\nPosicao: ").append(mmss(CastService.posSeg))
                                .append(" / ").append(mmss(CastService.durSeg))
                                .append(CastService.pausado
                                        ? "  (pausado)" : "");
                    if (CastService.quadrosEnviados > 0)
                        txt.append("\nQuadros enviados: ")
                                .append(CastService.quadrosEnviados);
                    if (!CastService.ackXbox.isEmpty())
                        txt.append("\nXbox: ").append(CastService.ackXbox);
                    if (!CastService.ultimoErro.isEmpty())
                        txt.append("\nErro: ").append(CastService.ultimoErro);
                    status.setText(txt.toString());
                } else if (status.getText().length() == 0) {
                    status.setText("Parado. Escolha a aba, o Xbox, e comece.");
                }
                if (pollHandler != null)
                    pollHandler.postDelayed(this, 500);
            }
        };
        pollHandler.post(pollRunnable);
    }

    private static String mmss(long seg) {
        if (seg < 0) seg = 0;
        long h = seg / 3600, m = (seg % 3600) / 60, s = seg % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, s)
                : String.format("%d:%02d", m, s);
    }

    @Override
    protected void onDestroy() {
        procurando = false;
        if (pollHandler != null && pollRunnable != null)
            pollHandler.removeCallbacks(pollRunnable);
        if (threadProcura != null) threadProcura.interrupt();
        try {
            if (multicastLock != null && multicastLock.isHeld())
                multicastLock.release();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    // ---- helpers de UI ----
    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView texto(String t, int sp, int cor) {
        TextView tv = new TextView(this);
        tv.setText(t);
        tv.setTextSize(sp);
        tv.setTextColor(cor);
        return tv;
    }

    private View espaco(int alturaDp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(alturaDp)));
        return v;
    }

    private LinearLayout.LayoutParams peso(float p) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, p);
        lp.setMargins(4, 6, 4, 6);
        return lp;
    }

    private GradientDrawable cartao() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(COR_CARTAO);
        g.setCornerRadius(dp(12));
        g.setStroke(2, Color.rgb(38, 64, 42));
        return g;
    }

    private GradientDrawable botaoFundo(int fundo) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fundo);
        g.setCornerRadius(dp(12));
        return g;
    }

    private Button botao(String t, int fundo, int corTexto) {
        Button b = new Button(this);
        b.setText(t);
        b.setTextColor(corTexto);
        b.setAllCaps(false);
        b.setBackground(botaoFundo(fundo));
        b.setGravity(Gravity.CENTER);
        return b;
    }
}
