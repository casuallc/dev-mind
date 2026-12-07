package com.devmind.common.attachment;

/**
 * CAP-119 受管附件引用守卫。实现方经 ObjectProvider 探测，禁止反向依赖附件实现。
 * id 是持久化 managedBy 使用的稳定、唯一托管域标识；即使引用尚未建立或实现缺席，
 * 已有托管标记也不得回落普通附件权限。多个守卫声明同一附件时，所有守卫必须同时允许。
 * 异常与缺失授权均按拒绝处理，不能因 ADMIN、上传者或 SHARED 绕过。
 */
public interface AttachmentReferenceGuard {
    String id();

    boolean isManaged(String attachmentId);

    boolean canRead(String attachmentId, AttachmentReadContext context);

    /** 历史引用仍有效时必须返回 false；系统删除同样调用此方法。 */
    boolean canDelete(String attachmentId);

    /** 普通 scope 以及 tags/description/expiresAt 更新均受此生命周期权限约束。 */
    boolean canChangeScope(String attachmentId);
}
