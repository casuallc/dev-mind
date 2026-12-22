package com.devmind.docs.authz;

import com.devmind.common.authz.GrantRule;
import com.devmind.common.authz.OperationEffect;
import com.devmind.common.authz.OperationSpec;
import com.devmind.common.authz.OperationSpecProvider;
import com.devmind.common.authz.ResourcePolicies;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * CAP-108 M2 文档域业务操作目录：读取/写入两档。
 * 角色底线：READ 全角色；WRITE 仅 ADMIN/DEVELOPER。
 * 资源策略挂 PROJECT_READ/PROJECT_WRITE：私有项目文档非成员 404，公开项目非成员可读、写 403。
 * 无项目归属的全局文档不挂资源策略（Service 侧跳过 require），沿用既有角色链。
 * doc 无项目级 ACTION 授权 key（MenuCatalog 只有 admin.docs.*），故 GrantRule.none() 走角色+资源策略。
 */
@Component
public class DocsOperationCatalog implements OperationSpecProvider {

    private static final Set<String> READ_ROLES = Set.of("ADMIN", "DEVELOPER", "VIEWER");
    private static final Set<String> WRITE_ROLES = Set.of("ADMIN", "DEVELOPER");

    @Override
    public List<OperationSpec> operations() {
        return List.of(
                OperationSpec.of("doc.read", "docs", OperationEffect.READ,
                        READ_ROLES, GrantRule.none(),
                        ResourcePolicies.PROJECT_READ, "DOCUMENT"),
                OperationSpec.of("doc.write", "docs", OperationEffect.WRITE,
                        WRITE_ROLES, GrantRule.none(),
                        ResourcePolicies.PROJECT_WRITE, "DOCUMENT"));
    }
}
