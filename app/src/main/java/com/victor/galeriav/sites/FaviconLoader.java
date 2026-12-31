package com.victor.galeriav.sites;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ImageView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Favicon dos sites salvos, extraído da tela de Sites do GaleriaV
 * (ui/sites/SitesScreen.loadFavicon): cache em memória e em disco
 * ({@code files/favicons}), timeout curto, teto de bytes e marca de
 * falha de 7 dias para não tentar baixar de novo a cada abertura
 * quando o site não tem favicon legível. Fora da thread principal;
 * enquanto não carrega (ou se não há), fica a inicial do nome.
 */
final class FaviconLoader {

    private FaviconLoader() {
    }

    private static final long MAX_FAVICON_BYTES = 256L * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final ExecutorService POOL =
            Executors.newFixedThreadPool(2, new ThreadFactory() {
                private final AtomicInteger seq = new AtomicInteger(1);

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r,
                            "galeriav-favicon-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            });

    private static final Set<String> IN_FLIGHT =
            Collections.synchronizedSet(new HashSet<String>());

    private static final Map<String, Bitmap> MEM = Collections.synchronizedMap(
            new LinkedHashMap<String, Bitmap>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
                    return size() > 80;
                }
            });

    /**
     * Carrega o favicon do domínio em {@code iv} e esconde o glifo da
     * inicial quando chega. A tag da vista guarda o domínio para uma
     * resposta atrasada não pintar na linha errada.
     */
    static void load(final Context ctx, final String hostName,
                     final ImageView iv, final View glyph) {
        if (hostName == null || hostName.isEmpty()) {
            return;
        }
        iv.setTag(hostName);
        Bitmap mem = MEM.get(hostName);
        if (mem != null) {
            iv.setImageBitmap(mem);
            glyph.setVisibility(View.GONE);
            return;
        }
        final Context app = ctx.getApplicationContext() != null
                ? ctx.getApplicationContext() : ctx;
        POOL.execute(() -> {
            Bitmap bmp = null;
            try {
                File dir = new File(app.getFilesDir(), "favicons");
                if (!dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                String safe = hostName.replaceAll("[^A-Za-z0-9.-]", "_");
                File fav = new File(dir, safe + ".img");
                File miss = new File(dir, safe + ".miss");
                if (fav.exists() && fav.length() > 0
                        && fav.length() <= MAX_FAVICON_BYTES) {
                    bmp = decodeSampled(fav, 96);
                }
                if (bmp == null) {
                    if (fav.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        fav.delete(); // ilegível ou acima do teto
                    }
                    boolean recentMiss = miss.exists()
                            && System.currentTimeMillis() - miss.lastModified()
                            < 7L * 24 * 3600 * 1000;
                    if (!recentMiss && IN_FLIGHT.add(hostName)) {
                        try {
                            for (String path : new String[]{"/favicon.ico",
                                    "/favicon.png", "/apple-touch-icon.png"}) {
                                bmp = fetch(hostName, path, fav);
                                if (bmp != null) {
                                    break;
                                }
                            }
                            if (bmp != null) {
                                //noinspection ResultOfMethodCallIgnored
                                miss.delete();
                            } else {
                                try {
                                    //noinspection ResultOfMethodCallIgnored
                                    miss.createNewFile();
                                    //noinspection ResultOfMethodCallIgnored
                                    miss.setLastModified(
                                            System.currentTimeMillis());
                                } catch (Exception ignored) {
                                }
                            }
                        } finally {
                            IN_FLIGHT.remove(hostName);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            if (bmp != null) {
                MEM.put(hostName, bmp);
                final Bitmap done = bmp;
                MAIN.post(() -> {
                    if (hostName.equals(iv.getTag())) {
                        iv.setImageBitmap(done);
                        glyph.setVisibility(View.GONE);
                    }
                });
            }
        });
    }

    private static Bitmap fetch(String hostName, String path, File fav) {
        File tmp = new File(fav.getParentFile(),
                fav.getName() + "." + System.nanoTime() + ".tmp");
        HttpURLConnection cn = null;
        try {
            cn = (HttpURLConnection) new URL("https://" + hostName + path)
                    .openConnection();
            cn.setConnectTimeout(5000);
            cn.setReadTimeout(5000);
            cn.setInstanceFollowRedirects(true);
            cn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
                            + "Chrome/120 Mobile Safari/537.36");
            int code = cn.getResponseCode();
            if (code < 200 || code >= 300) {
                return null;
            }
            if (cn.getContentLengthLong() > MAX_FAVICON_BYTES) {
                return null;
            }
            long total = 0;
            boolean tooBig = false;
            try (InputStream in = cn.getInputStream();
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_FAVICON_BYTES) {
                        tooBig = true;
                        break;
                    }
                    out.write(buf, 0, n);
                }
            }
            if (tooBig || tmp.length() == 0) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return null;
            }
            Bitmap bmp = decodeSampled(tmp, 96);
            if (bmp == null) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return null; // .ico não decodifica: tenta o próximo
            }
            if (!tmp.renameTo(fav)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            return bmp;
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return null;
        } finally {
            if (cn != null) {
                cn.disconnect();
            }
        }
    }

    private static Bitmap decodeSampled(File file, int maxPx) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            int sample = 1;
            while (bounds.outWidth / sample > maxPx
                    || bounds.outHeight / sample > maxPx) {
                sample *= 2;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sample;
            return BitmapFactory.decodeFile(file.getAbsolutePath(), o);
        } catch (Throwable t) {
            return null;
        }
    }
}
