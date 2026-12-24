package com.devmind.common.notification;

import java.util.List;

/**
 * CAP-127 通知接收人解析 SPI：通知中心扇出时按项目/平台维度取接收人名单。
 *
 * <p>由业务模块（devmind-project）实现，通知模块经 {@code ObjectProvider} 探测注入：
 * 缺席时回落旧广播语义（仅测试/裁剪部署场景）。实现方约定只返回可接收站内通知的
 * 有效真实用户（排除停用/已删除账号与系统身份 {@code local}），列表去重、顺序不敏感。</p>
 */
public interface NotificationAudienceProvider {

    /**
     * 项目成员用户名列表（项目不存在或成员均已失效时返回空列表）。
     *
     * @param projectId 项目 ID
     */
    List<String> projectMembers(String projectId);

    /** 平台管理员用户名列表（有效 ADMIN 账号，不含系统身份 local）。 */
    List<String> admins();
}
