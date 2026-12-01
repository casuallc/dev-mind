package com.devmind.security.service;

/**
 * 界面「停止同步」后中断正在运行的同步批次的控制流信号（CAP-66 FR-10-6）。
 *
 * <p>不是同步失败：由 {@code syncEpss/syncKev/syncNvd} 单独捕获并按 INFO 记录，
 * 不进「同步失败」告警日志。已落库的部分保留，下一轮开启后从增量窗口继续。</p>
 */
public class IntelSyncStoppedException extends RuntimeException {

    public IntelSyncStoppedException() {
        super("漏洞情报同步已被界面设置停止");
    }
}
