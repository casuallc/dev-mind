package com.devmind.common.agent.runtime;

import com.devmind.common.agent.InputFile;
import com.devmind.common.agent.InputImage;
import com.devmind.common.agent.SessionEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 会话运行时的共享内核：环形缓冲、订阅者、事件出口、状态机与交互语义。
 * 本地（{@link SessionRuntime}，持有子进程）与远程（{@link RemoteSessionRuntime}，
 * 经节点连接发指令）只差 5 个钩子：{@link #sendUserMessage} / {@link #sendPermissionResult} /
 * {@link #doFinish} / {@link #destroyTree} / {@link #alive}。
 *
 * <p>CAP-30 起由 session 模块上移至 common：Spring 依赖全部抽掉——事件落库走
 * {@link RuntimeEventSink} SPI（各能力自实现），参数走 {@link RuntimeSettings} 值对象，
 * session（项目开发会话）与 chat（CAP-30 通用问答）复用同一内核。</p>
 *
 * <p>核心语义（2026-08-30 spike 实测）：claude print 模式按回合输出，每回合结束发一条
 * {@code result} 然后继续等 stdin，只有 stdin 关闭(EOF) 才退出进程。因此 result 永远不是
 * 终局：一律转 WAITING_INPUT 保持连接，等用户继续注入或显式 {@link #finish()}。</p>
 */
public abstract class AbstractSessionRuntime implements SessionHandle {

    private static final Logger log = LoggerFactory.getLogger(AbstractSessionRuntime.class);

    protected final String id;
    protected final RuntimeEventSink sink;
    protected final RuntimeListener listener;
    protected final RuntimeSettings settings;

    private final Object stateLock = new Object();
    private final ArrayDeque<SessionEvent> ring = new ArrayDeque<>();
    private final Set<Consumer<SessionEvent>> subscribers = ConcurrentHashMap.newKeySet();
    private final AtomicLong seq = new AtomicLong();
    protected final AtomicBoolean exitHandled = new AtomicBoolean(false);

    private volatile SessionState state = SessionState.RUNNING;
    private volatile boolean lastResultSuccess = false;
    private volatile String summary = "";
    private volatile String pendingPermissionRequestId;
    private volatile long lastActivityAt = System.currentTimeMillis();

    protected AbstractSessionRuntime(String id, RuntimeEventSink sink, RuntimeListener listener,
                                     RuntimeSettings settings) {
        this.id = id;
        this.sink = sink;
        this.listener = listener;
        this.settings = settings;
    }

    // ---------------- 平台差异钩子 ----------------

    /**
     * 写一条 user message 到 agent stdin（本地=管道 JSONL；远程=节点指令）。
     * images 为 CAP-32 图片附件；files 为 CAP-68 文件附件（仅远程链路支持落盘）。
     */
    protected abstract void sendUserMessage(String text, List<InputImage> images, List<InputFile> files);

    /** 写 permission_result 到 agent stdin。 */
    protected abstract void sendPermissionResult(String requestId, boolean accepted, String scope);

    /** 优雅结束动作（本地=关 stdin EOF；远程=发 finish 指令）。 */
    protected abstract void doFinish();

    /** 强杀进程树（远程=发 kill/suspend 指令，尽力而为）。 */
    protected abstract void destroyTree();

    /** 会话是否存活（本地=process.isAlive；远程=未收到 exit 且节点在线）。 */
    protected abstract boolean alive();

    /** kill/suspend/handleExit 后的收尾（本地关 stdin writer；远程默认无事可做）。 */
    protected void cleanupStdin() {
    }

    // ---------------- SessionHandle ----------------

    @Override
    public String id() { return id; }

    @Override
    public SessionState state() { return state; }

    @Override
    public long currentSeq() { return seq.get(); }

    /** 下一服务端序号（远程事件重编 seq：单连接有序到达，runner seq 不带上行）。 */
    protected long nextSeq() { return seq.incrementAndGet(); }

    /**
     * 刷新活跃时间（空闲超时判定的依据）。子类自行编排交互次序时（如模型执行体的
     * {@code ModelSessionRuntime} 重写 injectInput）要调它，否则空闲计时不刷新。
     */
    protected void touchActivity() {
        lastActivityAt = System.currentTimeMillis();
    }

    // ---------------- 事件流 ----------------

    /**
     * 事件入流：环形缓冲 + 订阅者广播 + 落库 + 状态机分派。
     *
     * <p>CAP-50：{@code text_delta} 只广播与落库，**不进环形缓冲**。环形缓冲是
     * {@link #subscribe} 回放（= 会话 WS 的 snapshot）的唯一来源，而前端只在该会话已不活跃时
     * 才走 REST 拉全量历史——会话进行中刷新页面，环形缓冲就是唯一历史来源。一条长回答的增量
     * 几百条，按默认 1000 条缓冲会把它前面的话题、工具卡片、历史提问整片挤掉，用户满屏碎片。
     * 排除后回放退回「气泡等全量 assistant 到达时成形」的既有行为，DB 里增量仍在（会话被中断
     * 时那是唯一痕迹），只是不占回放窗口。</p>
     */
    protected void publish(SessionEvent ev) {
        if (!"text_delta".equals(ev.type())) {
            synchronized (ring) {
                ring.addLast(ev);
                while (ring.size() > settings.ringBuffer()) {
                    ring.removeFirst();
                }
            }
        }
        for (Consumer<SessionEvent> sub : subscribers) {
            try {
                sub.accept(ev);
            } catch (Exception e) {
                log.warn("会话订阅者抛异常: session={}", id, e);
            }
        }
        sink.offer(id, ev);
        dispatch(ev);
    }

    /**
     * 事件分派（本地/远程同语义，远程事件已由 runner 解析成同一模型）：
     * permission_request → 中转授权；result → 记录摘要转 WAITING_INPUT。
     */
    private void dispatch(SessionEvent ev) {
        switch (ev.type()) {
            case "permission_request" -> {
                pendingPermissionRequestId = (String) ev.payload().get("requestId");
                transition(SessionState.WAITING_AUTH, "等待授权: " + ev.content());
            }
            case "result" -> {
                lastResultSuccess = !Boolean.TRUE.equals(ev.payload().get("isError"));
                summary = ev.content() == null ? "" : ev.content();
                transition(SessionState.WAITING_INPUT, "回合完成，可继续输入或结束会话");
                scheduleIdleEnd();
                // CAP-84 FR-23：回合级后处理（引用校验）不依赖用量字段，必须无条件回调
                try {
                    listener.onResult(id, ev);
                } catch (Exception e) {
                    log.warn("回合结束回调失败: session={}", id, e);
                }
                // 用量账本：入账失败绝不能打断事件流，故这里兜底 catch（transition 的监听器调用
                // 不兜底是刻意的——状态通知失败本身就是 bug，要炸出来）
                TurnUsage usage = TurnUsage.from(ev.payload());
                if (!usage.isEmpty()) {
                    try {
                        listener.onTurnResult(id, usage);
                    } catch (Exception e) {
                        log.warn("回合用量回调失败: session={}", id, e);
                    }
                }
            }
            default -> { }
        }
    }

    /** 回合结束后（WAITING_INPUT 状态）空闲超时自动结束，防止进程/连接泄漏。 */
    private void scheduleIdleEnd() {
        long timeoutSec = settings.idleTimeoutSec();
        if (timeoutSec <= 0) {
            return;
        }
        Thread.ofVirtual().name("idle-" + id).start(() -> {
            while (alive() && state == SessionState.WAITING_INPUT) {
                long idleMs = System.currentTimeMillis() - lastActivityAt;
                if (idleMs >= timeoutSec * 1000) {
                    log.info("会话空闲超时({}s)，自动结束: session={}", timeoutSec, id);
                    finish();
                    return;
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    /** 状态变更：写状态事件进流（订阅者+回放+落库），并回调监听器。 */
    public void transition(SessionState to, String reason) {
        synchronized (stateLock) {
            this.state = to;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("state", to.name());
        payload.put("reason", reason);
        SessionEvent ev = SessionEvent.of(nextSeq(), "state", reason, "system", payload);
        publish(ev);
        listener.onStateChange(id, to, ev);
    }

    // ---------------- 交互 ----------------

    /** 注入用户消息；本地 publish 一条 user 事件保证"我输入了什么"在终端可见（agent 回显解析时被跳过）。 */
    @Override
    public void injectInput(String text) {
        injectInput(text, List.of());
    }

    /**
     * CAP-32：注入用户消息（可带图片附件）。文本与附件皆空才拒；user 事件 payload 放
     * attachments 引用（attachmentId/name/contentType，不放 base64——CLOB 虽 16MB，
     * WS snapshot 回放也带 payload，base64 会撑爆帧）。
     */
    @Override
    public void injectInput(String text, List<InputImage> images) {
        injectInput(text, images, List.of());
    }

    /**
     * CAP-68：注入用户消息（图片 + 文件附件）。文件引用一并记入 user 事件 payload
     * （前端据 contentType 区分图片内联 / 文件下载链接）。
     */
    @Override
    public void injectInput(String text, List<InputImage> images, List<InputFile> files) {
        injectInputInternal(text, images, files);
    }

    @Override
    public long injectInputForTurn(String text, List<InputImage> images) {
        return injectInputInternal(text, images, List.of());
    }

    private long injectInputInternal(String text, List<InputImage> images, List<InputFile> files) {
        return injectInputInternal(text, text, images, files);
    }

    /**
     * 展示文本与线路文本分离的注入：气泡/事件流记 displayText（用户原始输入），
     * 发给 agent 的是 wireText（可能含场景骨架/知识前缀等包装）。
     */
    private long injectInputInternal(String displayText, String wireText,
                                     List<InputImage> images, List<InputFile> files) {
        boolean hasText = wireText != null && !wireText.isBlank();
        boolean hasImages = images != null && !images.isEmpty();
        boolean hasFiles = files != null && !files.isEmpty();
        if ((!hasText && !hasImages && !hasFiles) || !alive()) {
            return 0;
        }
        touchActivity();
        List<InputImage> imgs = hasImages ? images : List.of();
        List<InputFile> fs = hasFiles ? files : List.of();
        sendUserMessage(hasText ? wireText : "", imgs, fs);
        boolean hasDisplay = displayText != null && !displayText.isBlank();
        long userSeq = nextSeq();
        publish(SessionEvent.of(userSeq, "user",
                hasDisplay ? displayText : (!fs.isEmpty() ? "[文件]" : "[图片]"), "system",
                attachmentPayload(imgs, fs)));
        if (state == SessionState.WAITING_INPUT) {
            transition(SessionState.RUNNING, "收到用户输入，继续执行");
        }
        return userSeq;
    }

    /**
     * 首条消息带图片的创建路径：launch 帧没有图片通道，首条改走本方法（input 帧）下发——
     * 调用方须以空 taskSpec launch，runner 启动准备窗口会缓冲 stdin、拉起后按序补写，
     * 图片与文本合为同一条 user message 到达 claude，不会出现「先答文本、后轮才看到图」。
     * 气泡只显示用户原始输入（displayText），线路文本（wireText，含场景/知识前缀）不下屏。
     */
    public long injectInitialInput(String displayText, String wireText, List<InputImage> images) {
        return injectInputInternal(displayText, wireText, images, List.of());
    }

    /** user 事件 payload：附件引用（只放 id/name/contentType，不放 base64）。 */
    private Map<String, Object> attachmentPayload(List<InputImage> images, List<InputFile> files) {
        if (images.isEmpty() && files.isEmpty()) {
            return Map.of();
        }
        List<Map<String, Object>> attachments = new ArrayList<>();
        for (InputImage img : images) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("attachmentId", img.attachmentId());
            if (img.name() != null) {
                a.put("name", img.name());
            }
            a.put("contentType", img.mediaType());
            attachments.add(a);
        }
        for (InputFile f : files) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("attachmentId", f.attachmentId());
            if (f.name() != null) {
                a.put("name", f.name());
            }
            if (f.mediaType() != null) {
                a.put("contentType", f.mediaType());
            }
            attachments.add(a);
        }
        return Map.of("attachments", attachments);
    }

    /**
     * 仅把用户消息记入事件流（不发 stdin）。用于创建会话时：首条提问已作为初始 prompt
     * 随 launch 下发，agent 回显又被解析器跳过——补一条 user 事件让开场气泡在对话流可见。
     */
    public void noteUserMessage(String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        publish(SessionEvent.of(nextSeq(), "user", text, "system"));
    }

    /**
     * 能力层补充一条系统事件（CAP-84 FR-23 引用校验结果等）。
     * 只入事件流，不改变会话状态；可在 result 分派回调里安全调用。
     */
    public void noteSystemEvent(String type, String content, Map<String, Object> payload) {
        publish(SessionEvent.of(nextSeq(), type, content, "system", payload));
    }

    /** 优雅结束：关 stdin（EOF）/发 finish 指令，agent 读完后自然退出 → DONE/FAILED；20s 不退兜底强杀。 */
    @Override
    public void finish() {
        finish(20);
    }

    /**
     * 优雅结束（自定义兜底宽限）：one-shot 关 stdin 后 claude 仍需完成当前回合才退出，
     * 大提示词回合可达分钟级，调用方须按业务超时预算给足宽限（如 one-shot 超时+余量），
     * 否则宽限到点强杀会把正常回合打成 FAILED（194 实测知识分析 one-shot 翻车点）。
     */
    @Override
    public void finish(long drainSeconds) {
        if (!alive()) {
            return;
        }
        touchActivity();
        doFinish();
        long drain = Math.max(1, drainSeconds);
        Thread.ofVirtual().name("finish-drain-" + id).start(() -> {
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(drain);
            while (alive() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (alive() && !exitHandled.get()) {
                log.warn("finish 后 {}s 会话未退出，强杀: session={}", drain, id);
                destroyTree();
            }
        });
    }

    /** 授权响应。 */
    @Override
    public void authorize(String requestId, boolean accepted, String scope) {
        touchActivity();
        String rid = (requestId != null && !requestId.isBlank()) ? requestId : pendingPermissionRequestId;
        if (rid == null) {
            rid = "unknown";
        }
        sendPermissionResult(rid, accepted, scope);
        pendingPermissionRequestId = null;
        if (state == SessionState.WAITING_AUTH) {
            transition(SessionState.RUNNING, accepted ? "已授权，继续执行" : "已拒绝");
        }
    }

    /** 强杀：整树 kill，状态 TERMINATED。 */
    @Override
    public void kill() {
        if (!exitHandled.compareAndSet(false, true)) {
            return;
        }
        destroyTree();
        transition(SessionState.TERMINATED, "已手动终止");
        cleanupStdin();
    }

    /** 挂起：杀进程但保留工作区（可 resume 续跑）。 */
    @Override
    public void suspend() {
        if (!exitHandled.compareAndSet(false, true)) {
            return;
        }
        destroyTree();
        transition(SessionState.SUSPENDED, "已挂起");
        cleanupStdin();
    }

    /** 订阅实时事件流，返回历史回放（环形缓冲快照）。 */
    @Override
    public List<SessionEvent> subscribe(Consumer<SessionEvent> consumer) {
        subscribers.add(consumer);
        synchronized (ring) {
            return new ArrayList<>(ring);
        }
    }

    @Override
    public void unsubscribe(Consumer<SessionEvent> consumer) {
        subscribers.remove(consumer);
    }

    @Override
    public void unsubscribeAll() {
        subscribers.clear();
    }

    @Override
    public List<SessionEvent> replay() {
        synchronized (ring) {
            return new ArrayList<>(ring);
        }
    }

    /**
     * 重建运行时（服务端重启 reattach / resume 恢复）后回填 DB 历史：seq 续接已落库最大值
     * （否则重编从 1 开始，与存量事件撞号——重启后新事件与历史同 seq，前端按 seq 去重直接丢），
     * 并把最近一段非 {@code text_delta} 事件补进环形缓冲——活动态会话的 WS snapshot 只回放
     * 环形缓冲（前端此时不走 REST 历史），不补则重启后打开会话页只剩一条"节点已重连"，
     * 看起来就像会话没反应。只在重建后、产生新事件前调用；纯内存回填，不广播、不落库。
     */
    public void restoreFromHistory(List<SessionEvent> history) {
        if (history == null || history.isEmpty()) {
            return;
        }
        long max = 0;
        synchronized (ring) {
            for (SessionEvent e : history) {
                max = Math.max(max, e.seq());
                if ("text_delta".equals(e.type())) {
                    continue; // 与 publish 同规约：增量不占回放窗口
                }
                ring.addLast(e);
                while (ring.size() > settings.ringBuffer()) {
                    ring.removeFirst();
                }
            }
        }
        seq.set(max);
    }

    // ---------------- 生命周期 ----------------

    /** 进程/远端会话退出收口：DONE/FAILED 口径 = 有 result 看 isError，否则看退出码。 */
    public void handleExit(int code) {
        if (!exitHandled.compareAndSet(false, true)) {
            return;
        }
        cleanupStdin();
        boolean hasResult = !summary.isEmpty();
        boolean ok = hasResult ? lastResultSuccess : code == 0;
        transition(ok ? SessionState.DONE : SessionState.FAILED,
                ok ? "会话正常完成" : "会话异常退出 (exit=" + code + ")");
        listener.onExit(id, code, ok, summary);
    }

    @Override
    public void close() {
        kill();
    }
}
