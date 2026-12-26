package com.claws.dsh.desktop;

/** 桌面端首版：沿用 Android v0.5.3 / versionCode 110；协议常量与手机端一致。 */
public final class DesktopInfo {
    private DesktopInfo() {}
    public static final int VERSION_CODE = 110;
    public static final String VERSION_NAME = "0.5.3";
    public static final String API = "https://api.clawsgo.cn";
    public static final String DISCOVERY_URL =
            "https://3600-0fac9b35-57fc-4db6-85af-402bb29bb491.sandbox.dormice.clawsgo.cn/";
    public static final String LOCAL_DSH_ORIGIN =
            "https://3500-0fac9b35-57fc-4db6-85af-402bb29bb491.sandbox.dormice.clawsgo.cn";
    public static final String LOCAL_AGENT_BASE =
            "https://3400-0fac9b35-57fc-4db6-85af-402bb29bb491.sandbox.dormice.clawsgo.cn";
    public static final String DEFAULT_LOG_URL = "http://192.168.8.67:8123/log";
}
