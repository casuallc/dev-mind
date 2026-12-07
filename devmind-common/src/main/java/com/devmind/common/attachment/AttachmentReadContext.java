package com.devmind.common.attachment;

/**
 * CAP-119 托管读取的授权上下文。外部请求不得直接绑定此对象；业务网关先校验当前用户/任务
 * 对固定资料修订的权限，再传入引用类型与 ID。守卫仍须重新校验 actor、引用与附件的关联。
 * 普通附件 HTTP 读取只传 actor，引用为空，不代表已获得资料权限。
 */
public record AttachmentReadContext(String actor, String referenceType, String referenceId) {
    public AttachmentReadContext {
        if (actor == null || actor.isBlank()) {
            throw new IllegalArgumentException("附件读取身份不能为空");
        }
        if ((referenceType == null) != (referenceId == null)
                || (referenceType != null && (referenceType.isBlank() || referenceId.isBlank()))) {
            throw new IllegalArgumentException("附件授权引用类型和 ID 必须同时提供");
        }
    }

    public static AttachmentReadContext user(String actor) {
        return new AttachmentReadContext(actor, null, null);
    }

    public boolean hasReference() {
        return referenceType != null;
    }
}
