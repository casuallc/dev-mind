package com.devmind.docs;

import com.devmind.common.authz.AuthorizationDecision;
import com.devmind.common.authz.AuthorizationException;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ExecutionSource;
import com.devmind.common.authz.ReasonCodes;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.authz.SubjectType;
import com.devmind.common.exception.ErrorCode;
import com.devmind.docs.dto.DocUpdateRequest;
import com.devmind.docs.model.DocumentEntity;
import com.devmind.docs.model.DocumentVersionEntity;
import com.devmind.docs.repo.DocumentRepository;
import com.devmind.docs.repo.DocumentVersionRepository;
import com.devmind.project.authz.ProjectQueryScope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-108 M2 文档域授权边界钉线（无 Spring 上下文，JDK 动态代理假仓储）：
 * 项目文档实例读/写按真实归属项目委托 doc.read/doc.write；全局文档（无项目归属）不触发授权；
 * 全局列表/检索按可读项目范围过滤（全局文档恒保留）；无上下文不触发不过滤（软边界）；
 * 拒绝即 404 语义。引擎拒绝矩阵由 CoreAuthorizationServiceTest 覆盖，此处只钉「文档服务调用了正确的判定」。
 */
class DocsAuthzBoundaryTest {

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    static class RecordingAuthz implements AuthorizationService {
        final List<String> calls = new ArrayList<>();

        @Override
        public void require(String operationId, ResourceTarget target) {
            calls.add(operationId + " @" + target.projectId());
        }

        @Override
        public AuthorizationDecision check(String operationId, ResourceTarget target) {
            return AuthorizationDecision.allow();
        }
    }

    static class DenyingAuthz implements AuthorizationService {
        @Override
        public void require(String operationId, ResourceTarget target) {
            throw AuthorizationException.from(
                    AuthorizationDecision.deny(ReasonCodes.RESOURCE_HIDDEN, "项目不可见"), operationId);
        }

        @Override
        public AuthorizationDecision check(String operationId, ResourceTarget target) {
            return AuthorizationDecision.deny(ReasonCodes.RESOURCE_HIDDEN, "项目不可见");
        }
    }

    /** 固定范围桩：真实 ProjectQueryScope 的「无上下文 → null」语义由其自身单测覆盖，此处只驱动过滤分支。 */
    private static ProjectQueryScope scopeOf(Set<String> readable) {
        return new ProjectQueryScope(null, null, null) {
            @Override
            public Set<String> readableProjectIdsForCurrent() {
                return readable;
            }
        };
    }

    private static DocumentEntity doc(Long id, String projectId, String title) {
        DocumentEntity e = new DocumentEntity();
        e.setId(id);
        e.setKind("requirement");
        e.setProjectId(projectId);
        e.setTitle(title);
        e.setStatus("draft");
        e.setCurrentVersion(1);
        e.setCreatedAt(Instant.now());
        e.setUpdatedAt(Instant.now());
        return e;
    }

    private static DocumentVersionEntity version(Long docId, int no, String content) {
        DocumentVersionEntity v = new DocumentVersionEntity();
        v.setDocumentId(docId);
        v.setVersionNo(no);
        v.setContentMd(content);
        v.setChangeNote("");
        v.setCreatedAt(Instant.now());
        return v;
    }

    /** 桩住 get/update/delete 路径：findById + save + delete + 最新版本查询 + deleteByDocumentId。 */
    private static DocumentRepository docRepoOf(DocumentEntity... docs) {
        return proxy(DocumentRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> {
                for (DocumentEntity d : docs) {
                    if (d.getId().equals(args[0])) {
                        yield Optional.of(d);
                    }
                }
                yield Optional.empty();
            }
            case "save" -> args[0];
            case "delete" -> null;
            case "findByProjectIdOrderByCreatedAtDesc" ->
                    List.of(docs).stream().filter(d -> ((String) args[0]).equals(d.getProjectId())).toList();
            case "findAllByOrderByCreatedAtDesc", "findAll" -> List.of(docs);
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static DocumentVersionRepository verRepoOf(DocumentVersionEntity... versions) {
        return proxy(DocumentVersionRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findTopByDocumentIdOrderByVersionNoDesc" -> {
                for (DocumentVersionEntity v : versions) {
                    if (v.getDocumentId().equals(args[0])) {
                        yield Optional.of(v);
                    }
                }
                yield Optional.empty();
            }
            case "deleteByDocumentId" -> null;
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static DocumentService newService(DocumentRepository docRepo, DocumentVersionRepository verRepo,
                                              AuthorizationService authz, ProjectQueryScope queryScope) {
        return new DocumentService(docRepo, verRepo, null, null, null, null, null, authz, queryScope);
    }

    private static ExecutionContextHolder.Scope userContext() {
        return ExecutionContextHolder.set(
                ExecutionContext.builder(SubjectType.USER, "alice", ExecutionSource.WEB).build());
    }

    @AfterEach
    void tearDown() {
        ExecutionContextHolder.clear();
    }

    @Test
    void 项目文档实例读写按真实归属项目委托判定() {
        DocumentEntity d = doc(1L, "prv", "私有文档");
        RecordingAuthz authz = new RecordingAuthz();
        DocumentService service = newService(docRepoOf(d), verRepoOf(version(1L, 1, "正文")), authz, scopeOf(null));

        try (var ignored = userContext()) {
            service.get(1L, null);
            // update 尾部经 get 回读详情 → 追加一次 doc.read，属既有内部复用
            service.update(1L, new DocUpdateRequest("新标题", null, null));
            service.delete(1L);
        }
        assertEquals(List.of("doc.read @prv", "doc.write @prv", "doc.read @prv", "doc.write @prv"), authz.calls);
    }

    @Test
    void 授权拒绝即抛出404语义() {
        DocumentEntity d = doc(1L, "prv", "私有文档");
        DocumentService service = newService(docRepoOf(d), verRepoOf(), new DenyingAuthz(), scopeOf(null));

        try (var ignored = userContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class, () -> service.get(1L, null));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");
            assertThrows(AuthorizationException.class,
                    () -> service.update(1L, new DocUpdateRequest("x", null, null)));
            assertThrows(AuthorizationException.class, () -> service.delete(1L));
        }
    }

    @Test
    void 全局文档不挂资源策略拒绝态也放行() {
        DocumentEntity d = doc(1L, null, "全局文档");
        DocumentService service = newService(docRepoOf(d), verRepoOf(version(1L, 1, "正文")),
                new DenyingAuthz(), scopeOf(null));

        try (var ignored = userContext()) {
            assertNotNull(service.get(1L, null));
            assertNotNull(service.update(1L, new DocUpdateRequest("改名", null, null)));
        }
    }

    @Test
    void 指定项目列表先判项目可读() {
        DocumentEntity d = doc(1L, "p1", "项目文档");
        RecordingAuthz authz = new RecordingAuthz();
        DocumentService service = newService(docRepoOf(d), verRepoOf(), authz, scopeOf(Set.of("p1")));

        try (var ignored = userContext()) {
            assertEquals(1, service.list(null, "p1", null, null).size());
        }
        assertEquals(List.of("doc.read @p1"), authz.calls);
    }

    @Test
    void 全局列表按可读范围过滤且保留全局文档() {
        DocumentEntity prv = doc(1L, "p1", "私有项目文档");
        DocumentEntity pub = doc(2L, "p2", "公开项目文档");
        DocumentEntity global = doc(3L, null, "全局文档");
        RecordingAuthz authz = new RecordingAuthz();
        // 可读范围只有 p2 → p1 文档被滤掉，全局文档保留
        DocumentService service = newService(docRepoOf(prv, pub, global), verRepoOf(), authz, scopeOf(Set.of("p2")));

        try (var ignored = userContext()) {
            var views = service.list(null, null, null, null);
            assertEquals(2, views.size());
            assertTrue(views.stream().noneMatch(v -> "私有项目文档".equals(v.title())));
        }
        assertTrue(authz.calls.isEmpty(), "全局列表不触发实例级 require");
    }

    @Test
    void 检索与列表同口径过滤() {
        DocumentEntity prv = doc(1L, "p1", "kw 私有");
        DocumentEntity global = doc(2L, null, "kw 全局");
        DocumentService service = newService(docRepoOf(prv, global), verRepoOf(),
                new RecordingAuthz(), scopeOf(Set.of()));

        try (var ignored = userContext()) {
            var views = service.search("kw");
            assertEquals(1, views.size());
            assertEquals("kw 全局", views.get(0).title());
        }
    }

    @Test
    void 无上下文不触发授权不过滤() {
        DocumentEntity d = doc(1L, "prv", "私有文档");
        // DenyingAuthz + 无上下文：require 被软边界跳过；scope=null 不过滤
        DocumentService service = newService(docRepoOf(d), verRepoOf(version(1L, 1, "正文")),
                new DenyingAuthz(), scopeOf(null));

        assertNotNull(service.get(1L, null));
        assertEquals(1, service.list(null, "prv", null, null).size());
    }
}
