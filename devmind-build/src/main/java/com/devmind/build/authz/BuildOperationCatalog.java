package com.devmind.build.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-108 M2 构建域业务操作目录：触发/读取/管理（配置保存与记录删除）。
 * 角色底线：READ 全角色；WRITE 仅 ADMIN/DEVELOPER。
 * 资源策略挂 PROJECT_READ/PROJECT_WRITE：私有项目非成员 404，公开项目非成员可读、写 403。
 * 接线语义同会话域：有可信上下文即 require，无上下文（内部异步）按系统语义放行。
 */
@Component
public class BuildOperationCatalog implements OperationSpecProvider {

    private static final Set<String> READ_ROLES = Set.of("ADMIN", "DEVELOPER", "VIEWER");
    private static final Set<String> WRITE_ROLES = Set.of("ADMIN", "DEVELOPER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("build.trigger", "build", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.builds.action.trigger"),
                        ResourcePolicies.PROJECT_WRITE, "BUILD"),
                OperationSpec.of("build.read", "build", OperationEffect.READ,
                        READ_ROLES, GrantRule.none(),
                        ResourcePolicies.PROJECT_READ, "BUILD"),
                OperationSpec.of("build.manage", "build", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.builds.action.manage"),
                        ResourcePolicies.PROJECT_WRITE, "BUILD"));
    }
}
