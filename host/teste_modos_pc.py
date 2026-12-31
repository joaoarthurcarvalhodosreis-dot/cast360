#!/usr/bin/env python3
"""Teste no PC da troca de modo do Cast360 v1.0 (espelhar x video).

Espelha as regras do src/main.cpp: pacote tipo 10 "ESPELHAR"/"VIDEO"
define o modo da sessao e limpa quadro/audio/estado do modo anterior;
tipo 3 e apresentacao ("CELULAR <modelo>") espelhando e titulo no
video; audio sempre entra espelhando e so tocando no video; sem
pacote de modo (app Cast360 v0.1) vale video; geometria cover do
espelhamento deitado (preenche a TV) x contain do video; barra do
espelhamento desenhada por ultimo em toda apresentacao e
reapresentacao periodica de 500 ms mesmo sem quadro novo (regra
conferida tambem no fonte do main.cpp). Nao prova o console.

Uso: python3 host/teste_modos_pc.py
"""
import pathlib


class Sessao:
    """Mesma logica de modo do XEX, sem rede/video de verdade."""

    def __init__(self):
        self.modo = 0            # 0 nao dito, 1 espelhar, 2 video
        self.tela_pedida = -1
        self.peer = ""
        self.titulo = ""
        self.video_ativo = False
        self.tocando = True
        self.volume = 100
        self.img = None
        self.audio = 0

    def guardar_modo(self, pl):
        txt = pl[:31].decode("ascii", "replace")
        novo = 1 if "ESPELHAR" in txt else 2 if "VIDEO" in txt else 0
        if not novo or novo == self.modo:
            if novo:
                self.tela_pedida = novo
            return
        self.modo = novo
        self.img = None
        self.titulo = ""
        self.tocando = True
        self.video_ativo = False
        self.audio = 0
        if novo == 1:
            self.volume = 100
        self.tela_pedida = novo

    def processar(self, tipo, pl):
        if tipo == 10:
            self.guardar_modo(pl)
        elif tipo == 3:
            if self.modo == 1:
                self.peer = pl[:63].decode("utf-8", "replace")
            else:
                self.titulo = pl.decode("utf-8", "replace")
                self.video_ativo = True
        elif tipo == 6:
            if self.modo != 1:
                self.video_ativo = True
            self.img = pl
        elif tipo == 7:
            if self.modo == 1 or self.tocando:
                self.audio += len(pl) - 4


def geometria(img_w, img_h, espelhar, W=1280, H=720):
    sc = W / img_w
    sc_h = H / img_h
    if espelhar:
        if (sc_h > sc) if img_w > img_h else (sc_h < sc):
            sc = sc_h
    elif sc_h < sc:
        sc = sc_h
    return round(img_w * sc), round(img_h * sc)


def main():
    # app antigo de video, sem tipo 10: titulo e video
    s = Sessao()
    s.processar(3, b"filme.mp4")
    assert s.modo == 0 and s.titulo == "filme.mp4" and s.video_ativo

    # espelhar: tipo 10 + apresentacao + quadro + audio sempre
    s = Sessao()
    s.volume = 40
    s.processar(10, b"ESPELHAR")
    assert (s.modo, s.tela_pedida, s.volume) == (1, 1, 100)
    s.processar(3, b"CELULAR realme Note 60x")
    assert s.peer == "CELULAR realme Note 60x" and not s.video_ativo
    s.processar(6, b"jpeg")
    assert not s.video_ativo and s.img == b"jpeg"
    s.tocando = False                     # mesmo "pausado", audio entra
    s.processar(7, b"1234" + b"x" * 2048)
    assert s.audio == 2048

    # troca p/ video no meio: limpa quadro/audio/estado do espelho
    s.processar(10, b"VIDEO")
    assert (s.modo, s.tela_pedida) == (2, 2)
    assert s.img is None and s.audio == 0 and s.tocando
    s.processar(3, b"outro.mp4")
    assert s.titulo == "outro.mp4" and s.video_ativo
    s.tocando = False
    s.processar(7, b"1234" + b"x" * 2048)  # video pausado: descarta
    assert s.audio == 0

    # mesmo modo de novo: so garante a tela, nao limpa a sessao
    s.img = b"quadro"
    s.processar(10, b"VIDEO")
    assert s.img == b"quadro" and s.tela_pedida == 2
    # modo invalido: ignora
    s.processar(10, b"QUALQUER")
    assert s.modo == 2

    # geometria: Fluidez deitado 888x400 cobre a TV; video contem
    assert geometria(888, 400, True) == (1598, 720)    # cover: corta lados
    assert geometria(888, 400, False) == (1280, 577)   # contain: faixa
    assert geometria(400, 888, True) == (324, 720)     # em pe: cabe inteiro
    assert geometria(960, 540, False) == (1280, 720)   # video 16:9 cheio

    # barra garantida: regra presente no fonte do receptor
    main_cpp = (pathlib.Path(__file__).resolve().parent.parent
                / "src" / "main.cpp").read_text()
    assert "hud_periodico" in main_cpp and "t - t_hud >= 500" in main_cpp
    assert "decoded_new || mirror_dirty || hud_periodico" in main_cpp
    # e nada da v0.7 no caminho do espelhamento
    for proibido in ("escala_blend", "usa_bilinear", "TCP_NODELAY",
                     "rcvbuf = 65536", "sessao_ativa"):
        assert proibido not in main_cpp, proibido
    assert "rcvbuf = 262144" in main_cpp
    assert "drenado >= 512 * 1024" in main_cpp
    # v1.1.0: tipo 11 (fonte) guardado e mostrado; menu de 3 itens
    # com atualizacao so pelo menu (nada automatico ao abrir)
    assert "type == 11" in main_cpp and "guardar_fonte" in main_cpp
    assert "PROCURAR ATUALIZACAO" in main_cpp
    assert main_cpp.count("cupd_start_check()") == 2  # menu + tentar de novo
    assert "LINK DIRETO OU PAGINA COM PLAYER" in main_cpp
    print("ok modo espelhar/video, troca limpa, tipo 3 por modo,")
    print("   audio por modo, cover x contain, barra periodica no fonte,")
    print("   sem bilinear/rcvbuf curto/spin da v0.7")
    print("PASSOU: modos do Cast360 v1.1.0 fecham no PC (console nao testado)")


if __name__ == "__main__":
    main()
