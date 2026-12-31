package com.victor.galeriav.sites;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.MutableContextWrapper;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Navegador interno de um site salvo, adaptado do DrawingV
 * (sites/SitesScreen.browser) via GaleriaV (ui/sites/BrowserScreen):
 * WebView retida por site enquanto o processo vive (sair e voltar
 * reabre a mesma página, histórico, rolagem e login), leitura de
 * imagens da tela durante a rolagem, clique-e-segure numa imagem
 * para baixar, bloqueador de anúncios por site e barra discreta
 * embaixo só em texto (voltar / ler-pausar / baixar / mais).
 * Os diálogos do site (alert/confirm/prompt) abrem em AlertDialog.
 *
 * <p>A vista é criada com um {@link android.content.MutableContextWrapper}: a
 * Activity hospedeira (SiteBrowserActivity) pode morrer e nascer de
 * novo (voltar à lista, rotação) e a mesma WebView é reanexada à
 * Activity nova, sem recarregar a página. Login persiste pelos
 * cookies do {@link CookieManager} (gravados com flush ao sair);
 * última página e rolagem persistem no {@link SiteStore}, então até
 * com o processo morto o retorno é ao mesmo ponto.</p>
 *
 * <p>Simplificações honestas em relação ao DrawingV: sem a capa
 * congelada (PixelCopy) no retorno, sem upload de arquivo
 * (onShowFileChooser), sem tela cheia de vídeo e sem permissão de
 * câmera/microfone/localização para o site — como no GaleriaV.</p>
 */
final class RetainedBrowser {

    /** Quem hospeda (SiteBrowserActivity) decide navegação e destino. */
    interface Callback {
        /** Fecha o navegador e volta à lista (WebView fica retida). */
        void onExitToList();

        /** Abre a seleção manual das imagens lidas. */
        void onPickImages(List<CollectedImage> images, Runnable afterDownload);

        /** Escolhe a pasta e enfileira o download destes endereços. */
        void onDownload(List<String> urls, Runnable afterDownload);
    }

    /** Teto de navegadores retidos; o menos usado recentemente é destruído. */
    private static final int MAX_BROWSERS = 4;

    private static final Map<String, RetainedBrowser> RETAINED =
            new LinkedHashMap<String, RetainedBrowser>(16, 0.75f, true);

    private final MutableContextWrapper ctxWrapper;
    private Activity activity;
    private Callback callback;
    private SiteItem site;
    private final FrameLayout root;
    private final WebView web;
    private final TextView chip;
    private final TextView readAction;
    private final TextView downloadAction;
    private final TextView backAction;
    private final TextView moreAction;
    private final LinearLayout bar;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final AtomicBoolean adBlock;
    /** Domínio da página, snapshot escrito na UI e lido fora dela. */
    private final AtomicReference<String> pageHost;
    private String pageTitle = "";
    private String curUrl;
    private int lastY;
    private long lastSaveMs;
    private boolean destroyed;
    private int renderFails;
    private long renderFailAtMs;

    // Leitura de imagens da tela.
    private final LinkedHashSet<String> read = new LinkedHashSet<>();
    private boolean reading;
    private boolean pollBusy;
    private final Runnable poll;

    // Restauração de rolagem ao voltar no histórico.
    private final Map<String, Integer> positions = new HashMap<>();
    private boolean expectRestore;
    private int restoreGen;

    private void pollStep() {
        if (!reading || pollBusy || destroyed) {
            return;
        }
        // Fora da tela (voltou p/ lista, trocou de página, app
        // atrás): a leitura para sozinha em vez de avaliar JS
        // escondida.
        if (!web.isShown()) {
            pauseReading(false);
            return;
        }
        if (read.size() >= ImageCollector.MAX_READ_TOTAL) {
            pauseReading(false);
            toast("Limite de " + read.size() + " imagens lidas");
            return;
        }
        pollBusy = true;
        try {
            web.evaluateJavascript(ImageCollector.JS, val -> {
                pollBusy = false;
                if (destroyed || activity == null
                        || activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                for (String u : ImageCollector.parse(val)) {
                    if (read.size() >= ImageCollector.MAX_READ_TOTAL) {
                        break;
                    }
                    read.add(u);
                }
                refreshReadUi();
            });
        } catch (Exception e) {
            pollBusy = false;
        }
        handler.postDelayed(poll, 1800);
    }

    private RetainedBrowser(Activity activity, SiteItem site,
                            Callback callback) {
        this.activity = activity;
        this.site = site;
        this.callback = callback;
        this.ctxWrapper = new MutableContextWrapper(activity);
        Context ctx = ctxWrapper;
        SiteStore store = SiteStore.get(activity);

        adBlock = new AtomicBoolean(site.adBlock);
        String last = SiteStore.cleanUrl(store.lastUrl(site.url));
        curUrl = last.isEmpty() ? site.url : last;
        pageHost = new AtomicReference<>(SiteItem.hostOf(curUrl));
        pageTitle = site.name;
        lastY = store.scrollY(curUrl);

        root = new FrameLayout(ctx);
        root.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        SitesUi.applySystemBarPadding(root);

        web = new WebView(ctx);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setBackgroundColor(SitesUi.backgroundColor(activity));
        try {
            CookieManager.getInstance().setAcceptCookie(true);
            CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        } catch (Throwable ignored) {
        }
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Barra discreta embaixo, só texto.
        bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(SitesUi.dp(ctx, 4), SitesUi.dp(ctx, 2),
                SitesUi.dp(ctx, 4), SitesUi.dp(ctx, 2));
        root.addView(bar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        backAction = barAction(ctx, "Voltar", v -> goBackOrExit());
        backAction.setContentDescription("Voltar");
        bar.addView(backAction);

        View spacer = new View(ctx);
        bar.addView(spacer, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        readAction = barAction(ctx, "Ler imagens", v -> {
            if (reading) {
                pauseReading(true);
            } else {
                startReading();
            }
        });
        bar.addView(readAction);
        downloadAction = barAction(ctx, "Baixar", v -> showReadOptions());
        bar.addView(downloadAction);
        moreAction = barAction(ctx, "Mais", v -> showMoreOptions());
        moreAction.setContentDescription("Funções do site");
        bar.addView(moreAction);

        // Chip flutuante da leitura (parar/retomar com a contagem viva),
        // como no DrawingV.
        chip = SitesUi.text(ctx, "", 14, SitesUi.textColor(activity), true);
        chip.setPadding(SitesUi.dp(ctx, 14), SitesUi.dp(ctx, 9),
                SitesUi.dp(ctx, 14), SitesUi.dp(ctx, 9));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setVisibility(View.GONE);
        chip.setOnClickListener(v -> {
            if (reading) {
                pauseReading(true);
            } else {
                startReading();
            }
        });
        FrameLayout.LayoutParams chipLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        chipLp.leftMargin = SitesUi.dp(ctx, 14);
        chipLp.bottomMargin = SitesUi.dp(ctx, 64);
        root.addView(chip, chipLp);

        // Method reference em vez de lambda atribuída ao campo final:
        // dentro da própria lambda, "poll" ainda é blank final não
        // atribuído e o javac recusa ("might not have been
        // initialized"). No método, a leitura do campo é normal.
        poll = this::pollStep;

        installClients();
        installTouchAndScroll(ctx);
        refreshTheme();
        refreshReadUi();

        // Saiu da tela: para a leitura e grava o ponto exato.
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                try {
                    web.resumeTimers();
                    web.onResume();
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                if (reading) {
                    pauseReading(false);
                }
                saveState();
                try {
                    web.onPause();
                    web.pauseTimers();
                } catch (Throwable ignored) {
                }
            }
        });

        expectRestore = lastY > 0;
        try {
            web.loadUrl(curUrl);
        } catch (Throwable t) {
            destroyed = true;
            throw new IllegalStateException("WebView indisponível", t);
        }
    }

    // ------------------------------------------------------------------
    // Abertura / retenção
    // ------------------------------------------------------------------

    /**
     * Abre (ou reabre retido) o navegador do site na Activity dada.
     * Devolve a vista pronta para {@code setContentView}, ou
     * {@code null} se a WebView do aparelho estiver indisponível.
     */
    static View open(Activity activity, SiteItem site, Callback callback) {
        if (activity == null || site == null
                || SiteStore.cleanUrl(site.url).isEmpty()) {
            return null;
        }
        RetainedBrowser kept;
        synchronized (RETAINED) {
            kept = RETAINED.get(site.url);
        }
        if (kept != null && !kept.destroyed) {
            kept.ctxWrapper.setBaseContext(activity);
            kept.activity = activity;
            kept.callback = callback;
            kept.site = site;
            kept.adBlock.set(site.adBlock);
            kept.refreshTheme();
            kept.refreshReadUi();
            detach(kept.root);
            return kept.root;
        }
        if (kept != null) {
            destroy(site.url);
        }
        RetainedBrowser created;
        try {
            created = new RetainedBrowser(activity, site, callback);
        } catch (Throwable t) {
            return null;
        }
        synchronized (RETAINED) {
            RETAINED.put(site.url, created);
        }
        evict(site.url);
        return created.root;
    }

    /** Destrói o navegador retido de um site (excluir/editar o endereço). */
    static void destroy(String siteUrl) {
        RetainedBrowser bs;
        synchronized (RETAINED) {
            bs = RETAINED.remove(siteUrl);
        }
        if (bs != null) {
            bs.destroyInternal();
        }
    }

    /** Destrói todos os navegadores retidos. */
    static void destroyAll() {
        List<String> urls;
        synchronized (RETAINED) {
            urls = new ArrayList<>(RETAINED.keySet());
        }
        for (String u : urls) {
            destroy(u);
        }
    }

    private static void evict(String keepUrl) {
        while (true) {
            String eldest = null;
            synchronized (RETAINED) {
                if (RETAINED.size() <= MAX_BROWSERS) {
                    return;
                }
                for (String k : RETAINED.keySet()) {
                    if (!k.equals(keepUrl)) {
                        eldest = k;
                        break;
                    }
                }
            }
            if (eldest == null) {
                return;
            }
            destroy(eldest);
        }
    }

    private void destroyInternal() {
        destroyed = true;
        reading = false;
        handler.removeCallbacks(poll);
        saveState();
        detach(root);
        try {
            web.stopLoading();
            web.setWebViewClient(new WebViewClient());
            web.setWebChromeClient(null);
            web.setDownloadListener(null);
            detach(web);
            web.removeAllViews();
            web.destroy();
        } catch (Throwable ignored) {
        }
    }

    private static void detach(View v) {
        if (v != null && v.getParent() instanceof ViewGroup) {
            ((ViewGroup) v.getParent()).removeView(v);
        }
    }

    /**
     * Voltar do sistema dentro do navegador: anda no histórico do
     * site; sem histórico, sai para a lista. Devolve {@code true} se
     * consumiu o voltar.
     */
    static boolean handleBack(String siteUrl) {
        RetainedBrowser bs;
        synchronized (RETAINED) {
            bs = RETAINED.get(siteUrl);
        }
        if (bs == null || bs.destroyed || !bs.root.isAttachedToWindow()) {
            return false;
        }
        bs.goBackOrExit();
        return true;
    }

    private void toast(String msg) {
        if (activity != null) {
            SitesUi.toast(activity, msg);
        }
    }

    // ------------------------------------------------------------------
    // Navegação
    // ------------------------------------------------------------------

    private void goBackOrExit() {
        if (destroyed) {
            return;
        }
        if (web.canGoBack()) {
            positions.put(curUrl, web.getScrollY());
            saveState();
            expectRestore = true;
            web.goBack();
            // Modal de SPA que fecha sem trocar o endereço: restaura
            // o ponto mesmo assim.
            handler.postDelayed(() -> {
                if (expectRestore && !destroyed) {
                    expectRestore = false;
                    scheduleRestore(curUrl);
                }
            }, 700);
        } else {
            exitToList();
        }
    }

    /** Sai direto para a lista, sem andar no histórico do site. */
    private void exitToList() {
        if (reading) {
            pauseReading(false);
        }
        syncFromWeb();
        saveState();
        if (callback != null) {
            callback.onExitToList();
        }
    }

    /** Sincroniza endereço/rolagem reais (SPA troca sem callback). */
    private void syncFromWeb() {
        try {
            String cur = SiteStore.cleanUrl(web.getUrl());
            if (!cur.isEmpty() && !cur.equals(curUrl)) {
                positions.put(curUrl, lastY);
                curUrl = cur;
                pageHost.set(SiteItem.hostOf(cur));
            }
            int y = web.getScrollY();
            // Rolagem real manda, menos o reset seco p/ o topo que o
            // site faz ao abrir modal/imagem (não apaga o ponto).
            if (!(y == 0 && lastY > 600)) {
                lastY = y;
            }
            positions.put(curUrl, lastY);
        } catch (Throwable ignored) {
        }
    }

    private void saveState() {
        try {
            Context ctx = activity != null ? activity : ctxWrapper;
            SiteStore.get(ctx).saveNavState(site.url, curUrl, lastY);
            // Login persistente: cookies gravados em disco já, não só
            // quando o processo fechar com calma.
            CookieManager.getInstance().flush();
        } catch (Throwable ignored) {
        }
    }

    private void onUrlChanged(String u) {
        if (u == null || SiteStore.cleanUrl(u).isEmpty()) {
            return;
        }
        pageHost.set(SiteItem.hostOf(u));
        if (u.equals(curUrl)) {
            return;
        }
        positions.put(curUrl, lastY);
        curUrl = u;
        lastY = positions.containsKey(u)
                ? positions.get(u)
                : SiteStore.get(ctxWrapper).scrollY(u);
        saveState();
        if (expectRestore) {
            expectRestore = false;
            scheduleRestore(u);
        }
    }

    /**
     * Restaura a rolagem salva: confere espaçado, tolera desvio
     * pequeno e para após duas conferências estáveis — corrigir a
     * cada quadro brigava com galeria pesada e travava o retorno.
     */
    private void scheduleRestore(final String url) {
        final int target = positions.containsKey(url)
                ? positions.get(url)
                : SiteStore.get(ctxWrapper).scrollY(url);
        if (target <= 0) {
            return;
        }
        final int gen = ++restoreGen;
        final long deadline = System.currentTimeMillis() + 2200;
        final int[] stable = {0};
        final Runnable[] loop = new Runnable[1];
        loop[0] = () -> {
            if (destroyed || gen != restoreGen || !url.equals(curUrl)) {
                return;
            }
            int max = Math.max(0,
                    (int) (web.getContentHeight() * web.getScale())
                            - web.getHeight());
            int y = web.getScrollY();
            if (target <= max + 24) {
                if (Math.abs(y - target) > 24) {
                    web.scrollTo(0, target);
                    stable[0] = 0;
                } else {
                    stable[0]++;
                }
                lastY = target;
                if (stable[0] >= 2) {
                    return;
                }
                handler.postDelayed(loop[0], 90);
                return;
            }
            if (System.currentTimeMillis() < deadline) {
                handler.postDelayed(loop[0], 90);
                return;
            }
            if (max > 0 && Math.abs(y - max) > 24) {
                web.scrollTo(0, max);
            }
        };
        handler.post(loop[0]);
    }

    // ------------------------------------------------------------------
    // Leitura de imagens (três caminhos de download)
    // ------------------------------------------------------------------

    private void startReading() {
        if (destroyed) {
            return;
        }
        reading = true;
        if (chip.getVisibility() != View.VISIBLE) {
            chip.setVisibility(View.VISIBLE);
            chip.setAlpha(0f);
            chip.animate().alpha(1f).setDuration(200).start();
        }
        chip.bringToFront();
        bar.bringToFront();
        refreshReadUi();
        handler.removeCallbacks(poll);
        poll.run();
        toast("Lendo imagens da tela… role a página");
    }

    /**
     * Pausa a leitura. Com {@code offerDownload}, abre a janela do
     * segundo caminho: baixar em lote, selecionar manualmente,
     * retomar ou só pausar — sem perder as já lidas.
     */
    private void pauseReading(boolean offerDownload) {
        boolean wasReading = reading;
        reading = false;
        handler.removeCallbacks(poll);
        refreshReadUi();
        if (!offerDownload || !wasReading) {
            return;
        }
        if (read.isEmpty()) {
            toast("Leitura pausada: nenhuma imagem lida ainda");
            return;
        }
        showReadOptions();
    }

    /** Janela com o que foi lido: lote, seleção manual, retomar, limpar. */
    private void showReadOptions() {
        if (read.isEmpty()) {
            toast("Nenhuma imagem lida ainda — toque em Ler imagens e role a página");
            return;
        }
        final List<String> urls = new ArrayList<>(read);
        List<SitesUi.Option> options = new ArrayList<>();
        options.add(new SitesUi.Option("Baixar em lote (" + urls.size() + ")",
                "Todas as imagens que a rolagem registrou, na melhor qualidade",
                () -> {
                    if (callback != null) {
                        callback.onDownload(urls, this::clearRead);
                    }
                }));
        options.add(new SitesUi.Option(
                "Selecionar manualmente (" + urls.size() + ")",
                "Escolher uma a uma quais baixar",
                () -> {
                    if (callback != null) {
                        callback.onPickImages(collected(urls), this::clearRead);
                    }
                }));
        options.add(new SitesUi.Option(
                reading ? "Continuar lendo" : "Retomar leitura",
                "Seguir registrando imagens ao rolar, sem perder as lidas",
                () -> {
                    if (!reading) {
                        startReading();
                    }
                }));
        options.add(new SitesUi.Option("Limpar leitura",
                "Descartar as " + urls.size() + " imagens registradas",
                this::clearRead));
        SitesUi.options(activity, "Imagens lidas · " + urls.size(), options);
    }

    private List<CollectedImage> collected(List<String> urls) {
        List<CollectedImage> out = new ArrayList<>();
        String page = web.getUrl() == null ? curUrl : web.getUrl();
        for (String u : urls) {
            out.add(new CollectedImage(u, page));
        }
        return out;
    }

    private void clearRead() {
        read.clear();
        refreshReadUi();
    }

    private void refreshReadUi() {
        if (activity == null) {
            return;
        }
        int text = SitesUi.textColor(activity);
        int accent = SitesUi.accentColor(activity);
        readAction.setText(reading
                ? "Pausar · " + read.size()
                : (read.isEmpty()
                        ? "Ler imagens"
                        : "Retomar · " + read.size()));
        readAction.setTextColor(reading ? accent : text);
        downloadAction.setText(read.isEmpty()
                ? "Baixar" : "Baixar (" + read.size() + ")");
        downloadAction.setTextColor(read.isEmpty()
                ? SitesUi.withAlpha(text, 0.55f) : accent);
        chip.setText(reading
                ? "Parar · " + read.size()
                : "Retomar · " + read.size());
        if (!read.isEmpty() || reading) {
            chip.setVisibility(View.VISIBLE);
        }
    }

    /** Menu discreto do site ("Mais"): o resto das funções do DrawingV. */
    private void showMoreOptions() {
        final String pageUrl = web.getUrl() == null ? curUrl : web.getUrl();
        List<SitesUi.Option> options = new ArrayList<>();
        options.add(new SitesUi.Option("Recarregar página", null,
                () -> {
                    positions.put(curUrl, web.getScrollY());
                    expectRestore = true;
                    web.reload();
                }));
        if (web.canGoForward()) {
            options.add(new SitesUi.Option("Avançar", null,
                    () -> {
                        if (web.canGoForward()) {
                            expectRestore = true;
                            web.goForward();
                        }
                    }));
        }
        options.add(new SitesUi.Option("Copiar link da página", pageUrl,
                () -> copyText(pageUrl, "Link copiado")));
        options.add(new SitesUi.Option("Abrir no navegador do aparelho", null,
                () -> {
                    try {
                        activity.startActivity(new Intent(
                                Intent.ACTION_VIEW, Uri.parse(pageUrl)));
                    } catch (Exception e) {
                        toast("Sem navegador no aparelho");
                    }
                }));
        options.add(new SitesUi.Option(adBlock.get()
                        ? "Anúncios bloqueados: sim"
                        : "Anúncios bloqueados: não",
                "Toque para " + (adBlock.get() ? "desligar" : "ligar")
                        + " neste site",
                () -> {
                    boolean now = !adBlock.get();
                    adBlock.set(now);
                    site = site.withAdBlock(now);
                    SiteStore.get(ctxWrapper).updateSite(site);
                    toast(now
                            ? "Bloqueio de anúncios ligado neste site"
                            : "Bloqueio de anúncios desligado neste site");
                    positions.put(curUrl, web.getScrollY());
                    expectRestore = true;
                    web.reload();
                }));
        DownloadQueue queue = DownloadQueue.get(ctxWrapper);
        if (queue.isBusy()) {
            options.add(new SitesUi.Option(
                    "Cancelar download (" + queue.pendingCount()
                            + " restante(s))",
                    "Para o lote em andamento e descarta os aguardando",
                    () -> {
                        DownloadQueue.get(ctxWrapper).cancel();
                        toast("Download cancelado");
                    }));
        }
        options.add(new SitesUi.Option("Voltar à lista de sites",
                "Sem perder o caminho: reabrir volta a esta página",
                this::exitToList));
        SitesUi.options(activity, "Funções do site", options);
    }

    private void copyText(String text, String toastMsg) {
        try {
            ClipboardManager cm = (ClipboardManager) ctxWrapper
                    .getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("link", text));
            }
            toast(toastMsg);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Clientes da WebView
    // ------------------------------------------------------------------

    private void installClients() {
        web.setDownloadListener((u, ua, cd, mime, len) -> {
            if (u == null || !(u.startsWith("http://")
                    || u.startsWith("https://"))) {
                toast("Esse download o site gera dentro da página "
                        + "e não dá para baixar direto");
                return;
            }
            if (callback != null) {
                callback.onDownload(
                        Arrays.asList(ImageCollector.upgrade(u)), null);
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v,
                                                    WebResourceRequest r) {
                String u = r.getUrl() == null ? "" : r.getUrl().toString();
                String scheme = r.getUrl() == null ? "" : r.getUrl().getScheme();
                if ("http".equals(scheme) || "https".equals(scheme)
                        || "about".equals(scheme)) {
                    return false; // dentro do app
                }
                // Esquemas de fora (telefone, e-mail, mapa, outro app):
                // abre no app certo em vez de página de erro.
                if (scheme != null && Arrays.asList("tel", "mailto", "sms",
                        "smsto", "geo", "market", "whatsapp", "tg", "intent")
                        .contains(scheme)) {
                    try {
                        Intent out = "intent".equals(scheme)
                                ? Intent.parseUri(u, Intent.URI_INTENT_SCHEME)
                                : new Intent(Intent.ACTION_VIEW, Uri.parse(u));
                        out.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ctxWrapper.startActivity(out);
                    } catch (Exception e) {
                        toast("Nenhum app no aparelho abre esse link");
                    }
                    return true;
                }
                return true; // javascript:, data:, file:, blob: não navegam
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView v, WebResourceRequest r) {
                // FORA da thread da tela: tocar na WebView aqui derruba
                // o processo (crash em qualquer site no DrawingV). Só o
                // pedido + snapshot do domínio da página.
                try {
                    if (adBlock.get() && r != null && !r.isForMainFrame()
                            && r.getUrl() != null) {
                        String hostName = r.getUrl().getHost();
                        String ph = pageHost.get();
                        if (hostName != null && !hostName.equalsIgnoreCase(ph)
                                && AdBlock.isBlocked(hostName)) {
                            return AdBlock.emptyResponse();
                        }
                    }
                } catch (Throwable ignored) {
                    // Bloqueador nunca derruba o site.
                }
                return null;
            }

            @Override
            public void onPageStarted(WebView v, String u, Bitmap fav) {
                onUrlChanged(u);
            }

            @Override
            public void doUpdateVisitedHistory(WebView v, String u,
                                               boolean reload) {
                onUrlChanged(u);
            }

            @Override
            public void onPageFinished(WebView v, String u) {
                renderFails = 0; // carregou: zera o teto de recarga
                // Restauração de rolagem só nossa: a do navegador
                // brigando com a nossa era parte dos saltos.
                try {
                    v.evaluateJavascript(
                            "try{history.scrollRestoration='manual'}catch(e){}",
                            null);
                } catch (Throwable ignored) {
                }
                if (u != null && u.equals(curUrl) && expectRestore) {
                    expectRestore = false;
                    scheduleRestore(u);
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView v,
                                               RenderProcessGoneDetail d) {
                // Teto + respiro: recarregar página pesada sem limite
                // vira loop de crash. Estourou: destrói e sai; reabrir
                // o site cria navegador novo e limpo.
                long now = System.currentTimeMillis();
                if (now - renderFailAtMs > 60000) {
                    renderFails = 0;
                }
                renderFailAtMs = now;
                renderFails++;
                if (renderFails > 2) {
                    toast("Esse site derrubou o navegador — "
                            + "reabra para tentar de novo");
                    v.post(() -> {
                        boolean shown = root.isAttachedToWindow();
                        String url = site.url;
                        destroy(url);
                        if (shown && callback != null) {
                            callback.onExitToList();
                        }
                    });
                    return true;
                }
                expectRestore = true;
                v.postDelayed(() -> {
                    if (!destroyed && root.isAttachedToWindow()) {
                        try {
                            v.loadUrl(curUrl);
                        } catch (Throwable ignored) {
                        }
                    }
                }, 600);
                return true;
            }
        });

        // alert/confirm/prompt do site viram AlertDialog do sistema.
        // Fechar sem responder (toque fora/voltar) responde
        // cancelamento ao JavaScript, senão a página trava esperando.
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onReceivedTitle(WebView v, String title) {
                if (title != null && !title.trim().isEmpty()) {
                    pageTitle = title.trim();
                }
            }

            @Override
            public boolean onJsAlert(WebView v, String u, String message,
                                     final JsResult result) {
                jsDialog(message, null, false, ok -> result.confirm(),
                        result::cancel);
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView v, String u, String message,
                                       final JsResult result) {
                jsDialog(message, null, true,
                        ok -> {
                            if (ok) {
                                result.confirm();
                            } else {
                                result.cancel();
                            }
                        }, result::cancel);
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView v, String u, String message,
                                      String def, final JsPromptResult result) {
                jsDialog(message, def == null ? "" : def, true,
                        ok -> {
                            // O texto digitado é lido no fechamento
                            // pelo campo guardado em jsPromptField.
                            if (ok) {
                                result.confirm(jsPromptField == null
                                        ? "" : jsPromptField.getText().toString());
                            } else {
                                result.cancel();
                            }
                        }, result::cancel);
                return true;
            }

            @Override
            public boolean onCreateWindow(WebView v, boolean isDialog,
                                          boolean isUserGesture,
                                          android.os.Message resultMsg) {
                WebView popup;
                try {
                    popup = new WebView(ctxWrapper);
                } catch (Throwable t) {
                    return false;
                }
                popup.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(
                            WebView pv, WebResourceRequest r) {
                        String target = r.getUrl() == null
                                ? "" : r.getUrl().toString();
                        if (target.startsWith("http://")
                                || target.startsWith("https://")) {
                            positions.put(curUrl, web.getScrollY());
                            saveState();
                            web.loadUrl(target);
                        }
                        pv.post(() -> {
                            try {
                                pv.destroy();
                            } catch (Throwable ignored) {
                            }
                        });
                        return true;
                    }
                });
                WebView.WebViewTransport transport =
                        (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(popup);
                resultMsg.sendToTarget();
                return true;
            }
        });

        // Primeiro caminho: clicar e segurar numa imagem específica.
        web.setOnLongClickListener(v -> {
            WebView.HitTestResult r = web.getHitTestResult();
            if (r != null && r.getExtra() != null
                    && (r.getType() == WebView.HitTestResult.IMAGE_TYPE
                    || r.getType() == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE)) {
                final String imgUrl = ImageCollector.upgrade(r.getExtra());
                List<SitesUi.Option> options = new ArrayList<>();
                options.add(new SitesUi.Option("Baixar esta imagem",
                        "Na melhor qualidade que o site oferece",
                        () -> {
                            if (callback != null) {
                                callback.onDownload(
                                        Arrays.asList(imgUrl), null);
                            }
                        }));
                options.add(new SitesUi.Option("Copiar link da imagem",
                        imgUrl, () -> copyText(imgUrl, "Link da imagem copiado")));
                SitesUi.options(activity, "Imagem do site", options);
                return true;
            }
            return false;
        });
    }

    /** Campo do prompt do site em aberto (lido ao confirmar). */
    private EditText jsPromptField;

    /**
     * Diálogo do site: mensagem, campo opcional (prompt) e
     * OK/Cancelar. Responde uma única vez — pelos botões, ou
     * cancelando ao fechar por fora. Sem Activity viva, cancela na
     * hora para a página não travar.
     */
    private void jsDialog(String message, String promptValue,
                          boolean withCancel,
                          final java.util.function.Consumer<Boolean> answer,
                          final Runnable onCancel) {
        if (activity == null || activity.isFinishing()
                || activity.isDestroyed()) {
            if (onCancel != null) {
                onCancel.run();
            }
            return;
        }
        final AtomicBoolean answered = new AtomicBoolean(false);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(pageTitle.isEmpty()
                        ? SiteItem.hostOf(site.url) : pageTitle)
                .setMessage(message == null ? "" : message)
                .setOnCancelListener(d -> {
                    if (answered.compareAndSet(false, true)
                            && onCancel != null) {
                        onCancel.run();
                    }
                })
                .setPositiveButton("OK", (d, w) -> {
                    if (answered.compareAndSet(false, true)) {
                        answer.accept(true);
                    }
                });
        if (withCancel) {
            builder.setNegativeButton("Cancelar", (d, w) -> {
                if (answered.compareAndSet(false, true)) {
                    answer.accept(false);
                }
            });
        }
        jsPromptField = null;
        if (promptValue != null) {
            jsPromptField = SitesUi.field(activity, "", promptValue,
                    InputType.TYPE_CLASS_TEXT);
            LinearLayout wrap = new LinearLayout(activity);
            wrap.setOrientation(LinearLayout.VERTICAL);
            int pad = SitesUi.dp(activity, 20);
            wrap.setPadding(pad, SitesUi.dp(activity, 4), pad, 0);
            wrap.addView(jsPromptField, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            builder.setView(wrap);
        }
        builder.show();
    }

    private void installTouchAndScroll(final Context ctx) {
        final float[] downY = {0};
        final boolean[] moving = {false};
        final long[] flingUntil = {0};
        web.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downY[0] = e.getY();
                moving[0] = false;
                restoreGen++; // dedo manda: restauração para
            } else if (action == MotionEvent.ACTION_MOVE) {
                if (Math.abs(e.getY() - downY[0]) > SitesUi.dp(ctx, 8)) {
                    moving[0] = true;
                }
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                if (moving[0]) {
                    flingUntil[0] = System.currentTimeMillis() + 1400;
                    lastY = web.getScrollY();
                    positions.put(curUrl, lastY);
                    saveState();
                }
                moving[0] = false;
            }
            return false;
        });
        web.setOnScrollChangeListener((v, x, y, ox, oy) -> {
            boolean gesture = moving[0]
                    || System.currentTimeMillis() < flingUntil[0];
            if (!gesture) {
                return;
            }
            // Salto seco p/ o topo vindo de fundo = reset do site,
            // não gesto dele: não apaga o ponto fundo.
            if (y == 0 && lastY > 600
                    && Math.abs(y - lastY) > Math.max(900, web.getHeight())) {
                return;
            }
            lastY = y;
            positions.put(curUrl, y);
            long now = System.currentTimeMillis();
            if (now - lastSaveMs > 800) {
                lastSaveMs = now;
                SiteStore.get(ctx).saveScroll(curUrl, y);
            }
        });
    }

    // ------------------------------------------------------------------
    // Visual
    // ------------------------------------------------------------------

    private TextView barAction(Context ctx, String label,
                               View.OnClickListener click) {
        TextView tv = SitesUi.text(ctx, label, 14,
                SitesUi.textColor(ctx), false);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tv.setPadding(SitesUi.dp(ctx, 8), SitesUi.dp(ctx, 12),
                SitesUi.dp(ctx, 8), SitesUi.dp(ctx, 12));
        tv.setClickable(true);
        tv.setFocusable(true);
        SitesUi.touchBackground(tv);
        tv.setOnClickListener(click);
        return tv;
    }

    /** Reaplica as cores do tema à barra e ao chip (site retido). */
    private void refreshTheme() {
        if (activity == null) {
            return;
        }
        int bg = SitesUi.backgroundColor(activity);
        int text = SitesUi.textColor(activity);
        bar.setBackgroundColor(SitesUi.withAlpha(bg, 0.92f));
        chip.setBackground(SitesUi.rounded(
                SitesUi.withAlpha(bg, 0.92f), 999f, activity));
        chip.setTextColor(text);
        backAction.setTextColor(text);
        moreAction.setTextColor(text);
        web.setBackgroundColor(bg);
    }
}
