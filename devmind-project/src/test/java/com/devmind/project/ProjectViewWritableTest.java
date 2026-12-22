package com.devmind.project;

import com.devmind.auth.authz.SubjectResolver;
import com.devmind.auth.model.RoleEntity;
import com.devmind.auth.model.UserEntity;
import com.devmind.auth.repo.RoleRepository;
import com.devmind.auth.repo.UserRepository;
import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ExecutionSource;
import com.devmind.common.authz.SubjectType;
import com.devmind.project.authz.ProjectAccess;
import com.devmind.project.model.ProjectEntity;
import com.devmind.project.repo.ProjectMemberRepository;
import com.devmind.project.repo.ProjectRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * CAP-62 FR-05：ProjectView.writable 视图标记与 PROJECT_WRITE 策略同口径（{@link ProjectAccess#canWrite}，
 * 主体解析走 {@link SubjectResolver} 同一入口）——有上下文成员=true、PUBLIC 非成员=false、无上下文=null（不判定不误锁）。
 */
class ProjectViewWritableTest {

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    private static ProjectEntity project(String id) {
        ProjectEntity e = new ProjectEntity();
        e.setId(id);
        e.setName("demo");
        e.setStatus("ACTIVE");
        e.setVisibility(ProjectEntity.VISIBILITY_PUBLIC);
        e.setKind(ProjectEntity.KIND_NORMAL);
        return e;
    }

    private static ProjectRepository projectRepo() {
        return proxy(ProjectRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(project((String) args[0]));
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static ProjectMemberRepository memberRepo(AtomicBoolean member) {
        return proxy(ProjectMemberRepository.class, (p, m, args) -> switch (m.getName()) {
            case "existsByProjectIdAndUserId" -> member.get();
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static UserRepository userRepo() {
        return proxy(UserRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findByUsername" -> {
                UserEntity u = new UserEntity();
                u.setId("u-" + args[0]);
                u.setUsername((String) args[0]);
                u.setRoleCode("DEV");
                u.setStatus("ACTIVE");
                yield Optional.of(u);
            }
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static RoleRepository roleRepo() {
        return proxy(RoleRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> {
                RoleEntity r = new RoleEntity();
                r.setCode((String) args[0]);
                r.setBaseRole("DEVELOPER");
                yield Optional.of(r);
            }
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static ProjectService newService(AtomicBoolean member) {
        ProjectRepository projects = projectRepo();
        ProjectMemberRepository members = memberRepo(member);
        ProjectAccess access = new ProjectAccess(projects, members);
        SubjectResolver subjects = new SubjectResolver(userRepo(), roleRepo());
        // authz=null：本测试只钉 writable 视图标记，不触发 get() 的 project.read 硬校验
        return new ProjectService(null, null, null, projects, null, null, null,
                null, null, null, null, null, null, null, null, members,
                null, null, access, subjects);
    }

    private static ExecutionContextHolder.Scope userContext(String username) {
        return ExecutionContextHolder.set(
                ExecutionContext.builder(SubjectType.USER, username, ExecutionSource.WEB).build());
    }

    @AfterEach
    void tearDown() {
        ExecutionContextHolder.clear();
    }

    @Test
    void 有上下文且为项目成员writable为true() {
        ProjectService service = newService(new AtomicBoolean(true));

        try (var ignored = userContext("alice")) {
            assertEquals(Boolean.TRUE, service.get("p1").writable());
        }
    }

    @Test
    void 有上下文的PUBLIC项目非成员writable为false() {
        ProjectService service = newService(new AtomicBoolean(false));

        try (var ignored = userContext("alice")) {
            assertEquals(Boolean.FALSE, service.get("p1").writable());
        }
    }

    @Test
    void 无上下文writable不判定为null() {
        ProjectService service = newService(new AtomicBoolean(true));

        assertNull(service.get("p1").writable());
    }
}
