package com.devmind.common.attachment;

import java.io.InputStream;

/**
 * CAP-83 附件存储 SPI（common 定义，devmind-attachment 实现，消费方 ObjectProvider 探测）。
 * 供无登录态/跨模块链路把字节流存为公共附件（attachments 表 + 磁盘），首个消费方 =
 * devmind-session 的二进制会话产出编排（runner 回传的 xlsx 等进附件管理）。
 *
 * <p>与 {@link AttachmentContentResolver}（读）对称的写路径；uploadedBy/scope 由调用方
 * 显式传入（系统链路无 SecurityContext，不走 AttachmentService 的当前用户判定）。</p>
 */
public interface AttachmentStore {

    /** 可见性：仅上传者+ADMIN（与 AttachmentEntity.SCOPE_PRIVATE 对齐，common 不依赖 attachment 模块） */
    String SCOPE_PRIVATE = "PRIVATE";
    /** 可见性：全体登录用户可读 */
    String SCOPE_SHARED = "SHARED";

    /**
     * 字节流落盘 + 元数据登记，返回 attachmentId。
     *
     * @param in          内容流（调用方不关闭，实现方负责关闭）
     * @param size        字节数（实现方据此卡上限，超限抛 BAD_REQUEST）
     * @param originalName 原始文件名（纯文件名）
     * @param contentType mime，null/blank 兜底 application/octet-stream
     * @param scope       PRIVATE / SHARED（见 AttachmentEntity.SCOPE_*）
     * @param uploadedBy  归属用户名（附件管理页可见性判定依据）
     * @param tags        逗号分隔标签（可 null）
     * @param description 描述（可 null）
     */
    String store(InputStream in, long size, String originalName, String contentType,
                 String scope, String uploadedBy, String tags, String description);

    /**
     * CAP-119：在附件首次登记时一并持久化托管域，禁止先 store 再补标记（会产生权限旁路窗口）。
     * managedBy 必须匹配 AttachmentReferenceGuard.id；引用尚未登记时读/删默认拒绝。
     * 不支持托管的旧实现必须显式失败，不能回落普通 store。
     */
    default String storeManaged(InputStream in, long size, String originalName, String contentType,
                                String uploadedBy, String tags, String description, String managedBy) {
        throw new UnsupportedOperationException("附件存储未实现托管写入");
    }

    /**
     * CAP-119：托管域内补偿删除（元数据 + 磁盘文件）。仅当附件的托管标记等于
     * managedBy 时才允许，且必须继续遵守实际引用守卫的删除授权；守卫不可用时拒绝。
     * 用于登记事务回滚后清理本域已落盘、但无任何引用登记的原件；不存在静默忽略。
     * 不支持托管的旧实现显式失败。
     */
    default void deleteManaged(String attachmentId, String managedBy) {
        throw new UnsupportedOperationException("附件存储未实现托管删除");
    }

    /**
     * 系统内部删除（元数据 + 磁盘文件），bypass 用户校验——仅限系统编排路径调用
     * （如 CAP-83 产出附件同名覆盖删旧）；不存在静默忽略。托管附件仍受引用守卫约束。
     */
    void delete(String attachmentId);
}
