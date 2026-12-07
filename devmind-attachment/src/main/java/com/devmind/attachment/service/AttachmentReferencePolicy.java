package com.devmind.attachment.service;

import com.devmind.attachment.model.AttachmentEntity;
import com.devmind.common.attachment.AttachmentReadContext;
import com.devmind.common.attachment.AttachmentReferenceGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.Predicate;

/** CAP-119：所有附件入口共用的 fail-closed 托管判定，不缓存权限。 */
@Component
public class AttachmentReferencePolicy {
    private static final Logger log = LoggerFactory.getLogger(AttachmentReferencePolicy.class);
    private final ObjectProvider<AttachmentReferenceGuard> guards;

    public AttachmentReferencePolicy(ObjectProvider<AttachmentReferenceGuard> guards) {
        this.guards = guards;
    }

    public boolean isManaged(AttachmentEntity attachment) {
        return inspect(attachment).managed();
    }

    public boolean canRead(AttachmentEntity attachment, AttachmentReadContext context) {
        return permits(attachment, guard -> guard.canRead(attachment.getId(), context));
    }

    public boolean canDelete(AttachmentEntity attachment) {
        return permits(attachment, guard -> guard.canDelete(attachment.getId()));
    }

    public boolean canChangeScope(AttachmentEntity attachment) {
        return permits(attachment, guard -> guard.canChangeScope(attachment.getId()));
    }

    /**
     * CAP-119 补偿删除前置：是否有守卫实际声明引用。无可判定性（守卫缺席或抛错）无从
     * 证明“无人引用”，一律按已引用处理（fail-closed）。
     */
    public boolean isClaimed(AttachmentEntity attachment) {
        State state = inspect(attachment);
        return state.unavailable() || !state.claimants().isEmpty();
    }

    private boolean permits(AttachmentEntity attachment, Predicate<AttachmentReferenceGuard> check) {
        State state = inspect(attachment);
        if (!state.valid()) {
            return false;
        }
        try {
            return state.claimants().stream().allMatch(check);
        } catch (RuntimeException e) {
            log.warn("附件引用授权失败，拒绝操作: id={} errorType={}",
                    attachment.getId(), e.getClass().getSimpleName());
            return false;
        }
    }

    private State inspect(AttachmentEntity attachment) {
        List<AttachmentReferenceGuard> claimants = new ArrayList<>();
        boolean ownerPresent = attachment.getManagedBy() == null;
        try {
            var ids = new HashSet<String>();
            for (AttachmentReferenceGuard guard : guards.orderedStream().toList()) {
                String id = guard.id();
                if (id == null || id.isBlank() || !ids.add(id)) {
                    throw new IllegalStateException("托管守卫标识为空或重复");
                }
                if (guard.isManaged(attachment.getId())) {
                    claimants.add(guard);
                    if (id.equals(attachment.getManagedBy())) {
                        ownerPresent = true;
                    }
                }
            }
            return new State(attachment.getManagedBy() != null || !claimants.isEmpty(),
                    ownerPresent, claimants, false);
        } catch (RuntimeException e) {
            // 连是否托管都无法判定时，不能回落普通可见性或通用解析路径。
            log.warn("附件引用守卫不可用，拒绝操作: id={} errorType={}",
                    attachment.getId(), e.getClass().getSimpleName());
            return new State(true, false, List.of(), true);
        }
    }

    private record State(boolean managed, boolean valid, List<AttachmentReferenceGuard> claimants,
                         boolean unavailable) {}
}
