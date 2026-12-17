package org.kidsmediatv.app;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 环形缓冲: 保存最近 N 采样, 语音起点时整体 drain 进 speech segment (pre-roll) */
final class ShortRingBuffer {
    private final short[] data;
    private int head = 0, count = 0;

    ShortRingBuffer(int capacity) { data = new short[capacity]; }

    synchronized void write(short[] b, int n) {
        for (int i = 0; i < n; i++) {
            data[head] = b[i];
            head = (head + 1) % data.length;
            if (count < data.length) count++;
        }
    }

    synchronized void drainTo(ByteArrayOutputStream out) {
        int start = (head - count + data.length) % data.length;
        ByteBuffer bb = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) bb.putShort(data[(start + i) % data.length]);
        out.write(bb.array(), 0, count * 2);
        count = 0;
    }
}
