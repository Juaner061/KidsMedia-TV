package org.kidsmediatv.app;

import android.content.Context;
import android.view.KeyEvent;
import android.view.View;
import android.widget.ScrollView;

/**
 * P0-12: 电视焦点优先的滚动容器.
 * 原生 ScrollView/HorizontalScrollView 会把 DPAD 方向键消费成页面滚动,
 * 导致卡片焦点永远不动. 这里对纵向容器放行 UP/DOWN (横向容器放行 LEFT/RIGHT),
 * 让系统焦点搜索移动卡片焦点; 滚动由 requestRectangleOnScreen 自动完成 (最小滚动量).
 */
public final class FocusScrollView extends ScrollView {

    private final boolean vertical;

    public FocusScrollView(Context c, boolean vertical) {
        super(c);
        this.vertical = vertical;
        setFocusable(false);
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (intercepts(keyCode)) return false;   // 交给焦点系统移动卡片焦点
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (intercepts(keyCode)) return false;
        return super.onKeyUp(keyCode, event);
    }

    private boolean intercepts(int keyCode) {
        return vertical
                ? (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                : (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT);
    }

    /** 保持滚动位置在合法范围 (焦点移动后框架会调 requestRectangleOnScreen) */
    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        View child = getChildAt(0);
        if (child != null && getScrollY() > child.getHeight()) scrollTo(0, 0);
    }
}
