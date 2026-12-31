package com.victor.galeriav.sites;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Registro persistente do que já foi baixado, para nunca duplicar.
 *
 * <p>Portado do GaleriaV (download/DownloadRegistry). Arquivo
 * próprio do app ({@code files/downloads/registry.tsv}),
 * uma linha por chave: {@code epochMillis \t destino \t chave}, onde a
 * chave é a URL normalizada ({@link BestQuality#normalize}). A fila
 * grava duas chaves por imagem salva — a URL pedida e a URL realmente
 * baixada (que pode ser a versão {@code originals} da miniatura) — de
 * modo que pedir depois qualquer uma das duas conta como já baixada,
 * mas uma miniatura salva pela URL original <em>não</em> bloqueia um
 * pedido futuro direto pelo original em alta qualidade.
 *
 * <p>Escrita em acréscimo (append) a cada imagem concluída: se o
 * processo morrer no meio do lote, o já baixado continua registrado e
 * a retomada pula esses itens. Compactação oportunista na leitura
 * quando o arquivo acumula linhas repetidas demais.
 *
 * <p>Todos os métodos são sincronizados; a leitura inicial é preguiçosa
 * e acontece na primeira consulta (normalmente na thread da fila).
 */
public final class DownloadRegistry {

    private static final String TAG = "GaleriaV/Download";

    /** Compacta na leitura se houver mais que o dobro de linhas úteis. */
    private static final int COMPACT_SLACK = 500;

    private final File file;
    private final Map<String, String[]> entries = new LinkedHashMap<>();
    private boolean loaded;

    public DownloadRegistry(Context context) {
        Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        File dir = new File(app.getFilesDir(), "downloads");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        this.file = new File(dir, "registry.tsv");
    }

    /** Arquivo do registro (para diagnóstico; não editar por fora). */
    public File file() {
        return file;
    }

    /** Verdadeiro se esta chave (URL já normalizada) já foi baixada. */
    public synchronized boolean contains(String normalizedKey) {
        if (normalizedKey == null || normalizedKey.isEmpty()) {
            return false;
        }
        ensureLoaded();
        return entries.containsKey(normalizedKey);
    }

    /**
     * Registra as chaves de uma imagem salva, com destino e data.
     * Chaves repetidas são ignoradas; falha de escrita não derruba o
     * download (a imagem já está salva; no pior caso, um pedido futuro
     * baixa de novo e o nome ganha sufixo numérico).
     */
    public synchronized void record(List<String> normalizedKeys, String destination) {
        if (normalizedKeys == null || normalizedKeys.isEmpty()) {
            return;
        }
        ensureLoaded();
        long now = System.currentTimeMillis();
        String dest = clean(destination);
        List<String> fresh = new ArrayList<>();
        for (String key : normalizedKeys) {
            String k = clean(key);
            if (!k.isEmpty() && !entries.containsKey(k)) {
                entries.put(k, new String[]{String.valueOf(now), dest});
                fresh.add(k);
            }
        }
        if (fresh.isEmpty()) {
            return;
        }
        BufferedWriter writer = null;
        try {
            writer = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(file, true), StandardCharsets.UTF_8));
            for (String k : fresh) {
                writer.write(now + "\t" + dest + "\t" + k);
                writer.newLine();
            }
            writer.flush();
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível gravar no registro de downloads", e);
        } finally {
            closeQuietly(writer);
        }
    }

    /** Quantas chaves estão registradas (diagnóstico). */
    public synchronized int size() {
        ensureLoaded();
        return entries.size();
    }

    /** Apaga o registro inteiro (próximos pedidos baixam de novo). */
    public synchronized void clear() {
        ensureLoaded();
        entries.clear();
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    // --- Leitura / compactação ----------------------------------------------

    private void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        if (!file.isFile()) {
            return;
        }
        int lines = 0;
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(file), StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                lines++;
                // epoch \t destino \t chave (chave pode conter tab? não:
                // URL normalizada não tem espaços; split limitado a 3).
                String[] parts = line.split("\t", 3);
                if (parts.length == 3 && !parts[2].isEmpty()) {
                    entries.put(parts[2], new String[]{parts[0], parts[1]});
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível ler o registro de downloads", e);
        } finally {
            closeQuietly(reader);
        }
        if (lines > entries.size() * 2 + COMPACT_SLACK) {
            compact();
        }
    }

    /** Reescreve o arquivo só com as chaves vivas (tmp + rename). */
    private void compact() {
        File tmp = new File(file.getParentFile(), "registry.tsv.tmp");
        BufferedWriter writer = null;
        try {
            writer = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(tmp, false), StandardCharsets.UTF_8));
            for (Map.Entry<String, String[]> e : entries.entrySet()) {
                writer.write(e.getValue()[0] + "\t" + e.getValue()[1]
                        + "\t" + e.getKey());
                writer.newLine();
            }
            writer.flush();
            closeQuietly(writer);
            writer = null;
            if (!tmp.renameTo(file)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível compactar o registro", e);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        } finally {
            closeQuietly(writer);
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ')
                .replace('\r', ' ').trim();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // Fechamento de arquivo do registro: nada a fazer.
            }
        }
    }
}
