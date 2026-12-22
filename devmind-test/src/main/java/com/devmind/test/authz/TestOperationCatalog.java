package com.devmind.test.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-108 M2 测试域业务操作目录：读取 / 套件 / 运行 / 用例 / 资产 / 方案 / 证据 / 基线。
 * 角色底线：READ 全角色；WRITE 仅 ADMIN/DEVELOPER。
 * 资源策略挂 PROJECT_READ/PROJECT_WRITE：私有项目非成员 404，公开项目非成员可读、写 403。
 * 脚本套件（CAP-69）强制绑定项目，复用套件/运行操作，不单独设平台级操作。
 * 接线语义同构建域：有可信上下文即 require，无上下文（内部异步/事件）按系统语义放行。
 */
@Component
public class TestOperationCatalog implements OperationSpecProvider {

    private static final Set<String> READ_ROLES = Set.of("ADMIN", "DEVELOPER", "VIEWER");
    private static final Set<String> WRITE_ROLES = Set.of("ADMIN", "DEVELOPER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("test.read", "test", OperationEffect.READ,
                        READ_ROLES, GrantRule.none(),
                        ResourcePolicies.PROJECT_READ, "TEST"),
                OperationSpec.of("test.suite.manage", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.manage-suite"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_SUITE"),
                OperationSpec.of("test.run", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.run"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_RUN"),
                OperationSpec.of("test.run.manage", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.manage-run"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_RUN"),
                OperationSpec.of("test.suite.publish", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.publish"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_SUITE"),
                OperationSpec.of("test.case.manage", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.manage-case"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_CASE"),
                OperationSpec.of("test.case.review", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.review-case"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_CASE"),
                OperationSpec.of("test.asset.manage", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.manage-asset"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_ASSET"),
                OperationSpec.of("test.plan.manage", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.manage-plan"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_PLAN"),
                OperationSpec.of("test.plan.run", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.run-plan"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_PLAN_RUN"),
                OperationSpec.of("test.evidence.export", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.export-evidence"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_RUN"),
                OperationSpec.of("test.baseline.manage", "test", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.tests.action.manage-baseline"),
                        ResourcePolicies.PROJECT_WRITE, "TEST_BASELINE"));
    }
}
