package org.kidsmediatv.app;

/** 一次搜索命中的媒体集合(系列或单文件) */
public final class MediaCollection {
    public String title;
    public String type;          // series | file
    public int[] indexes;        // 集号
    public String[] titles;      // 集标题
    public String[] paths;       // 相对路径(原始中文)
    public int seasonCount = 1;  // P0-14: 同 canonical 的季目录数 (speculative completeness 用)
}
