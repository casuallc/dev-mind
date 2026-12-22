package com.devmind.deploy.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-108 M2 部署域业务操作目录：读取/创建/执行（含确认）/回滚/配置保存/删除。
 * 角色底线：READ 全角色；WRITE 仅 ADMIN/DEVELOPER。
 * 资源策略挂 PROJECT_READ/PROJECT_WRITE：私有项目非成员 404，公开项目非成员可读、写 403。
 * 接线语义同会话域：有可信上下文即 require，无上下文（内部异步）按系统语义放行。
 */
@Component
public class DeployOperationCatalog implements OperationSpecProvider {

    private static final Set<String> READ_ROLES = Set.of("ADMIN", "DEVELOPER", "VIEWER");
    private static final Set<String> WRITE_ROLES = Set.of("ADMIN", "DEVELOPER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("deploy.read", "deploy", OperationEffect.READ,
                        READ_ROLES, GrantRule.none(),
                        ResourcePolicies.PROJECT_READ, "DEPLOYMENT"),
                OperationSpec.of("deploy.create", "deploy", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.deployments.action.create"),
                        ResourcePolicies.PROJECT_WRITE, "DEPLOYMENT"),
                OperationSpec.of("deploy.execute", "deploy", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.deployments.action.execute"),
                        ResourcePolicies.PROJECT_WRITE, "DEPLOYMENT"),
                OperationSpec.of("deploy.rollback", "deploy", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.deployments.action.rollback"),
                        ResourcePolicies.PROJECT_WRITE, "DEPLOYMENT"),
                OperationSpec.of("deploy.config", "deploy", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.deployments.action.save-config"),
                        ResourcePolicies.PROJECT_WRITE, "DEPLOYMENT"),
                OperationSpec.of("deploy.delete", "deploy", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.deployments.action.delete"),
                        ResourcePolicies.PROJECT_WRITE, "DEPLOYMENT"));
    }
}
