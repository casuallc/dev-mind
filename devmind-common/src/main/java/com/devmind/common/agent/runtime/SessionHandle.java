package com.devmind.common.agent.runtime;

import com.devmind.common.agent.InputImage;
import com.devmind.common.agent.SessionEvent;

import java.util.List;
import java.util.function.Consumer;

/**
 * 会话运行时句柄：能力服务层（session/chat）面向本接口，屏蔽本地子进程（{@link SessionRuntime}）
 * 与远程节点会话（{@link RemoteSessionRuntime}，CAP-21）的差异。
 */
public interface SessionHandle extends AutoCloseable {

    String id();

    SessionState state();

    long currentSeq();

    /** 注入用户消息。 */
    void injectInput(String text);

    /** CAP-32：注入用户消息（可带图片附件，附件引用记入 user 事件 payload）。 */
    void injectInput(String text, List<InputImage> images);

    /**
     * CAP-84 FR-19：注入用户消息并返回本轮 user 事件 seq（知识引用快照按轮次关联）。
     * 默认实现退回 {@link #injectInput} 并以当前 seq 兜底；输入被忽略时返回 0。
     */
    default long injectInputForTurn(String text, List<InputImage> images) {
        injectInput(text, images);
        return currentSeq();
    }

    /**
     * CAP-68：注入用户消息（图片 + 文件附件）。默认丢弃 files 降级到两参版本——
     * 实现方应覆盖本方法；远程链路（runner）才有工作区落盘能力。
     */
    default void injectInput(String text, List<InputImage> images, List<com.devmind.common.agent.InputFile> files) {
        injectInput(text, images);
    }

    /** 授权响应。 */
    void authorize(String requestId, boolean accepted, String scope);

    /** 优雅结束（关 stdin，agent 自然退出 → DONE/FAILED）。 */
    void finish();

    /**
     * 优雅结束并自定义兜底强杀宽限（秒）：one-shot 等场景关 stdin 后 agent 仍需完成
     * 当前回合（大提示词生成可达分钟级），20s 默认宽限会把正常回合强杀成 FAILED；
     * 由调用方按自身超时预算给足宽限，超时强杀责任仍在调用方。
     */
    default void finish(long drainSeconds) {
        finish();
    }

    /** 强杀。 */
    void kill();

    /** 挂起（杀进程保记录，可 resume）。 */
    void suspend();

    /** 订阅实时事件流，返回历史回放（环形缓冲快照）。 */
    List<SessionEvent> subscribe(Consumer<SessionEvent> consumer);

    void unsubscribe(Consumer<SessionEvent> consumer);

    void unsubscribeAll();

    List<SessionEvent> replay();

    @Override
    void close();
}
