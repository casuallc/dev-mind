package com.devmind.common.attachment;

import java.util.Optional;

/**
 * CAP-119 授权后的托管附件读取；消费方 ObjectProvider 探测。仅接受带业务引用的上下文，
 * 守卫对具体用户/任务、资料修订和附件重新鉴权；未托管、无授权、文件缺失均返回 empty。
 * 不允许通用 AttachmentContentResolver 通过这个接口自动降级重试。
 */
public interface ManagedAttachmentContentResolver {
    Optional<AttachmentContentResolver.ResolvedAttachment> resolve(String attachmentId,
                                                                  AttachmentReadContext context);

    Optional<AttachmentContentResolver.AttachmentMeta> meta(String attachmentId,
                                                           AttachmentReadContext context);
}
