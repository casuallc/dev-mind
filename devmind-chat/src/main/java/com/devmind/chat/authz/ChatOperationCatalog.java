package com.devmind.chat.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-108 M2 问答域业务操作目录：chat.read / chat.write 挂 OWNER_ONLY——
 * 问答属个人空间，仅归属本人可读写，不因 ADMIN 扩展（§4.2.2），非本人一律 404 语义。
 * GrantRule.none()：个人域无 ACTION 授权表，角色底线 + 归属策略即全部判定。
 */
@Component
public class ChatOperationCatalog implements OperationSpecProvider {

    private static final Set<String> READ_ROLES = Set.of("ADMIN", "DEVELOPER", "VIEWER");
    private static final Set<String> WRITE_ROLES = Set.of("ADMIN", "DEVELOPER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("chat.read", "chat", OperationEffect.READ,
                        READ_ROLES, GrantRule.none(), ResourcePolicies.OWNER_ONLY, "CHAT"),
                OperationSpec.of("chat.write", "chat", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.none(), ResourcePolicies.OWNER_ONLY, "CHAT"));
    }
}
