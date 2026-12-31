package com.victor.galeriav.sites;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.CookieManager;


import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Motor de download dos Sites: fila sequencial fora da thread
 * principal, sempre na melhor qualidade disponível, sem duplicar e
 * com retomada após fechar o app. Portado do GaleriaV
 * (download/DownloadQueue); a única troca é o post para a thread
 * principal, que aqui usa um Handler próprio em vez do AppExecutors.
 *
 * <p>Adaptado do DrawingV ({@code sites/SitesScreen.download} +
 * {@code openFollowing}, {@code core/DeviceFolders.writeStream},
 * {@code core/ImageActions.exportToGalleryFolder}): redirect seguido à
 * mão com cookie da sessão só para o mesmo host (nunca em downgrade
 * https-&gt;http), User-Agent de navegador, teto de 80&nbsp;MB por
 * arquivo, validação por decode e gravação via SAF ou MediaStore com
 * {@code IS_PENDING}. O que o GaleriaV acrescenta: fila como serviço
 * reutilizável (não um diálogo), registro persistente anti-duplicação
 * ({@link DownloadRegistry}), fila pendente persistida com retomada
 * automática, nome derivado da URL sem sobrescrever e progresso por
 * {@link Listener} na thread principal.
 *
 * <h3>Contrato</h3>
 * <ul>
 *   <li>{@link #enqueue} aceita vários lotes; eles rodam um após o
 *       outro, itens em sequência (uma conexão por vez).</li>
 *   <li>{@code treeUri != null}: salva na pasta SAF escolhida (memória
 *       interna ou cartão SD). {@code treeUri == null}: salva em
 *       {@code Pictures/GaleriaV} via MediaStore — se
 *       {@code folderLabel} vier preenchido (e não for "GaleriaV"),
 *       vira subpasta {@code Pictures/GaleriaV/<folderLabel>}.</li>
 *   <li>Progresso: {@code onProgress(done, total, current)} na thread
 *       principal, {@code done} = itens já processados do lote e
 *       {@code current} = nome do arquivo em andamento.
 *       {@code onFinish(ok, failed, skipped)} ao fim do lote;
 *       {@code skipped} = já baixadas antes (registro) + duplicadas no
 *       lote + não tentadas por cancelamento.</li>
 *   <li>Melhor qualidade: tenta {@link BestQuality#candidates} em
 *       ordem (originals/s0/orig... e por fim a URL original); erro
 *       HTTP ou corpo inválido na versão grande cai para a próxima.</li>
 *   <li>Retomada: itens pendentes ficam em
 *       {@code files/downloads/pending.tsv}; na primeira chamada a
 *       {@link #get} de um processo novo, o que ficou pendente volta
 *       para a fila sozinho (sem Listener) e o registro faz pular o
 *       que já tinha sido baixado. Re-enfileirar manualmente também é
 *       seguro pelo mesmo motivo.</li>
 * </ul>
 *
 * <p>Pré-requisito fora desta classe: permissão {@code INTERNET} no
 * manifesto (e, só para Android &lt; 10 sem SAF,
 * {@code WRITE_EXTERNAL_STORAGE}).
 */
public final class DownloadQueue {

    private static final String TAG = "GaleriaV/Download";

    /** {@code true} a partir do lote 2: a fila baixa de verdade. */
    public static final boolean DISPONIVEL = true;

    /** Teto de itens por lote (o coletor de sites já limita bem abaixo). */
    public static final int MAX_PER_JOB = 5000;

    /** Teto por arquivo, como no DrawingV. */
    private static final long MAX_BYTES = 80L * 1024 * 1024;

    /** Abaixo disso é pixel de rastreio/ícone, não imagem (DrawingV). */
    private static final long MIN_BYTES = 2048;

    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final int MAX_REDIRECTS = 6;

    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
                    + "Chrome/120 Mobile Safari/537.36";

    private static final int RESULT_OK = 0;
    private static final int RESULT_FAILED = 1;
    private static final int RESULT_SKIPPED = 2;

    /** Progresso e fim de um lote; sempre na thread principal. */
    public interface Listener {
        /** {@code done} itens processados de {@code total}; {@code current} em andamento. */
        void onProgress(int done, int total, String current);

        /** Fim do lote: baixadas, falhadas e puladas (já tinha/duplicada/cancelada). */
        void onFinish(int ok, int failed, int skipped);
    }

    private static volatile DownloadQueue instance;

    private final Context appContext;
    private final DownloadRegistry registry;
    private final File pendingFile;
    private final ExecutorService worker;

    private final Object lock = new Object();
    private final Deque<Job> queue = new ArrayDeque<>();
    private Job currentJob;
    private boolean workerRunning;

    /** Conexão em andamento, para o cancelamento interromper a leitura. */
    private volatile HttpURLConnection currentConnection;

    private DownloadQueue(Context context) {
        Context app = context.getApplicationContext();
        this.appContext = app != null ? app : context;
        this.registry = new DownloadRegistry(appContext);
        File dir = new File(appContext.getFilesDir(), "downloads");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        this.pendingFile = new File(dir, "pending.tsv");
        this.worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "galeriav-download");
                t.setDaemon(true);
                return t;
            }
        });
        // Retomada: o que ficou pendente de um processo anterior volta
        // para a fila (sem Listener); o registro pula o já baixado.
        loadPending();
    }

    /** Instância única do processo; a primeira chamada retoma pendentes. */
    public static DownloadQueue get(Context context) {
        DownloadQueue local = instance;
        if (local == null) {
            synchronized (DownloadQueue.class) {
                local = instance;
                if (local == null) {
                    local = new DownloadQueue(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    // --- API pública ----------------------------------------------------------

    /**
     * Enfileira um lote de URLs de imagem. Pode ser chamado de qualquer
     * thread; o download roda em sequência fora da thread principal e o
     * {@code listener} (pode ser {@code null}) é chamado na principal.
     *
     * @param urls        URLs http(s); nulas/vazias são ignoradas,
     *                    inválidas contam como falha
     * @param treeUri     pasta SAF de destino, ou {@code null} para
     *                    {@code Pictures/GaleriaV} via MediaStore
     * @param folderLabel nome da pasta de destino (subpasta em
     *                    {@code Pictures/GaleriaV} quando sem SAF;
     *                    apenas rótulo quando com SAF)
     */
    public void enqueue(List<String> urls, Uri treeUri, String folderLabel,
                        Listener listener) {
        List<String> clean = new ArrayList<>();
        if (urls != null) {
            for (String u : urls) {
                if (u == null) {
                    continue;
                }
                String t = u.trim();
                if (!t.isEmpty()) {
                    clean.add(t);
                }
                if (clean.size() >= MAX_PER_JOB) {
                    break;
                }
            }
        }
        if (clean.isEmpty()) {
            postFinish(listener, 0, 0, 0);
            return;
        }
        if (treeUri != null) {
            // Permissão persistida: a retomada após reiniciar o aparelho
            // continua enxergando a pasta escolhida (se o seletor deu
            // permissão persistível; se não deu, segue sem).
            try {
                appContext.getContentResolver().takePersistableUriPermission(
                        treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {
                // Sem permissão persistível: vale a da sessão atual.
            }
        }
        Job job = new Job(clean, treeUri, folderLabel, listener);
        synchronized (lock) {
            queue.addLast(job);
        }
        persistPending();
        ensureWorker();
    }

    /** Verdadeiro se há lote rodando ou aguardando. */
    public boolean isBusy() {
        synchronized (lock) {
            return workerRunning || currentJob != null || !queue.isEmpty();
        }
    }

    /** Itens ainda não processados (lote atual + aguardando). */
    public int pendingCount() {
        synchronized (lock) {
            int total = 0;
            if (currentJob != null && !currentJob.finished && !currentJob.cancelled) {
                total += Math.max(0, currentJob.urls.size() - currentJob.nextIndex);
            }
            for (Job job : queue) {
                total += job.urls.size();
            }
            return total;
        }
    }

    /**
     * Cancela o lote atual e descarta os aguardando. O parcial em
     * andamento é apagado, nada pela metade fica no destino e a fila
     * persistida é limpa (cancelado não retoma). Listeners recebem
     * {@code onFinish} com os não tentados contados como pulados.
     */
    public void cancel() {
        List<Job> dropped = new ArrayList<>();
        synchronized (lock) {
            if (currentJob != null) {
                currentJob.cancelled = true;
            }
            Job job;
            while ((job = queue.pollFirst()) != null) {
                job.cancelled = true;
                dropped.add(job);
            }
        }
        HttpURLConnection conn = currentConnection;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
                // Desconectar é só para destravar a leitura.
            }
        }
        persistPending();
        for (Job job : dropped) {
            postFinish(job.listener, 0, 0, job.urls.size());
        }
    }

    /** Verdadeiro se esta URL (ou a versão em alta qualidade dela) já foi baixada. */
    public boolean isDownloaded(String url) {
        if (url == null) {
            return false;
        }
        return registry.contains(BestQuality.normalize(url))
                || registry.contains(BestQuality.normalize(BestQuality.upgrade(url)));
    }

    /** Registro anti-duplicação (diagnóstico/limpeza pelas configurações). */
    public DownloadRegistry registry() {
        return registry;
    }

    // --- Fila / trabalhador ---------------------------------------------------

    private static final class Job {
        final List<String> urls;
        final Uri treeUri;
        final String folderLabel;
        final Listener listener;
        volatile boolean cancelled;
        volatile boolean finished;
        volatile int nextIndex;
        /** Chaves já resolvidas neste lote (dedupe interno). */
        final Set<String> seenKeys = new HashSet<>();
        /** Nomes já existentes no destino (minúsculas), semeado 1x. */
        final Set<String> usedNames = new HashSet<>();
        boolean namesSeeded;

        Job(List<String> urls, Uri treeUri, String folderLabel, Listener listener) {
            this.urls = urls;
            this.treeUri = treeUri;
            this.folderLabel = folderLabel;
            this.listener = listener;
        }
    }

    private void ensureWorker() {
        synchronized (lock) {
            if (workerRunning) {
                return;
            }
            workerRunning = true;
        }
        worker.execute(new Runnable() {
            @Override
            public void run() {
                drainQueue();
            }
        });
    }

    private void drainQueue() {
        while (true) {
            Job job;
            synchronized (lock) {
                job = queue.pollFirst();
                if (job == null) {
                    currentJob = null;
                    workerRunning = false;
                    return;
                }
                currentJob = job;
            }
            try {
                processJob(job);
            } catch (Throwable e) {
                // Falha inesperada de um lote nunca derruba a fila.
                Log.w(TAG, "Falha inesperada em lote de download", e);
                job.finished = true;
            }
            synchronized (lock) {
                if (currentJob == job) {
                    currentJob = null;
                }
            }
            persistPending();
        }
    }

    private void processJob(Job job) {
        int total = job.urls.size();
        int ok = 0;
        int failed = 0;
        int skipped = 0;
        int processed = 0;
        for (int i = 0; i < total; i++) {
            if (job.cancelled) {
                break;
            }
            job.nextIndex = i;
            String url = job.urls.get(i);
            postProgress(job.listener, processed, total, displayName(url));
            int result;
            try {
                result = processItem(job, url);
            } catch (Exception e) {
                Log.w(TAG, "Falha ao baixar " + url, e);
                result = RESULT_FAILED;
            }
            if (result == RESULT_OK) {
                ok++;
            } else if (result == RESULT_SKIPPED) {
                skipped++;
            } else {
                failed++;
            }
            processed++;
            job.nextIndex = i + 1;
            if (processed % 10 == 0) {
                // Não perde o andamento se o processo morrer no lote;
                // o registro cobre os itens entre uma gravação e outra.
                persistPending();
            }
        }
        if (job.cancelled && processed < total) {
            skipped += total - processed;
        }
        job.finished = true;
        postProgress(job.listener, total, total, "");
        postFinish(job.listener, ok, failed, skipped);
    }

    private int processItem(Job job, String url) {
        if (!isHttpUrl(url)) {
            return RESULT_FAILED;
        }
        String keyRequested = BestQuality.normalize(url);
        String keyUpgraded = BestQuality.normalize(BestQuality.upgrade(url));
        if (job.seenKeys.contains(keyRequested) || job.seenKeys.contains(keyUpgraded)
                || registry.contains(keyRequested) || registry.contains(keyUpgraded)) {
            job.seenKeys.add(keyRequested);
            return RESULT_SKIPPED;
        }
        for (String attempt : BestQuality.candidates(url)) {
            if (job.cancelled) {
                return RESULT_SKIPPED;
            }
            Downloaded downloaded = tryDownload(job, attempt);
            if (downloaded == null) {
                continue; // versão grande falhou: tenta a próxima/original
            }
            try {
                String destination = saveToDestination(job, downloaded, url);
                if (destination == null) {
                    // Baixou mas não salvou (permissão/disco): tentar a
                    // URL menor não resolve o destino.
                    return RESULT_FAILED;
                }
                List<String> keys = new ArrayList<>(2);
                keys.add(keyRequested);
                keys.add(BestQuality.normalize(attempt));
                registry.record(keys, destination);
                job.seenKeys.add(keyRequested);
                job.seenKeys.add(keyUpgraded);
                return RESULT_OK;
            } finally {
                //noinspection ResultOfMethodCallIgnored
                downloaded.tempFile.delete();
            }
        }
        return job.cancelled ? RESULT_SKIPPED : RESULT_FAILED;
    }

    // --- Download de um item --------------------------------------------------

    private static final class Downloaded {
        final File tempFile;
        final String mime;

        Downloaded(File tempFile, String mime) {
            this.tempFile = tempFile;
            this.mime = mime;
        }
    }

    /**
     * Baixa uma tentativa para arquivo temporário e valida. Devolve
     * {@code null} em qualquer falha (HTTP, tipo, tamanho, corpo que
     * não é imagem), para o chamador cair para a próxima tentativa.
     */
    private Downloaded tryDownload(Job job, String url) {
        HttpURLConnection conn = null;
        File temp = null;
        try {
            conn = openFollowing(url);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return null;
            }
            String contentType = baseMime(conn.getContentType());
            if (contentType != null && !contentType.startsWith("image/")
                    && !contentType.contains("octet-stream")) {
                return null;
            }
            if (conn.getContentLengthLong() > MAX_BYTES) {
                return null;
            }
            File dir = new File(appContext.getCacheDir(), "downloads");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            temp = new File(dir, "dl-" + System.nanoTime() + ".part");
            long total = 0;
            InputStream in = conn.getInputStream();
            try {
                OutputStream out = new FileOutputStream(temp);
                try {
                    byte[] buffer = new byte[32768];
                    int n;
                    while ((n = in.read(buffer)) > 0) {
                        if (job.cancelled) {
                            return null;
                        }
                        total += n;
                        if (total > MAX_BYTES) {
                            return null;
                        }
                        out.write(buffer, 0, n);
                    }
                    out.flush();
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            if (job.cancelled || total < MIN_BYTES) {
                return null;
            }
            String sniffed = sniffMime(temp);
            if (sniffed == null && !decodesAsImage(temp)) {
                // HTML de erro com 200, SVG, corpo truncado etc.
                return null;
            }
            String mime = sniffed != null ? sniffed
                    : contentType != null && contentType.startsWith("image/")
                            ? contentType
                            : mimeFromUrl(url);
            Downloaded result = new Downloaded(temp, mime);
            temp = null; // posse passa para o chamador
            return result;
        } catch (Exception e) {
            if (!job.cancelled) {
                Log.w(TAG, "Tentativa falhou: " + url, e);
            }
            return null;
        } finally {
            if (temp != null) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
            if (conn != null) {
                conn.disconnect();
            }
            if (currentConnection == conn) {
                currentConnection = null;
            }
        }
    }

    /**
     * Abre a URL seguindo redirect à mão (DrawingV): cookie da sessão
     * do navegador interno só vai para o mesmo host da URL original e
     * nunca em downgrade https-&gt;http; outro host vai sem cookie.
     */
    private HttpURLConnection openFollowing(String start) throws Exception {
        String current = start;
        String originalHost = hostOf(start);
        boolean originalHttps = start.startsWith("https://");
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(current).openConnection();
            currentConnection = conn;
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            boolean sameHost = originalHost.equalsIgnoreCase(hostOf(current));
            boolean downgrade = originalHttps && current.startsWith("http://");
            if (sameHost && !downgrade) {
                try {
                    String cookie = CookieManager.getInstance().getCookie(current);
                    if (cookie != null && !cookie.isEmpty()) {
                        conn.setRequestProperty("Cookie", cookie);
                    }
                } catch (Throwable ignored) {
                    // Sem WebView inicializado não há cookie; segue sem.
                }
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IllegalStateException("redirect sem destino");
                }
                current = new URL(new URL(current), location).toString();
                if (!isHttpUrl(current)) {
                    throw new IllegalStateException("redirect para esquema estranho");
                }
                continue;
            }
            return conn;
        }
        throw new IllegalStateException("redirects demais");
    }

    // --- Gravação no destino --------------------------------------------------

    /**
     * Copia o temporário validado para o destino do lote. Devolve a
     * descrição do destino (para o registro) ou {@code null} se não
     * salvou; parcial de gravação interrompida é removido.
     */
    private String saveToDestination(Job job, Downloaded downloaded, String sourceUrl) {
        seedUsedNames(job);
        String base = baseNameFromUrl(sourceUrl);
        String ext = extForMime(downloaded.mime);
        String name = uniqueName(base, ext, job.usedNames);
        try {
            String destination;
            if (job.treeUri != null) {
                destination = saveToSaf(job, downloaded, name);
            } else if (Build.VERSION.SDK_INT >= 29) {
                destination = saveToMediaStore(job, downloaded, name);
            } else {
                destination = saveToLegacyFile(job, downloaded, name);
            }
            if (destination != null) {
                job.usedNames.add(name.toLowerCase(Locale.ROOT));
            }
            return destination;
        } catch (Exception e) {
            Log.w(TAG, "Não foi possível salvar " + name, e);
            return null;
        }
    }

    /** Pasta SAF (memória interna ou cartão SD) via DocumentsContract. */
    private String saveToSaf(Job job, Downloaded downloaded, String name)
            throws Exception {
        ContentResolver resolver = appContext.getContentResolver();
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(job.treeUri,
                DocumentsContract.getTreeDocumentId(job.treeUri));
        Uri doc = DocumentsContract.createDocument(
                resolver, parent, downloaded.mime, name);
        if (doc == null) {
            return null;
        }
        try {
            OutputStream out = resolver.openOutputStream(doc, "w");
            if (out == null) {
                throw new IllegalStateException("sem fluxo de escrita SAF");
            }
            try {
                copyFile(job, downloaded.tempFile, out);
            } finally {
                out.close();
            }
        } catch (Exception e) {
            try {
                DocumentsContract.deleteDocument(resolver, doc);
            } catch (Exception ignored) {
                // Parcial que não deu para apagar: provedor decide.
            }
            throw e;
        }
        String actual = queryDisplayName(doc,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME);
        return job.treeUri + "/" + (actual != null ? actual : name);
    }

    /** Pictures/GaleriaV[/rótulo] via MediaStore (Android 10+). */
    private String saveToMediaStore(Job job, Downloaded downloaded, String name)
            throws Exception {
        String relativePath = relativePath(job);
        ContentResolver resolver = appContext.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, downloaded.mime);
        values.put(MediaStore.Images.Media.RELATIVE_PATH, relativePath);
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = resolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            return null;
        }
        try {
            OutputStream out = resolver.openOutputStream(uri);
            if (out == null) {
                throw new IllegalStateException("sem fluxo de escrita MediaStore");
            }
            try {
                copyFile(job, downloaded.tempFile, out);
            } finally {
                out.close();
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
        } catch (Exception e) {
            try {
                resolver.delete(uri, null, null);
            } catch (Exception ignored) {
                // Linha pendente órfã some na próxima varredura do sistema.
            }
            throw e;
        }
        String actual = queryDisplayName(uri, MediaStore.MediaColumns.DISPLAY_NAME);
        return relativePath + "/" + (actual != null ? actual : name);
    }

    /** Android &lt; 10 sem SAF: arquivo em Pictures + varredura. */
    private String saveToLegacyFile(Job job, Downloaded downloaded, String name)
            throws Exception {
        File pictures = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES);
        File dir = new File(pictures, relativePath(job).substring("Pictures/".length()));
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return null;
        }
        File target = new File(dir, name);
        try {
            OutputStream out = new FileOutputStream(target);
            try {
                copyFile(job, downloaded.tempFile, out);
            } finally {
                out.close();
            }
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            throw e;
        }
        // A galeria (MediaStore) precisa enxergar o arquivo novo.
        MediaScannerConnection.scanFile(appContext,
                new String[]{target.getAbsolutePath()},
                new String[]{downloaded.mime}, null);
        return target.getAbsolutePath();
    }

    private void copyFile(Job job, File source, OutputStream out) throws Exception {
        InputStream in = new FileInputStream(source);
        try {
            byte[] buffer = new byte[32768];
            int n;
            while ((n = in.read(buffer)) > 0) {
                if (job.cancelled) {
                    throw new IllegalStateException("download cancelado");
                }
                out.write(buffer, 0, n);
            }
            out.flush();
        } finally {
            in.close();
        }
    }

    /** Pictures/GaleriaV, com o rótulo como subpasta quando informado. */
    private String relativePath(Job job) {
        String label = job.folderLabel == null ? "" : job.folderLabel.trim();
        if (!label.isEmpty() && !"GaleriaV".equalsIgnoreCase(label)) {
            String segment = sanitizeSegment(label);
            if (!segment.isEmpty() && !"GaleriaV".equalsIgnoreCase(segment)) {
                return "Pictures/GaleriaV/" + segment;
            }
        }
        return "Pictures/GaleriaV";
    }

    // --- Nomes sem sobrescrever ----------------------------------------------

    /** Lê os nomes já existentes no destino, uma vez por lote. */
    private void seedUsedNames(Job job) {
        if (job.namesSeeded) {
            return;
        }
        job.namesSeeded = true;
        try {
            if (job.treeUri != null) {
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                        job.treeUri, DocumentsContract.getTreeDocumentId(job.treeUri));
                collectNames(children,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME, null, null, job);
            } else if (Build.VERSION.SDK_INT >= 29) {
                String rel = relativePath(job);
                collectNames(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.RELATIVE_PATH + " IN (?, ?)",
                        new String[]{rel, rel + "/"}, job);
            } else {
                File pictures = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES);
                File dir = new File(pictures,
                        relativePath(job).substring("Pictures/".length()));
                String[] names = dir.list();
                if (names != null) {
                    for (String name : names) {
                        job.usedNames.add(name.toLowerCase(Locale.ROOT));
                    }
                }
            }
        } catch (Exception e) {
            // Sem a lista, o provedor/MediaStore ainda renomeia em
            // conflito; só perdemos o sufixo determinístico.
            Log.w(TAG, "Não foi possível listar nomes do destino", e);
        }
    }

    private void collectNames(Uri uri, String column, String selection,
                              String[] args, Job job) {
        Cursor cursor = null;
        try {
            cursor = appContext.getContentResolver().query(
                    uri, new String[]{column}, selection, args, null);
            if (cursor == null) {
                return;
            }
            int index = cursor.getColumnIndex(column);
            if (index < 0) {
                return;
            }
            while (cursor.moveToNext()) {
                String name = cursor.getString(index);
                if (name != null) {
                    job.usedNames.add(name.toLowerCase(Locale.ROOT));
                }
            }
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    /** Nome livre no destino: {@code base.ext}, {@code base (1).ext}, ... */
    private static String uniqueName(String base, String ext, Set<String> usedLower) {
        String candidate = base + ext;
        if (!usedLower.contains(candidate.toLowerCase(Locale.ROOT))) {
            return candidate;
        }
        for (int i = 1; i <= 9999; i++) {
            candidate = base + " (" + i + ")" + ext;
            if (!usedLower.contains(candidate.toLowerCase(Locale.ROOT))) {
                return candidate;
            }
        }
        return base + "-" + System.nanoTime() + ext;
    }

    private String queryDisplayName(Uri uri, String column) {
        Cursor cursor = null;
        try {
            cursor = appContext.getContentResolver().query(
                    uri, new String[]{column}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(column);
                if (index >= 0) {
                    return cursor.getString(index);
                }
            }
        } catch (Exception ignored) {
            // Nome real é só para o registro; o pedido já basta.
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
        return null;
    }

    // --- Fila pendente persistida (retomada) ----------------------------------
    // Formato: linhas "JOB\t<treeUri ou ->\t<rótulo>" seguidas das URLs
    // pendentes daquele lote, uma por linha. Reescrito (tmp + rename) ao
    // enfileirar, a cada 10 itens, ao fim de cada lote e ao cancelar.

    private void persistPending() {
        // Snapshot e escrita sob o mesmo lock: sem isso, um snapshot
        // antigo gravado depois de um novo ressuscitaria lote cancelado.
        synchronized (pendingFile) {
            StringBuilder snapshot = new StringBuilder();
            synchronized (lock) {
                if (currentJob != null && !currentJob.finished
                        && !currentJob.cancelled) {
                    appendJob(snapshot, currentJob, currentJob.nextIndex);
                }
                for (Job job : queue) {
                    if (!job.cancelled) {
                        appendJob(snapshot, job, 0);
                    }
                }
            }
            try {
                if (snapshot.length() == 0) {
                    //noinspection ResultOfMethodCallIgnored
                    pendingFile.delete();
                    return;
                }
                File tmp = new File(pendingFile.getParentFile(), "pending.tsv.tmp");
                BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(tmp, false), StandardCharsets.UTF_8));
                try {
                    writer.write(snapshot.toString());
                    writer.flush();
                } finally {
                    writer.close();
                }
                if (!tmp.renameTo(pendingFile)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            } catch (Exception e) {
                Log.w(TAG, "Não foi possível persistir a fila pendente", e);
            }
        }
    }

    private static void appendJob(StringBuilder out, Job job, int fromIndex) {
        if (fromIndex >= job.urls.size()) {
            return;
        }
        out.append("JOB\t")
                .append(job.treeUri != null ? job.treeUri.toString() : "-")
                .append('\t')
                .append(cleanField(job.folderLabel))
                .append('\n');
        for (int i = fromIndex; i < job.urls.size(); i++) {
            out.append(cleanField(job.urls.get(i))).append('\n');
        }
    }

    private void loadPending() {
        if (!pendingFile.isFile()) {
            return;
        }
        if (pendingFile.length() > 4L * 1024L * 1024L) {
            // Fila absurda/corrompida: quarentena, app abre limpo.
            //noinspection ResultOfMethodCallIgnored
            pendingFile.renameTo(new File(pendingFile.getParentFile(), "pending.bad"));
            return;
        }
        List<Job> restored = new ArrayList<>();
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(pendingFile), StandardCharsets.UTF_8));
            List<String> urls = null;
            Uri treeUri = null;
            String label = null;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("JOB\t")) {
                    if (urls != null && !urls.isEmpty()) {
                        restored.add(new Job(urls, treeUri, label, null));
                    }
                    String[] parts = line.split("\t", 3);
                    treeUri = parts.length > 1 && !"-".equals(parts[1])
                            ? Uri.parse(parts[1]) : null;
                    label = parts.length > 2 ? parts[2] : null;
                    urls = new ArrayList<>();
                } else if (urls != null && urls.size() < 2000
                        && line.length() < 8192 && !line.trim().isEmpty()) {
                    urls.add(line.trim());
                }
            }
            if (urls != null && !urls.isEmpty()) {
                restored.add(new Job(urls, treeUri, label, null));
            }
        } catch (Throwable e) {
            Log.w(TAG, "Não foi possível ler a fila pendente", e);
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignored) {
                    // Nada a fazer no fechamento.
                }
            }
        }
        if (!restored.isEmpty()) {
            synchronized (lock) {
                queue.addAll(restored);
            }
            Log.i(TAG, "Retomando " + restored.size() + " lote(s) pendente(s)");
            ensureWorker();
        }
    }

    // --- Utilidades -----------------------------------------------------------

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private void postProgress(final Listener listener, final int done,
                              final int total, final String current) {
        if (listener == null) {
            return;
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    listener.onProgress(done, total, current);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Listener de progresso falhou", e);
                }
            }
        });
    }

    private void postFinish(final Listener listener, final int ok,
                            final int failed, final int skipped) {
        if (listener == null) {
            return;
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    listener.onFinish(ok, failed, skipped);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Listener de fim falhou", e);
                }
            }
        });
    }

    private static boolean isHttpUrl(String url) {
        if (url == null) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= ' ' || c == 0x7F) {
                return false;
            }
        }
        return true;
    }

    private static String hostOf(String url) {
        try {
            String host = new URL(url).getHost();
            return host != null ? host : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** Nome curto para o progresso: arquivo da URL ou o host. */
    private static String displayName(String url) {
        String base = baseNameFromUrl(url);
        return base.isEmpty() ? hostOf(url) : base;
    }

    /**
     * Base do nome do arquivo derivada da URL (sem extensão): último
     * segmento do caminho, decodificado e limpo; {@code imagem-<hash>}
     * quando a URL não traz nome aproveitável.
     */
    private static String baseNameFromUrl(String url) {
        String path = url == null ? "" : url;
        int cut = path.length();
        int q = path.indexOf('?');
        if (q >= 0) {
            cut = Math.min(cut, q);
        }
        int h = path.indexOf('#');
        if (h >= 0) {
            cut = Math.min(cut, h);
        }
        path = path.substring(0, cut);
        int slash = path.lastIndexOf('/');
        String segment = slash >= 0 ? path.substring(slash + 1) : path;
        try {
            segment = Uri.decode(segment);
        } catch (Exception ignored) {
            // Segmento cru mesmo; a limpeza abaixo resolve.
        }
        int dot = segment.lastIndexOf('.');
        if (dot > 0) {
            String ext = segment.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (ext.matches("jpe?g|png|webp|gif|avif|heic|heif|bmp")) {
                segment = segment.substring(0, dot);
            }
        }
        String clean = sanitizeName(segment);
        if (clean.isEmpty()) {
            return "imagem-" + Integer.toHexString(
                    url == null ? 0 : url.hashCode() & 0x7fffffff);
        }
        return clean.length() > 60 ? clean.substring(0, 60).trim() : clean;
    }

    /** Limpeza de nome de arquivo (adaptada de DeviceFolders.sanitizeName). */
    private static String sanitizeName(String raw) {
        if (raw == null) {
            return "";
        }
        String name = raw.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t\\p{Cntrl}]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        while (name.startsWith(".")) {
            name = name.substring(1).trim();
        }
        while (name.endsWith(".")) {
            name = name.substring(0, name.length() - 1).trim();
        }
        return ".".equals(name) || "..".equals(name) ? "" : name;
    }

    /** Segmento de pasta seguro para RELATIVE_PATH (sem barra nem ..). */
    private static String sanitizeSegment(String raw) {
        String segment = sanitizeName(raw == null ? "" : raw.replace("/", " "));
        return segment.length() > 60 ? segment.substring(0, 60).trim() : segment;
    }

    private static String cleanField(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ')
                .replace('\r', ' ').trim();
    }

    /** Content-Type sem parâmetros, em minúsculas; {@code null} se ausente. */
    private static String baseMime(String contentType) {
        if (contentType == null) {
            return null;
        }
        int semi = contentType.indexOf(';');
        String mime = (semi >= 0 ? contentType.substring(0, semi) : contentType)
                .trim().toLowerCase(Locale.ROOT);
        return mime.isEmpty() ? null : mime;
    }

    private static String mimeFromUrl(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        int q = lower.indexOf('?');
        if (q >= 0) {
            lower = lower.substring(0, q);
        }
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".avif")) {
            return "image/avif";
        }
        if (lower.endsWith(".heic")) {
            return "image/heic";
        }
        if (lower.endsWith(".bmp")) {
            return "image/bmp";
        }
        return "image/jpeg";
    }

    /** Extensão correta pelo tipo real da imagem (adaptado de extForMime). */
    private static String extForMime(String mime) {
        if (mime == null) {
            return ".jpg";
        }
        switch (mime) {
            case "image/png":
                return ".png";
            case "image/webp":
                return ".webp";
            case "image/gif":
                return ".gif";
            case "image/avif":
                return ".avif";
            case "image/heic":
                return ".heic";
            case "image/heif":
                return ".heif";
            case "image/bmp":
            case "image/x-ms-bmp":
                return ".bmp";
            default:
                return ".jpg";
        }
    }

    /** Tipo real pelos primeiros bytes; {@code null} se não reconhecer. */
    private static String sniffMime(File file) {
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] head = new byte[16];
            int read = 0;
            while (read < head.length) {
                int n = in.read(head, read, head.length - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            if (read >= 3
                    && (head[0] & 0xFF) == 0xFF
                    && (head[1] & 0xFF) == 0xD8
                    && (head[2] & 0xFF) == 0xFF) {
                return "image/jpeg";
            }
            if (read >= 8
                    && (head[0] & 0xFF) == 0x89 && head[1] == 'P'
                    && head[2] == 'N' && head[3] == 'G') {
                return "image/png";
            }
            if (read >= 4 && head[0] == 'G' && head[1] == 'I'
                    && head[2] == 'F' && head[3] == '8') {
                return "image/gif";
            }
            if (read >= 12 && head[0] == 'R' && head[1] == 'I'
                    && head[2] == 'F' && head[3] == 'F'
                    && head[8] == 'W' && head[9] == 'E'
                    && head[10] == 'B' && head[11] == 'P') {
                return "image/webp";
            }
            if (read >= 2 && head[0] == 'B' && head[1] == 'M') {
                return "image/bmp";
            }
            if (read >= 12 && head[4] == 'f' && head[5] == 't'
                    && head[6] == 'y' && head[7] == 'p') {
                String brand = new String(head, 8, 4, StandardCharsets.US_ASCII);
                if (brand.startsWith("avif") || brand.startsWith("avis")) {
                    return "image/avif";
                }
                if (brand.startsWith("heic") || brand.startsWith("heix")
                        || brand.startsWith("hevc")) {
                    return "image/heic";
                }
                if (brand.startsWith("mif1") || brand.startsWith("msf1")) {
                    return "image/heif";
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                    // Nada a fazer no fechamento.
                }
            }
        }
    }

    /** Decode de cabeçalho (bounds) como no PhantomItems do DrawingV. */
    private static boolean decodesAsImage(File file) {
        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), options);
            return options.outWidth > 0 && options.outHeight > 0;
        } catch (Exception e) {
            return false;
        }
    }
}
