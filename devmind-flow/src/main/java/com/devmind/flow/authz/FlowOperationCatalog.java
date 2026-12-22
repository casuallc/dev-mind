package com.devmind.flow.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-108 M2 流程域业务操作目录：需求验证（CAP-73）的触发/读取。
 * 角色底线：READ 全角色；WRITE 仅 ADMIN/DEVELOPER。
 * 资源策略挂 PROJECT_READ/PROJECT_WRITE：私有项目非成员 404，公开项目非成员可读、触发 403。
 * 流程的规划/开发/起会话/导入工作单元复用已登记操作（session.create / work_item.create），
 * 会话产出推送复用 session.write，本目录不重复登记。
 */
@Component
public class FlowOperationCatalog implements OperationSpecProvider {

    private static final Set<String> READ_ROLES = Set.of("ADMIN", "DEVELOPER", "VIEWER");
    private static final Set<String> WRITE_ROLES = Set.of("ADMIN", "DEVELOPER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("verify.trigger", "flow", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.requirements.action.verify"),
                        ResourcePolicies.PROJECT_WRITE, "REQUIREMENT"),
                OperationSpec.of("verify.read", "flow", OperationEffect.READ,
                        READ_ROLES, GrantRule.none(),
                        ResourcePolicies.PROJECT_READ, "REQUIREMENT"));
    }
}
