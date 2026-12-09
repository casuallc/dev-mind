package com.devmind.knowledge.service;

import com.devmind.knowledge.dto.KnowledgeViews.ArtifactView;
import com.devmind.knowledge.dto.KnowledgeViews.ClassificationSelection;
import com.devmind.knowledge.dto.KnowledgeViews.GrantView;
import com.devmind.knowledge.dto.KnowledgeViews.MaterialView;
import com.devmind.knowledge.dto.KnowledgeViews.RevisionView;
import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialGrantEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.model.KnowledgeRevisionContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeRevisionContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeRevisionDomainRepository;
import org.springframework.stereotype.Component;

import java.util.List;

/** CAP-119 M0 实体 → 对外视图装配；分类值按原始/建议/确认来源原样返回。 */
@Component
public class KnowledgeViewAssembler {

    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeRevisionDomainRepository revisionDomains;
    private final KnowledgeRevisionContentTypeRepository revisionContentTypes;

    public KnowledgeViewAssembler(KnowledgeMaterialRevisionRepository revisions,
                                  KnowledgeRevisionDomainRepository revisionDomains,
                                  KnowledgeRevisionContentTypeRepository revisionContentTypes) {
        this.revisions = revisions;
        this.revisionDomains = revisionDomains;
        this.revisionContentTypes = revisionContentTypes;
    }

    public RevisionView revision(KnowledgeMaterialRevisionEntity r) {
        return new RevisionView(r.getId(), r.getMaterialId(), r.getRevisionNo(), r.getSourceRevision(),
                r.getContentDigest(), r.getTitle(), r.getFormat(), r.getSourceLocation(),
                r.getParseStatus(), r.isBusinessDomainPending(), r.isContentTypePending(),
                r.getAttachmentId(), r.getSourceFieldsJson(), r.getCollectedAt(), r.getCreatedAt(),
                domains(r.getId()), contentTypes(r.getId()), r.getAnalysisMode(),
                r.getAnalysisTemplateId(), r.getAnalysisTemplateKey(), r.getAnalysisTemplateVersion(),
                r.getAnalysisTemplateVersionId(), r.getAnalysisRunId());
    }

    public MaterialView material(KnowledgeMaterialEntity m) {
        KnowledgeMaterialRevisionEntity latest =
                revisions.findFirstByMaterialIdOrderByRevisionNoDesc(m.getId()).orElse(null);
        return new MaterialView(m.getId(), m.getSourceInstanceId(), m.getSourceRecordId(),
                m.getMaintainer(), m.getAccessMode(), m.getSensitivity(), m.getProjectId(),
                m.getStatus(),
                latest == null ? null : latest.getTitle(),
                latest == null ? 0 : latest.getRevisionNo(),
                latest == null ? null : latest.getParseStatus(),
                latest == null ? List.of() : domains(latest.getId()),
                latest == null ? List.of() : contentTypes(latest.getId()),
                m.getCreatedAt(), m.getUpdatedAt());
    }

    public ArtifactView artifact(KnowledgeArtifactEntity a) {
        return new ArtifactView(a.getId(), a.getRevisionId(), a.getArtifactType(), a.getStatus(),
                a.getAttemptCount(), a.getError(), a.getBody(), a.getCreatedAt(), a.getUpdatedAt());
    }

    public GrantView grant(KnowledgeMaterialGrantEntity g) {
        return new GrantView(g.getId(), g.getMaterialId(), g.getSubjectType(), g.getSubjectId(),
                g.getPermission(), g.getGrantedBy(), g.getCreatedAt());
    }

    private List<ClassificationSelection> domains(String revisionId) {
        return revisionDomains.findByRevisionId(revisionId).stream()
                .map(this::domainSelection).toList();
    }

    private List<ClassificationSelection> contentTypes(String revisionId) {
        return revisionContentTypes.findByRevisionId(revisionId).stream()
                .map(this::contentTypeSelection).toList();
    }

    private ClassificationSelection domainSelection(KnowledgeRevisionDomainEntity d) {
        return new ClassificationSelection(d.getCode(), d.getValueSource(), d.isPrimaryFlag());
    }

    private ClassificationSelection contentTypeSelection(KnowledgeRevisionContentTypeEntity c) {
        return new ClassificationSelection(c.getCode(), c.getValueSource(), c.isPrimaryFlag());
    }
}
