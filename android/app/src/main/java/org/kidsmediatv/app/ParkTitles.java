package org.kidsmediatv.app;

/** Display labels only. Never change the folder, resolver ID or progress key. */
final class ParkTitles {
    static String episode(String title) {
        String clean = title.replaceAll("(?i)【[^】]*www\\.[^】]*】|\\[超清\\]|[- ]*(超清|高清)?(720|1080)[pP]", "")
                .replaceAll("\\s+", " ").trim();
        return clean.isEmpty() ? title : clean;
    }
    static String series(String title) {
        if (title.matches("(1 20|21 40|41 60|61 80|81 100)"))
            return "英文儿歌 " + title.replace(" ", "–");
        String clean = episode(title).replaceFirst("^\\d{2} +宝宝巴士", "宝宝巴士")
                .replaceFirst("^宝宝巴士(?:启蒙音乐剧之|之| +)", "")
                .replaceFirst("(?i) *(音频 *(mp3|m4a)?)? *(全|共)? *\\d+ *[集首张]$", "").trim();
        return clean.isEmpty() ? title : clean;
    }
}
