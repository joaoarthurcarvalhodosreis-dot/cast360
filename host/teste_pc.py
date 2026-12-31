#!/usr/bin/env python3
"""Teste no PC do modo VIDEO do Cast360 v1.0, sem console/celular.

Sobe um receptor simulado em loopback TCP que espelha as regras do
src/main.cpp (descoberta UDP, pacotes 'C3', montagem de JPEG em
pedacos, sequencia de audio, titulo/estado, ACK e comandos) e um
emissor simulado no papel do app Android. Confere os bytes exatos do
protocolo, a remontagem do quadro, o descarte de quadro velho, o
audio descartado em pausa, a geometria contain e o formato do tempo
do HUD. A descoberta UDP e conferida pela logica de resposta (o
sendto UDP e bloqueado neste ambiente; o caminho de socket e o mesmo
do Espelho360, ja provado no console). Nao prova nada no console:
prova que o protocolo fecha.

Uso: python3 host/teste_pc.py
"""
import socket
import unicodedata
import struct
import threading

UDP_PORT, TCP_PORT = 47920, 47921
HOST = "127.0.0.1"


def pacote(tipo, payload):
    return b"C3" + bytes([tipo]) + struct.pack(">I", len(payload)) + payload


def ler_pacote(conn):
    cab = b""
    while len(cab) < 7:
        pedaco = conn.recv(7 - len(cab))
        if not pedaco:
            raise ConnectionError("conexao fechou no cabecalho")
        cab += pedaco
    assert cab[:2] == b"C3", cab
    tipo, tam = cab[2], struct.unpack(">I", cab[3:7])[0]
    payload = b""
    while len(payload) < tam:
        pedaco = conn.recv(tam - len(payload))
        if not pedaco:
            raise ConnectionError("conexao fechou no payload")
        payload += pedaco
    return tipo, payload


# ---- regras espelhadas do main.cpp ----
def sanitizar_titulo(payload):
    # espelho do C++: acento UTF-8 vira letra sem acento, resto 1 espaco
    txt = unicodedata.normalize("NFKD", payload.decode("utf-8", "replace"))
    txt = "".join(c if 32 <= ord(c) < 127 else " "
                  for c in txt if not unicodedata.combining(c))
    return " ".join(txt.split())[:127].rstrip(" ")


def parse_seg(txt):
    txt = txt.lstrip(" ")
    digitos = ""
    for c in txt:
        if c.isdigit():
            digitos += c
        else:
            break
    if not digitos:
        return -1
    v = int(digitos)
    resto = txt[len(digitos):]
    if resto[:1] in (".", ",") and len(resto) > 1 and resto[1] >= "5":
        v += 1
    return v


def parse_estado(payload):
    txt = payload[:127].decode("ascii", "replace")
    pos = dur = None
    tocando = None
    if "POS " in txt:
        pos = parse_seg(txt.split("POS ", 1)[1])
    if "DUR " in txt:
        dur = parse_seg(txt.split("DUR ", 1)[1])
    if "PAUSADO" in txt:
        tocando = False
    elif "TOCANDO" in txt:
        tocando = True
    return pos, dur, tocando


def contain(iw, ih, w=1280, h=720):
    sc = min(w / iw, h / ih)
    dw, dh = round(iw * sc), round(ih * sc)
    return dw, dh, (w - dw) // 2, (h - dh) // 2


def fmt_tempo(seg):
    if seg < 0:
        return "--:--"
    if seg >= 3600:
        return f"{seg // 3600}:{(seg // 60) % 60:02d}:{seg % 60:02d}"
    return f"{seg // 60}:{seg % 60:02d}"


class Receptor:
    """Mesma logica de recepcao do XEX, sem video/audio de verdade."""

    def __init__(self):
        self.titulo = ""
        self.pos = self.dur = 0
        self.tocando = True
        self.frame_seq = None
        self.frame_buf = bytearray()
        self.frame_total = 0
        self.pendente = None
        self.pulados = 0
        self.audio_bytes = 0
        self.audio_faltas = 0
        self.audio_seq_esperado = None
        self.quadros = []

    def processar(self, tipo, pl):
        if tipo == 3:
            self.titulo = sanitizar_titulo(pl)
        elif tipo == 9:
            pos, dur, tocando = parse_estado(pl)
            if pos is not None and pos >= 0:
                self.pos = pos
            if dur is not None and dur >= 0:
                self.dur = dur
            if tocando is not None:
                self.tocando = tocando
        elif tipo == 6:
            seq, off, total = struct.unpack(">III", pl[:12])
            dados = pl[12:]
            if self.frame_seq != seq:
                if self.pendente is not None:
                    self.pulados += 1
                self.pendente = None
                self.frame_seq = seq
                self.frame_total = total
                self.frame_buf = bytearray()
            if off == len(self.frame_buf) and off + len(dados) <= total:
                self.frame_buf += dados
                if len(self.frame_buf) == total:
                    self.pendente = bytes(self.frame_buf)
                    self.quadros.append(self.pendente)
        elif tipo == 7:
            seq = struct.unpack(">I", pl[:4])[0]
            if (self.audio_seq_esperado is not None
                    and seq != self.audio_seq_esperado):
                falta = seq - self.audio_seq_esperado
                if 0 < falta < 10000:
                    self.audio_faltas += falta
            self.audio_seq_esperado = seq + 1
            if self.tocando:  # pausado: descarta, igual ao XEX
                self.audio_bytes += len(pl) - 4


def main():
    # bytes dourados do enquadramento
    assert pacote(8, b"PAUSE") == b"C3\x08\x00\x00\x00\x05PAUSE"
    assert pacote(8, b"SEEK+10") == b"C3\x08\x00\x00\x00\x07SEEK+10"
    assert pacote(3, b"oi") == b"C3\x03\x00\x00\x00\x02oi"
    print("ok enquadramento C3 (tipo 8 PAUSE/SEEK+10, tipo 3)")

    # geometria contain + tempo do HUD
    assert contain(1920, 1080) == (1280, 720, 0, 0)
    assert contain(1280, 544) == (1280, 544, 0, 88)     # 21:9: faixa em cima/baixo
    assert contain(640, 480) == (960, 720, 160, 0)       # 4:3: faixa nas laterais
    assert contain(720, 1280) == (405, 720, 437, 0)      # retrato cabe inteiro
    assert [fmt_tempo(s) for s in (0, 83, 600, 3725, -1)] == \
        ["0:00", "1:23", "10:00", "1:02:05", "--:--"]
    print("ok contain (16:9, 21:9, 4:3, retrato) e fmt_tempo")

    # parse de estado/titulo igual ao C++
    assert parse_estado(b"POS 83.5 DUR 600 ESTADO TOCANDO") == (84, 600, True)
    assert parse_estado(b"POS 10 DUR 0 ESTADO PAUSADO") == (10, 0, False)
    assert sanitizar_titulo("Vídeo ação".encode("utf-8")) == "Video acao"
    print("ok parse POS/DUR/ESTADO e titulo sem acento p/ a fonte")

    rec = Receptor()
    erros = []

    def responder_descoberta(dados):
        # espelho do main.cpp: responde a procura e anuncia o mesmo texto
        if b"CAST360-PROCURA" in dados:
            return b"CAST360|Xbox 360|47921"
        return None

    def receptor_tcp():
        try:
            with socket.socket() as srv:
                srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                srv.bind((HOST, TCP_PORT))
                srv.listen(1)
                srv.settimeout(5)
                conn, _ = srv.accept()
                with conn:
                    conn.settimeout(5)
                    # le ate o marcador de fim (titulo vazio nao; usa STOP eco)
                    while True:
                        tipo, pl = ler_pacote(conn)
                        if tipo == 99:  # so no teste: encerra a leitura
                            break
                        rec.processar(tipo, pl)
                    ack = (f"OK quadros={len(rec.quadros)} pulados={rec.pulados} "
                           f"audio_ms=140 faltas={rec.audio_faltas} "
                           f"decode_ms=9 escala_ms=4").encode()
                    conn.sendall(pacote(5, ack))
                    for cmd in (b"PAUSE", b"PLAY", b"SEEK+10", b"SEEK-10", b"STOP"):
                        conn.sendall(pacote(8, cmd))
        except Exception as e:  # noqa: BLE001
            erros.append(e)

    t_tcp = threading.Thread(target=receptor_tcp, daemon=True)
    t_tcp.start()

    # descoberta, como o app (logica; sendto UDP bloqueado aqui)
    assert responder_descoberta(b"CAST360-PROCURA") == b"CAST360|Xbox 360|47921"
    assert responder_descoberta(b"outra coisa") is None
    print("ok descoberta UDP 47920 -> CAST360|Xbox 360|47921 (logica)")

    # sessao, como o app: titulo, estado, JPEG em pedacos com audio no meio
    jpeg1 = bytes(range(256)) * 80          # 20480 bytes "JPEG"
    jpeg2 = b"\xff\xd8" + b"x" * 5000
    with socket.create_connection((HOST, TCP_PORT), timeout=5) as c:
        c.sendall(pacote(10, b"VIDEO"))
        c.sendall(pacote(3, "Vídeo de teste".encode("utf-8")))
        c.sendall(pacote(9, b"POS 83.5 DUR 600 ESTADO TOCANDO"))
        audio_seq = 0

        def audio(n=2048):
            nonlocal audio_seq
            c.sendall(pacote(7, struct.pack(">I", audio_seq) + b"\x00\x01" * (n // 2)))
            audio_seq += 1

        def quadro(seq, jpeg, pedaco=8192):
            for off in range(0, len(jpeg), pedaco):
                dados = jpeg[off:off + pedaco]
                c.sendall(pacote(6, struct.pack(">III", seq, off, len(jpeg)) + dados))
                audio()  # audio intercalado entre pedacos, como o app

        quadro(1, jpeg1)
        quadro(2, jpeg2)   # quadro 1 ainda pendente: vira "pulado"
        audio_seq += 2     # buraco de 2 pacotes de audio
        audio()
        c.sendall(pacote(9, b"POS 90 DUR 600 ESTADO PAUSADO"))
        audio()            # pausado: receptor descarta
        c.sendall(pacote(99, b""))
        tipo, ack = ler_pacote(c)
        assert tipo == 5 and ack.startswith(b"OK quadros=2 pulados=1"), ack
        assert b"faltas=2" in ack, ack
        cmds = []
        for _ in range(5):
            tipo, pl = ler_pacote(c)
            assert tipo == 8
            cmds.append(pl)
        assert cmds == [b"PAUSE", b"PLAY", b"SEEK+10", b"SEEK-10", b"STOP"], cmds

    t_tcp.join(5)
    assert not erros, erros
    assert rec.titulo == "Video de teste", rec.titulo
    assert (rec.pos, rec.dur, rec.tocando) == (90, 600, False)
    assert rec.quadros == [jpeg1, jpeg2]          # remontagem exata
    assert rec.pulados == 1 and rec.audio_faltas == 2
    # audio aceito: 3 (quadro1) + 1 (quadro2) + 1 (apos buraco); o da pausa fora
    assert rec.audio_bytes == 5 * 2048, rec.audio_bytes
    print("ok sessao TCP 47921: titulo/estado, JPEG remontado, quadro velho")
    print("   pulado, faltas de audio contadas, audio em pausa descartado,")
    print("   ACK tipo 5 e comandos tipo 8 PAUSE/PLAY/SEEK+10/SEEK-10/STOP")
    print("PASSOU: modo video do Cast360 v1.0 fecha no PC (console nao testado)")


if __name__ == "__main__":
    main()
