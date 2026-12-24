package com.devmind.notification.service;

import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.common.notification.NotificationAudienceProvider;
import com.devmind.common.notification.NotificationEvent;
import com.devmind.notification.action.NotificationActionHandler;
import com.devmind.notification.channel.NotificationChannel;
import com.devmind.notification.config.NotificationProperties;
import com.devmind.notification.dto.ActionDef;
import com.devmind.notification.dto.ChannelRequest;
import com.devmind.notification.dto.ChannelView;
import com.devmind.notification.dto.EmitRequest;
import com.devmind.notification.dto.NotificationDraft;
import com.devmind.notification.dto.NotificationView;
import com.devmind.notification.dto.NotificationViews;
import com.devmind.notification.dto.PrefsRequest;
import com.devmind.notification.dto.PrefsView;
import com.devmind.notification.model.NotificationChannelEntity;
import com.devmind.notification.model.NotificationEntity;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.model.NotificationPrefsEntity;
import com.devmind.notification.NotificationPublisher;
import com.devmind.notification.repo.NotificationChannelRepository;
import com.devmind.notification.repo.NotificationPrefsRepository;
import com.devmind.notification.repo.NotificationRepository;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * CAP-06 通知中心核心：事件路由→分级→去重→免打扰→分发通道；通知中心（未读/历史/动作）。
 * CAP-127：接收人扇出（定向/项目成员/平台管理员）→ 逐人落行；外部通道一次逻辑 emit 最多实发一次；
 * 偏好按用户隔离。
 *
 * <p>实现 {@link NotificationPublisher}——会话层只调 publish(NotificationEvent)，不关心通道。
 * 消息流：publish → draftFrom(事件路由) → emit(接收人解析/去重/持久化/分发)。</p>
 */
@Service
public class NotificationService implements NotificationPublisher {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    private static final String LOCAL_USER = "local";
    private static final String ENTITY_SESSION = "SESSION";
    /** 站内中心通道：不走免打扰/静默过滤（中心是常驻，不是打扰）。 */
    private static final String CENTER_CODE = "ws";

    private final NotificationRepository repo;
    private final NotificationChannelRepository channelRepo;
    private final NotificationPrefsRepository prefsRepo;
    private final NotificationProperties props;
    private final ObjectMapper mapper;
    private final List<NotificationChannel> channels;
    /** 动作处理器用 ObjectProvider 延迟解析，避免与 session 模块形成启动期循环依赖。 */
    private final ObjectProvider<NotificationActionHandler> actionHandlers;
    /** CAP-108 M2：授权引擎（测试桩传 null 时靠 visibleToCurrent 兜底）。 */
    private final AuthorizationService authz;
    /** CAP-127：项目成员/管理员名单 SPI（devmind-project 实现；缺省回落旧广播语义）。 */
    private final ObjectProvider<NotificationAudienceProvider> audience;

    public NotificationService(NotificationRepository repo,
                               NotificationChannelRepository channelRepo,
                               NotificationPrefsRepository prefsRepo,
                               NotificationProperties props,
                               ObjectMapper mapper,
                               List<NotificationChannel> channels,
                               ObjectProvider<NotificationActionHandler> actionHandlers,
                               AuthorizationService authz,
                               ObjectProvider<NotificationAudienceProvider> audience) {
        this.repo = repo;
        this.channelRepo = channelRepo;
        this.prefsRepo = prefsRepo;
        this.props = props;
        this.mapper = mapper;
        this.channels = channels;
        this.actionHandlers = actionHandlers;
        this.authz = authz;
        this.audience = audience;
    }

    @PostConstruct
    void seed() {
        // CAP-75 FR-02：逐 code 兜底插入（原为 count()==0 整段守卫，存量库永不补插新通道）。
        // 既有行一律不动，不重置用户配置。
        seedChannelIfAbsent("ws", "站内（WebSocket）", true, NotificationLevel.P2, Map.of());
        seedChannelIfAbsent("log", "日志", true, NotificationLevel.P2, Map.of());
        seedChannelIfAbsent("bark", "Bark（iPhone 推送）", false, NotificationLevel.P0,
                Map.of("server", "https://api.day.app", "key", ""));
        seedChannelIfAbsent("wecom", "企业微信 Webhook", false, NotificationLevel.P0,
                Map.of("webhookUrl", ""));
        seedChannelIfAbsent("feishu", "飞书自定义机器人", false, NotificationLevel.P0,
                Map.of("webhookUrl", "", "secret", ""));
        // CAP-127：不再种子 local 偏好行；偏好按真实用户名首次保存时建行，存量 local 行保留不读不写。
    }

    // ---------------- Publisher（会话层入口） ----------------

    @Override
    public void publish(NotificationEvent event) {
        try {
            emit(draftFrom(event));
        } catch (Exception e) {
            log.warn("通知发布失败: kind={} session={} err={}",
                    event.kind(), event.sessionId(), e.getMessage());
        }
    }

    /** 事件路由：kind → 级别 + 快捷动作（FR-02/FR-04）；CAP-127 透传事件接收人（归属人）。 */
    private NotificationDraft draftFrom(NotificationEvent ev) {
        NotificationLevel level = switch (ev.kind()) {
            case "WAITING_AUTH", "WAITING_INPUT", "SESSION_FAILED", "INPUT_TIMEOUT" -> NotificationLevel.P0;
            case "SESSION_DONE" -> NotificationLevel.P1;
            default -> NotificationLevel.P2; // SESSION_STARTED 及未知
        };
        List<ActionDef> actions = switch (ev.kind()) {
            case "WAITING_AUTH" -> List.of(
                    new ActionDef("authorize", "允许授权"),
                    new ActionDef("deny", "拒绝"));
            case "WAITING_INPUT" -> List.of(new ActionDef("finish", "结束会话"));
            case "SESSION_DONE", "SESSION_FAILED", "SESSION_STARTED" -> List.of(new ActionDef("view", "查看会话"));
            default -> List.of();
        };
        return new NotificationDraft(level, ev.kind(), ev.title(), ev.content(),
                ENTITY_SESSION, ev.sessionId(), null, actions, ev.recipient());
    }

    // ---------------- emit 核心 ----------------

    /**
     * 发布一条完整通知：解析接收人 → 逐人去重/落行 → 分组分发 → 返回视图（全部被去重跳过时返回 null）。
     * CAP-127：显式接收人单条；带 projectId 按项目成员扇出（空回落管理员）；平台级按管理员扇出；
     * SPI 缺失或名单为空回落旧广播行（兼容测试/裁剪部署）。
     */
    public NotificationView emit(NotificationDraft draft) {
        if (draft.title() == null || draft.title().isBlank()) {
            return null;
        }
        List<NotificationEntity> emitted = new ArrayList<>();
        for (String recipient : resolveRecipients(draft)) {
            NotificationEntity ent = persistOne(draft, recipient);
            if (ent != null) {
                emitted.add(ent);
            }
        }
        if (emitted.isEmpty()) {
            return null;
        }
        dispatch(emitted, draft);
        String me = currentUser();
        NotificationEntity preferred = emitted.stream()
                .filter(e -> me.equals(e.getRecipient()))
                .findFirst()
                .orElse(emitted.get(0));
        return NotificationViews.toView(preferred, mapper);
    }

    /** 逐人落行；该接收人在去重窗口内已收过同事件同实体则跳过（不影响其他接收人）。 */
    private NotificationEntity persistOne(NotificationDraft draft, String recipient) {
        if (draft.entityId() != null && !draft.entityId().isBlank()) {
            Instant cutoff = Instant.now().minus(Duration.ofMinutes(props.dedupMinutes()));
            long dup = repo.countDuplicates(draft.eventType(), draft.entityId(), cutoff, recipient);
            if (dup > 0) {
                log.info("去重忽略重复通知: {} entity={} recipient={}（{}s 内）",
                        draft.eventType(), draft.entityId(), recipient, props.dedupMinutes() * 60);
                return null;
            }
        }
        NotificationEntity ent = new NotificationEntity();
        ent.setLevel(draft.level());
        ent.setEventType(draft.eventType());
        ent.setTitle(draft.title());
        ent.setBody(draft.body());
        ent.setEntityType(draft.entityType());
        ent.setEntityId(draft.entityId());
        ent.setProjectId(draft.projectId());
        ent.setRecipient(recipient);
        ent.setActions(NotificationViews.toJson(mapper, draft.actions()));
        ent.setCreatedAt(Instant.now());
        return repo.save(ent);
    }

    /**
     * CAP-127 FR-01：接收人列表。null 元素代表旧广播行（仅兜底）。
     * 定向 → 单接收人；项目 → 有效成员（空回落管理员）；平台 → 有效管理员；最终为空 → 广播兜底。
     */
    private List<String> resolveRecipients(NotificationDraft draft) {
        if (isRealUser(draft.recipient())) {
            return List.of(draft.recipient());
        }
        NotificationAudienceProvider provider = audience == null ? null : audience.getIfAvailable();
        Set<String> users = new LinkedHashSet<>();
        if (provider != null) {
            try {
                if (draft.projectId() != null && !draft.projectId().isBlank()) {
                    provider.projectMembers(draft.projectId()).stream()
                            .filter(NotificationService::isRealUser).forEach(users::add);
                }
                if (users.isEmpty()) {
                    provider.admins().stream()
                            .filter(NotificationService::isRealUser).forEach(users::add);
                }
            } catch (Exception e) {
                log.warn("接收人名单解析失败，回落广播: project={} err={}", draft.projectId(), e.getMessage());
            }
        }
        if (users.isEmpty()) {
            List<String> broadcast = new ArrayList<>(1);
            broadcast.add(null);
            return broadcast;
        }
        return new ArrayList<>(users);
    }

    private static boolean isRealUser(String username) {
        return username != null && !username.isBlank()
                && !LOCAL_USER.equals(username) && !"system".equals(username);
    }

    /**
     * 通道分发（CAP-127 FR-05）：
     * 站内中心通道逐行推送（不受阈值/免打扰/静默影响）；外部通道一次逻辑 emit 每通道最多实发一次——
     * 逐接收人按本人偏好判定门槛（阈值→免打扰→静默），任一通过即发送一次，结果记到通过者行上；
     * 全部被挡下时每行记各自第一个失败门槛；通道禁用时所有行 SKIPPED:disabled。
     */
    private void dispatch(List<NotificationEntity> rows, NotificationDraft draft) {
        List<Map<String, String>> statuses = new ArrayList<>();
        List<String> users = new ArrayList<>();
        rows.forEach(e -> {
            statuses.add(new LinkedHashMap<>());
            users.add(e.getRecipient() != null && !e.getRecipient().isBlank() ? e.getRecipient() : currentUser());
        });
        Instant now = Instant.now();
        Map<String, PrefsView> prefsByUser = new LinkedHashMap<>();
        users.forEach(u -> prefsByUser.computeIfAbsent(u, this::getPrefsFor));
        for (NotificationChannelEntity ch : channelRepo.findAll()) {
            if (isCenter(ch.getCode())) {
                for (int i = 0; i < rows.size(); i++) {
                    String st;
                    try {
                        if (!ch.isEnabled()) {
                            st = "SKIPPED:disabled";
                        } else {
                            channelFor(ch.getCode()).send(ch, NotificationViews.toView(rows.get(i), mapper));
                            st = "SENT";
                        }
                    } catch (Exception ex) {
                        st = "FAILED:" + failureMessage(ex);
                        log.warn("通道发送失败: code={} event={} err={}", ch.getCode(), draft.eventType(), ex.getMessage());
                    }
                    statuses.get(i).put(ch.getCode(), st);
                }
                continue;
            }
            if (!ch.isEnabled()) {
                statuses.forEach(st -> st.put(ch.getCode(), "SKIPPED:disabled"));
                continue;
            }
            List<Integer> eligible = new ArrayList<>();
            Map<Integer, String> gate = new LinkedHashMap<>();
            for (int i = 0; i < rows.size(); i++) {
                PrefsView prefs = prefsByUser.get(users.get(i));
                String skip = null;
                if (!NotificationLevel.meets(draft.level().name(), ch.getLevelThreshold())) {
                    skip = "SKIPPED:threshold(" + ch.getLevelThreshold() + ")";
                } else if (inQuietHours(prefs.quietStart(), prefs.quietEnd(), now)
                        && draft.level() != NotificationLevel.P0) {
                    skip = "SKIPPED:quiet-hours";
                } else if (isMuted(prefs, draft.eventType(), draft.entityId())) {
                    skip = "SKIPPED:muted";
                }
                if (skip == null) {
                    eligible.add(i);
                } else {
                    gate.put(i, skip);
                }
            }
            if (eligible.isEmpty()) {
                for (int i = 0; i < rows.size(); i++) {
                    statuses.get(i).put(ch.getCode(), gate.get(i));
                }
                continue;
            }
            String result;
            try {
                channelFor(ch.getCode()).send(ch, NotificationViews.toView(rows.get(eligible.get(0)), mapper));
                result = "SENT";
            } catch (Exception ex) {
                result = "FAILED:" + failureMessage(ex);
                log.warn("通道发送失败: code={} event={} err={}", ch.getCode(), draft.eventType(), ex.getMessage());
            }
            for (int i = 0; i < rows.size(); i++) {
                statuses.get(i).put(ch.getCode(), gate.containsKey(i) ? gate.get(i) : result);
            }
        }
        for (int i = 0; i < rows.size(); i++) {
            rows.get(i).setChannelStatus(NotificationViews.toJson(mapper, statuses.get(i)));
            repo.save(rows.get(i));
        }
    }

    private static String failureMessage(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private boolean isCenter(String code) {
        return CENTER_CODE.equals(code);
    }

    private NotificationChannel channelFor(String code) {
        for (NotificationChannel c : channels) {
            if (c.code().equals(code)) {
                return c;
            }
        }
        throw new IllegalStateException("未注册的通道: " + code);
    }

    // ---------------- 通知中心 ----------------

    /** 当前用户（CAP-62 FR-04 可见性过滤口径）：HTTP 上下文用户名；无上下文（内部/测试）回退 local 单租户口径。 */
    private String currentUser() {
        return ExecutionContextHolder.current()
                .map(ExecutionContext::username)
                .filter(u -> !u.isBlank())
                .orElse(LOCAL_USER);
    }

    /** 定向通知仅接收人可见；不可见按不存在处理（防探测）。 */
    private boolean visibleToCurrent(NotificationEntity e) {
        return e.getRecipient() == null || e.getRecipient().equals(currentUser());
    }

    /**
     * CAP-108 M2：实例操作先经引擎 OWNER_ONLY 判定（有执行上下文时）。
     * 广播（recipient==null）按当前用户自归属处理——任何人可标己读广播的语义不变；
     * 无上下文（内部/异步路径）跳过引擎，由 visibleToCurrent 兜底（fail-closed）。
     */
    private void requireWriteIfContext(NotificationEntity e) {
        if (authz == null || ExecutionContextHolder.current().isEmpty()) {
            return;
        }
        String owner = e.getRecipient() != null && !e.getRecipient().isBlank()
                ? e.getRecipient() : currentUser();
        authz.require("notification.write",
                ResourceTarget.owned("NOTIFICATION", String.valueOf(e.getId()), owner));
    }

    public List<NotificationView> list(String level, boolean unreadOnly, int limit) {
        String user = currentUser();
        NotificationLevel lv = parseLevel(level);
        List<NotificationEntity> all;
        if (lv != null) {
            all = unreadOnly ? repo.listUnreadVisibleByLevel(lv, user) : repo.listVisibleByLevel(lv, user);
        } else {
            all = unreadOnly ? repo.listUnreadVisible(user) : repo.listVisible(user);
        }
        if (limit > 0 && all.size() > limit) {
            all = all.subList(0, limit);
        }
        return all.stream().map(e -> NotificationViews.toView(e, mapper)).toList();
    }

    private NotificationLevel parseLevel(String level) {
        if (level == null || level.isBlank()) {
            return null;
        }
        try {
            return NotificationLevel.valueOf(level.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "未知通知级别: " + level);
        }
    }

    public long unreadCount() {
        return repo.countUnreadVisible(currentUser());
    }

    @Transactional
    public void markRead(Long id) {
        NotificationEntity e = repo.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "通知不存在: " + id));
        requireWriteIfContext(e);
        if (!visibleToCurrent(e)) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "通知不存在: " + id);
        }
        e.setReadAt(Instant.now());
        repo.save(e);
    }

    @Transactional
    public int markAllRead() {
        List<NotificationEntity> unread = repo.listUnreadVisible(currentUser());
        if (unread.isEmpty()) {
            return 0;
        }
        Instant now = Instant.now();
        unread.forEach(e -> e.setReadAt(now));
        repo.saveAll(unread);
        return unread.size();
    }

    /** 执行快捷动作（FR-04）：交给注册的 handler；"view" 由前端跳转，服务端仅标记已读。 */
    @Transactional
    public NotificationView action(Long id, String action) {
        NotificationEntity ent = repo.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "通知不存在: " + id));
        requireWriteIfContext(ent);
        if (!visibleToCurrent(ent)) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "通知不存在: " + id);
        }
        if (action == null || action.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "缺少动作");
        }
        boolean handled = false;
        if (!"view".equals(action)) {
            for (NotificationActionHandler h : actionHandlers.orderedStream().toList()) {
                if (h.supports(ent.getEntityType()) && h.canHandle(action)) {
                    h.handle(ent.getEntityType(), ent.getEntityId(), action);
                    handled = true;
                    break;
                }
            }
            if (!handled) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "不支持的动作: " + action + " entityType=" + ent.getEntityType());
            }
        }
        ent.setReadAt(Instant.now());
        repo.save(ent);
        return NotificationViews.toView(ent, mapper);
    }

    /** 测试/调试 emit（临时端点）；CAP-127：平台级发管理员，返回优先当前用户的行。 */
    public NotificationView emitTest(EmitRequest req) {
        NotificationLevel level = req.level() != null ? req.level() : NotificationLevel.P2;
        String eventType = req.eventType() != null && !req.eventType().isBlank() ? req.eventType() : "TEST_" + level;
        String entityId = req.entityId() != null && !req.entityId().isBlank()
                ? req.entityId() : "test-" + System.currentTimeMillis();
        return emit(new NotificationDraft(level, eventType,
                req.title() != null ? req.title() : "测试通知",
                req.body(), req.entityType() != null ? req.entityType() : "TEST",
                entityId, null, List.of()));
    }

    // ---------------- 通道配置 ----------------

    public List<ChannelView> listChannels() {
        return channelRepo.findAll().stream().map(this::toChannelView).toList();
    }

    @Transactional
    public ChannelView updateChannel(Long id, ChannelRequest req) {
        NotificationChannelEntity ent = channelRepo.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "通道不存在: " + id));
        if (req.enabled() != null) {
            ent.setEnabled(req.enabled());
        }
        if (req.levelThreshold() != null && !req.levelThreshold().isBlank()) {
            ent.setLevelThreshold(req.levelThreshold().toUpperCase());
        }
        if (req.config() != null) {
            Map<String, Object> merged = new LinkedHashMap<>(NotificationViews.parseJsonMap(mapper, ent.getConfigJson()));
            merged.putAll(req.config());
            ent.setConfigJson(NotificationViews.toJson(mapper, merged));
        }
        return toChannelView(channelRepo.save(ent));
    }

    private ChannelView toChannelView(NotificationChannelEntity e) {
        return new ChannelView(e.getId(), e.getCode(), e.getName(), e.isEnabled(),
                e.getLevelThreshold(), NotificationViews.parseJsonMap(mapper, e.getConfigJson()));
    }

    // ---------------- 偏好 ----------------

    /** CAP-127 FR-04：偏好读写当前登录账号（无上下文回退 local，兼容内部/测试调用）。 */
    public PrefsView getPrefs() {
        return getPrefsFor(currentUser());
    }

    /** 指定用户偏好（分发门槛判定用）；无行按默认空偏好，不落库。 */
    PrefsView getPrefsFor(String user) {
        NotificationPrefsEntity e = prefsRepo.findById(user).orElseGet(() -> defaultPrefs(user));
        Map<String, List<String>> mutes = NotificationViews.parseJsonMap(mapper, e.getMutesJson())
                .entrySet().stream()
                .collect(LinkedHashMap::new,
                        (m, kv) -> m.put(kv.getKey(), NotificationViews.listFrom(mapper, jsonOf(kv.getValue()), String.class)),
                        LinkedHashMap::putAll);
        List<String> entityIds = mutes.getOrDefault("entityIds", List.of());
        List<String> eventTypes = mutes.getOrDefault("eventTypes", List.of());
        return new PrefsView(Map.of("eventTypes", eventTypes), e.getQuietStart(), e.getQuietEnd(), entityIds);
    }

    private String jsonOf(Object value) {
        return value instanceof String s ? s : NotificationViews.toJson(mapper, value);
    }

    @Transactional
    public PrefsView updatePrefs(PrefsRequest req) {
        String user = currentUser();
        NotificationPrefsEntity e = prefsRepo.findById(user).orElseGet(() -> defaultPrefs(user));
        if (req.mutes() != null && req.mutes().get("eventTypes") != null) {
            Map<String, Object> mutes = new LinkedHashMap<>(NotificationViews.parseJsonMap(mapper, e.getMutesJson()));
            mutes.put("eventTypes", req.mutes().get("eventTypes"));
            e.setMutesJson(NotificationViews.toJson(mapper, mutes));
        }
        if (req.perSessionSilence() != null) {
            Map<String, Object> mutes = new LinkedHashMap<>(NotificationViews.parseJsonMap(mapper, e.getMutesJson()));
            mutes.put("entityIds", req.perSessionSilence());
            e.setMutesJson(NotificationViews.toJson(mapper, mutes));
        }
        // 整体替换语义：null/空 = 清除
        e.setQuietStart(blankToNull(req.quietStart()));
        e.setQuietEnd(blankToNull(req.quietEnd()));
        prefsRepo.save(e);
        return getPrefs();
    }

    private String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private NotificationPrefsEntity defaultPrefs(String user) {
        NotificationPrefsEntity p = new NotificationPrefsEntity();
        p.setUserId(user);
        p.setMutesJson("{}");
        return p;
    }

    // ---------------- 过滤小工具 ----------------

    private boolean isMuted(PrefsView prefs, String eventType, String entityId) {
        for (String t : prefs.mutes().getOrDefault("eventTypes", List.of())) {
            if (t.equalsIgnoreCase(eventType)) {
                return true;
            }
        }
        for (String id : prefs.perSessionSilence()) {
            if (id != null && id.equalsIgnoreCase(entityId)) {
                return true;
            }
        }
        return false;
    }

    /** "HH:mm" 时段判断；start>=end 视为跨天（如 23:00~07:30）。 */
    static boolean inQuietHours(String start, String end, Instant now) {
        if (start == null || start.isBlank() || end == null || end.isBlank()) {
            return false;
        }
        int s = hm(start);
        int e = hm(end);
        if (s == e) {
            return false;
        }
        ZonedDateTime z = now.atZone(ZoneId.systemDefault());
        int n = z.getHour() * 60 + z.getMinute();
        return s < e ? (n >= s && n < e) : (n >= s || n < e);
    }

    private static int hm(String s) {
        try {
            String[] p = s.split(":");
            return Integer.parseInt(p[0].trim()) * 60 + Integer.parseInt(p[1].trim());
        } catch (Exception ex) {
            return -1;
        }
    }

    private void seedChannelIfAbsent(String code, String name, boolean enabled,
                                     NotificationLevel threshold, Map<String, Object> config) {
        if (channelRepo.findByCode(code).isPresent()) {
            return;
        }
        NotificationChannelEntity e = new NotificationChannelEntity();
        e.setCode(code);
        e.setName(name);
        e.setEnabled(enabled);
        e.setLevelThreshold(threshold.name());
        e.setConfigJson(NotificationViews.toJson(mapper, config));
        channelRepo.save(e);
    }
}
