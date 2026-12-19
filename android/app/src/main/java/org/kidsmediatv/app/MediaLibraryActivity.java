package org.kidsmediatv.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.util.Log;
import android.text.TextUtils;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/** P0-12 家庭媒体中心: 首页(继续观看/分类) + 系列详情(季/选集). 遥控器优先, 全程序化 View.
 *  播放走 AppCore.playFolder (与语音同一 playback 管线); 语音/overlay 与本页天然共存. */
public class MediaLibraryActivity extends Activity {

    private static final String TAG = AppCore.TVLOG;
    private static final int BG = 0xFF0B0E14;
    private static final int CARD_BG = 0xE6FFFFFF;
    private static final int ACCENT = 0xFF87E9DB;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private LinearLayout homeBox;        // 顶部栏 + 滚动区
    private LinearLayout homeList;       // 各行容器
    private ScrollView homeScroll;       // 首页纵向滚动
    private TextView homeStatus;         // PC 在线状态
    private ScrollView detailScroll;
    private LinearLayout detailBox;
    private boolean onDetail = false;
    private LibraryApi.Library data;
    private String pendingFocusId;       // BACK 回首页时恢复焦点
    private String detailId;             // 当前详情 family
    private JSONObject detailSeason;     // 当前选中季
    private boolean loading = false;
    private boolean active;
    private int retrySeconds = 2;
    private int generation;
    private final Runnable refreshTask = this::refresh;

    private void scheduleRefresh(int seconds) {
        ui.removeCallbacks(refreshTask);
        if (active) ui.postDelayed(refreshTask, seconds * 1000L);
    }
    private boolean gridKeyPending = false;
    private String browseCategory = "animation";
    private int browsePage = 0;
    private static final int COLUMNS = 4;
    private static final int PAGE_SIZE = 3 * COLUMNS;
    private static final int GOLD = 0xFFFFE567;
    private static final int INK = 0xFF142C50;
    private int browsePages = 1;
    private java.util.List<View> gridCards = new java.util.ArrayList<>(); // 当前页卡片, 供贴边翻页定位焦点
    private final java.util.List<View> categoryTabs = new java.util.ArrayList<>();
    private View activeCategoryTab;
    private int pendingEdgeCol = -1;           // >=0: 翻页后按列恢复焦点
    private boolean pendingEdgeLastRow = false; // true: 恢复到新页末行同列

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        BackendConfig.load(this);
        buildUi();
        AppCore.get(this);            // 确保助手/反馈层已初始化
        AssistantService.start(this); // P11: 媒体库打开时语音助手必须在线 (引擎/收音/overlay)
        String cached = LibraryApi.loadCache(this);
        if (cached != null) {
            try { renderHome(LibraryApi.parse(cached), true); } catch (Exception ignore) {}
        }
        if (cached == null) showLoading();
        refresh();
    }

    @Override protected void onResume() {
        super.onResume(); AppCore.get(this).resumed(this);
        active = true;
        if (gridKeyPending) return;
        restoreFocus();
        refresh();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 1 && result == RESULT_OK) {
            generation++;
            loading = false;
            data = null;
            showLoading();
            refresh();
        }
    }

    private void refresh() {
        if (loading) return;
        ui.removeCallbacks(refreshTask);
        final int request = generation;
        loading = true;
        new Thread(() -> {
            try {
                LibraryApi.Library lib = LibraryApi.fetchLibrary();
                ui.post(() -> {
                    if (request != generation || isDestroyed()) return;
                    loading = false;
                    retrySeconds = 2;
                    boolean changed = data == null || !lib.raw.equals(data.raw);
                    data = lib;
                    if (changed) LibraryApi.saveCache(this, lib.raw);
                    if (!onDetail && changed) renderHome(lib, false);
                    setStatus(true);
                    scheduleRefresh(30);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    if (request != generation || isDestroyed()) return;
                    loading = false;
                    scheduleRefresh(retrySeconds);
                    retrySeconds = Math.min(16, retrySeconds * 2);
                    setStatus(false);
                    if (data == null) {
                        String cached = LibraryApi.loadCache(this);
                        if (cached != null) {
                            try { renderHome(LibraryApi.parse(cached), true); } catch (Exception ignore) {}
                            postCenter("小酷暂时连接不上电脑（显示缓存内容）");
                            return;
                        }
                        showOffline();
                    } else {
                        postCenter("小酷暂时连接不上电脑");
                    }
                });
            }
        }, "lib-refresh").start();
    }

    // ================= UI 构建 =================

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE);
        View sky = new View(this);
        sky.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFF309FF9, 0xFF87E3FF}));
        root.addView(sky, new FrameLayout.LayoutParams(-1, dp(218)));

        homeBox = new LinearLayout(this);
        homeBox.setOrientation(LinearLayout.VERTICAL);
        homeBox.setPadding(dp(46), dp(10), dp(46), dp(12));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView star = new ImageView(this);
        star.setImageResource(R.drawable.park_star);
        top.addView(star, new LinearLayout.LayoutParams(dp(98), dp(84)));
        TextView logo = new TextView(this);
        logo.setText(" 小酷乐园");
        logo.setTextColor(Color.WHITE);
        logo.getPaint().setFakeBoldText(true);
        logo.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(32 * 2));
        logo.setTypeface(null, Typeface.BOLD);
        top.addView(logo);
        View stretch = new View(this);
        top.addView(stretch, new LinearLayout.LayoutParams(0, 1, 1));

        homeStatus = new TextView(this);
        homeStatus.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(16 * 2));
        homeStatus.setPadding(dp(10), dp(4), dp(10), dp(4));
        top.addView(homeStatus);
        setStatus(true);

        TextView remote = new TextView(this);
        remote.setText(" 手机遥控 ");
        remote.setTextColor(Color.WHITE);
        remote.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(18 * 2));
        remote.setFocusable(true);
        remote.setClickable(true);
        remote.setPadding(dp(14), dp(4), dp(14), dp(4));
        remote.setOnClickListener(v -> startActivity(new Intent(this, MobileRemotePairActivity.class)));
        remote.setOnFocusChangeListener((v, f) -> v.setBackgroundColor(f ? 0xFF176CB0 : Color.TRANSPARENT));
        top.addView(remote);

        TextView dbg = new TextView(this);
        dbg.setText(" ⚙ 设置 ");
        dbg.setTextColor(Color.WHITE);
        dbg.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(16 * 2));
        dbg.setFocusable(true);
        dbg.setPadding(dp(14), dp(4), dp(14), dp(4));
        dbg.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
                .setTitle("媒体中心设置")
                .setItems(new String[]{"手机遥控与配对", "刷新媒体库", "配置后端与语音"}, (dialog, which) -> {
                    if (which == 0) startActivity(new Intent(this, MobileRemotePairActivity.class));
                    else if (which == 1) refresh();
                    else startActivityForResult(new Intent(this, SettingsActivity.class), 1);
                }).show());
        dbg.setOnFocusChangeListener((v, f) -> v.setBackgroundColor(f ? 0xFF176CB0 : Color.TRANSPARENT));
        top.addView(dbg);
        homeBox.addView(top, new LinearLayout.LayoutParams(-1, -2));

        homeList = new LinearLayout(this);
        homeList.setOrientation(LinearLayout.VERTICAL);
        homeScroll = new FocusScrollView(this, true);
        homeScroll.addView(homeList);
        homeBox.addView(homeScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        root.addView(homeBox, new FrameLayout.LayoutParams(-1, -1));

        detailScroll = new FocusScrollView(this, true);
        detailBox = new LinearLayout(this);
        detailBox.setOrientation(LinearLayout.VERTICAL);
        detailScroll.setBackground(PastelSky.create(getResources()));
        detailBox.setPadding(dp(60), dp(16), dp(60), dp(30));
        detailScroll.addView(detailBox);
        detailScroll.setVisibility(View.GONE);
        root.addView(detailScroll, new FrameLayout.LayoutParams(-1, -1));

        setContentView(root);
    }

    private void setStatus(boolean online) {
        if (homeStatus == null) return;
        homeStatus.setText(online ? "● 在线" : "● 离线");
        homeStatus.setTextColor(online ? Color.WHITE : 0xFF882433);
    }

    private void showLoading() {
        homeList.removeAllViews();
        TextView t = new TextView(this);
        t.setText("正在加载媒体库…");
        t.setTextColor(INK);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(22 * 2));
        t.setPadding(dp(10), dp(30), 0, 0);
        homeList.addView(t);
    }

    private void showOffline() {
        homeList.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        TextView t = new TextView(this);
        t.setText("小酷暂时连接不上电脑");
        t.setTextColor(INK);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(26 * 2));
        box.addView(t, new LinearLayout.LayoutParams(-2, -2));
        TextView hint = new TextView(this);
        hint.setText("电脑端启动后会自动重试，首次使用请选择连接电脑");
        hint.setTextColor(INK);
        hint.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(18 * 2));
        hint.setGravity(Gravity.CENTER);
        box.addView(hint, new LinearLayout.LayoutParams(-2, -2));
        TextView retry = mkButton("重 试");
        retry.setOnClickListener(v -> { showLoading(); refresh(); });
        TextView pair = mkButton("连接电脑");
        pair.setOnClickListener(v -> startActivityForResult(new Intent(this, SettingsActivity.class), 1));
        box.addView(pair, new LinearLayout.LayoutParams(-2, -2));
        pair.requestFocus();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(30);
        box.addView(retry, lp);
        homeList.addView(box, new LinearLayout.LayoutParams(-1, -2));
        homeList.setGravity(Gravity.CENTER_VERTICAL);
    }

    // ================= 首页渲染 =================

    private void renderHome(LibraryApi.Library lib, boolean fromCache) {
        View focused = getCurrentFocus();
        Object tag = focused == null ? null : focused.getTag();
        String focusedCategory = tag instanceof String && ((String) tag).startsWith("tab:")
                ? ((String) tag).substring(4) : null;
        renderHome(lib, fromCache, focusedCategory);
    }

    private void selectBrowseCategory(String key) {
        if (onDetail || data == null || key.equals(browseCategory)) return;
        browseCategory = key;
        browsePage = 0;
        pendingFocusId = null;
        pendingEdgeCol = -1;
        renderHome(data, false, key);
        if ("favorites".equals(key)) refresh();
    }

    private void renderHome(LibraryApi.Library lib, boolean fromCache, String focusedCategory) {
        if (onDetail) return;
        data = lib;
        View focused = getCurrentFocus();
        if (focused != null && focused.getTag() instanceof String && ((String) focused.getTag()).startsWith("card:")) pendingFocusId = (String) focused.getTag();
        covers.getQueue().clear();
        homeList.removeAllViews();
        homeList.setGravity(Gravity.TOP);
        if (fromCache) setStatus(false);

        String[] keys = {"continue","favorites","animation","songs","audio","book","other","all"};
        String[] labels = {"继续看","收藏","动画","儿歌","故事","绘本","其他","全部"};
        int[] icons = {R.drawable.park_nav_0,R.drawable.park_nav_1,R.drawable.park_nav_2,R.drawable.park_nav_3,
                R.drawable.park_nav_4,R.drawable.park_nav_5,R.drawable.park_nav_6,R.drawable.park_nav_7};
        java.util.List<JSONObject> items = browseItems(lib, browseCategory);
        browsePages = Math.max(1, (items.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        browsePage = Math.min(browsePage, browsePages - 1);
        LinearLayout tabs = new LinearLayout(this);
        tabs.setGravity(Gravity.CENTER_VERTICAL);
        tabs.setPadding(dp(8), 0, dp(8), 0);
        View tabToFocus = null;
        categoryTabs.clear();
        activeCategoryTab = null;
        for (int i = 0; i < keys.length; i++) {
            final String key = keys[i];
            boolean selected = key.equals(browseCategory);
            TextView tab = mkButton(labels[i]);
            android.graphics.drawable.Drawable icon = getDrawable(icons[i]);
            icon.setBounds(0,0,dp(78),dp(78));
            tab.setCompoundDrawables(null,icon,null,null);
            tab.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(36));
            tab.setIncludeFontPadding(false);
            tab.setSingleLine();
            tab.setPadding(0,0,0,0);
            tab.setTextColor(INK);
            GradientDrawable bg = (GradientDrawable)tab.getBackground();
            bg.setCornerRadii(new float[]{dp(52),dp(52),dp(52),dp(52),0,0,0,0});
            bg.setColor(selected ? Color.WHITE : Color.TRANSPARENT);
            bg.setStroke(0,0);
            tab.setTag("tab:" + key);
            tab.setSelected(selected);
            categoryTabs.add(tab);
            if (selected) activeCategoryTab = tab;
            if (key.equals(focusedCategory) || (focusedCategory == null && selected && items.isEmpty())) {
                tabToFocus = tab;
            }
            tab.setOnFocusChangeListener((v, focusedTab) -> {
                bg.setColor(focusedTab ? GOLD : selected ? Color.WHITE : Color.TRANSPARENT);
                if (focusedTab && !key.equals(browseCategory)) {
                    // Wait until Android finishes moving focus; discard callbacks from an old tab row.
                    v.post(() -> {
                        if (v.isAttachedToWindow() && v.isFocused()) selectBrowseCategory(key);
                    });
                }
            });
            tab.setOnClickListener(v -> selectBrowseCategory(key));
            tabs.addView(tab, new LinearLayout.LayoutParams(0, dp(124), i == 0 ? 1.25f : 1f));
        }
        for (int direction : new int[]{-1,1}) {
            TextView arrow = mkButton(direction < 0 ? "‹" : "›");
            arrow.setContentDescription(direction < 0 ? "上一页" : "下一页");
            arrow.setPadding(0,0,0,0);
            boolean enabled = direction < 0 ? browsePage > 0 : browsePage+1 < browsePages;
            arrow.setEnabled(enabled); arrow.setFocusable(enabled); arrow.setAlpha(enabled ? 1f : .4f);
            arrow.setOnClickListener(v -> changeBrowsePage(direction));
            tabs.addView(arrow, new LinearLayout.LayoutParams(dp(64),dp(64)));
            if (direction < 0) {
                TextView page = new TextView(this);
                page.setGravity(Gravity.CENTER);
                page.setTextColor(INK);
                page.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(19 * 2));
                page.setText((browsePage+1) + " / " + browsePages);
                tabs.addView(page, new LinearLayout.LayoutParams(dp(124),dp(64)));
            }
        }
        homeList.addView(tabs);
        homeList.addView(new View(this),new LinearLayout.LayoutParams(-1,dp(10)));
        java.util.List<View> cards = new java.util.ArrayList<>();
        LinearLayout row = null;
        int end = Math.min(items.size(), (browsePage + 1) * PAGE_SIZE);
        for (int i = browsePage * PAGE_SIZE; i < end; i++) {
            if ((i - browsePage * PAGE_SIZE) % COLUMNS == 0) {
                row = new LinearLayout(this);
                row.setPadding(0, 0, 0, 0); row.setClipChildren(false);
                homeList.addView(row);
            }
            JSONObject f = items.get(i);
            LinearLayout card = "continue".equals(browseCategory)
                    ? makeContinueCard(f.optString("family_id"), f.optString("display_title"), f.optInt("episode_index"), f.optLong("position_ms"), f.optLong("duration_ms"), f.optString("category"), f.optString("folder"))
                    : makeFamilyCard(f.optString("family_id"), f.optString("display_title"), f.optString("category"), f.optJSONObject("progress"), f.optInt("episode_count_total"));
            card.setId(View.generateViewId());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1); lp.rightMargin = dp(4);
            row.addView(card, lp); cards.add(card);
        }
        int remainder = cards.size() % COLUMNS;
        if (row != null && remainder > 0) for (int i = remainder; i < COLUMNS; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, 1, 1); lp.rightMargin = dp(4);
            row.addView(new View(this), lp);
        }
        for (int i = 0; i < cards.size(); i++) {
            View c = cards.get(i);
            c.setNextFocusLeftId(i % COLUMNS > 0 ? cards.get(i - 1).getId() : c.getId());
            c.setNextFocusRightId(i % COLUMNS < COLUMNS - 1 && i + 1 < cards.size() ? cards.get(i + 1).getId() : c.getId());
            if (i >= COLUMNS) c.setNextFocusUpId(cards.get(i - COLUMNS).getId());
            if (i + COLUMNS < cards.size()) c.setNextFocusDownId(cards.get(i + COLUMNS).getId());
            else if (i / COLUMNS < (cards.size() - 1) / COLUMNS) c.setNextFocusDownId(cards.get(cards.size() - 1).getId());
        }
        gridCards = cards;
        if (items.isEmpty()) homeList.addView(subHeader("favorites".equals(browseCategory) ? "在手机遥控的系列详情里点收藏，就会出现在这里" : "此分类暂无资源"));
        homeScroll.scrollTo(0, 0);
        if (tabToFocus != null) {
            // Keep the highlight on the selected tab so repeated LEFT/RIGHT stays in the tab row.
            tabToFocus.requestFocus();
        } else if (pendingEdgeCol >= 0 && !cards.isEmpty()) {
            int target;
            if (pendingEdgeLastRow) {
                int lastRowStart = ((cards.size() - 1) / COLUMNS) * COLUMNS;
                target = Math.min(lastRowStart + pendingEdgeCol, cards.size() - 1);
            } else {
                target = Math.min(pendingEdgeCol, cards.size() - 1);
            }
            final View edgeTarget = cards.get(target);
            homeList.post(() -> edgeTarget.requestFocus());
            pendingEdgeCol = -1; pendingEdgeLastRow = false;
        } else if (pendingFocusId == null || findCardByTag(homeList, pendingFocusId) == null) focusFirstCard();
        else restoreFocus();
    }

    private java.util.List<JSONObject> browseItems(LibraryApi.Library lib, String category) {
        java.util.List<JSONObject> result = new java.util.ArrayList<>();
        JSONArray source = "continue".equals(category) ? lib.continueWatching : lib.families;
        if (source == null) return result;
        for (int i = 0; i < source.length(); i++) {
            JSONObject f = source.optJSONObject(i);
            if (f == null) continue;
            String c = f.optString("category");
            if (("favorites".equals(category) && f.optBoolean("favorite")) || "continue".equals(category) || "all".equals(category) || category.equals(c)
                    || ("audio".equals(category) && "story".equals(c))
                    || ("other".equals(category) && !java.util.Arrays.asList("animation", "songs", "audio", "story", "book").contains(c))) result.add(f);
        }
        if ("animation".equals(category)) {
            java.util.List<String> front = java.util.Arrays.asList("汪汪队立大功","布鲁伊","小猪佩奇","依娜和恰恰","围棋入门动画","YakkaDee 启蒙","布鲁伊迷你剧","Super Simple Songs");
            java.util.Collections.sort(result, (left,right) -> {
                int x = front.indexOf(left.optString("display_title"));
                int y = front.indexOf(right.optString("display_title"));
                return Integer.compare(x < 0 ? 99 : x, y < 0 ? 99 : y);
            });
        }
        return result;
    }

    private void changeBrowsePage(int direction) {
        int page = browsePage + direction;
        if (page < 0 || page >= browsePages || data == null) return;
        browsePage = page; pendingFocusId = null; renderHome(data, false);
    }

    /** Share explicit home navigation between real DPAD and the in-app phone dispatcher. */
    private boolean handleTabDirection(KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        View focus = getCurrentFocus();
        int tab = categoryTabs.indexOf(focus);
        int key = event.getKeyCode();
        if (tab >= 0) {
            if (key == KeyEvent.KEYCODE_DPAD_LEFT && tab > 0) {
                return categoryTabs.get(tab - 1).requestFocus(View.FOCUS_LEFT);
            }
            if (key == KeyEvent.KEYCODE_DPAD_RIGHT && tab + 1 < categoryTabs.size()) {
                return categoryTabs.get(tab + 1).requestFocus(View.FOCUS_RIGHT);
            }
            if (key == KeyEvent.KEYCODE_DPAD_DOWN) {
                return gridCards.isEmpty() || gridCards.get(0).requestFocus(View.FOCUS_DOWN);
            }
        }
        int card = gridCards.indexOf(focus);
        if (key == KeyEvent.KEYCODE_DPAD_UP && browsePage == 0 && card >= 0 && card < COLUMNS
                && activeCategoryTab != null) {
            return activeCategoryTab.requestFocus(View.FOCUS_UP);
        }
        return false;
    }

    /** 贴边翻页: 末行↓/末卡→ 翻下页, 首行↑/首卡← 翻上页, 新页按原列位恢复焦点 */
    private boolean handleGridEdge(int keyCode, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        View focus = getCurrentFocus();
        if (focus == null || gridCards.isEmpty()) return false;
        int idx = gridCards.indexOf(focus);
        if (idx < 0) return false;
        int size = gridCards.size();
        int col = idx % COLUMNS;
        boolean lastRow = idx / COLUMNS == (size - 1) / COLUMNS;
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && lastRow) {
            if (browsePage + 1 >= browsePages) return false; // 末页贴边放行, 系统本就无焦点可移
            pendingEdgeCol = col; pendingEdgeLastRow = false;
            changeBrowsePage(1);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP && idx < COLUMNS && browsePage > 0) {
            pendingEdgeCol = col; pendingEdgeLastRow = true;
            changeBrowsePage(-1);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && idx == size - 1) {
            if (browsePage + 1 >= browsePages) return false;
            pendingEdgeCol = 0; pendingEdgeLastRow = false;
            changeBrowsePage(1);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && idx == 0 && browsePage > 0) {
            pendingEdgeCol = COLUMNS - 1; pendingEdgeLastRow = true;
            changeBrowsePage(-1);
            return true;
        }
        // MTK focus search can stall even with nextFocus IDs; move within the grid explicitly.
        int target = -1;
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && col < COLUMNS - 1 && idx + 1 < size) target = idx + 1;
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && col > 0) target = idx - 1;
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && idx / COLUMNS < (size - 1) / COLUMNS) target = Math.min(idx + COLUMNS, size - 1);
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP && idx >= COLUMNS) target = idx - COLUMNS;
        if (target >= 0) {
            boolean moved = gridCards.get(target).requestFocus();
            Log.i(TAG, "[GRID_NAV] index=" + idx + " target=" + target + " moved=" + moved);
            return true;
        }
        return false;
    }

    /** 进入页面/刷新后默认聚焦第一张内容卡 (遥控器可直接开始导航) */
    private void focusFirstCard() {
        homeList.post(() -> {
            View first = findCardByTag(homeList, null);
            if (first != null) first.requestFocus();
        });
    }

    /** tag 前缀查找: prefix=null 返回第一张 card */
    private static View findCardByTag(ViewGroup group, String prefix) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View c = group.getChildAt(i);
            Object t = c.getTag();
            if (t instanceof String) {
                String ts = (String) t;
                if (prefix == null ? ts.startsWith("card:") : ts.equals(prefix)) return c;
            }
            if (c instanceof ViewGroup) {
                View r = findCardByTag((ViewGroup) c, prefix);
                if (r != null) return r;
            }
        }
        return null;
    }

    private FrameLayout posterBox(int w, int h, String category, String label) {
        FrameLayout poster = new FrameLayout(this);
        int color = categoryColor(category);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(30));
        poster.setBackground(gd);
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(0x66FFFFFF);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(40 * 2));
        t.setTypeface(null, Typeface.BOLD);
        t.setGravity(Gravity.CENTER);
        poster.addView(t, new FrameLayout.LayoutParams(-1, -1));
        poster.setClipToOutline(true);
        return poster;
    }

    private LinearLayout makeFamilyCard(String fid, String title, String category, JSONObject prog, int totalEps) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(9), dp(7), dp(9), dp(5));
        card.setTag("card:family:" + fid);

        FrameLayout poster = posterBox(posterWidth(), posterHeight(), category, categoryEmoji(category));
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        poster.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        card.addView(poster, new LinearLayout.LayoutParams(posterWidth(), posterHeight()));

        TextView cap = new TextView(this);
        cap.setContentDescription(title);
        cap.setText(displayFamily(title));
        cap.setTextColor(INK);
        cap.getPaint().setFakeBoldText(true);
        cap.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(22 * 2));
        cap.setGravity(Gravity.CENTER);
        cap.setIncludeFontPadding(false);
        cap.setTypeface(null, Typeface.BOLD);
        cap.setMaxLines(1);
        if (android.os.Build.VERSION.SDK_INT >= 26) cap.setAutoSizeTextTypeUniformWithConfiguration(dp(30),dp(42),2,0);
        cap.setMinLines(1);
        cap.setEllipsize(TextUtils.TruncateAt.END);
        cap.setPadding(0, dp(4), 0, 0);
        card.addView(cap, new LinearLayout.LayoutParams(posterWidth(), dp(52)));

        wireCard(card, fid, v -> openDetailById(fid, displayFamily(title)));
        loadCoverInto(iv, fid, posterWidth());
        return card;
    }

    private LinearLayout makeContinueCard(String fid, String title, int ep, long posMs, long durMs,
                                          String category, String folder) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(9), dp(7), dp(9), dp(5));
        card.setTag("card:continue:" + folder);

        FrameLayout poster = new FrameLayout(this);
        FrameLayout pbox = posterBox(posterWidth(), posterHeight(), category, categoryEmoji(category));
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        pbox.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        poster.addView(pbox, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.VERTICAL);
        meta.setBackgroundColor(0xB3000000);
        meta.setPadding(dp(10), dp(6), dp(10), dp(8));
        meta.setGravity(Gravity.BOTTOM);
        TextView epText = new TextView(this);
        epText.setText("第 " + ep + " 集");
        epText.setTextColor(Color.WHITE);
        epText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(18 * 2));
        meta.addView(epText);
        if (durMs > 0 && posMs > 0) {
            ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            pb.setMax(100);
            pb.setProgress((int) Math.min(100, posMs * 100 / durMs));
            pb.getProgressDrawable().setTint(ACCENT);
            meta.addView(pb, new LinearLayout.LayoutParams(-1, dp(8)));
        }
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        poster.addView(meta, mlp);
        card.addView(poster, new LinearLayout.LayoutParams(posterWidth(), posterHeight()));

        TextView cap = new TextView(this);
        cap.setContentDescription(title);
        cap.setText(displayFamily(title));
        cap.setTextColor(INK);
        cap.getPaint().setFakeBoldText(true);
        cap.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(22 * 2));
        cap.setGravity(Gravity.CENTER);
        cap.setIncludeFontPadding(false);
        cap.setTypeface(null, Typeface.BOLD);
        cap.setMaxLines(1);
        if (android.os.Build.VERSION.SDK_INT >= 26) cap.setAutoSizeTextTypeUniformWithConfiguration(dp(30),dp(42),2,0);
        cap.setMinLines(1);
        cap.setEllipsize(TextUtils.TruncateAt.END);
        cap.setPadding(0, dp(4), 0, 0);
        card.addView(cap, new LinearLayout.LayoutParams(posterWidth(), dp(52)));

        wireCard(card, fid, v -> AppCore.get(this).playFolder(folder, false, 0));
        loadCoverInto(iv, fid, posterWidth());
        return card;
    }

    private void wireCard(View card, String fid, View.OnClickListener click) {
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setClickable(true);
        FrameLayout poster = (FrameLayout) ((LinearLayout) card).getChildAt(0);
        TextView focusBadge = new TextView(this);
        focusBadge.setText("▶");
        focusBadge.setGravity(Gravity.CENTER);
        focusBadge.setTextColor(INK);
        focusBadge.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(18 * 2));
        GradientDrawable circle = new GradientDrawable();
        circle.setColor(GOLD);
        circle.setShape(GradientDrawable.OVAL);
        focusBadge.setBackground(circle);
        focusBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(dp(54), dp(54), Gravity.BOTTOM | Gravity.RIGHT);
        badgeLp.bottomMargin = dp(16); badgeLp.rightMargin = dp(16);
        poster.addView(focusBadge, badgeLp);
        TextView caption = (TextView) ((LinearLayout) card).getChildAt(1);
        GradientDrawable border = new GradientDrawable();
        border.setColor(Color.TRANSPARENT);
        border.setCornerRadius(dp(30));
        border.setStroke(0, Color.TRANSPARENT);
        poster.setForeground(border);
        card.setOnKeyListener((v, keyCode, ev) -> {
            if (ev.getAction() == KeyEvent.ACTION_DOWN)
                Log.i(TAG, "[KEY] card=" + fid + " keyCode=" + keyCode);
            return false;
        });
        card.setOnFocusChangeListener((v, f) -> {
            if (f && v.getTag() instanceof String) pendingFocusId = (String) v.getTag();
            v.animate().scaleX(f ? 1.018f : 1f).scaleY(f ? 1.018f : 1f).setDuration(140).start();

            border.setStroke(f ? dp(9) : 0, GOLD);
            focusBadge.setVisibility(f ? View.VISIBLE : View.GONE);
            caption.setTypeface(null, Typeface.BOLD);
            caption.setTextColor(INK);
            GradientDrawable tag = new GradientDrawable();
            tag.setCornerRadius(dp(20));
            tag.setColor(f ? GOLD : Color.TRANSPARENT);
            caption.setBackground(tag);
            Log.i(TAG, "[FOCUS_MOVE] " + (f ? "-> " : "<- ") + fid);
        });
        card.setOnClickListener(click);
    }

    private final java.util.concurrent.ThreadPoolExecutor covers = new java.util.concurrent.ThreadPoolExecutor(
            3, 3, 15, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<Runnable>(24),
            new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());

    @Override protected void onDestroy() {
        covers.shutdownNow();
        super.onDestroy();
    }

    private void loadCoverInto(ImageView iv, String fid, int reqW) {
        if (isDestroyed() || isFinishing()) return;
        Bitmap mem = LibraryApi.coverFromMemory(fid);
        if (mem != null) { iv.setImageBitmap(mem); return; }
        iv.setImageBitmap(null);
        covers.execute(() -> {
            if (isDestroyed() || isFinishing()) return;
            final Bitmap bmp = LibraryApi.fetchCover(fid, reqW);
            if (bmp != null) ui.post(() -> iv.setImageBitmap(bmp));
        });
    }

    // ================= 详情页 =================

    private void openDetailById(String familyId, String display) {
        if (!onDetail && getCurrentFocus() != null && getCurrentFocus().getTag() instanceof String) pendingFocusId = (String) getCurrentFocus().getTag();
        detailId = familyId;
        onDetail = true;
        homeBox.setVisibility(View.GONE);
        detailScroll.setVisibility(View.VISIBLE);
        detailBox.removeAllViews();
        TextView loading = new TextView(this);
        loading.setText("正在加载…");
        loading.setTextColor(INK);
        loading.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(22 * 2));
        detailBox.addView(loading);
        Log.i(TAG, "[UI] detail open " + familyId);
        new Thread(() -> {
            try {
                final JSONObject d = LibraryApi.fetchDetail(familyId);
                ui.post(() -> { if (onDetail && detailId.equals(familyId)) renderDetail(d, display); });
            } catch (Exception e) {
                ui.post(() -> { if (onDetail && familyId.equals(detailId)) { postCenter("小酷暂时连接不上电脑"); showHome(); } });
            }
        }, "lib-detail").start();
    }

    private void renderDetail(JSONObject d, String display) {
        detailBox.removeAllViews();
        JSONObject family = d.optJSONObject("family");
        JSONObject season = d.optJSONObject("season");
        JSONArray eps = d.optJSONArray("episodes");
        if (family == null || season == null) return;
        String fid = family.optString("family_id");
        String folder = season.optString("folder");
        String displayTitle = family.optString("display_title");

        // 顶部: 返回
        TextView back = mkButton("← 返回");
        back.setOnClickListener(v -> showHome());
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(back);
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        ImageView mascot = new ImageView(this);
        mascot.setImageResource(R.drawable.park_star);
        bar.addView(mascot, new LinearLayout.LayoutParams(dp(88),dp(78)));
        TextView brand = new TextView(this);
        brand.setText(" 小酷乐园");
        brand.setTextColor(0xFF176CB0);
        brand.setTypeface(null, Typeface.BOLD);
        brand.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(25 * 2));
        bar.addView(brand);
        detailBox.addView(bar);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(20),dp(20),dp(24),dp(20));
        GradientDrawable hero = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x99FFFFFF,0x60FFFFFF,0x30FFFFFF});
        hero.setCornerRadius(dp(36));
        hero.setStroke(dp(2),0x99FFFFFF);
        head.setBackground(hero);
        FrameLayout cover = posterBox(dp(442), dp(249), family.optString("category"), categoryEmoji(family.optString("category")));
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        loadCoverInto(iv, fid, dp(442));
        head.addView(cover, new LinearLayout.LayoutParams(dp(442), dp(249)));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(dp(30), dp(10), 0, 0);
        TextView title = new TextView(this);
        title.setText(displayFamily(displayTitle));
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTextColor(INK);
        title.getPaint().setFakeBoldText(true);
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(34 * 2));
        title.setTypeface(null, Typeface.BOLD);
        info.addView(title);
        boolean pictureBook = "book".equals(family.optString("category"));
        JSONObject prog = season.optJSONObject("progress");
        int curEp = prog == null ? 0 : prog.optInt("episode_index", 0);
        if (curEp == 1 && prog.optLong("position_ms", 0) < 1000) curEp = 0;
        final int resumeEp = curEp;
        int n = eps == null ? 0 : eps.length();
        StringBuilder meta = new StringBuilder();
        if (season.optInt("season", 0) > 0) meta.append(seasonText(season.optString("season"))).append(" · ");
        if (!season.isNull("edition") && season.optString("edition").length() > 0)
            meta.append(season.optString("edition")).append(" · ");
        if (season.isNull("edition") && !season.isNull("language") && !season.optString("language").isEmpty())
            meta.append(season.optString("language")).append(" · ");
        meta.append("共 ").append(season.optInt("episode_count")).append(pictureBook ? " 页" : " 集");
        if (curEp > 0 && !pictureBook) {
            long seconds = prog.optLong("position_ms", 0) / 1000;
            meta.append("     上次看到第 ").append(curEp).append(" 集  ")
                .append(String.format(java.util.Locale.ROOT, "%02d:%02d",seconds/60,seconds%60));
        }
        TextView metaT = new TextView(this);
        metaT.setText(meta.toString());
        metaT.setTextColor(0xFF294669);
        metaT.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(20 * 2));
        metaT.setPadding(0, dp(12), 0, 0);
        info.addView(metaT);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(16), 0, 0);
        TextView cont = mkButton(pictureBook ? "▶ 开始浏览" : curEp > 0
                ? "▶ 继续第 " + curEp + " 集" : n > 1 ? "▶ 播放第 1 集" : "▶ 开始播放");
        styleChoice(cont, true);
        cont.setOnClickListener(v -> AppCore.get(this).playFolder(folder, false, 0));
        cont.post(() -> cont.requestFocus());
        btns.addView(cont);
        TextView fromStart = mkButton(pictureBook ? "↺ 从第一张浏览" : "↺ 从头播放");
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(-2, -2);
        flp.leftMargin = dp(20);
        if (curEp > 0 && !pictureBook) btns.addView(fromStart, flp);
        fromStart.setOnClickListener(v -> AppCore.get(this).playFolder(folder, true, 1));
        if (n > 1 && !pictureBook) {
            TextView random = mkButton("随机一集");
            random.setOnClickListener(v -> AppCore.get(this).playFolder(folder, false, -1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2,-2);
            lp.leftMargin = dp(18);
            btns.addView(random, lp);
        }
        info.addView(btns);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(0, -2);
        ilp.weight = 1;
        head.addView(info, ilp);
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(-1, -2);
        heroLp.topMargin = dp(14);
        detailBox.addView(head, heroLp);

        // 季选择 chips (>1 季)
        JSONArray seasons = family.optJSONArray("seasons");
        if (seasons != null && seasons.length() > 1) {
            LinearLayout seasonLine = new LinearLayout(this);
            seasonLine.setGravity(Gravity.CENTER_VERTICAL);
            seasonLine.addView(subHeader("版本　"));
            LinearLayout chips = new LinearLayout(this);
            chips.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < seasons.length(); i++) {
                JSONObject s = seasons.optJSONObject(i);
                if (s == null) continue;
                boolean cur = s.optString("folder").equals(folder);
                TextView c = mkButton(seasonChipText(s));
                c.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(21 * 2));
                c.setPadding(dp(26),dp(12),dp(26),dp(12));
                styleChoice(c, cur);
                String sid = s.optString("folder");
                c.setOnClickListener(v -> openDetailById(sid, display));
                if (cur) c.post(() -> c.requestRectangleOnScreen(new android.graphics.Rect(0,0,c.getWidth(),c.getHeight()),true));
                LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(-2, -2);
                chipLp.rightMargin = dp(12);
                c.setLayoutParams(chipLp);
                chips.addView(c);
            }
            HorizontalScrollView seasonScroll = new HorizontalScrollView(this);
            seasonScroll.setFocusable(false);
            seasonScroll.addView(chips);
            seasonLine.addView(seasonScroll,new LinearLayout.LayoutParams(0,-2,1));
            detailBox.addView(seasonLine);
        }

        if (pictureBook || n < 2) {
            detailScroll.scrollTo(0,0);
            return;
        }
        LinearLayout rangeLine = new LinearLayout(this);
        rangeLine.setGravity(Gravity.CENTER_VERTICAL);
        rangeLine.addView(subHeader("选集　"));
        LinearLayout ranges = new LinearLayout(this);
        ranges.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        int start = Math.max(0, Math.min(n-1,curEp-1)) / 30 * 30;
        for (int offset = 0; offset < n; offset += 30) {
            final int first = offset;
            TextView range = mkButton((offset + 1) + "–" + Math.min(n, offset + 30));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-2, -2);
            rlp.rightMargin = dp(12);
            ranges.addView(range, rlp);
            styleChoice(range, first == start);
            if (first == start) range.post(() -> {
                if (ranges.getParent() instanceof HorizontalScrollView)
                    ((HorizontalScrollView)ranges.getParent()).scrollTo(range.getLeft(), 0);
            });
            range.setOnClickListener(v -> {
                for (int j=0; j<ranges.getChildCount(); j++)
                    styleChoice((TextView)ranges.getChildAt(j), ranges.getChildAt(j) == v);
                renderEpisodes(grid, folder, eps, first, resumeEp);
                if (grid.getChildCount() > 0) ((ViewGroup)grid.getChildAt(0)).getChildAt(0).requestFocus();
            });
        }
        HorizontalScrollView rangeScroll = new HorizontalScrollView(this);
        rangeScroll.setFocusable(false);
        rangeScroll.addView(ranges);
        if (n > 30) rangeLine.addView(rangeScroll,new LinearLayout.LayoutParams(0,-2,1));
        detailBox.addView(rangeLine);
        detailBox.addView(grid);
        renderEpisodes(grid, folder, eps, start, curEp);
        Log.i(TAG, "[UI] detail rendered " + fid + " eps=" + n);
        detailScroll.post(() -> detailScroll.scrollTo(0, 0));
    }

    private void renderEpisodes(LinearLayout grid, String folder, JSONArray eps, int first, int curEp) {
        grid.removeAllViews();
        grid.setPadding(0, dp(16), 0, 0);
        if (eps == null) return;
        LinearLayout row = null;
        for (int i = first; i < Math.min(eps.length(), first + 30); i++) {
            if ((i - first) % 5 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                // Leave room for the focused card's scale animation, including at the left edge.
                row.setPadding(dp(10), dp(4), dp(10), 0);
                row.setClipToPadding(false);
                row.setClipChildren(false);
                grid.addView(row);
            }
            JSONObject ep = eps.optJSONObject(i);
            int index = ep == null ? i + 1 : ep.optInt("index", i + 1);
            String title = ep == null ? "" : ep.optString("display_title", ep.optString("title", ""));
            row.addView(makeEpisodeCell(folder, index, title, index == curEp ? 1 : 0));
        }
        int remainder = (Math.min(eps.length(), first + 30) - first) % 5;
        if (row != null && remainder > 0) {
            for (int i = remainder; i < 5; i++) {
                LinearLayout.LayoutParams spacer = new LinearLayout.LayoutParams(0, 1, 1);
                spacer.rightMargin = dp(14);
                row.addView(new View(this), spacer);
            }
        }
    }

    private TextView subHeader(String text) {
        TextView h = new TextView(this);
        h.setText(text);
        h.setTextColor(INK);
        h.getPaint().setFakeBoldText(true);
        h.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(22 * 2));
        h.setTypeface(null, Typeface.BOLD);
        h.setPadding(dp(6), dp(20), 0, dp(20));
        return h;
    }

    private LinearLayout makeEpisodeCell(String folder, int index, String epTitle, int state) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable gd = new GradientDrawable();
        final int fill = state == 1 ? 0xFF96EFDA : 0xDDFFFFFF;
        gd.setColor(fill);
        gd.setCornerRadius(dp(25));
        cell.setBackground(gd);
        TextView num = new TextView(this);
        num.setText("第 " + index + " 集");
        num.setTextColor(INK);
        num.getPaint().setFakeBoldText(true);
        num.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(26 * 2));
        num.setTypeface(null,Typeface.BOLD);
        num.setGravity(Gravity.CENTER);
        cell.addView(num);
        TextView name = new TextView(this);
        boolean genericTitle = epTitle.matches("(?i)S[0-9]+E[0-9]+") || epTitle.replace(" ", "").equals("第" + index + "集");
        name.setText(genericTitle ? "" : ParkTitles.episode(epTitle));
        name.setGravity(Gravity.CENTER);
        if (genericTitle || epTitle.isEmpty()) name.setVisibility(View.GONE);
        name.setTextColor(0xFF284764);
        name.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(16 * 2));
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        cell.addView(name, new LinearLayout.LayoutParams(-1, -2));
        String stateText = state == 1 ? "上次播放" : "";
        if (stateText.length() > 0) {
            TextView st = new TextView(this);
            st.setText(stateText);
            st.setTextColor(0xFF075244);
            st.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(14 * 2));
            st.setGravity(Gravity.CENTER);
            cell.addView(st);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(136), 1);
        lp.rightMargin = dp(14);
        lp.bottomMargin = dp(12);
        cell.setLayoutParams(lp);
        cell.setFocusable(true);
        cell.setOnClickListener(v -> AppCore.get(this).playFolder(folder, true, index));
        cell.setOnFocusChangeListener((v, f) -> {
            v.animate().scaleX(f ? 1.025f : 1f).scaleY(f ? 1.025f : 1f).setDuration(140).start();
            GradientDrawable g = (GradientDrawable) v.getBackground();
            g.setColor(f ? GOLD : fill);
            g.setStroke(f ? dp(5) : 0,0xFFFFBB36);
            for(int i=0;i<cell.getChildCount();i++)
                ((TextView)cell.getChildAt(i)).setTextColor(f ? INK : i==0 ? INK : 0xFF284764);
        });
        return cell;
    }

    private TextView mkButton(String text) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp(22 * 2));
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(34), dp(14), dp(34), dp(14));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(0xD21A4279);
        gd.setCornerRadius(dp(24));
        gd.setStroke(dp(2), 0x60549DDD);
        b.setBackground(gd);
        b.setFocusable(true);
        b.setTypeface(null,Typeface.BOLD);
        styleChoice(b,false);
        return b;
    }

    private void styleChoice(TextView b, boolean selected) {
        GradientDrawable bg = (GradientDrawable)b.getBackground();
        View.OnFocusChangeListener paint = (v, focused) -> {
            bg.setColor(focused ? GOLD : selected ? ACCENT : CARD_BG);
            bg.setStroke(dp(2), focused || selected ? Color.TRANSPARENT : 0x90FFFFFF);
            b.setTextColor(INK);
            b.getPaint().setFakeBoldText(true);
        };
        b.setOnFocusChangeListener(paint);
        paint.onFocusChange(b,b.isFocused());
    }

    // ================= 页面切换 / 焦点恢复 =================

    private void showHome() {
        onDetail = false;
        detailScroll.setVisibility(View.GONE);
        homeBox.setVisibility(View.VISIBLE);
        restoreFocus();
        scheduleRefresh(0);
        Log.i(TAG, "[FOCUS_RESTORE] home pendingFocusId=" + pendingFocusId);
    }

    private void restoreFocus() {
        if (onDetail || pendingFocusId == null) return;
        View target = findCardByTag(homeList, pendingFocusId);
        if (target != null) {
            target.requestFocus();
            target.post(() -> target.requestFocus());
        }
    }

    // ================= 工具 =================

    private static String displayFamily(String folder) {
        return ParkTitles.series(folder);
    }

    private static String categoryEmoji(String category) {
        if ("songs".equals(category)) return "儿歌";
        if ("book".equals(category) || "story".equals(category)) return "绘本";
        return "▶";
    }

    private static int categoryColor(String category) {
        if ("songs".equals(category)) return 0xFF3A2E52;
        if ("book".equals(category) || "story".equals(category)) return 0xFF4A3A28;
        if ("audio".equals(category)) return 0xFF2E4436;
        return 0xFF1E3252;
    }

    private static String seasonChipText(JSONObject s) {
        StringBuilder b = new StringBuilder();
        if (s.optInt("season", 0) > 0) b.append(seasonText(s.optString("season")));
        else b.append("正片");
        String ed = s.optString("edition", "");
        String lang = s.optString("language", "");
        if (ed.length() > 0 && !"null".equals(ed)) b.append(" · ").append(ed);
        else if (lang.length() > 0 && !"null".equals(lang)) b.append(" · ").append(lang);
        return b.toString();
    }

    private static String seasonText(String raw) {
        Integer n = null;
        try { n = Integer.parseInt(raw); } catch (Exception ignore) {}
        String[] cn = {"", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        if (n == null) return "第" + raw + "季";
        return "第" + (n <= 10 ? cn[n] : raw) + "季";
    }

    private int posterWidth() {
        return (getResources().getDisplayMetrics().widthPixels - dp(92)) / COLUMNS - dp(22);
    }

    private int posterHeight() {
        return Math.min(posterWidth() * 9 / 16,
                (getResources().getDisplayMetrics().heightPixels - dp(244)) / 3 - dp(64));
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().widthPixels / 1920f);
    }

    private void postCenter(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    /** 拦截在焦点搜索之前: 贴边方向键直接翻页, 否则"↑"会被上方的翻页按钮抢走焦点 */
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP
                && AppCore.get(this).family.interceptVolumeUp(event)) return true;
        if (event.getAction() == KeyEvent.ACTION_DOWN) Log.i(TAG, "[GRID_KEY] code=" + event.getKeyCode() + " detail=" + onDetail);
        if (!onDetail && (handleTabDirection(event) || handleGridEdge(event.getKeyCode(), event))) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (!onDetail && keyCode == KeyEvent.KEYCODE_PAGE_DOWN) { changeBrowsePage(1); return true; }
        if (!onDetail && keyCode == KeyEvent.KEYCODE_PAGE_UP) { changeBrowsePage(-1); return true; }
        if (keyCode == KeyEvent.KEYCODE_BACK && onDetail) {
            showHome();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** The phone is an in-app remote: Back may close detail, not leave the library root. */
    void remoteBack() {
        if (onDetail) showHome();
    }

    @Override public void onUserLeaveHint() { super.onUserLeaveHint(); }
    @Override protected void onPause() {
        AppCore.get(this).paused(this);
        active = false;
        ui.removeCallbacks(refreshTask);
        super.onPause();
    }
}
