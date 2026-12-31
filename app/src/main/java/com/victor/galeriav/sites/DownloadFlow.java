package com.victor.galeriav.sites;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Fluxo de destino + progresso do download, compartilhado pelo
 * navegador e pela seleção de imagens. Adaptado da tela de Sites do
 * GaleriaV (ui/sites/SitesScreen.chooseFolder/enqueueDownload):
 * última pasta usada, galeria do celular (Pictures/GaleriaV via
 * MediaStore), pastas SAF já autorizadas e o seletor do sistema
 * (memória interna/SD) com permissão persistida. O download em si é
 * da fila sequencial {@link DownloadQueue}; aqui fica a janela de
 * progresso com cancelamento.
 *
 * <p>Quem chama precisa repassar o retorno do seletor de pasta:
 * {@code onActivityResult} → {@link #handleActivityResult}.</p>
 */
final class DownloadFlow {

    /** Código do seletor de pasta de destino (SAF). */
    static final int REQ_DOWNLOAD_FOLDER = 41;

    private DownloadFlow() {
    }

    // Download aguardando a escolha da pasta no seletor do sistema.
    private static List<String> pendingUrls;
    private static Runnable pendingAfterEnqueue;
    private static Runnable pendingAfterProgressClosed;
    private static WeakReference<Activity> pendingActivity;

    /**
     * Abre a escolha de destino para baixar {@code urls}.
     *
     * @param afterEnqueue        roda logo após enfileirar (ex.: limpar
     *                            a leitura); não roda se a escolha de
     *                            pasta for cancelada
     * @param afterProgressClosed roda quando a janela de progresso é
     *                            fechada pelo usuário (ex.: a seleção
     *                            volta ao navegador); pode ser null
     */
    static void chooseFolder(final Activity activity, final List<String> urls,
                             final Runnable afterEnqueue,
                             final Runnable afterProgressClosed) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        if (urls == null || urls.isEmpty()) {
            SitesUi.toast(activity, "Nenhuma imagem para baixar");
            return;
        }
        final SiteStore store = SiteStore.get(activity);
        List<SitesUi.Option> options = new ArrayList<>();

        Uri lastTree = store.downloadTreeUri();
        String lastLabel = store.downloadFolderLabel();
        if (lastTree != null && !lastLabel.isEmpty()) {
            options.add(new SitesUi.Option(lastLabel,
                    "Última pasta usada",
                    () -> enqueue(activity, activity, urls, lastTree, lastLabel,
                            lastLabel, afterEnqueue, afterProgressClosed)));
        }
        options.add(new SitesUi.Option("Galeria do celular",
                "Pictures/GaleriaV",
                // Rótulo "GaleriaV" + treeUri nulo = Pictures/GaleriaV
                // na fila (outro rótulo viraria subpasta dela).
                () -> enqueue(activity, activity, urls, null, "GaleriaV",
                        "Pictures/GaleriaV", afterEnqueue,
                        afterProgressClosed)));

        // Pastas SAF já autorizadas (interna/SD), sem repetir a última.
        try {
            Set<String> seen = new HashSet<>();
            if (lastTree != null) {
                seen.add(lastTree.toString());
            }
            for (UriPermission perm : activity.getContentResolver()
                    .getPersistedUriPermissions()) {
                Uri tree = perm.getUri();
                if (tree == null || !perm.isWritePermission()
                        || !seen.add(tree.toString())) {
                    continue;
                }
                final Uri chosen = tree;
                final String label = folderLabel(tree);
                options.add(new SitesUi.Option(label,
                        "Pasta do aparelho já autorizada",
                        () -> {
                            store.saveDownloadFolder(chosen, label);
                            enqueue(activity, activity, urls, chosen, label, label,
                                    afterEnqueue, afterProgressClosed);
                        }));
            }
        } catch (Throwable ignored) {
        }

        options.add(new SitesUi.Option("Escolher pasta do aparelho…",
                "Memória interna ou cartão SD, no seletor do sistema",
                () -> pickFolderTree(activity, urls, afterEnqueue,
                        afterProgressClosed)));

        SitesUi.options(activity,
                "Baixar " + urls.size() + " imagem(ns) · melhor qualidade",
                options);
    }

    private static void pickFolderTree(Activity activity, List<String> urls,
                                       Runnable afterEnqueue,
                                       Runnable afterProgressClosed) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        pendingUrls = new ArrayList<>(urls);
        pendingAfterEnqueue = afterEnqueue;
        pendingAfterProgressClosed = afterProgressClosed;
        pendingActivity = new WeakReference<>(activity);
        try {
            activity.startActivityForResult(intent, REQ_DOWNLOAD_FOLDER);
        } catch (Exception e) {
            pendingUrls = null;
            pendingAfterEnqueue = null;
            pendingAfterProgressClosed = null;
            pendingActivity = null;
            SitesUi.toast(activity, "Nenhum seletor de pasta no aparelho");
        }
    }

    /**
     * Retorno do seletor de pasta do sistema (SAF). A Activity que
     * chamou {@link #chooseFolder} repassa o resultado para cá;
     * devolve {@code true} se o código era deste fluxo.
     */
    static boolean handleActivityResult(Activity activity, int requestCode,
                                        int resultCode, Intent data) {
        if (requestCode != REQ_DOWNLOAD_FOLDER) {
            return false;
        }
        List<String> urls = pendingUrls;
        Runnable afterEnqueue = pendingAfterEnqueue;
        Runnable afterProgressClosed = pendingAfterProgressClosed;
        Activity pending = pendingActivity != null ? pendingActivity.get() : null;
        pendingUrls = null;
        pendingAfterEnqueue = null;
        pendingAfterProgressClosed = null;
        pendingActivity = null;
        // A Activity atual manda; a pendente é reserva (rotação no meio).
        Activity host = activity != null && !activity.isFinishing()
                ? activity : pending;
        if (urls == null) {
            return true;
        }
        if (resultCode != Activity.RESULT_OK || data == null
                || data.getData() == null) {
            if (host != null) {
                SitesUi.toast(host,
                        "Download cancelado: nenhuma pasta escolhida");
            }
            return true;
        }
        Uri treeUri = data.getData();
        Context ctx = host != null ? host : activity;
        if (ctx == null) {
            return true;
        }
        try {
            ctx.getContentResolver().takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {
            // Sem permissão persistente a pasta vale para este download;
            // a fila recebe o Uri do mesmo jeito.
        }
        String label = folderLabel(treeUri);
        SiteStore.get(ctx).saveDownloadFolder(treeUri, label);
        enqueue(host, ctx, urls, treeUri, label, label, afterEnqueue,
                afterProgressClosed);
        return true;
    }

    /** Nome amigável de uma árvore SAF ("primary:Pictures/Foo"). */
    static String folderLabel(Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            if (docId != null && !docId.isEmpty()) {
                int colon = docId.indexOf(':');
                String volume = colon > 0 ? docId.substring(0, colon) : "";
                String path = colon >= 0 ? docId.substring(colon + 1) : docId;
                if ("primary".equals(volume)) {
                    return path.isEmpty()
                            ? "Memória interna" : "Memória interna/" + path;
                }
                return path.isEmpty()
                        ? "Cartão SD" : "Cartão SD/" + path;
            }
        } catch (Exception ignored) {
        }
        String last = treeUri.getLastPathSegment();
        return last == null || last.isEmpty() ? "Pasta escolhida" : last;
    }

    /**
     * Enfileira na {@link DownloadQueue} e mostra o progresso em
     * diálogo com cancelamento. {@code treeUri} nulo = galeria do
     * celular (Pictures/GaleriaV), conforme o contrato da fila. Sem
     * Activity viva (rotação/processo), enfileira mesmo assim e avisa
     * por toast ao fim.
     */
    private static void enqueue(final Activity activity, Context ctx,
                                List<String> urls,
                                Uri treeUri, String folderLabel,
                                final String displayLabel,
                                Runnable afterEnqueue,
                                final Runnable afterProgressClosed) {
        LinkedHashSet<String> uniq = new LinkedHashSet<>();
        for (String u : urls) {
            if (u != null && (u.startsWith("http://")
                    || u.startsWith("https://"))) {
                uniq.add(u);
            }
        }
        List<String> list = new ArrayList<>(uniq);
        if (list.size() > ImageCollector.MAX_READ_TOTAL) {
            list = new ArrayList<>(
                    list.subList(0, ImageCollector.MAX_READ_TOTAL));
        }
        if (list.isEmpty()) {
            if (activity != null) {
                SitesUi.toast(activity, "Nenhuma imagem para baixar");
            }
            return;
        }
        final int total = list.size();
        DownloadQueue queue = DownloadQueue.get(ctx);
        if (queue.isBusy() && activity != null) {
            SitesUi.toast(activity,
                    "Já há download em andamento — este entrou na fila");
        }

        final boolean showDialog = activity != null
                && !activity.isFinishing() && !activity.isDestroyed();
        final TextView progressText;
        final ProgressBar progressBar;
        final AlertDialog dialog;
        if (showDialog) {
            LinearLayout col = new LinearLayout(activity);
            col.setOrientation(LinearLayout.VERTICAL);
            int pad = SitesUi.dp(activity, 20);
            col.setPadding(pad, SitesUi.dp(activity, 8), pad, 0);
            progressText = SitesUi.text(activity,
                    "Preparando " + total + " imagem(ns) para "
                            + displayLabel + "…",
                    15, SitesUi.textColor(activity), false);
            progressText.setLineSpacing(0f, 1.3f);
            col.addView(progressText);
            progressBar = new ProgressBar(activity, null,
                    android.R.attr.progressBarStyleHorizontal);
            progressBar.setMax(total);
            progressBar.setProgress(0);
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            barLp.topMargin = SitesUi.dp(activity, 12);
            col.addView(progressBar, barLp);
            dialog = new AlertDialog.Builder(activity)
                    .setTitle("Baixando imagens")
                    .setView(col)
                    .setCancelable(false)
                    .setNegativeButton("Cancelar download", (d, w) -> {
                        DownloadQueue.get(activity).cancel();
                        SitesUi.toast(activity, "Download cancelado");
                        if (afterProgressClosed != null) {
                            afterProgressClosed.run();
                        }
                    })
                    .setPositiveButton("Entendi", (d, w) -> {
                        if (afterProgressClosed != null) {
                            afterProgressClosed.run();
                        }
                    })
                    .create();
            dialog.show();
        } else {
            progressText = null;
            progressBar = null;
            dialog = null;
        }

        queue.enqueue(list, treeUri, folderLabel, new DownloadQueue.Listener() {
            @Override
            public void onProgress(int done, int totalCount, String current) {
                if (dialog != null && dialog.isShowing()) {
                    progressBar.setProgress(done);
                    progressText.setText("Baixando " + done + " de "
                            + totalCount + " para " + displayLabel + "…"
                            + (current == null || current.isEmpty()
                                    ? "" : "\n" + current));
                }
            }

            @Override
            public void onFinish(int ok, int failed, int skipped) {
                StringBuilder msg = new StringBuilder();
                msg.append(ok).append(" imagem(ns) baixada(s) para ")
                        .append(displayLabel).append('.');
                if (skipped > 0) {
                    msg.append(' ').append(skipped)
                            .append(" já existia(m) e foi(ram) pulada(s).");
                }
                if (failed > 0) {
                    msg.append(' ').append(failed)
                            .append(" falhou(ram) — o site pode ter "
                                    + "bloqueado ou o endereço expirou.");
                }
                if (dialog != null && dialog.isShowing()) {
                    progressBar.setProgress(total);
                    progressText.setText(msg.toString());
                    // Fim: o botão de cancelar some, fica só o Entendi.
                    if (dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                            != null) {
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                                .setVisibility(android.view.View.GONE);
                    }
                }
                SitesUi.toast(activity != null ? activity : ctx,
                        ok + " de " + total + " imagem(ns) baixada(s)");
            }
        });
        if (afterEnqueue != null) {
            afterEnqueue.run();
        }
        if (!showDialog && afterProgressClosed != null) {
            afterProgressClosed.run();
        }
    }
}
