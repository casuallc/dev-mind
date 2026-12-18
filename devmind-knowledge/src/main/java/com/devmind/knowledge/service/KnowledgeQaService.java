package com.devmind.knowledge.service;

import com.devmind.common.agent.OneShotAgentRunner;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.common.knowledge.PublishedKnowledgeProvider;
import com.devmind.common.knowledge.PublishedKnowledgeProvider.PublishedKnowledgeHit;
import com.devmind.common.model.ModelEndpointProvider;
import com.devmind.common.model.ModelEndpointView;
import com.devmind.common.model.OpenAiCompatToolChat;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.IngestCommand;
import com.devmind.knowledge.dto.KnowledgeViews.ReceiptView;
import com.devmind.knowledge.model.KnowledgeQaMessageEntity;
import com.devmind.knowledge.model.KnowledgeQaSessionEntity;
import com.devmind.knowledge.repo.KnowledgeQaMessageRepository;
import com.devmind.knowledge.repo.KnowledgeQaSessionRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CAP-122 知识问答：多轮会话 + 权限化检索注入 + 双路由回答 + 总结回流。
 *
 * <p>回答与总结异步执行（虚拟线程），状态落库供前端轮询；异步方法刻意不加
 * {@code @Transactional}——靠 save 自身事务即时提交（CLAUDE.md 红线）。
 * AI 仅获得属主可读的已发布知识（检索 actor=属主，逐命中实时校验）；
 * Runner 未装配/超时、模型端点缺失一律该条失败，不自动互切。</p>
 */
@Service
public class KnowledgeQaService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeQaService.class);

    private static final String ROUTE_RUNNER = "RUNNER";
    private static final String ROUTE_MODEL = "MODEL";
    private static final Pattern CITATION = Pattern.compile("\\[(\\d{1,2})]");
    private static final int TITLE_LEN = 30;
    private static final int SUMMARY_TRANSCRIPT_PAIRS_MIN = 2;

    private final KnowledgeQaSessionRepository sessions;
    private final KnowledgeQaMessageRepository messages;
    private final KnowledgeAuthorizationService authz;
    private final PublishedKnowledgeProvider knowledgeProvider;
    private final KnowledgeIngestService ingest;
    private final ObjectProvider<ModelEndpointProvider> endpointProvider;
    private final ObjectProvider<OneShotAgentRunner> runnerProvider;
    private final KnowledgeProperties props;
    private final ObjectMapper mapper;
    private final ExecutorService qaExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public KnowledgeQaService(KnowledgeQaSessionRepository sessions,
                              KnowledgeQaMessageRepository messages,
                              KnowledgeAuthorizationService authz,
                              PublishedKnowledgeProvider knowledgeProvider,
                              KnowledgeIngestService ingest,
                              ObjectProvider<ModelEndpointProvider> endpointProvider,
                              ObjectProvider<OneShotAgentRunner> runnerProvider,
                              KnowledgeProperties props,
                              ObjectMapper mapper) {
        this.sessions = sessions;
        this.messages = messages;
        this.authz = authz;
        this.knowledgeProvider = knowledgeProvider;
        this.ingest = ingest;
        this.endpointProvider = endpointProvider;
        this.runnerProvider = runnerProvider;
        this.props = props;
        this.mapper = mapper;
    }

    @PreDestroy
    void shutdown() {
        qaExecutor.shutdown();
    }

    // ---------------- 会话管理（FR-01） ----------------

    public KnowledgeQaSessionEntity createSession(String title) {
        KnowledgeQaSessionEntity s = new KnowledgeQaSessionEntity();
        s.setId(KnowledgeIds.of("kqs"));
        s.setOwner(authz.actor());
        s.setTitle(title == null || title.isBlank() ? null : title.trim());
        s.setStatus(KnowledgeQaSessionEntity.STATUS_ACTIVE);
        s.setSummaryStatus(KnowledgeQaSessionEntity.SUMMARY_NONE);
        s.setCreatedAt(Instant.now());
        s.setUpdatedAt(s.getCreatedAt());
        return sessions.save(s);
    }

    public List<KnowledgeQaSessionEntity> listSessions(boolean includeArchived) {
        String owner = authz.actor();
        return includeArchived
                ? sessions.findByOwnerOrderByUpdatedAtDesc(owner)
                : sessions.findByOwnerAndStatusOrderByUpdatedAtDesc(owner,
                        KnowledgeQaSessionEntity.STATUS_ACTIVE);
    }

    public KnowledgeQaSessionEntity ownedSession(String sessionId) {
        KnowledgeQaSessionEntity s = sessions.findById(sessionId).orElse(null);
        if (s == null || !s.getOwner().equals(authz.actor())) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "问答会话不存在");
        }
        return s;
    }

    public List<KnowledgeQaMessageEntity> sessionMessages(String sessionId) {
        return messages.findBySessionIdOrderBySeqAsc(sessionId);
    }

    public KnowledgeQaSessionEntity archive(String sessionId, boolean archived) {
        KnowledgeQaSessionEntity s = ownedSession(sessionId);
        s.setStatus(archived
                ? KnowledgeQaSessionEntity.STATUS_ARCHIVED : KnowledgeQaSessionEntity.STATUS_ACTIVE);
        s.setUpdatedAt(Instant.now());
        return sessions.save(s);
    }

    // ---------------- 发消息与异步回答（FR-02/03/04） ----------------

    /** 落用户消息 + RUNNING 占位助手消息后异步生成回答；返回两条消息（助手在前）。 */
    public List<KnowledgeQaMessageEntity> postMessage(String sessionId, String content) {
        KnowledgeQaSessionEntity s = ownedSession(sessionId);
        if (!KnowledgeQaSessionEntity.STATUS_ACTIVE.equals(s.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话已归档，请先恢复再提问");
        }
        String question = content == null ? "" : content.trim();
        if (question.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "问题不能为空");
        }
        if (question.length() > props.getQaMaxMessageChars()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "单条消息超过 " + props.getQaMaxMessageChars() + " 字上限");
        }
        if (messages.countBySessionId(sessionId) >= props.getQaMaxMessagesPerSession()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "会话消息数已达上限（" + props.getQaMaxMessagesPerSession() + " 条），请新建会话");
        }
        boolean answering = messages.findBySessionIdOrderBySeqAsc(sessionId).stream()
                .anyMatch(m -> KnowledgeQaMessageEntity.ROLE_ASSISTANT.equals(m.getRole())
                        && KnowledgeQaMessageEntity.STATUS_RUNNING.equals(m.getStatus()));
        if (answering) {
            throw new DevMindException(ErrorCode.CONFLICT, "上一条回答仍在生成中，请稍候");
        }
        int nextSeq = messages.findTopBySessionIdOrderBySeqDesc(sessionId)
                .map(m -> m.getSeq() + 1).orElse(1);

        KnowledgeQaMessageEntity user = newMessage(sessionId, nextSeq,
                KnowledgeQaMessageEntity.ROLE_USER, question);
        user.setStatus(KnowledgeQaMessageEntity.STATUS_SUCCEEDED);
        messages.save(user);
        KnowledgeQaMessageEntity assistant = newMessage(sessionId, nextSeq + 1,
                KnowledgeQaMessageEntity.ROLE_ASSISTANT, null);
        assistant.setStatus(KnowledgeQaMessageEntity.STATUS_RUNNING);
        messages.save(assistant);

        if (s.getTitle() == null) {
            s.setTitle(question.length() <= TITLE_LEN ? question : question.substring(0, TITLE_LEN) + "…");
        }
        s.setLastMessageAt(Instant.now());
        s.setUpdatedAt(Instant.now());
        sessions.save(s);

        qaExecutor.submit(() -> answerQuietly(s.getId(), assistant.getId(), s.getOwner()));
        return List.of(assistant, user);
    }

    /** 失败助手消息重试：重置 RUNNING 重新生成（保留原问题与 seq）。 */
    public KnowledgeQaMessageEntity retryMessage(String sessionId, String messageId) {
        KnowledgeQaSessionEntity s = ownedSession(sessionId);
        KnowledgeQaMessageEntity m = messages.findById(messageId).orElse(null);
        if (m == null || !sessionId.equals(m.getSessionId())
                || !KnowledgeQaMessageEntity.ROLE_ASSISTANT.equals(m.getRole())) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "消息不存在");
        }
        if (!KnowledgeQaMessageEntity.STATUS_FAILED.equals(m.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "仅失败的回答可重试");
        }
        m.setStatus(KnowledgeQaMessageEntity.STATUS_RUNNING);
        m.setError(null);
        m.setFinishedAt(null);
        messages.save(m);
        qaExecutor.submit(() -> answerQuietly(s.getId(), m.getId(), s.getOwner()));
        return m;
    }

    private void answerQuietly(String sessionId, String assistantId, String owner) {
        try {
            answer(sessionId, assistantId, owner);
        } catch (Throwable e) { // 含 Error：异步线程必须兜住，否则占位消息永远 RUNNING
            log.warn("知识问答回答生成失败: session={} msg={} errorType={}",
                    sessionId, assistantId, e.getClass().getSimpleName());
            failMessage(assistantId, e);
        }
    }

    private void answer(String sessionId, String assistantId, String owner) {
        KnowledgeQaMessageEntity assistant = messages.findById(assistantId).orElse(null);
        if (assistant == null) {
            return;
        }
        List<KnowledgeQaMessageEntity> all = messages.findBySessionIdOrderBySeqAsc(sessionId);
        KnowledgeQaMessageEntity question = all.stream()
                .filter(m -> m.getSeq() == assistant.getSeq() - 1
                        && KnowledgeQaMessageEntity.ROLE_USER.equals(m.getRole()))
                .findFirst().orElse(null);
        if (question == null) {
            throw new IllegalStateException("找不到对应的用户提问");
        }
        List<PublishedKnowledgeHit> hits =
                KnowledgeQaRetrieval.recall(knowledgeProvider, owner, question.getContent(), props.getQaTopN());
        List<KnowledgeQaMessageEntity> history = all.stream()
                .filter(m -> m.getSeq() < question.getSeq()
                        && KnowledgeQaMessageEntity.STATUS_SUCCEEDED.equals(m.getStatus()))
                .toList();
        String route = props.getQaRoute() == null ? ROUTE_RUNNER : props.getQaRoute().trim().toUpperCase();
        Prompt prompt = buildPrompt(hits, history, question.getContent(), props.getQaMaxInputTokens());

        String answerText;
        String aiSessionId = null;
        String aiModel = null;
        if (ROUTE_MODEL.equals(route)) {
            ModelAnswer ma = modelAnswer(prompt);
            answerText = ma.text();
            aiModel = ma.model();
        } else {
            OneShotAgentRunner runner = runnerProvider.getIfAvailable();
            if (runner == null) {
                throw new IllegalStateException("平台未装配 Agent Runner 执行能力，无法生成回答"
                        + "（不自动切回模型直连；可将 devmind.knowledge.qa-route 改为 MODEL）");
            }
            OneShotAgentRunner.Result result;
            try {
                result = runner.run(prompt.runnerText(), props.getQaTimeoutSeconds());
            } catch (RuntimeException e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                throw new IllegalStateException("Agent Runner 执行失败（节点不可用或超时 "
                        + props.getQaTimeoutSeconds() + "s）: " + reason, e);
            }
            answerText = result.summary();
            aiSessionId = result.sessionId();
        }
        if (answerText == null || answerText.isBlank()) {
            throw new IllegalStateException("AI 返回空回答");
        }

        assistant.setContent(answerText.trim());
        assistant.setStatus(KnowledgeQaMessageEntity.STATUS_SUCCEEDED);
        assistant.setCitationsJson(buildCitationsJson(hits, answerText));
        assistant.setAiRoute(route);
        assistant.setAiSessionId(aiSessionId);
        assistant.setAiModel(aiModel);
        assistant.setError(null);
        assistant.setFinishedAt(Instant.now());
        messages.save(assistant);
        sessions.findById(sessionId).ifPresent(s -> {
            s.setLastMessageAt(Instant.now());
            s.setUpdatedAt(Instant.now());
            sessions.save(s);
        });
    }

    private void failMessage(String assistantId, Throwable e) {
        messages.findById(assistantId).ifPresent(m -> {
            m.setStatus(KnowledgeQaMessageEntity.STATUS_FAILED);
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            m.setError(reason.length() <= 1000 ? reason : reason.substring(0, 1000));
            m.setFinishedAt(Instant.now());
            messages.save(m);
        });
    }

    private record ModelAnswer(String text, String model) {
    }

    private ModelAnswer modelAnswer(Prompt prompt) {
        ModelEndpointProvider provider = endpointProvider.getIfAvailable();
        if (provider == null) {
            throw new IllegalStateException("平台未装配模型端点能力，MODEL 路由无法执行");
        }
        ModelEndpointView endpoint = provider.defaultEndpoint(ModelEndpointView.KIND_CHAT)
                .orElseThrow(() -> new IllegalStateException("平台未配置默认对话模型端点，MODEL 路由无法执行"));
        if (!endpoint.chat() || endpoint.mock() || endpoint.baseUrl() == null || endpoint.baseUrl().isBlank()) {
            throw new IllegalStateException("默认模型端点不可用于问答（非对话/假端点/未配置地址）: "
                    + endpoint.id());
        }
        OpenAiCompatToolChat.Options options = new OpenAiCompatToolChat.Options(
                endpoint.baseUrl(), endpoint.apiKey(), endpoint.model(),
                endpoint.timeoutSeconds(), 0.3);
        OpenAiCompatToolChat.Completion completion = OpenAiCompatToolChat.complete(options, List.of(
                OpenAiCompatToolChat.Message.system(prompt.system()),
                OpenAiCompatToolChat.Message.user(prompt.user())), List.of());
        return new ModelAnswer(completion.content(), endpoint.model());
    }

    // ---------------- prompt 组装与预算（FR-03） ----------------

    private record Prompt(String system, String user) {
        String runnerText() {
            return system + "\n\n" + user;
        }
    }

    /**
     * 系统指令 + 编号知识块 + 近期历史 + 当前问题。超预算先丢最老历史、再减知识条数，
     * 知识正文不截断；减到 0 历史 + 1 条知识仍超预算则失败。
     */
    private Prompt buildPrompt(List<PublishedKnowledgeHit> hits, List<KnowledgeQaMessageEntity> history,
                               String question, int maxInputTokens) {
        String system = """
                你是 Dev-Mind 平台的知识库问答助手。规则：
                1. 仅依据下方「知识库内容」作答；使用某条知识时在回答中以 [编号] 标注引用（如 [1]）。
                2. 知识库内容不足以回答时，明确说明「知识库暂未覆盖该问题」；可补充通用经验，但必须明确标注为「通用建议（非知识库内容）」，且不得伪造 [编号] 引用。
                3. 回答使用 Markdown；涉及版本、环境、适用条件时以知识的适用性说明为准。
                4. 不读写任何文件，不执行任何命令，直接输出回答正文。
                """;
        List<PublishedKnowledgeHit> kept = new ArrayList<>(hits);
        List<KnowledgeQaMessageEntity> keptHistory = new ArrayList<>(history);
        while (true) {
            String user = userBlock(kept, keptHistory, question);
            int estimate = estimateTokens(system) + estimateTokens(user);
            if (estimate <= maxInputTokens) {
                return new Prompt(system, user);
            }
            if (!keptHistory.isEmpty()) {
                keptHistory.remove(0); // 先丢最老历史
            } else if (kept.size() > 1) {
                kept.remove(kept.size() - 1); // 再减知识条数（保留最相关的）
            } else {
                throw new IllegalStateException("输入约 " + estimate + " tokens，超过问答预算 "
                        + maxInputTokens + " tokens；请缩短问题或提高 devmind.knowledge.qa-max-input-tokens"
                        + "（知识正文未截断）");
            }
        }
    }

    private String userBlock(List<PublishedKnowledgeHit> hits, List<KnowledgeQaMessageEntity> history,
                             String question) {
        StringBuilder sb = new StringBuilder();
        sb.append("【知识库内容】\n");
        if (hits.isEmpty()) {
            sb.append("（本次检索未命中任何已发布知识，按规则 2 处理）\n");
        } else {
            int n = 1;
            for (PublishedKnowledgeHit hit : hits) {
                sb.append('[').append(n++).append("] 标题：").append(hit.title()).append('\n');
                if (hit.applicabilitySummary() != null && !hit.applicabilitySummary().isBlank()) {
                    sb.append("适用性：").append(hit.applicabilitySummary()).append('\n');
                }
                sb.append("结论：").append(hit.conclusion()).append("\n\n");
            }
        }
        if (!history.isEmpty()) {
            sb.append("【对话历史】\n");
            for (KnowledgeQaMessageEntity m : history) {
                sb.append(KnowledgeQaMessageEntity.ROLE_USER.equals(m.getRole()) ? "用户：" : "助手：")
                        .append(m.getContent()).append('\n');
            }
        }
        sb.append("【当前问题】\n").append(question);
        return sb.toString();
    }

    /** 引用解析：回答中出现的 [n] 且 n 在注入清单内 → 实际引用；清单恒落库供审计。 */
    private String buildCitationsJson(List<PublishedKnowledgeHit> hits, String answerText) {
        if (hits.isEmpty()) {
            return null;
        }
        Map<String, Object> root = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        int n = 1;
        for (PublishedKnowledgeHit hit : hits) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("n", n++);
            item.put("itemId", hit.itemId());
            item.put("itemRevisionId", hit.itemRevisionId());
            item.put("title", hit.title());
            items.add(item);
        }
        Set<Integer> cited = new LinkedHashSet<>();
        Matcher matcher = CITATION.matcher(answerText == null ? "" : answerText);
        while (matcher.find()) {
            int idx = Integer.parseInt(matcher.group(1));
            if (idx >= 1 && idx <= hits.size()) {
                cited.add(idx);
            }
        }
        root.put("items", items);
        root.put("cited", List.copyOf(cited));
        return mapper.writeValueAsString(root);
    }

    // ---------------- 总结与回流（FR-05） ----------------

    /** 发起总结：状态 RUNNING 后异步生成文档草稿。 */
    public KnowledgeQaSessionEntity requestSummary(String sessionId) {
        KnowledgeQaSessionEntity s = ownedSession(sessionId);
        if (KnowledgeQaSessionEntity.SUMMARY_RUNNING.equals(s.getSummaryStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "总结正在生成中，请稍候");
        }
        long pairs = messages.findBySessionIdOrderBySeqAsc(sessionId).stream()
                .filter(m -> KnowledgeQaMessageEntity.ROLE_USER.equals(m.getRole())).count();
        if (pairs < 1) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话还没有提问，无法总结");
        }
        s.setSummaryStatus(KnowledgeQaSessionEntity.SUMMARY_RUNNING);
        s.setSummaryError(null);
        s.setUpdatedAt(Instant.now());
        sessions.save(s);
        qaExecutor.submit(() -> summarizeQuietly(s.getId(), s.getOwner()));
        return s;
    }

    private void summarizeQuietly(String sessionId, String owner) {
        try {
            summarize(sessionId, owner);
        } catch (Throwable e) {
            log.warn("知识问答总结失败: session={} errorType={}", sessionId, e.getClass().getSimpleName());
            sessions.findById(sessionId).ifPresent(s -> {
                s.setSummaryStatus(KnowledgeQaSessionEntity.SUMMARY_FAILED);
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                s.setSummaryError(reason.length() <= 1000 ? reason : reason.substring(0, 1000));
                s.setUpdatedAt(Instant.now());
                sessions.save(s);
            });
        }
    }

    private void summarize(String sessionId, String owner) {
        List<KnowledgeQaMessageEntity> all = messages.findBySessionIdOrderBySeqAsc(sessionId).stream()
                .filter(m -> KnowledgeQaMessageEntity.STATUS_SUCCEEDED.equals(m.getStatus()))
                .toList();
        String system = """
                你是 Dev-Mind 平台的知识沉淀助手。把给定的问答会话总结成一篇可入库的知识文档，只输出一个 JSON 对象（不要输出其他内容），字段：
                - title：文档标题（一句话）
                - contentMd：Markdown 正文，面向后续读者，提炼已确认的结论、操作步骤、注意事项；去除客套与过程性内容
                - businessDomains：建议业务领域编码数组，从 [PRODUCT,RND,TECH,DELIVERY,OPS,TEST,PRESALES,INDUSTRY] 中选 0~2 个
                - contentTypes：建议知识内容类型编码数组，从 [CONCEPT,GUIDE,PARAM,TROUBLE,ARCH,STANDARD,TEST,CAPABILITY,REQUIREMENT,EXPERIENCE,REFERENCE] 中选 0~2 个
                只输出 JSON，不要用代码围栏包裹，不读写任何文件。
                """;
        // 超预算丢最老的问答对（明确标注省略），不截断保留内容
        List<KnowledgeQaMessageEntity> kept = new ArrayList<>(all);
        String transcript;
        boolean omitted = false;
        while (true) {
            transcript = transcript(kept, omitted);
            int estimate = estimateTokens(system) + estimateTokens(transcript);
            if (estimate <= props.getQaMaxInputTokens()) {
                break;
            }
            if (kept.size() <= SUMMARY_TRANSCRIPT_PAIRS_MIN) {
                throw new IllegalStateException("会话内容约 " + estimate + " tokens，超过总结预算 "
                        + props.getQaMaxInputTokens() + " tokens；请精简会话或提高预算");
            }
            kept.remove(0);
            omitted = true;
        }
        String route = props.getQaRoute() == null ? ROUTE_RUNNER : props.getQaRoute().trim().toUpperCase();
        String raw;
        if (ROUTE_MODEL.equals(route)) {
            raw = modelAnswer(new Prompt(system, transcript)).text();
        } else {
            OneShotAgentRunner runner = runnerProvider.getIfAvailable();
            if (runner == null) {
                throw new IllegalStateException("平台未装配 Agent Runner 执行能力，无法生成总结");
            }
            try {
                raw = runner.run(system + "\n\n" + transcript, props.getQaTimeoutSeconds()).summary();
            } catch (RuntimeException e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                throw new IllegalStateException("Agent Runner 执行失败: " + reason, e);
            }
        }
        Map<String, Object> draft = parseSummaryDraft(raw);
        sessions.findById(sessionId).ifPresent(s -> {
            s.setSummaryStatus(KnowledgeQaSessionEntity.SUMMARY_SUCCEEDED);
            s.setSummaryDraftJson(mapper.writeValueAsString(draft));
            s.setSummaryError(null);
            s.setUpdatedAt(Instant.now());
            sessions.save(s);
        });
    }

    private static String transcript(List<KnowledgeQaMessageEntity> messages, boolean omitted) {
        StringBuilder sb = new StringBuilder();
        if (omitted) {
            sb.append("（早期部分对话已省略）\n");
        }
        for (KnowledgeQaMessageEntity m : messages) {
            sb.append(KnowledgeQaMessageEntity.ROLE_USER.equals(m.getRole()) ? "用户：" : "助手：")
                    .append(m.getContent()).append("\n\n");
        }
        return sb.toString();
    }

    /** 宽松解析总结 JSON：容忍代码围栏与前后杂讯；校验 title/contentMd 非空。 */
    private Map<String, Object> parseSummaryDraft(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("AI 返回空总结");
        }
        String text = raw.trim();
        if (text.startsWith("```")) {
            text = text.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("```\\s*$", "").trim();
        }
        int from = text.indexOf('{');
        int to = text.lastIndexOf('}');
        if (from < 0 || to <= from) {
            throw new IllegalStateException("总结结果不是 JSON 对象");
        }
        Map<String, Object> parsed = mapper.readValue(text.substring(from, to + 1),
                new TypeReference<>() {
                });
        Object title = parsed.get("title");
        Object contentMd = parsed.get("contentMd");
        if (title == null || title.toString().isBlank()
                || contentMd == null || contentMd.toString().isBlank()) {
            throw new IllegalStateException("总结结果缺少 title 或 contentMd");
        }
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("title", title.toString().trim());
        draft.put("contentMd", contentMd.toString());
        draft.put("businessDomains", stringList(parsed.get("businessDomains")));
        draft.put("contentTypes", stringList(parsed.get("contentTypes")));
        return draft;
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().filter(String.class::isInstance).map(String.class::cast)
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** 总结回流：经统一收集网关以手工来源提交为 MD 资料（FR-01 语义），回写资料指针。 */
    public ReceiptView collect(String sessionId, String title, String contentMd,
                               List<String> businessDomains, List<String> contentTypes) {
        KnowledgeQaSessionEntity s = ownedSession(sessionId);
        if (!authz.canContribute()) {
            throw new DevMindException(ErrorCode.FORBIDDEN, "缺少知识贡献授权（contribute），无法回流收集");
        }
        if (title == null || title.isBlank() || contentMd == null || contentMd.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "标题与正文不能为空");
        }
        IngestCommand command = new IngestCommand("1.0", null, null,
                "qa-collect:" + sessionId + ":" + KnowledgeIds.of("c"),
                null, null, title.trim(), "MD", contentMd, null, null, null,
                null, "qa-session:" + sessionId, null, null,
                businessDomains == null ? List.of() : businessDomains,
                contentTypes == null ? List.of() : contentTypes,
                null, List.of("知识问答回流"), "PRIVATE", null, null,
                Map.of("qaSessionId", sessionId), null, null);
        ReceiptView receipt = ingest.submit(command);
        s.setCollectedMaterialId(receipt.materialId());
        s.setUpdatedAt(Instant.now());
        sessions.save(s);
        return receipt;
    }

    // ---------------- 小工具 ----------------

    private static KnowledgeQaMessageEntity newMessage(String sessionId, int seq, String role,
                                                       String content) {
        KnowledgeQaMessageEntity m = new KnowledgeQaMessageEntity();
        m.setId(KnowledgeIds.of("kqm"));
        m.setSessionId(sessionId);
        m.setSeq(seq);
        m.setRole(role);
        m.setContent(content);
        m.setCreatedAt(Instant.now());
        return m;
    }

    /** CJK 感知粗估（与 FR-13 同口径）：CJK 每字 1 token，其余约 4 字符 1 token。 */
    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            Character.UnicodeBlock block = Character.UnicodeBlock.of(text.charAt(i));
            if (block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                    || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A) {
                cjk++;
            } else {
                other++;
            }
        }
        return cjk + other / 4 + 1;
    }
}
