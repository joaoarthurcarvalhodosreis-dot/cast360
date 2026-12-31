"""Teste no PC do modo ESPELHAR do Cast360 v1.0, sem console/celular.

Protocolo unificado: descoberta UDP 47920 "CAST360-PROCURA", TCP
47921 magic C3, pacote tipo 10 "ESPELHAR" abrindo a sessao; o
pipeline de quadros/audio e o da v0.6 provada.

Simula os dois lados com a logica nova:
- Emissor (celular): fila com prioridade de audio, JPEG em pedacos de
  8 KB (tipo 6) intercalando audio (tipo 7, pacotes de 2048 bytes com
  sequencia) entre os pedacos, so o quadro mais novo espera envio.
  Um atraso artificial de 2 ms por pedaco simula a rede disputada --
  na v0.2 o audio esperava o JPEG inteiro; aqui ele fura a fila.
- Receptor (Xbox): monta so o quadro mais novo (velho descartado sem
  decodificar), audio num buffer de jitter com pre-buffer de 140 ms e
  consumo de 48 kHz stereo; conta faltas de sequencia e underruns.
Mede fps decodificado e continuidade do audio por ~3 s a 30 fps.
Uso: python3 host/teste_pc.py
"""
import io
import queue
import random
import socket
import struct
import threading
import time

from PIL import Image, ImageDraw

UDP_PORT, TCP_PORT = 47920, 47921
DURACAO = 3.0
FPS_ALVO = 30
result = {"frames": 0, "pulados": 0, "pcm_bytes": 0, "acks": 0,
          "faltas": 0, "underruns": 0, "tamanhos": set(),
          "audio_gaps_ms": [], "descoberta": False}
lock = threading.Lock()
parar = threading.Event()


def pacote(tipo, payload):
    return b"C3" + bytes([tipo]) + struct.pack(">I", len(payload)) + payload


def tiled_orig(x, y, pitch):
    return (((y >> 5) * 32 * pitch + ((x >> 5) << 10) + (x & 3)
             + ((y & 1) << 2) + (((x & 31) >> 2) << 3)
             + (((y & 31) >> 1) << 6)) ^ ((y & 8) << 2))


def tiled_rapido(x, y, pitch):
    a = (y >> 5) * 32 * pitch + ((y & 1) << 2) + (((y & 31) >> 1) << 6)
    b = ((x >> 5) << 10) + (x & 3) + (((x & 31) >> 2) << 3)
    return a + (b ^ ((y & 8) << 2))


# ---------------- receptor (logica do XEX v0.3) ----------------
class Receptor:
    def __init__(self):
        self.frame_seq = None
        self.frame_buf = bytearray()
        self.frame_total = 0
        self.pendente = None
        self.audio = bytearray()
        self.audio_tocando = False
        self.seq_esperado = None
        self.ultimo_audio = None
        self.inicio = None
        self.fim = None

    def consumidor_audio(self):
        # driver: quadro de 256 amostras stereo a cada 5,33 ms, apos
        # pre-buffer de 140 ms (26880 bytes)
        while not parar.is_set():
            with lock:
                if not self.audio_tocando and len(self.audio) >= 26880:
                    self.audio_tocando = True
                if self.audio_tocando:
                    if len(self.audio) >= 1024:
                        del self.audio[:1024]
                    else:
                        result["underruns"] += 1
            time.sleep(256 / 48000)

    def processar(self, tipo, payload):
        if tipo == 6:
            seq, off, total = struct.unpack(">III", payload[:12])
            dados = payload[12:]
            if self.frame_seq != seq:
                if self.pendente is not None:
                    with lock:
                        result["pulados"] += 1
                    self.pendente = None
                self.frame_seq = seq
                self.frame_buf = bytearray()
                self.frame_total = total
            if off == len(self.frame_buf):
                self.frame_buf += dados
                if len(self.frame_buf) == self.frame_total:
                    self.pendente = bytes(self.frame_buf)
        elif tipo == 7:
            (seq,) = struct.unpack(">I", payload[:4])
            agora = time.monotonic()
            with lock:
                if self.seq_esperado is not None and seq != self.seq_esperado:
                    result["faltas"] += max(0, seq - self.seq_esperado)
                self.seq_esperado = seq + 1
                if self.ultimo_audio is not None:
                    result["audio_gaps_ms"].append(
                        (agora - self.ultimo_audio) * 1000)
                self.ultimo_audio = agora
                self.audio += payload[4:]
                result["pcm_bytes"] += len(payload) - 4

    def decodificar_pendente(self):
        if self.pendente is None:
            return
        jpg, self.pendente = self.pendente, None
        img = Image.open(io.BytesIO(jpg))
        img.load()
        with lock:
            result["tamanhos"].add(img.size)
            result["frames"] += 1
            if self.inicio is None:
                self.inicio = time.monotonic()
            self.fim = time.monotonic()


def receptor():
    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    udp.bind(("127.0.0.1", UDP_PORT))
    udp.settimeout(10)
    data, addr = udp.recvfrom(256)
    assert b"CAST360-PROCURA" in data, data
    udp.connect(addr)
    udp.send(b"CAST360|Xbox 360|47921")
    result["descoberta"] = True
    udp.close()

    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", TCP_PORT))
    srv.listen(1)
    srv.settimeout(10)
    cli, _ = srv.accept()
    cli.settimeout(0.05)
    rec = Receptor()
    cons = threading.Thread(target=rec.consumidor_audio, daemon=True)
    cons.start()
    buf = b""
    ultimo_ack = 0
    while not parar.is_set():
        try:
            chunk = cli.recv(65536)
            if not chunk:
                break
            buf += chunk
        except socket.timeout:
            pass
        while len(buf) >= 7:
            assert buf[:2] == b"C3", buf[:8]
            tipo = buf[2]
            (tam,) = struct.unpack(">I", buf[3:7])
            if len(buf) < 7 + tam:
                break
            payload = buf[7:7 + tam]
            buf = buf[7 + tam:]
            rec.processar(tipo, payload)  # audio entra antes de decodificar
        rec.decodificar_pendente()        # so o mais novo
        if time.monotonic() - ultimo_ack >= 1.0:
            ultimo_ack = time.monotonic()
            with lock:
                ack = ("OK quadros=%d pulados=%d audio_ms=%d faltas=%d "
                       "decode_ms=5" % (result["frames"], result["pulados"],
                                         len(rec.audio) // 192,
                                         result["faltas"]))
            try:
                cli.sendall(pacote(5, ack.encode()))
            except OSError:
                break
    cli.close()
    srv.close()
    result["rec"] = rec


# ---------------- emissor (logica do APK, modo espelhar) ----------------
def quadro(i):
    # imagem com detalhe suficiente p/ JPEG de tamanho realista
    rnd = random.Random(i)
    img = Image.new("RGB", (360, 800), (20, 40, 90))
    d = ImageDraw.Draw(img)
    for _ in range(260):
        x, y = rnd.randrange(340), rnd.randrange(780)
        d.rectangle([x, y, x + rnd.randrange(8, 42), y + rnd.randrange(8, 42)],
                    fill=(rnd.randrange(256), rnd.randrange(256),
                          rnd.randrange(256)))
    d.rectangle([10, 10 + (i % 60) * 10, 350, 60 + (i % 60) * 10],
                fill=(0, 230, 180))
    d.text((20, 700), f"QUADRO {i}", fill=(255, 255, 255))
    jpg = io.BytesIO()
    img.save(jpg, "JPEG", quality=55)
    return jpg.getvalue()


def emissor():
    time.sleep(0.3)
    udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    udp.settimeout(3)
    udp.connect(("127.0.0.1", UDP_PORT))
    udp.send(b"CAST360-PROCURA")
    data, _ = udp.recvfrom(256)
    assert data.startswith(b"CAST360|"), data
    udp.close()

    tcp = socket.create_connection(("127.0.0.1", TCP_PORT), timeout=3)
    tcp.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    fila_audio = queue.Queue(maxsize=64)
    video_pendente = {"jpg": None}
    trava = threading.Lock()
    seq_video = [0]
    seq_audio = [0]

    def leitor_ack():
        buf = b""
        tcp.settimeout(0.2)
        while not parar.is_set():
            try:
                data = tcp.recv(4096)
            except (socket.timeout, OSError):
                continue
            if not data:
                break
            buf += data
            result["acks"] += buf.count(b"OK quadros=")
            buf = b""

    def produtor_audio():
        # pacote de 2048 bytes a cada ~10,7 ms (48 kHz stereo s16)
        prox = time.monotonic()
        while not parar.is_set():
            prox += 2048 / 192000
            seq_audio[0] += 1
            pkt = pacote(7, struct.pack(">I", seq_audio[0]) + b"\x00\x10" * 1024)
            try:
                fila_audio.put_nowait(pkt)
            except queue.Full:
                fila_audio.get_nowait()  # joga o velho fora
                fila_audio.put_nowait(pkt)
            time.sleep(max(0, prox - time.monotonic()))

    def produtor_video():
        prox = time.monotonic()
        i = 0
        while not parar.is_set():
            prox += 1.0 / FPS_ALVO
            with trava:
                video_pendente["jpg"] = quadro(i)  # so o mais novo espera
            i += 1
            time.sleep(max(0, prox - time.monotonic()))

    def enviador():
      try:
        tcp.sendall(pacote(10, b"ESPELHAR"))
        tcp.sendall(pacote(3, b"CELULAR TESTE-PC"))
        while not parar.is_set():
            try:
                tcp.sendall(fila_audio.get(timeout=0.005))
                continue
            except queue.Empty:
                pass
            with trava:
                jpg = video_pendente["jpg"]
                video_pendente["jpg"] = None
            if jpg is None:
                continue
            seq_video[0] += 1
            seq, total = seq_video[0], len(jpg)
            for off in range(0, total, 8192):
                pedaco = jpg[off:off + 8192]
                tcp.sendall(pacote(6, struct.pack(">III", seq, off, total)
                                   + pedaco))
                time.sleep(0.002)  # rede disputada: audio tem que furar
                while True:
                    try:
                        tcp.sendall(fila_audio.get_nowait())
                    except queue.Empty:
                        break
      except OSError:
        pass  # socket fechado no fim do teste

    threads = [threading.Thread(target=f, daemon=True)
               for f in (leitor_ack, produtor_audio, produtor_video, enviador)]
    for t in threads:
        t.start()
    time.sleep(DURACAO)
    parar.set()
    time.sleep(0.4)
    tcp.close()


if __name__ == "__main__":
    # indice tiled otimizado do XEX == formula original
    for pitch in (640, 1280, 1920):
        for y in range(0, 1080, 13):
            for x in range(0, 1920, 7):
                assert tiled_orig(x, y, pitch) == tiled_rapido(x, y, pitch)

    t = threading.Thread(target=receptor)
    t.start()
    emissor()
    t.join(timeout=10)
    rec = result.pop("rec")
    gaps = sorted(result.pop("audio_gaps_ms"))
    gap_p95 = gaps[int(len(gaps) * 0.95)] if gaps else 0
    fps = 0
    if rec.inicio and rec.fim and rec.fim > rec.inicio:
        fps = (result["frames"] - 1) / (rec.fim - rec.inicio)
    print(result)
    print("fps=%.1f audio_gap_p95=%.1fms audio_max=%.1fms"
          % (fps, gap_p95, gaps[-1] if gaps else 0))
    assert result["descoberta"]
    assert result["tamanhos"] == {(360, 800)}, result
    assert fps >= 24, fps                 # alvo 30, folga p/ sandbox
    assert result["faltas"] == 0, result  # audio sem buraco de sequencia
    assert result["underruns"] == 0, result
    assert gap_p95 < 40, gap_p95          # audio nao espera o JPEG inteiro
    assert result["acks"] >= 2, result
    print("HOSTCHECK espelho360 v0.3 descoberta=1 fps=%.1f pulados=%d "
          "audio_faltas=0 underruns=0 gap_p95=%.1fms acks=%d jpeg=360x800 OK"
          % (fps, result["pulados"], gap_p95, result["acks"]))
