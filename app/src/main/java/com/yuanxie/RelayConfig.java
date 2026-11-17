package com.yuanxie;

import android.content.Context;

/**
 * 中继地址。
 *
 * 以前踩过坑：build.gradle 的 resValue 会覆盖 strings.xml 里的同名条目，
 * 导致改了 xml 却不生效。现在以字符串资源为准，并在代码里再兜一层默认值，
 * 这样即使资源被覆盖也能连上。
 */
public class RelayConfig {

    /** 备用地址，资源里读不到时用这个 */
    private static final String FALLBACK = "wss://relay.yxrelay.dpdns.org";

    /** 最后的兜底：优选域名异常时回退到 Cloudflare 原生域名，保证永远连得上 */
    public static final String ORIGIN_FALLBACK = "wss://yuanxie-relay.2127795416.workers.dev";

    public static String base(Context c) {
        String v = null;
        try {
            v = c.getString(R.string.relay_base);
        } catch (Exception ignored) {}
        if (v == null || v.trim().isEmpty() || v.contains("YOUR-SUBDOMAIN")) {
            v = FALLBACK;
        }
        return v.trim();
    }

    public static boolean configured(Context c) {
        String b = base(c);
        return b.startsWith("ws") && !b.contains("YOUR-SUBDOMAIN");
    }
}
