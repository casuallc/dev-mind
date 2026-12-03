package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.RelationView;
import com.devmind.knowledge.model.KnowledgeDocument;
import com.devmind.knowledge.model.KnowledgeDocumentRelation;
import com.devmind.knowledge.repo.KnowledgeDocumentRelationRepository;
import com.devmind.knowledge.repo.KnowledgeDocumentRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 文档关联关系服务（CAP-117 FR-10）：全员提案、有权限者确认/驳回。
 * SUPERSEDE 确认后联动目标文档 quality_status=OUTDATED（不自动改生命周期）。
 */
@Service
public class KnowledgeRelationService {

    private static final List<String> ACTIVE_STATUSES = List.of(
            KnowledgeDocumentRelation.STATUS_PROPOSED, KnowledgeDocumentRelation.STATUS_CONFIRMED);

    private final KnowledgeDocumentRelationRepository relationRepository;
    private final KnowledgeDocumentRepository documentRepository;

    public KnowledgeRelationService(KnowledgeDocumentRelationRepository relationRepository,
                           KnowledgeDocumentRepository documentRepository) {
        this.relationRepository = relationRepository;
        this.documentRepository = documentRepository;
    }

    /** 提案：全员可提；源≠目标；同三元组已有未决/已确认关系则冲突。 */
    public RelationView propose(Long sourceDocumentId, Long targetDocumentId,
                                String relationType, String note, String actor) {
        if (sourceDocumentId.equals(targetDocumentId)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "源文档与目标文档不能是同一篇");
        }
        KnowledgeDocument source = requireDocument(sourceDocumentId);
        KnowledgeDocument target = requireDocument(targetDocumentId);
        relationRepository.findBySourceDocumentIdAndTargetDocumentIdAndRelationTypeAndStatusIn(
                sourceDocumentId, targetDocumentId, relationType, ACTIVE_STATUSES)
                .ifPresent(existing -> {
                    throw new DevMindException(ErrorCode.CONFLICT,
                            "同类型关系已存在（id=" + existing.getId() + ", 状态=" + existing.getStatus() + "）");
                });
        KnowledgeDocumentRelation relation = new KnowledgeDocumentRelation();
        relation.setSourceDocumentId(sourceDocumentId);
        relation.setTargetDocumentId(targetDocumentId);
        relation.setRelationType(relationType);
        relation.setStatus(KnowledgeDocumentRelation.STATUS_PROPOSED);
        relation.setNote(note == null || note.isBlank() ? null : note.trim());
        relation.setProposedBy(actor);
        relation.setProposedAt(Instant.now());
        relationRepository.save(relation);
        return RelationView.from(relation, source.getTitle(), target.getTitle());
    }

    /** 确认：PROPOSED → CONFIRMED；SUPERSEDE 联动目标质量状态 = OUTDATED。 */
    public RelationView confirm(Long relationId, String actor) {
        KnowledgeDocumentRelation relation = requireProposed(relationId);
        relation.setStatus(KnowledgeDocumentRelation.STATUS_CONFIRMED);
        relation.setConfirmedBy(actor);
        relation.setConfirmedAt(Instant.now());
        relationRepository.save(relation);
        KnowledgeDocument source = requireDocument(relation.getSourceDocumentId());
        KnowledgeDocument target = requireDocument(relation.getTargetDocumentId());
        if (KnowledgeDocumentRelation.TYPE_SUPERSEDE.equals(relation.getRelationType())
                && !KnowledgeDocument.QUALITY_OUTDATED.equals(target.getQualityStatus())) {
            target.setQualityStatus(KnowledgeDocument.QUALITY_OUTDATED);
            target.setUpdatedAt(Instant.now());
            documentRepository.save(target);
        }
        return RelationView.from(relation, source.getTitle(), target.getTitle());
    }

    /** 驳回：PROPOSED → REJECTED（终态，不再可确认）。 */
    public RelationView reject(Long relationId, String actor) {
        KnowledgeDocumentRelation relation = requireProposed(relationId);
        relation.setStatus(KnowledgeDocumentRelation.STATUS_REJECTED);
        relation.setConfirmedBy(actor);
        relation.setConfirmedAt(Instant.now());
        relationRepository.save(relation);
        KnowledgeDocument source = requireDocument(relation.getSourceDocumentId());
        KnowledgeDocument target = requireDocument(relation.getTargetDocumentId());
        return RelationView.from(relation, source.getTitle(), target.getTitle());
    }

    /** 双向列出文档关系（源或目标命中），附两端标题。documentId 为空则全量列表。 */
    public List<RelationView> list(Long documentId) {
        List<KnowledgeDocumentRelation> relations = documentId == null
                ? relationRepository.findAll()
                : relationRepository.findByDocumentId(documentId);
        Set<Long> docIds = new HashSet<>();
        for (KnowledgeDocumentRelation r : relations) {
            docIds.add(r.getSourceDocumentId());
            docIds.add(r.getTargetDocumentId());
        }
        Map<Long, String> titles = new HashMap<>();
        if (!docIds.isEmpty()) {
            documentRepository.findAllById(docIds).forEach(d -> titles.put(d.getId(), d.getTitle()));
        }
        return relations.stream()
                .map(r -> RelationView.from(r,
                        titles.getOrDefault(r.getSourceDocumentId(), "#" + r.getSourceDocumentId()),
                        titles.getOrDefault(r.getTargetDocumentId(), "#" + r.getTargetDocumentId())))
                .toList();
    }

    private KnowledgeDocument requireDocument(Long id) {
        return documentRepository.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "文档不存在: " + id));
    }

    private KnowledgeDocumentRelation requireProposed(Long relationId) {
        KnowledgeDocumentRelation relation = relationRepository.findById(relationId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "关系不存在: " + relationId));
        if (!KnowledgeDocumentRelation.STATUS_PROPOSED.equals(relation.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "关系状态须为 PROPOSED（当前: " + relation.getStatus() + "，已终态不可再处理）");
        }
        return relation;
    }
}
