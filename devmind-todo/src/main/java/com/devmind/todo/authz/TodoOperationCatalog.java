package com.devmind.todo.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-124 待办域业务操作目录（对照 CAP-108 WorklogOperationCatalog 先例）。
 * 个人域：角色底线 ADMIN/DEVELOPER（VIEWER 只读不写），ACTION 用「顶栏-待办-管理待办」授权，
 * 资源策略 OWNER_ONLY（本人归属，不因 ADMIN 扩展）。
 */
@Component
public class TodoOperationCatalog implements OperationSpecProvider {

    private static final Set<String> WRITE_ROLES = Set.of("ADMIN", "DEVELOPER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("todo.item.manage", "todo", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("top.todo.action.manage"),
                        ResourcePolicies.OWNER_ONLY, "TODO_ITEM"));
    }
}
