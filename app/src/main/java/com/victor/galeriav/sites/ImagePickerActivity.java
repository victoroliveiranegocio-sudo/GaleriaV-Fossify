package com.victor.galeriav.sites;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Selecionar imagens lidas do site, adaptado do DrawingV
 * (sites/ImagePickerScreen, 1.36) via GaleriaV
 * (ui/sites/ImagePickerScreen): selecionar todas ou manualmente
 * cada uma, na maior qualidade lida, e baixar só as escolhidas.
 *
 * <p>Grade com reciclagem (GridView), faixa fixa com as miniaturas
 * selecionadas para conferir o lote antes de baixar, e miniaturas
 * reduzidas com cache limitado e poucas threads — lista grande não
 * estoura memória nem derruba o app. Destino (Pictures/GaleriaV via
 * MediaStore ou pasta SAF) e progresso/cancelamento são do
 * {@link DownloadFlow} + {@link DownloadQueue}; ao fechar a janela
 * de progresso, volta ao navegador.</p>
 *
 * <p>Entrada por {@link #launch}: a lista (até
 * {@link ImageCollector#MAX_READ_TOTAL} endereços) e a ação pós-
 * download ficam em campos estáticos — não cabem com segurança num
 * Intent. Se o processo morrer com a seleção aberta, a tela avisa e
 * volta; a leitura continua registrada no navegador retido apenas
 * enquanto o processo vive.</p>
 */
public final class ImagePickerActivity extends Activity {

    private static List<CollectedImage> pendingImages;
    private static Runnable pendingAfterDownload;

    /**
     * Abre a seleção com as imagens lidas. {@code afterDownload} roda
     * logo após enfileirar o download (ex.: limpar a leitura).
     */
    static void launch(Activity from, List<CollectedImage> images,
                       Runnable afterDownload) {
        pendingImages = images != null ? new ArrayList<>(images) : null;
        pendingAfterDownload = afterDownload;
        from.startActivity(new Intent(from, ImagePickerActivity.class));
    }

    // Miniaturas remotas: pool próprio e pequeno, para não disputar o
    // resto do app nem abrir dezenas de conexões.
    private static final ExecutorService THUMB_POOL =
            Executors.newFixedThreadPool(3, new ThreadFactory() {
                private final AtomicInteger seq = new AtomicInteger(1);

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r,
                            "galeriav-thumb-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            });

    private static final Map<String, Bitmap> CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
                    return size() > 60;
                }
            });

    private static final Set<String> THUMB_IN_FLIGHT =
            Collections.synchronizedSet(new HashSet<String>());

    // Grade + faixa de selecionadas pedem a mesma miniatura: todas as
    // vistas esperando recebem, não só a primeira.
    private static final Map<String, List<WeakReference<ImageView>>> THUMB_WAITERS =
            Collections.synchronizedMap(
                    new HashMap<String, List<WeakReference<ImageView>>>());

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Selecionar imagens");
        List<CollectedImage> images = pendingImages;
        if (images == null || images.isEmpty()) {
            // Processo recriado com a seleção aberta: nada a selecionar.
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            int pad = SitesUi.dp(this, 24);
            col.setPadding(pad, SitesUi.dp(this, 40), pad, pad);
            SitesUi.applySystemBarPadding(col);
            TextView msg = SitesUi.text(this,
                    "A seleção se perdeu ao fechar o aplicativo. "
                            + "Volte ao site e leia as imagens de novo.",
                    16, SitesUi.textColor(this), false);
            msg.setGravity(Gravity.CENTER);
            col.addView(msg);
            col.addView(SitesUi.action(this, "Voltar",
                    SitesUi.accentColor(this), true, v -> finish()));
            setContentView(col);
            return;
        }
        setContentView(buildPicker(images));
    }

    @Override
    protected void onDestroy() {
        if (isFinishing()) {
            pendingImages = null;
            pendingAfterDownload = null;
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        // Retorno do seletor de pasta de destino (SAF).
        DownloadFlow.handleActivityResult(this, requestCode, resultCode, data);
    }

    /**
     * Tela de seleção. Começa com todas selecionadas (lote); tocar
     * numa imagem marca/desmarca.
     */
    private View buildPicker(List<CollectedImage> images) {
        final Context ctx = this;
        final int text = SitesUi.textColor(ctx);
        final int muted = SitesUi.mutedColor(ctx);
        final int accent = SitesUi.accentColor(ctx);
        final int cardBg = SitesUi.withAlpha(
                SitesUi.backgroundColor(ctx), 0.85f);

        final List<String> all = new ArrayList<>();
        for (CollectedImage img : images) {
            if (img != null && img.url.startsWith("http")
                    && !all.contains(img.url)) {
                all.add(img.url);
            }
        }
        if (all.size() > ImageCollector.MAX_READ_TOTAL) {
            all.subList(ImageCollector.MAX_READ_TOTAL, all.size()).clear();
        }
        final LinkedHashSet<String> selected = new LinkedHashSet<>(all);

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = SitesUi.dp(ctx, 18);
        col.setPadding(pad, SitesUi.dp(ctx, 20), pad, SitesUi.dp(ctx, 12));
        SitesUi.applySystemBarPadding(col);

        col.addView(SitesUi.text(ctx, "Selecionar imagens", 26, text, true));

        final TextView count = SitesUi.text(ctx, "", 14, muted, false);
        count.setPadding(0, SitesUi.dp(ctx, 2), 0, SitesUi.dp(ctx, 8));
        col.addView(count);

        // Faixa fixa com as selecionadas, para conferir o lote.
        col.addView(SitesUi.text(ctx, "Selecionadas para baixar:",
                13.5f, muted, false));
        final LinearLayout stripRow = new LinearLayout(ctx);
        stripRow.setOrientation(LinearLayout.HORIZONTAL);
        stripRow.setGravity(Gravity.CENTER_VERTICAL);
        HorizontalScrollView stripScroll = new HorizontalScrollView(ctx);
        stripScroll.setHorizontalScrollBarEnabled(false);
        stripScroll.addView(stripRow);
        LinearLayout.LayoutParams stripLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, SitesUi.dp(ctx, 76));
        stripLp.bottomMargin = SitesUi.dp(ctx, 6);
        col.addView(stripScroll, stripLp);

        final Runnable[] refreshStrip = new Runnable[1];
        refreshStrip[0] = () -> {
            stripRow.removeAllViews();
            if (selected.isEmpty()) {
                stripRow.addView(SitesUi.text(ctx, "nenhuma ainda",
                        14, muted, false));
                return;
            }
            int shown = 0;
            for (String u : selected) {
                if (shown >= 60) {
                    break;
                }
                shown++;
                ImageView thumb = new ImageView(ctx);
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                SitesUi.clipRounded(thumb, 12f);
                thumb.setTag(u);
                thumb.setBackgroundColor(cardBg);
                Bitmap cached = CACHE.get(u);
                if (cached != null) {
                    thumb.setImageBitmap(cached);
                } else {
                    loadThumb(u, thumb);
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        SitesUi.dp(ctx, 64), SitesUi.dp(ctx, 64));
                lp.setMargins(SitesUi.dp(ctx, 3), SitesUi.dp(ctx, 3),
                        SitesUi.dp(ctx, 3), SitesUi.dp(ctx, 3));
                stripRow.addView(thumb, lp);
            }
            if (selected.size() > shown) {
                TextView more = SitesUi.text(ctx,
                        "+" + (selected.size() - shown), 16, text, true);
                more.setPadding(SitesUi.dp(ctx, 8), 0, SitesUi.dp(ctx, 8), 0);
                stripRow.addView(more);
            }
        };

        final Runnable refreshCount = () -> {
            count.setText(selected.size() + " de " + all.size()
                    + " selecionadas · toque numa imagem p/ marcar/desmarcar");
            refreshStrip[0].run();
        };
        refreshCount.run();

        final int cell = Math.max(SitesUi.dp(ctx, 80),
                ctx.getResources().getDisplayMetrics().widthPixels / 3
                        - SitesUi.dp(ctx, 16));
        GridView grid = new GridView(ctx);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(SitesUi.dp(ctx, 4));
        grid.setVerticalSpacing(SitesUi.dp(ctx, 4));
        grid.setSelector(new android.graphics.drawable.ColorDrawable(
                Color.TRANSPARENT));
        grid.setVerticalScrollBarEnabled(false);

        final BaseAdapter adapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return all.size();
            }

            @Override
            public Object getItem(int i) {
                return all.get(i);
            }

            @Override
            public long getItemId(int i) {
                return i;
            }

            @Override
            public View getView(int i, View convert, ViewGroup parent) {
                FrameLayout cellView;
                ImageView iv;
                TextView mark;
                if (convert instanceof FrameLayout
                        && convert.getTag() instanceof Object[]) {
                    cellView = (FrameLayout) convert;
                    Object[] hold = (Object[]) convert.getTag();
                    iv = (ImageView) hold[0];
                    mark = (TextView) hold[1];
                } else {
                    cellView = new FrameLayout(ctx);
                    iv = new ImageView(ctx);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    iv.setBackgroundColor(cardBg);
                    SitesUi.clipRounded(iv, 14f);
                    cellView.addView(iv, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT));
                    // Marca de seleção só em texto, sem símbolo.
                    mark = SitesUi.text(ctx, "Selecionada", 11,
                            Color.WHITE, true);
                    mark.setGravity(Gravity.CENTER);
                    mark.setBackground(SitesUi.rounded(
                            Color.argb(0xB3, 0, 0, 0), 999f, ctx));
                    mark.setPadding(SitesUi.dp(ctx, 8), SitesUi.dp(ctx, 4),
                            SitesUi.dp(ctx, 8), SitesUi.dp(ctx, 4));
                    FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP | Gravity.END);
                    mlp.topMargin = SitesUi.dp(ctx, 6);
                    mlp.rightMargin = SitesUi.dp(ctx, 6);
                    cellView.addView(mark, mlp);
                    cellView.setTag(new Object[]{iv, mark});
                }
                cellView.setLayoutParams(new GridView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, cell));
                String u = all.get(i);
                boolean on = selected.contains(u);
                mark.setVisibility(on ? View.VISIBLE : View.GONE);
                iv.setAlpha(on ? 1f : 0.35f);
                iv.setTag(u);
                iv.setImageBitmap(null);
                Bitmap cached = CACHE.get(u);
                if (cached != null) {
                    iv.setImageBitmap(cached);
                } else {
                    loadThumb(u, iv);
                }
                return cellView;
            }
        };
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, view, pos, id) -> {
            String u = all.get(pos);
            if (selected.contains(u)) {
                selected.remove(u);
            } else {
                selected.add(u);
            }
            adapter.notifyDataSetChanged();
            refreshCount.run();
        });

        // Ações em texto: todas / limpar / baixar.
        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.addView(SitesUi.action(ctx, "Todas", text, false, v -> {
            selected.addAll(all);
            adapter.notifyDataSetChanged();
            refreshCount.run();
        }));
        actions.addView(SitesUi.action(ctx, "Limpar", text, false, v -> {
            selected.clear();
            adapter.notifyDataSetChanged();
            refreshCount.run();
        }));
        View spacer = new View(ctx);
        actions.addView(spacer, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        actions.addView(SitesUi.action(ctx, "Baixar selecionadas",
                accent, true, v -> {
                    if (selected.isEmpty()) {
                        SitesUi.toast(ctx, "Selecione ao menos uma imagem");
                        return;
                    }
                    Runnable after = pendingAfterDownload;
                    DownloadFlow.chooseFolder(this,
                            new ArrayList<>(selected),
                            () -> {
                                if (after != null) {
                                    after.run();
                                }
                            },
                            // Fechou o progresso: volta ao navegador.
                            this::finish);
                }));
        col.addView(actions);
        col.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return col;
    }

    /** Limpa o cache de miniaturas (pressão de memória). */
    static void clearThumbCache() {
        CACHE.clear();
    }

    /**
     * Miniatura reduzida (máx. ~320px) fora da UI, bytes com teto:
     * baixar a imagem cheia só para prévia era caminho de falta de
     * memória. Cookie da sessão só vai para o mesmo domínio da imagem.
     */
    private static void loadThumb(final String url, ImageView iv) {
        synchronized (THUMB_WAITERS) {
            List<WeakReference<ImageView>> waiters = THUMB_WAITERS.get(url);
            if (waiters == null) {
                waiters = new ArrayList<>();
                THUMB_WAITERS.put(url, waiters);
            }
            waiters.add(new WeakReference<>(iv));
        }
        if (!THUMB_IN_FLIGHT.add(url)) {
            return; // mesma miniatura: um download só
        }
        THUMB_POOL.execute(() -> {
            Bitmap bmp = null;
            try {
                HttpURLConnection cn = openFollowing(url);
                try {
                    int code = cn.getResponseCode();
                    if (code >= 200 && code < 300) {
                        byte[] data;
                        try (InputStream in = cn.getInputStream();
                             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                            byte[] buf = new byte[8192];
                            int n;
                            long total = 0;
                            while ((n = in.read(buf)) > 0) {
                                total += n;
                                if (total > 10L * 1024 * 1024) {
                                    break;
                                }
                                bos.write(buf, 0, n);
                            }
                            data = bos.toByteArray();
                        }
                        BitmapFactory.Options bounds = new BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
                        int sample = 1;
                        while (bounds.outWidth / sample > 320
                                || bounds.outHeight / sample > 320) {
                            sample *= 2;
                        }
                        BitmapFactory.Options o = new BitmapFactory.Options();
                        o.inSampleSize = sample;
                        bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                    }
                } finally {
                    cn.disconnect();
                }
            } catch (Exception ignored) {
            }
            try {
                if (bmp == null) {
                    return;
                }
                CACHE.put(url, bmp);
                final Bitmap done = bmp;
                List<WeakReference<ImageView>> waiters;
                synchronized (THUMB_WAITERS) {
                    waiters = THUMB_WAITERS.remove(url);
                }
                if (waiters == null) {
                    waiters = Collections.singletonList(new WeakReference<>(iv));
                }
                for (WeakReference<ImageView> ref : waiters) {
                    final ImageView target = ref.get();
                    if (target == null) {
                        continue;
                    }
                    MAIN.post(() -> {
                        if (url.equals(target.getTag())) {
                            target.setImageBitmap(done);
                        }
                    });
                }
            } finally {
                THUMB_IN_FLIGHT.remove(url);
                synchronized (THUMB_WAITERS) {
                    // Falha: limpa esperas p/ tentar de novo ao rolar.
                    if (!CACHE.containsKey(url)) {
                        THUMB_WAITERS.remove(url);
                    }
                }
            }
        });
    }

    /**
     * Abre o endereço seguindo redirecionamento na mão: o cookie da
     * sessão só vai para o MESMO domínio do endereço original (e nunca
     * em rebaixamento https-&gt;http); para outro domínio vai sem
     * cookie. Regra do DrawingV (sites/SitesScreen.openFollowing).
     */
    static HttpURLConnection openFollowing(String start) throws Exception {
        String cur = start;
        String origHost = SiteItem.hostOf(start);
        boolean origHttps = start.startsWith("https://");
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection cn = (HttpURLConnection) new URL(cur).openConnection();
            cn.setInstanceFollowRedirects(false);
            cn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36");
            cn.setConnectTimeout(12000);
            cn.setReadTimeout(20000);
            boolean sameHost = origHost.equalsIgnoreCase(SiteItem.hostOf(cur));
            boolean downgrade = origHttps && cur.startsWith("http://");
            if (sameHost && !downgrade) {
                try {
                    String cookie = android.webkit.CookieManager.getInstance()
                            .getCookie(cur);
                    if (cookie != null && !cookie.isEmpty()) {
                        cn.setRequestProperty("Cookie", cookie);
                    }
                } catch (Throwable ignored) {
                }
            }
            int code = cn.getResponseCode();
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String loc = cn.getHeaderField("Location");
                cn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IllegalStateException("redirecionamento sem destino");
                }
                cur = new URL(new URL(cur), loc).toString();
                if (!cur.startsWith("http://") && !cur.startsWith("https://")) {
                    throw new IllegalStateException("redirecionamento p/ esquema estranho");
                }
                continue;
            }
            return cn;
        }
        throw new IllegalStateException("redirecionamentos demais");
    }
}
