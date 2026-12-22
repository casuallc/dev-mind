package com.devmind.notification.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-108 M2 通知域业务操作目录：notification.write 挂 OWNER_ONLY——
 * 标已读/快捷动作只许接收人本人操作（广播通知按当前用户自归属处理，保住
 * 「任何人可标己读广播」语义），非本人一律 404 语义。
 * 角色给全集：标自己的通知已读是每个角色的基本动作，无角色底线收窄。
 * GrantRule.none()：个人域无 ACTION 授权表，角色底线 + 归属策略即全部判定。
 */
@Component
public class NotificationOperationCatalog implements OperationSpecProvider {

    private static final Set<String> ALL_ROLES = Set.of("ADMIN", "DEVELOPER", "VIEWER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("notification.write", "notification", OperationEffect.WRITE,
                        ALL_ROLES, GrantRule.none(), ResourcePolicies.OWNER_ONLY, "NOTIFICATION"));
    }
}
