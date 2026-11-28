package com.yuanxie;

/**
 * 构建来源标识（A2）。
 *
 * 不同分支会构建出相近的版本号，容易把旧 APK 当成最新 APK。
 * CI 构建时把 GIT_BRANCH / GIT_COMMIT / GITHUB_RUN_NUMBER / BUILD_TIME
 * 注入 BuildConfig（见 app/build.gradle 与 .github/workflows/build.yml），
 * 这里统一拼成一行诊断信息，服务端和协助方界面都能显示。
 *
 * 验收方式：装上 APK 后看「诊断/运行状态」那一行，
 * 分支和 commit 必须与本次修复分支一致，否则说明装错了包。
 */
public final class BuildInfo {

    private BuildInfo() {}

    /** 完整的一行：版本 + 分支 + commit + Run + 构建时间。 */
    public static String line() {
        StringBuilder sb = new StringBuilder("构建 ");
        try {
            sb.append("v").append(com.yuanxie.BuildConfig.VERSION_NAME)
                    .append(" build").append(com.yuanxie.BuildConfig.VERSION_CODE);
        } catch (Throwable t) {
            sb.append("版本未知");
        }
        sb.append(" · 分支 ").append(field("GIT_BRANCH", "unknown"));
        sb.append(" · commit ").append(field("GIT_COMMIT", "unknown").length() > 12
                ? field("GIT_COMMIT", "unknown").substring(0, 12) : field("GIT_COMMIT", "unknown"));
        String run = field("GIT_RUN_NUMBER", "");
        if (!run.isEmpty()) sb.append(" · Run ").append(run);
        String bt = field("BUILD_TIME", "");
        if (!bt.isEmpty()) sb.append(" · ").append(bt);
        return sb.toString();
    }

    private static String field(String name, String fallback) {
        try {
            String v = (String) com.yuanxie.BuildConfig.class.getField(name).get(null);
            return v == null || v.isEmpty() ? fallback : v;
        } catch (Throwable t) {
            return fallback;
        }
    }
}