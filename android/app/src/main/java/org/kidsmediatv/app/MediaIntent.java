package org.kidsmediatv.app;

/** 路由结果: type + query (+fromStart: "从头播放" 忽略断点) */
public final class MediaIntent {
    public final String type;
    public final String query;
    public boolean fromStart;
    public boolean random;

    public MediaIntent(String type, String query) {
        this.type = type;
        this.query = query;
    }
}
