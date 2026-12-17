package org.kidsmediatv.app;

import android.graphics.Bitmap;

import java.util.ArrayList;
import java.util.HashMap;

/** P0-12: 封面内存缓存 (简单 LRU; d8 8.2.2-dev 对 LruCache 子类/匿名类会 NPE, 故手写) */
public final class BitmapLruCache {

    private final HashMap<String, Bitmap> map = new HashMap<>();
    private final ArrayList<String> order = new ArrayList<>();
    private final int maxEntries;

    public BitmapLruCache(int maxEntries) { this.maxEntries = Math.max(4, maxEntries); }

    public synchronized Bitmap get(String key) {
        Bitmap b = map.get(key);
        if (b != null) touch(key);
        return b;
    }

    public synchronized void put(String key, Bitmap value) {
        if (value == null) return;
        map.put(key, value);
        touch(key);
        while (order.size() > maxEntries) {
            String oldest = order.remove(0);
            map.remove(oldest);
        }
    }

    public synchronized void clear() {
        map.clear();
        order.clear();
    }

    private void touch(String key) {
        order.remove(key);
        order.add(key);
    }
}
