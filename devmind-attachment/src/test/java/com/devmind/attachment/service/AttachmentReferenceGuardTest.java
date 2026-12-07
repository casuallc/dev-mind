package com.devmind.attachment.service;

import com.devmind.attachment.config.AttachmentProperties;
import com.devmind.attachment.controller.AttachmentController;
import com.devmind.attachment.model.AttachmentEntity;
import com.devmind.auth.IdentityService;
import com.devmind.auth.model.UserEntity;
import com.devmind.common.attachment.AttachmentReadContext;
import com.devmind.common.attachment.AttachmentReferenceGuard;
import com.devmind.common.attachment.AttachmentStore;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** CAP-119：托管标记、守卫交集及每条附件访问/生命周期路径的契约。 */
class AttachmentReferenceGuardTest {
    @TempDir Path root;
    private AttachmentServiceTest.FakeRepo repo;
    private StaticListableBeanFactory beans;
    private AttachmentService service;
    private AttachmentStore store;
    private AttachmentContentResolverImpl resolver;
    private String actor = "alice";
    private boolean admin;

    @BeforeEach
    void setup() {
        repo = new AttachmentServiceTest.FakeRepo();
        beans = new StaticListableBeanFactory();
        AttachmentReferencePolicy policy = new AttachmentReferencePolicy(
                beans.getBeanProvider(AttachmentReferenceGuard.class));
        AttachmentProperties props = new AttachmentProperties();
        props.setRootDir(root.toString());
        IdentityService identity = new IdentityService(null, null, null) {
            @Override public String currentActor() { return actor; }
            @Override public Optional<UserEntity> currentUser() {
                UserEntity user = new UserEntity();
                user.setRole(admin ? UserEntity.ROLE_ADMIN : UserEntity.ROLE_DEVELOPER);
                return Optional.of(user);
            }
        };
        service = new AttachmentService(repo.jpa(), props, identity, policy);
        store = new AttachmentStoreImpl(service);
        resolver = new AttachmentContentResolverImpl(repo.jpa(), service, policy);
    }

    private String managed() {
        return store.storeManaged(new ByteArrayInputStream(new byte[]{1, 2, 3}), 3,
                "original.png", "image/png", "alice", null, null, "knowledge");
    }

    private String ordinary() {
        return store.store(new ByteArrayInputStream(new byte[]{4, 5}), 2,
                "ordinary.png", "image/png", "PRIVATE", "alice", null, null);
    }

    private MutableGuard guard(String id, String attachment) {
        MutableGuard guard = new MutableGuard(id, attachment);
        beans.addBean(id, guard);
        return guard;
    }

    private void notFound(Runnable operation) {
        assertEquals(ErrorCode.NOT_FOUND, assertThrows(DevMindException.class, operation::run).getErrorCode());
    }

    private void conflict(Runnable operation) {
        assertEquals(ErrorCode.CONFLICT, assertThrows(DevMindException.class, operation::run).getErrorCode());
    }

    @Test
    void markerIsPersistedAtRegistrationAndMissingGuardFailsClosedEvenForAdmin() {
        String id = managed();
        AttachmentEntity entity = repo.store.get(id);
        assertEquals("knowledge", entity.getManagedBy());
        assertEquals("PRIVATE", entity.getScope());
        assertNull(entity.getExpiresAt());
        // 故意改成 SHARED：持久化标记仍具有约束力。
        entity.setScope("SHARED");
        admin = true;
        assertTrue(service.list(null, null, null).isEmpty());
        notFound(() -> service.get(id));
        notFound(() -> service.raw(id));
        notFound(() -> service.updateScope(id, "SHARED"));
        notFound(() -> service.updateMeta(id, null, null, "2000-01-01 00:00:00"));
        notFound(() -> service.delete(id));
        conflict(() -> store.delete(id));
        assertFalse(service.batchDelete(java.util.List.of(id)).getFirst().ok());
        assertTrue(resolver.resolve(id).isEmpty());
        assertTrue(resolver.resolveAny(id).isEmpty());
        assertTrue(resolver.meta(id).isEmpty());
        assertTrue(resolver.resolve(id, new AttachmentReadContext("alice", "revision", "r1")).isEmpty());
        assertTrue(repo.store.containsKey(id));
    }

    @Test
    void guardianMustMatchMarkerAndActuallyClaimTheAsset() {
        String id = managed();
        MutableGuard wrong = guard("other-domain", id);
        wrong.read = true;
        notFound(() -> service.raw(id));
        MutableGuard owner = guard("knowledge", "different-asset");
        owner.read = true;
        notFound(() -> service.get(id));
        owner.attachment = id;
        assertEquals(id, service.get(id).attachmentId());
    }

    @Test
    void authorizedReaderDoesNotNeedUploaderOrSharedScopeAndRevocationIsImmediate() {
        String id = managed();
        MutableGuard owner = guard("knowledge", id);
        owner.read = true;
        actor = "bob";
        assertEquals(id, service.get(id).attachmentId());
        assertEquals(1, service.list(null, null, null).size());
        assertTrue(service.raw(id).managed());
        assertEquals("no-store", new AttachmentController(service).raw(id).getHeaders().getCacheControl());
        owner.read = false;
        assertTrue(service.list(null, null, null).isEmpty());
        notFound(() -> service.raw(id));
        notFound(() -> service.delete(id));
    }

    @Test
    void genericResolversAlwaysExcludeManagedAssetsEvenWhenAuthorized() {
        String id = managed();
        MutableGuard owner = guard("knowledge", id);
        owner.read = true;
        assertTrue(resolver.resolve(id).isEmpty());
        assertTrue(resolver.resolveAny(id).isEmpty());
        assertTrue(resolver.meta(id).isEmpty());
        assertTrue(resolver.resolve(id, AttachmentReadContext.user("alice")).isEmpty());
        assertTrue(resolver.meta(id, null).isEmpty());
        var valid = new AttachmentReadContext("alice", "revision", "r1");
        assertArrayEquals(new byte[]{1, 2, 3}, resolver.resolve(id, valid).orElseThrow().bytes());
        assertEquals(3, resolver.meta(id, valid).orElseThrow().sizeBytes());
        assertTrue(resolver.resolve(id, new AttachmentReadContext("bob", "revision", "r1")).isEmpty());
        assertTrue(resolver.meta(id, new AttachmentReadContext("alice", "revision", "r2")).isEmpty());
        owner.read = false;
        assertTrue(resolver.resolve(id, valid).isEmpty());
    }

    @Test
    void multipleClaimantsUseIntersectionAndSystemDeletionNeverBypassesIt() {
        String id = managed();
        MutableGuard owner = guard("knowledge", id);
        MutableGuard second = guard("audit", id);
        owner.read = true;
        notFound(() -> service.get(id));
        second.read = true;
        assertEquals(id, service.get(id).attachmentId());
        owner.delete = true;
        conflict(() -> service.delete(id));
        conflict(() -> store.delete(id));
        owner.changeScope = true;
        conflict(() -> service.updateScope(id, "SHARED"));
        conflict(() -> service.updateMeta(id, "edit", "tag", ""));
        second.changeScope = true;
        assertEquals("SHARED", service.updateScope(id, "SHARED").scope());
        second.delete = true;
        store.delete(id);
        assertFalse(repo.store.containsKey(id));
    }

    @Test
    void cleanupSkipsManagedAssetsEvenWhenGuardsAllowDeleteAndCountsOnlyRealDeletes() throws Exception {
        String id = managed();
        String plain = ordinary();
        MutableGuard owner = guard("knowledge", id);
        owner.delete = true;
        repo.store.get(id).setExpiresAt(Instant.now().minusSeconds(10));
        repo.store.get(plain).setExpiresAt(Instant.now().minusSeconds(10));
        Path managedPath = root.resolve(repo.store.get(id).getStoragePath());
        Path ordinaryPath = root.resolve(repo.store.get(plain).getStoragePath());
        assertEquals(1, service.cleanupExpired(Instant.now()));
        assertTrue(Files.exists(managedPath));
        assertTrue(Files.notExists(ordinaryPath));
        beans = new StaticListableBeanFactory(); // 另一个无守卫实例模拟重启后实现缺席。
        AttachmentProperties props = new AttachmentProperties();
        props.setRootDir(root.toString());
        AttachmentService withoutGuard = new AttachmentService(repo.jpa(), props, null,
                new AttachmentReferencePolicy(beans.getBeanProvider(AttachmentReferenceGuard.class)));
        assertEquals(0, withoutGuard.cleanupExpired(Instant.now()));
        assertTrue(Files.exists(managedPath));
    }

    @Test
    void guardCanAlsoProtectExistingUnmarkedAttachment() {
        String id = ordinary();
        guard("knowledge", id);
        notFound(() -> service.raw(id));
        assertTrue(resolver.resolveAny(id).isEmpty());
        conflict(() -> store.delete(id));
    }

    @Test
    void guardExceptionsDoNotFallBackToOrdinaryPermissionsOrGenericResolvers() {
        String id = ordinary();
        MutableGuard broken = guard("knowledge", id);
        broken.failInspection = true;
        admin = true;
        notFound(() -> service.get(id));
        assertTrue(resolver.resolveAny(id).isEmpty());
        conflict(() -> store.delete(id));
        broken.failInspection = false;
        broken.failAuthorization = true;
        notFound(() -> service.raw(id));
        conflict(() -> store.delete(id));
        repo.store.get(id).setExpiresAt(Instant.now().minusSeconds(10));
        assertEquals(0, service.cleanupExpired(Instant.now()));
    }

    @Test
    void duplicateGuardIdsFailClosed() {
        String id = managed();
        guard("knowledge", id).read = true;
        beans.addBean("duplicate", new MutableGuard("knowledge", id));
        notFound(() -> service.get(id));
        assertTrue(resolver.resolveAny(id).isEmpty());
    }

    @Test
    void managedOrphanCompensationOnlyByOwningDomainAndNeverPastGuards() {
        // 无引用登记的孤儿：只有同托管域可补偿删除，通用删除仍拒绝。
        String orphan = managed();
        conflict(() -> store.deleteManaged(orphan, "other-domain"));
        conflict(() -> store.delete(orphan));
        assertTrue(repo.store.containsKey(orphan));
        store.deleteManaged(orphan, "knowledge");
        assertFalse(repo.store.containsKey(orphan));

        // 有守卫声明引用时仍须守卫授权。
        String guarded = managed();
        MutableGuard owner = guard("knowledge", guarded);
        owner.delete = false;
        conflict(() -> store.deleteManaged(guarded, "knowledge"));
        assertTrue(repo.store.containsKey(guarded));
        owner.delete = true;
        store.deleteManaged(guarded, "knowledge");
        assertFalse(repo.store.containsKey(guarded));

        // 守卫不可用无法证明无人引用 → 拒绝。
        String broken = managed();
        guard("knowledge", broken).failInspection = true;
        conflict(() -> store.deleteManaged(broken, "knowledge"));
        assertTrue(repo.store.containsKey(broken));
    }

    @Test
    void ordinaryAssetsKeepExistingSystemAndResolverBehavior() {
        String id = ordinary();
        assertTrue(resolver.resolve(id).isPresent());
        assertTrue(resolver.resolveAny(id).isPresent());
        assertTrue(resolver.meta(id).isPresent());
        assertFalse(service.raw(id).managed());
        assertTrue(resolver.resolve(id, new AttachmentReadContext("alice", "revision", "r1")).isEmpty());
        store.delete(id);
        assertFalse(repo.store.containsKey(id));
        assertDoesNotThrow(() -> store.delete(id));
    }

    static class MutableGuard implements AttachmentReferenceGuard {
        final String id;
        String attachment;
        boolean read, delete, changeScope, failInspection, failAuthorization;

        MutableGuard(String id, String attachment) { this.id = id; this.attachment = attachment; }
        @Override public String id() { return id; }
        @Override public boolean isManaged(String attachmentId) {
            if (failInspection) throw new IllegalStateException("unavailable");
            return attachment.equals(attachmentId);
        }
        @Override public boolean canRead(String attachmentId, AttachmentReadContext context) {
            if (failAuthorization) throw new IllegalStateException("unavailable");
            return read && (context.referenceId() == null || ("alice".equals(context.actor())
                    && "revision".equals(context.referenceType()) && "r1".equals(context.referenceId())));
        }
        @Override public boolean canDelete(String attachmentId) {
            if (failAuthorization) throw new IllegalStateException("unavailable");
            return delete;
        }
        @Override public boolean canChangeScope(String attachmentId) { return changeScope; }
    }
}
