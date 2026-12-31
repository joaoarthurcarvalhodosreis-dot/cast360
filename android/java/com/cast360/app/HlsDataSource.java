package com.cast360.app;

import android.media.MediaDataSource;

import java.io.IOException;

// Embrulho Android da HlsFonte p/ o MediaExtractor:
// extractor.setDataSource(new HlsDataSource(fonte)). Os segmentos
// HLS concatenados (TS ou fMP4) viram um arquivo so que cresce
// conforme baixa; readAt bloqueia esperando o proximo pedaco.
public class HlsDataSource extends MediaDataSource {
    private final HlsFonte fonte;

    public HlsDataSource(HlsFonte fonte) {
        this.fonte = fonte;
    }

    @Override
    public int readAt(long position, byte[] buffer, int offset, int size)
            throws IOException {
        return fonte.lerEm(position, buffer, offset, size);
    }

    @Override
    public long getSize() throws IOException {
        return fonte.tamanho();
    }

    @Override
    public void close() throws IOException {
        fonte.fechar();
    }
}
