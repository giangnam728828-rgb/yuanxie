package com.yuanxie;

import android.content.Context;

/**
 * 中继地址来源：优先读 build.gradle 里的 resValue（构建时注入），
 * 其次读 values/strings.xml。改服务器只需要改一处。
 */
public class RelayConfig {
    public static String base(Context c) {
        try {
            return c.getString(R.string.relay_base).trim();
        } catch (Exception e) {
            return "";
        }
    }

    public static boolean configured(Context c) {
        String b = base(c);
        return b.startsWith("ws") && !b.contains("YOUR-SUBDOMAIN");
    }
}
