package com.devmind.release.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-108 M2 发版域业务操作目录：读取/创建/执行/回滚/删除。
 * 角色底线：READ 全角色；WRITE 仅 ADMIN/DEVELOPER。
 * 资源策略挂 PROJECT_READ/PROJECT_WRITE：私有项目非成员 404，公开项目非成员可读、写 403。
 * 接线语义同会话域：有可信上下文即 require，无上下文（内部异步）按系统语义放行。
 */
@Component
public class ReleaseOperationCatalog implements OperationSpecProvider {

    private static final Set<String> READ_ROLES = Set.of("ADMIN", "DEVELOPER", "VIEWER");
    private static final Set<String> WRITE_ROLES = Set.of("ADMIN", "DEVELOPER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("release.read", "release", OperationEffect.READ,
                        READ_ROLES, GrantRule.none(),
                        ResourcePolicies.PROJECT_READ, "RELEASE"),
                OperationSpec.of("release.create", "release", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.releases.action.create"),
                        ResourcePolicies.PROJECT_WRITE, "RELEASE"),
                OperationSpec.of("release.execute", "release", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.releases.action.execute"),
                        ResourcePolicies.PROJECT_WRITE, "RELEASE"),
                OperationSpec.of("release.rollback", "release", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.releases.action.rollback"),
                        ResourcePolicies.PROJECT_WRITE, "RELEASE"),
                // 发版配置读写托管在 devmind-project 的 ProjectController（/projects/{id}/release-config）
                OperationSpec.of("release.config", "release", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.releases.action.save-config"),
                        ResourcePolicies.PROJECT_WRITE, "RELEASE"),
                OperationSpec.of("release.delete", "release", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.releases.action.delete"),
                        ResourcePolicies.PROJECT_WRITE, "RELEASE"));
    }
}
