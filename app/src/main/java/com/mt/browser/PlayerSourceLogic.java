package com.mt.browser;
import android.net.Uri;import android.webkit.CookieManager;
import androidx.annotation.NonNull;import androidx.annotation.Nullable;
import androidx.media3.common.MimeTypes;
import java.nio.charset.StandardCharsets;import java.util.Locale;import java.util.Map;
/** Player source helpers: MIME detection, origin/cookie, ClearKey JWK building. */
final class PlayerSourceLogic {
    private PlayerSourceLogic(){}
    @NonNull
    static String mimeFromDeclaredType(@Nullable String type) {
        if (type == null) {
            return PlayerActivity.MIME_AUTO;
        }
        if (type.equals(MediaItem.TYPE_HLS)) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (type.equals(MediaItem.TYPE_DASH)) {
            return MimeTypes.APPLICATION_MPD;
        }
        // MP4 and anything else: progressive streams are sniffed by the extractors.
        return PlayerActivity.MIME_AUTO;
    }

    @NonNull
    static String mimeFromUrl(@NonNull String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        Uri uri = Uri.parse(url);
        String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
        if (path.endsWith(".m3u8") || path.contains(".m3u8")) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (path.endsWith(".mpd") || path.contains(".mpd")) {
            return MimeTypes.APPLICATION_MPD;
        }
        // Extension hidden in a query string, e.g. ?file=index.m3u8
        if (lower.contains(".m3u8")) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (lower.contains(".mpd")) {
            return MimeTypes.APPLICATION_MPD;
        }
        return PlayerActivity.MIME_AUTO;
    }

    @Nullable
    static String cookieFor(@Nullable String url) {
        if (url == null) {
            return null;
        }
        try {
            return CookieManager.getInstance().getCookie(url);
        } catch (Exception e) {
            return null;
        }
    }

    @Nullable
    static String originOf(@Nullable String url) {
        if (url == null) {
            return null;
        }
        try {
            Uri uri = Uri.parse(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            int port = uri.getPort();
            return scheme + "://" + host + (port > 0 ? ":" + port : "");
        } catch (Exception e) {
            return null;
        }
    }

    static boolean isHex32(@Nullable String value) {
        if (value == null || value.length() != 32) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.digit(value.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    @NonNull
    static byte[] buildClearKeyJwk(@NonNull Map<String, String> kidToKeyHex) {
        StringBuilder keys = new StringBuilder();
        for (Map.Entry<String, String> entry : kidToKeyHex.entrySet()) {
            if (keys.length() > 0) {
                keys.append(',');
            }
            keys.append("{\"kty\":\"oct\",\"k\":\"")
                    .append(b64url(hexToBytes(entry.getValue())))
                    .append("\",\"kid\":\"")
                    .append(b64url(hexToBytes(entry.getKey())))
                    .append("\"}");
        }
        String json = "{\"keys\":[" + keys + "]}";
        return json.getBytes(StandardCharsets.UTF_8);
    }

    @NonNull
    static byte[] hexToBytes(@NonNull String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return out;
    }

    @NonNull
    static String b64url(@NonNull byte[] data) {
        return android.util.Base64.encodeToString(data,
                android.util.Base64.URL_SAFE
                        | android.util.Base64.NO_PADDING
                        | android.util.Base64.NO_WRAP);
    }

}
