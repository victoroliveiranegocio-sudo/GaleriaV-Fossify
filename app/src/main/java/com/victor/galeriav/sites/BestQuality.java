package com.victor.galeriav.sites;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Melhor qualidade possível a partir da URL que o site mostrou.
 *
 * <p>Base portada do DrawingV ({@code sites/ImageCollector.upgrade})
 * via GaleriaV (download/BestQuality):
 * Pinterest {@code originals}, WordPress/Shopify sem sufixo de tamanho,
 * Blogger/Google {@code s0}, {@code thumb -> full}. Acrescentados no
 * GaleriaV: googleusercontent {@code =sNNN -> =s0}, Twitter/X
 * ({@code name=orig} / {@code :orig}), Wikimedia sem {@code /thumb/} e,
 * no Pinterest, um degrau intermediário {@code 736x} entre o
 * {@code originals} e a miniatura original.
 *
 * <p>Nenhuma transformação é garantida: URL assinada (Instagram/Facebook,
 * por exemplo) pode recusar a versão alterada. Por isso quem baixa usa
 * {@link #candidates(String)} em ordem e cai para a URL original se a
 * versão grande falhar — nunca se perde a imagem por tentar melhorar,
 * e nunca se baixa miniatura se o original estiver acessível.
 */
public final class BestQuality {

    private BestQuality() {
    }

    /**
     * URL na maior qualidade conhecida para o padrão detectado.
     * Sem padrão conhecido, devolve a própria URL.
     */
    public static String upgrade(String url) {
        if (url == null) {
            return "";
        }
        String o = url.trim();
        // Pinterest: qualquer tamanho conhecido -> originals.
        o = o.replaceAll("/(236x|474x|564x|736x)/", "/originals/");
        o = o.replaceAll("(?i)(i\\.pinimg\\.com/)(?:\\d+x|\\d+x\\d+|originals)/",
                "$1originals/");
        // WordPress / Shopify: remove o sufixo -LARGURAxALTURA / _LARGURAxALTURA.
        o = o.replaceAll("-(\\d{2,4})x(\\d{2,4})(\\.(jpe?g|png|webp|gif))", "$3");
        o = o.replaceAll("_(\\d{2,4})x(\\d{2,4})(\\.(jpe?g|png|webp|gif))", "$3");
        // Blogger: /sNNN/ ou /sNNN-c/ -> /s0/ (tamanho original).
        o = o.replaceAll("/s\\d{2,4}(-c)?/", "/s0/");
        // googleusercontent (lh3/lh4...): =wNNN-hNNN-flags ou =sNNN -> =s0.
        o = o.replaceAll("=w\\d{2,5}(-h\\d{2,5})?(-[a-z0-9]+)*$", "=s0");
        o = o.replaceAll("=s\\d{2,5}(-[a-z0-9]+)*$", "=s0");
        // Genéricos: /thumb/ -> /full/ e sufixo _thumb/-thumb fora.
        o = o.replaceAll("(?i)/thumbs?/", "/full/");
        o = o.replaceAll("(?i)([_-])thumb(\\.(jpe?g|png|webp|gif))", "$2");
        // Twitter/X: name=small/medium/large/NNNxNNN -> name=orig;
        // sufixo antigo :small/:medium/:thumb -> :orig.
        if (o.contains("pbs.twimg.com")) {
            o = o.replaceAll("([?&]name=)(small|medium|large|\\d+x\\d+)", "$1orig");
            o = o.replaceAll(":(small|medium|thumb)(\\?|#|$)", ":orig$2");
        }
        // Wikimedia: .../thumb/a/ab/Nome.jpg/320px-Nome.jpg -> .../a/ab/Nome.jpg
        if (o.contains("upload.wikimedia.org") && o.contains("/thumb/")) {
            o = o.replaceAll("/thumb/(.+)/[^/]+$", "/$1");
        }
        return o;
    }

    /**
     * Tentativas em ordem, da melhor para a original, sem repetição:
     * {@code [upgrade, (736x do Pinterest), original]}.
     */
    public static List<String> candidates(String url) {
        List<String> out = new ArrayList<>(3);
        if (url == null) {
            return out;
        }
        String original = url.trim();
        String upgraded = upgrade(original);
        if (!upgraded.isEmpty() && !upgraded.equals(original)) {
            out.add(upgraded);
            // Degrau intermediário do Pinterest: se o originals não
            // existir (pin antigo), 736x ainda é bem maior que a
            // miniatura que a página mostrou.
            if (upgraded.contains("i.pinimg.com/originals/")
                    && !original.contains("/736x/")) {
                String mid = original.replaceAll(
                        "(?i)(i\\.pinimg\\.com/)(?:\\d+x|\\d+x\\d+)/", "$1736x/");
                if (!mid.equals(original) && !out.contains(mid)) {
                    out.add(mid);
                }
            }
        }
        if (!original.isEmpty() && !out.contains(original)) {
            out.add(original);
        }
        return out;
    }

    /**
     * Chave de deduplicação: esquema e host em minúsculas, porta padrão
     * removida, fragmento fora. Caminho e query ficam intactos de
     * propósito — query pode ser assinatura ou diferenciar imagens
     * (lição do DrawingV: cortar a query juntava imagens diferentes).
     */
    public static String normalize(String url) {
        if (url == null) {
            return "";
        }
        String u = url.trim();
        int hash = u.indexOf('#');
        if (hash >= 0) {
            u = u.substring(0, hash);
        }
        try {
            URI uri = new URI(u);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return u;
            }
            scheme = scheme.toLowerCase(Locale.ROOT);
            host = host.toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = ("http".equals(scheme) && port == 80)
                    || ("https".equals(scheme) && port == 443);
            StringBuilder b = new StringBuilder();
            b.append(scheme).append("://");
            if (uri.getRawUserInfo() != null) {
                b.append(uri.getRawUserInfo()).append('@');
            }
            b.append(host);
            if (port >= 0 && !defaultPort) {
                b.append(':').append(port);
            }
            if (uri.getRawPath() != null) {
                b.append(uri.getRawPath());
            }
            if (uri.getRawQuery() != null) {
                b.append('?').append(uri.getRawQuery());
            }
            return b.toString();
        } catch (Exception e) {
            return u;
        }
    }
}
