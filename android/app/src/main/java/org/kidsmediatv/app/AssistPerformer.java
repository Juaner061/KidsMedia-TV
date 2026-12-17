package org.kidsmediatv.app;

/** 助手动作执行器(由 AppCore 实现) */
public interface AssistPerformer {
    boolean perform(String type, String query);

    /** 携带完整 MediaIntent 执行 (fromStart 等扩展字段由此传递) */
    boolean performIntent(MediaIntent it);

    /** P0-14: 查询解析到的系列包含几个季目录 (0=无命中); speculative completeness 用 */
    int seasonsFor(String query);
}
