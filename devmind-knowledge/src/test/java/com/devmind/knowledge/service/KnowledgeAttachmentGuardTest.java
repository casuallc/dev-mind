package com.devmind.knowledge.service;

import com.devmind.common.attachment.AttachmentReadContext;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** CAP-119 §7：托管附件守卫必须失败关闭；只有具体资料修订引用 + 授权主体可读。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeAttachmentGuardTest {

    @Mock KnowledgeMaterialRevisionRepository revisions;
    @Mock KnowledgeMaterialRepository materials;
    @Mock KnowledgeAuthorizationService authorization;

    private KnowledgeAttachmentGuard guard;
    private KnowledgeMaterialRevisionEntity revision;
    private KnowledgeMaterialEntity material;

    @BeforeEach
    void setUp() {
        guard = new KnowledgeAttachmentGuard(revisions, materials, authorization);
        revision = new KnowledgeMaterialRevisionEntity();
        revision.setId("rev_1");
        revision.setMaterialId("mat_1");
        revision.setAttachmentId("att_1");
        material = new KnowledgeMaterialEntity();
        material.setId("mat_1");
        when(revisions.findById("rev_1")).thenReturn(Optional.of(revision));
        when(revisions.existsByAttachmentId("att_1")).thenReturn(true);
        when(revisions.existsByAttachmentId("att_orphan")).thenReturn(false);
        when(materials.findById("mat_1")).thenReturn(Optional.of(material));
        when(authorization.actor()).thenReturn("alice");
        when(authorization.canReadMaterial(material)).thenReturn(true);
    }

    @Test
    void readRequiresConcreteRevisionReference() {
        assertThat(guard.canRead("att_1", AttachmentReadContext.user("alice"))).isFalse();
        assertThat(guard.canRead("att_1", new AttachmentReadContext("alice", "material-item", "rev_1")))
                .isFalse();
        assertThat(guard.canRead("att_1", new AttachmentReadContext("alice",
                KnowledgeAttachmentGuard.REFERENCE_REVISION, "rev_missing"))).isFalse();
    }

    @Test
    void readRequiresRevisionToActuallyReferenceTheAttachment() {
        assertThat(guard.canRead("att_other", new AttachmentReadContext("alice",
                KnowledgeAttachmentGuard.REFERENCE_REVISION, "rev_1"))).isFalse();
    }

    @Test
    void readRequiresContextActorToMatchCurrentActor() {
        assertThat(guard.canRead("att_1", new AttachmentReadContext("bob",
                KnowledgeAttachmentGuard.REFERENCE_REVISION, "rev_1"))).isFalse();
    }

    @Test
    void readDeniedWhenMaterialAclDenies() {
        when(authorization.canReadMaterial(material)).thenReturn(false);
        assertThat(guard.canRead("att_1", new AttachmentReadContext("alice",
                KnowledgeAttachmentGuard.REFERENCE_REVISION, "rev_1"))).isFalse();
    }

    @Test
    void readAllowedWithValidReferenceAndAcl() {
        assertThat(guard.canRead("att_1", new AttachmentReadContext("alice",
                KnowledgeAttachmentGuard.REFERENCE_REVISION, "rev_1"))).isTrue();
    }

    @Test
    void authorizationExceptionsFailClosed() {
        when(authorization.canReadMaterial(any())).thenThrow(new IllegalStateException("boom"));
        assertThat(guard.canRead("att_1", new AttachmentReadContext("alice",
                KnowledgeAttachmentGuard.REFERENCE_REVISION, "rev_1"))).isFalse();
    }

    @Test
    void deleteAndScopeOnlyAllowedForOrphans() {
        assertThat(guard.canDelete("att_1")).isFalse();
        assertThat(guard.canChangeScope("att_1")).isFalse();
        assertThat(guard.canDelete("att_orphan")).isTrue();
        assertThat(guard.canChangeScope("att_orphan")).isTrue();
    }

    @Test
    void referenceLookupFailureFailsClosed() {
        when(revisions.existsByAttachmentId(anyString())).thenThrow(new IllegalStateException("db down"));
        assertThat(guard.canDelete("att_1")).isFalse();
        assertThat(guard.canChangeScope("att_1")).isFalse();
        assertThat(guard.isManaged("att_1")).isTrue();
    }
}
