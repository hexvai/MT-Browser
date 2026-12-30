package com.mt.browser;

import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java Web App Manifest handling (Phase 4): parse, icon choice, scope
 * derivation and in-scope checks. Parsing reuses the inspector's strict
 * JSON parser so JVM tests cover it without org.json.
 *
 * <p>Honesty note: a saved web app here is a pinned Android shortcut that
 * opens MT Browser in a minimal-chrome mode. It is not a native PWA
 * install and gets no service-worker isolation — storage is the active
 * browser profile's, shared with normal tabs.
 */
final class WebAppLogic {

    private WebAppLogic() {
    }

    static final class Icon {
        String src = "";
        int size; // largest declared edge, 0 when unknown/"any"
        String purpose = "";
        String type = "";
    }

    static final class Manifest {
        String name = "";
        String shortName = "";
        String startUrl = "";
        String scope = "";
        String display = "";
        String themeColor = "";
        String backgroundColor = "";
        String description = "";
        final List<Icon> icons = new ArrayList<>();

        String displayName() {
            return !shortName.isEmpty() ? shortName : name;
        }

        boolean eligible() {
            return !displayName().isEmpty()
                    && (startUrl.startsWith("https://")
                    || startUrl.startsWith("http://"));
        }
    }

    /**
     * Parses manifest JSON, resolving start_url/scope/icons against the
     * manifest URL. Returns null when the JSON is not an object.
     */
    static Manifest parse(String json, String manifestUrl) {
        InspectorLogic.JsonNode root = InspectorLogic.tryParseJson(json);
        if (root == null || root.type != InspectorLogic.JsonNode.Type.OBJECT) {
            return null;
        }
        Manifest manifest = new Manifest();
        manifest.name = text(root, "name").trim();
        manifest.shortName = text(root, "short_name").trim();
        manifest.display = text(root, "display").trim().toLowerCase(Locale.ROOT);
        manifest.themeColor = text(root, "theme_color").trim();
        manifest.backgroundColor = text(root, "background_color").trim();
        manifest.description = text(root, "description").trim();
        manifest.startUrl = resolve(manifestUrl, text(root, "start_url").trim());
        String scope = text(root, "scope").trim();
        manifest.scope = scope.isEmpty()
                ? defaultScope(manifest.startUrl)
                : resolve(manifestUrl, scope);
        InspectorLogic.JsonNode icons = child(root, "icons");
        if (icons != null && icons.type == InspectorLogic.JsonNode.Type.ARRAY) {
            for (InspectorLogic.JsonNode item : icons.values) {
                if (item.type != InspectorLogic.JsonNode.Type.OBJECT) {
                    continue;
                }
                Icon icon = new Icon();
                icon.src = resolve(manifestUrl, text(item, "src").trim());
                icon.purpose = text(item, "purpose").trim()
                        .toLowerCase(Locale.ROOT);
                icon.type = text(item, "type").trim().toLowerCase(Locale.ROOT);
                icon.size = largestSize(text(item, "sizes"));
                if (!icon.src.isEmpty()) {
                    manifest.icons.add(icon);
                }
            }
        }
        return manifest;
    }

    /** Largest edge from a sizes list like "192x192 512x512"; 0 for "any". */
    static int largestSize(String sizes) {
        int best = 0;
        if (sizes == null) {
            return 0;
        }
        for (String part : sizes.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            int x = part.indexOf('x');
            if (x <= 0) {
                continue;
            }
            try {
                int edge = Math.max(Integer.parseInt(part.substring(0, x)),
                        Integer.parseInt(part.substring(x + 1)));
                best = Math.max(best, edge);
            } catch (NumberFormatException ignored) {
            }
        }
        return best;
    }

    /**
     * Best shortcut icon: prefer a raster icon of at least 192px with
     * purpose any/maskable/unspecified; otherwise the largest raster;
     * SVG only when nothing else exists. Null when there are no icons.
     */
    static Icon pickIcon(List<Icon> icons) {
        Icon best = null;
        int bestScore = -1;
        for (Icon icon : icons) {
            boolean svg = icon.type.contains("svg")
                    || icon.src.toLowerCase(Locale.ROOT).endsWith(".svg");
            boolean usablePurpose = icon.purpose.isEmpty()
                    || icon.purpose.contains("any")
                    || icon.purpose.contains("maskable");
            int score = icon.size;
            if (icon.size >= 192) {
                score += 100_000;
            }
            if (usablePurpose) {
                score += 10_000;
            }
            if (svg) {
                score -= 50_000;
            }
            if (score > bestScore) {
                bestScore = score;
                best = icon;
            }
        }
        return best;
    }

    /** Scope defaults to the start_url's directory, per spec. */
    static String defaultScope(String startUrl) {
        try {
            URL url = new URL(startUrl);
            String path = url.getPath();
            int slash = path.lastIndexOf('/');
            String dir = slash >= 0 ? path.substring(0, slash + 1) : "/";
            return new URL(url.getProtocol(), url.getHost(), url.getPort(), dir)
                    .toString();
        } catch (Exception e) {
            return startUrl == null ? "" : startUrl;
        }
    }

    /** True when {@code url} is inside {@code scope} (same origin + prefix). */
    static boolean inScope(String url, String scope) {
        if (url == null || scope == null || scope.isEmpty()) {
            return false;
        }
        try {
            URL target = new URL(url);
            URL base = new URL(scope);
            if (!target.getProtocol().equalsIgnoreCase(base.getProtocol())
                    || !target.getHost().equalsIgnoreCase(base.getHost())
                    || effectivePort(target) != effectivePort(base)) {
                return false;
            }
            String path = target.getPath().isEmpty() ? "/" : target.getPath();
            String scopePath = base.getPath().isEmpty() ? "/" : base.getPath();
            return path.startsWith(scopePath);
        } catch (Exception e) {
            return false;
        }
    }

    private static int effectivePort(URL url) {
        if (url.getPort() != -1) {
            return url.getPort();
        }
        return "https".equalsIgnoreCase(url.getProtocol()) ? 443 : 80;
    }

    static String resolve(String base, String relative) {
        if (relative == null || relative.isEmpty()) {
            return "";
        }
        try {
            return new URL(new URL(base), relative).toString();
        } catch (Exception e) {
            return relative.startsWith("http://")
                    || relative.startsWith("https://") ? relative : "";
        }
    }

    /** Stable shortcut/store id from the start URL. */
    static String idFor(String startUrl) {
        int hash = startUrl == null ? 0 : startUrl.hashCode();
        return "webapp_" + Integer.toHexString(hash & 0x7fffffff);
    }

    private static String text(InspectorLogic.JsonNode node, String key) {
        InspectorLogic.JsonNode value = child(node, key);
        return value == null || value.text == null ? "" : value.text;
    }

    private static InspectorLogic.JsonNode child(InspectorLogic.JsonNode node,
                                                 String key) {
        if (node == null || node.type != InspectorLogic.JsonNode.Type.OBJECT) {
            return null;
        }
        for (int i = 0; i < node.keys.size(); i++) {
            if (key.equals(node.keys.get(i))) {
                return node.values.get(i);
            }
        }
        return null;
    }
}
