package com.devmind.session.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-108 M2 会话域业务操作目录：会话创建/读取/交互写入。
 * 角色底线：READ 全角色；WRITE 仅 ADMIN/DEVELOPER（VIEWER 只读）。
 * 资源策略挂 PROJECT_READ/PROJECT_WRITE：私有项目非成员 404（RESOURCE_HIDDEN），
 * 公开项目非成员可读、写 403（SCOPE_DENIED）。
 *
 * <p>接线语义（SessionManagerService）：HTTP 入口恒有可信上下文（ExecutionContextFilter），
 * 有上下文即 require；无上下文（WS 线程/内部异步自动化——flow 自动开发、定时报告、验证回写）
 * 按系统语义放行，避免把自动化链路全打成 401。</p>
 */
@Component
public class SessionOperationCatalog implements OperationSpecProvider {

    private static final Set<String> READ_ROLES = Set.of("ADMIN", "DEVELOPER", "VIEWER");
    private static final Set<String> WRITE_ROLES = Set.of("ADMIN", "DEVELOPER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("session.create", "session", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.sessions.action.create"),
                        ResourcePolicies.PROJECT_WRITE, "SESSION"),
                OperationSpec.of("session.read", "session", OperationEffect.READ,
                        READ_ROLES, GrantRule.none(),
                        ResourcePolicies.PROJECT_READ, "SESSION"),
                OperationSpec.of("session.write", "session", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.anyOf("project.sessions.action.manage"),
                        ResourcePolicies.PROJECT_WRITE, "SESSION"));
    }
}
