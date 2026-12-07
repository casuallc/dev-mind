package com.devmind.attachment.service;

import com.devmind.attachment.model.AttachmentEntity;
import com.devmind.attachment.repo.AttachmentRepository;
import com.devmind.common.attachment.AttachmentContentResolver;
import com.devmind.common.attachment.AttachmentReadContext;
import com.devmind.common.attachment.ManagedAttachmentContentResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * CAP-32 {@link AttachmentContentResolver} 实现：供 chat 等运行时把 attachmentId 解析为
 * 下发 claude 的图片素材。仅图片类附件返回字节（非图片 empty）；权限由调用方负责
 * （chat 内已鉴权会话归属，附件本体可见性在上传/引用时判定）。
 */
@Component
public class AttachmentContentResolverImpl implements AttachmentContentResolver, ManagedAttachmentContentResolver {

    private static final Logger log = LoggerFactory.getLogger(AttachmentContentResolverImpl.class);

    private final AttachmentRepository repo;
    private final AttachmentService attachmentService;
    private final AttachmentReferencePolicy referencePolicy;

    public AttachmentContentResolverImpl(AttachmentRepository repo, AttachmentService attachmentService,
                                         AttachmentReferencePolicy referencePolicy) {
        this.repo = repo;
        this.attachmentService = attachmentService;
        this.referencePolicy = referencePolicy;
    }

    @Override
    public Optional<ResolvedAttachment> resolve(String attachmentId) {
        return unmanaged(attachmentId)
                .filter(AttachmentEntity::isImage)
                .flatMap(this::readBytes);
    }

    /** CAP-40：不限 mime（需求附件投送：pdf/text 等一并给 agent）；盘文件读取失败同样 empty。 */
    @Override
    public Optional<ResolvedAttachment> resolveAny(String attachmentId) {
        return unmanaged(attachmentId).flatMap(this::readBytes);
    }

    /** CAP-83：元数据查询（不读字节、无权限判定——调用方负责业务鉴权）。 */
    @Override
    public Optional<AttachmentMeta> meta(String attachmentId) {
        return unmanaged(attachmentId).map(this::metadata);
    }

    @Override
    public Optional<ResolvedAttachment> resolve(String attachmentId, AttachmentReadContext context) {
        return authorizedManaged(attachmentId, context).flatMap(this::readBytes);
    }

    @Override
    public Optional<AttachmentMeta> meta(String attachmentId, AttachmentReadContext context) {
        return authorizedManaged(attachmentId, context).map(this::metadata);
    }

    private Optional<AttachmentEntity> unmanaged(String id) {
        return repo.findById(id).filter(e -> !referencePolicy.isManaged(e));
    }

    private Optional<AttachmentEntity> authorizedManaged(String id, AttachmentReadContext context) {
        if (context == null || !context.hasReference()) {
            return Optional.empty();
        }
        return repo.findById(id)
                .filter(referencePolicy::isManaged)
                .filter(e -> referencePolicy.canRead(e, context));
    }

    private AttachmentMeta metadata(AttachmentEntity e) {
        return new AttachmentMeta(e.getId(), e.getOriginalName(), e.getContentType(),
                e.getSizeBytes() == null ? 0 : e.getSizeBytes());
    }

    private Optional<ResolvedAttachment> readBytes(AttachmentEntity ent) {
        Path path = attachmentService.rootDir().resolve(ent.getStoragePath()).normalize();
        try {
            return Optional.of(new ResolvedAttachment(ent.getId(), ent.getContentType(),
                    Files.readAllBytes(path), ent.getOriginalName()));
        } catch (IOException e) {
            log.warn("附件盘文件读取失败: id={} path={} err={}", ent.getId(), path, e.getMessage());
            return Optional.empty();
        }
    }
}
