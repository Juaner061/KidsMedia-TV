package org.kidsmediatv.app;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MVP v0.1 本地意图路由(零 LLM, 纯规则)
 * PLAY_LOCAL / PAUSE / RESUME / NEXT / VOLUME_UP / VOLUME_DOWN / TELL_STORY / UNKNOWN
 */
public final class LocalIntentRouter {

    private static final Pattern[] PLAY_PATTERNS = {
            Pattern.compile("(?:我要看|给我放|帮我放|放一下|播放|来点|来一首|看)(?:一集|一个|一部|点|些)?(.+)$"),
            Pattern.compile("^放(.+)$"),
    };
    private static final Pattern[] STORY_PATTERNS = {
            Pattern.compile("(?:给我)?讲(?:一个|个)?(.+?)(?:的)?(?:睡前)?故[事]"),
            // 兜底: ASR 常丢尾词("讲一个小恐龙故事"→"讲一个小恐龙。"), 只要"讲"开头就按故事处理
            Pattern.compile("^(?:给我)?讲(?:一个|个|下)?(.+)$"),
    };
    // ASR 转写常有字级瑕疵("继继继继播放"/"识下一集"/"暂继续播放小"), 控制类指令用包含式模糊匹配
    private static final Pattern STOP_FUZZY = Pattern.compile("(?:关闭播放|停止播放|退出播放|不看了|关掉|关闭|停止|退出|别放)");
    private static final Pattern PAUSE_FUZZY = Pattern.compile("(?:暂停|停一下|停下|先停)");
    private static final Pattern RESUME_FUZZY = Pattern.compile("(?:继续|接着|继继|续播|续放|播下去|恢复)");
    private static final Pattern NEXT_EP_FUZZY = Pattern.compile("(?:下一?集|换一?集|下一?话)");
    private static final Pattern NEXT_LOOSE_FUZZY = Pattern.compile("(?:下一个|下个)");
    private static final Pattern PLAY_PREFIX = Pattern.compile("(?:我要看|给我放|帮我放|放一下|播放|来点|来一首|看|放|唱)");

    public static MediaIntent parse(String raw) {
        String s = raw == null ? "" : raw.trim();
        s = s.replaceAll("^[，。, ?？!！、；;：:]+", "").trim();
        // "从头播放/重头播放 XXX": 先剥前缀, 否则 PLAY_PATTERNS 的 matches() 全串匹配不命中
        boolean fromStart = s.contains("从头") || s.contains("重头");
        if (fromStart) s = s.replace("从头", "").replace("重头", "").trim();
        // "随机播放/随便放 XXX": 随机起点 (P0-13.2.1)
        boolean random = s.startsWith("随机") || s.startsWith("随便");
        if (random) s = s.replaceFirst("^(随机|随便)", "").trim();
        String n = AssistantEngine.normalize(s);
        if (n.isEmpty()) return new MediaIntent("UNKNOWN", null);

        // --- 播放控制类(短指令, 优先精确匹配) ---
        if (n.equals("暂停") || n.equals("停") || n.equals("停一下") || n.equals("暂停播放"))
            return new MediaIntent("PAUSE", null);
        if (n.equals("关闭播放") || n.equals("停止播放") || n.equals("关掉") || n.equals("别放了")
                || n.equals("关闭") || n.equals("停止") || n.equals("不看了") || n.equals("退出播放"))
            return new MediaIntent("STOP", null);
        if (n.equals("继续") || n.equals("继续播放") || n.equals("播下去") || n.equals("接着放") || n.equals("接着播"))
            return new MediaIntent("RESUME", null);
        if (n.equals("下一集") || n.equals("下一个") || n.equals("换一集") || n.equals("下集"))
            return new MediaIntent("NEXT", null);

        // --- 控制类模糊匹配(先于播放/故事: 避免被转写噪声吞掉) ---
        if (STOP_FUZZY.matcher(n).find())
            return new MediaIntent("STOP", null);
        if (PAUSE_FUZZY.matcher(n).find())
            return new MediaIntent("PAUSE", null);
        if (RESUME_FUZZY.matcher(n).find())
            return new MediaIntent("RESUME", null);
        // --- 绘本翻页 (AppCore 仅在绘本会话中拦截执行, 其余场景当 UNKNOWN) ---
        if (n.equals("下一页") || n.equals("翻页") || n.equals("往后翻") || n.equals("下一张"))
            return new MediaIntent("BOOK_NEXT", null);
        if (n.equals("上一页") || n.equals("翻回去") || n.equals("往前翻") || n.equals("上一张"))
            return new MediaIntent("BOOK_PREV", null);
        if (n.equals("不看了") || n.equals("合上书") || n.equals("不读了") || n.equals("退出绘本"))
            return new MediaIntent("BOOK_EXIT", null);
        // "翻到第N页"
        java.util.regex.Matcher gm = java.util.regex.Pattern
                .compile("翻到第([一二三四五六七八九十0-9]+)页").matcher(s);
        if (gm.find())
            return new MediaIntent("BOOK_GOTO", gm.group(1));
        // "下一集"类无歧义直接命中; "下一个"仅在无播放前缀时才算(避免吞掉"放下一个视频")
        if (NEXT_EP_FUZZY.matcher(n).find() || (NEXT_LOOSE_FUZZY.matcher(n).find() && !PLAY_PREFIX.matcher(n).find()))
            return new MediaIntent("NEXT", null);

        boolean hasDa = n.contains("大声") || n.contains("声音大") || n.contains("音量大");
        boolean hasXiao = n.contains("小声") || n.contains("声音小") || n.contains("音量小");
        if (hasDa) return new MediaIntent("VOLUME_UP", null);
        if (hasXiao) return new MediaIntent("VOLUME_DOWN", null);

        // --- 讲故事(先于播放: 含"讲...故事") ---
        for (Pattern p : STORY_PATTERNS) {
            Matcher m = p.matcher(s);
            if (m.find()) {
                String topic = m.group(1);
                if (topic != null && topic.length() >= 1) {
                    return new MediaIntent("TELL_STORY", "讲一个" + topic + "的睡前故事");
                }
            }
        }
        if (n.contains("讲故事") || n.contains("讲个故事") || n.contains("睡前故事"))
            return new MediaIntent("TELL_STORY", "讲一个温馨的睡前故事");

        // --- 播放本地媒体 ---
        for (Pattern p : PLAY_PATTERNS) {
            Matcher m = p.matcher(s);
            if (m.matches()) {
                String q = m.group(1);
                if (q != null) {
                    q = q.replaceAll("(?:的)?(?:视频|动画|动画片|儿歌|歌曲)$", "").trim();
                    if (!q.isEmpty()) {
                        MediaIntent it = new MediaIntent("PLAY_LOCAL", q);
                        it.fromStart = fromStart;   // P10: "从头播放" 忽略断点
                        it.random = random;         // 随机起点
                        return it;
                    }
                }
            }
        }

        return new MediaIntent("UNKNOWN", null);
    }
}
