package com.devmind.knowledge.controller;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeQaViews.ArchiveQaSessionRequest;
import com.devmind.knowledge.dto.KnowledgeQaViews.CollectQaSummaryRequest;
import com.devmind.knowledge.dto.KnowledgeQaViews.CreateQaSessionRequest;
import com.devmind.knowledge.dto.KnowledgeQaViews.PostQaMessageRequest;
import com.devmind.knowledge.dto.KnowledgeQaViews.QaMessageView;
import com.devmind.knowledge.dto.KnowledgeQaViews.QaPostedMessagesView;
import com.devmind.knowledge.dto.KnowledgeQaViews.QaSessionView;
import com.devmind.knowledge.dto.KnowledgeViews.ReceiptView;
import com.devmind.knowledge.model.KnowledgeQaMessageEntity;
import com.devmind.knowledge.model.KnowledgeQaSessionEntity;
import com.devmind.knowledge.service.KnowledgeQaService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

/**
 * CAP-122 知识问答 REST API：会话管理 / 多轮消息（异步回答）/ 总结回流。
 * 权限判定全在服务层（owner 404；collect 需 contribute 授权）；本控制器只做绑定与 JSON 解析。
 */
@RestController
@RequestMapping("/api/knowledge-ingest/qa-sessions")
public class KnowledgeQaController {

    private static final TypeReference<Map<String, Object>> JSON_OBJECT = new TypeReference<>() {
    };

    private final KnowledgeQaService qa;
    private final ObjectMapper mapper;

    public KnowledgeQaController(KnowledgeQaService qa, ObjectMapper mapper) {
        this.qa = qa;
        this.mapper = mapper;
    }

    // ---------------- 会话（FR-01） ----------------

    @PostMapping
    public QaSessionView createSession(@RequestBody(required = false) CreateQaSessionRequest req) {
        return sessionView(qa.createSession(req == null ? null : req.title()));
    }

    @GetMapping
    public List<QaSessionView> listSessions(
            @RequestParam(required = false, defaultValue = "false") boolean includeArchived) {
        return qa.listSessions(includeArchived).stream().map(this::sessionView).toList();
    }

    @GetMapping("/{id}")
    public QaSessionView session(@PathVariable String id) {
        return sessionView(qa.ownedSession(id));
    }

    @PostMapping("/{id}/archive")
    public QaSessionView archive(@PathVariable String id,
                                 @RequestBody(required = false) ArchiveQaSessionRequest req) {
        return sessionView(qa.archive(id, req == null || req.archived() == null || req.archived()));
    }

    // ---------------- 消息（FR-02/03/04） ----------------

    @GetMapping("/{id}/messages")
    public List<QaMessageView> messages(@PathVariable String id) {
        qa.ownedSession(id);
        return qa.sessionMessages(id).stream().map(this::messageView).toList();
    }

    /** 发消息：落用户消息 + RUNNING 助手占位，回答异步生成，前端轮询 messages。 */
    @PostMapping("/{id}/messages")
    public QaPostedMessagesView postMessage(@PathVariable String id,
                                            @RequestBody PostQaMessageRequest req) {
        List<KnowledgeQaMessageEntity> pair = qa.postMessage(id, req == null ? null : req.content());
        return new QaPostedMessagesView(messageView(pair.get(0)), messageView(pair.get(1)));
    }

    /** 失败回答重试：仅 FAILED 助手消息可重试。 */
    @PostMapping("/{id}/messages/{messageId}/retry")
    public QaMessageView retry(@PathVariable String id, @PathVariable String messageId) {
        return messageView(qa.retryMessage(id, messageId));
    }

    // ---------------- 总结与回流（FR-05） ----------------

    /** 发起总结：状态 RUNNING 后异步生成草稿，前端轮询会话详情。 */
    @PostMapping("/{id}/summary")
    public QaSessionView requestSummary(@PathVariable String id) {
        return sessionView(qa.requestSummary(id));
    }

    /** 总结回流：以手工来源提交为 MD 资料进入收集流程，回写 collectedMaterialId。 */
    @PostMapping("/{id}/collect")
    public ReceiptView collect(@PathVariable String id,
                               @RequestBody CollectQaSummaryRequest req) {
        if (req == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "回流收集请求不能为空");
        }
        return qa.collect(id, req.title(), req.contentMd(), req.businessDomains(), req.contentTypes());
    }

    // ---------------- 视图组装 ----------------

    private QaSessionView sessionView(KnowledgeQaSessionEntity s) {
        Map<String, Object> draft = parseJson(s.getSummaryDraftJson());
        return QaSessionView.of(s, draft);
    }

    private QaMessageView messageView(KnowledgeQaMessageEntity m) {
        return QaMessageView.of(m, parseJson(m.getCitationsJson()));
    }

    private Map<String, Object> parseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(json, JSON_OBJECT);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
