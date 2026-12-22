package com.devmind.integration.service;

import com.devmind.integration.connector.IntegrationConnector;
import com.devmind.integration.model.IntegrationBindingEntity;
import com.devmind.integration.model.IntegrationEntity;
import com.devmind.integration.repo.IntegrationBindingRepository;
import com.devmind.project.model.ProjectRepoEntity;
import com.devmind.project.repo.ProjectRepoRepository;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 连接测试 git 探测（2026-12-22 amdc-console 事故回归网）：API（/user）只要求 read_api，
 * PAT 缺 read_repository 时 API 全绿而 clone/push 全 401——probeGitAccess 必须把 scope 缺失
 * 暴露在测试时。覆盖：无仓库跳过、git 正常、git 401 判失败点名 scope、绑定回落取 URL、
 * file:// 跳过、BASIC 凭据 userInfo 转写。
 */
class IntegrationServiceGitProbeTest {

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    /** 内存 project_repos：findByIntegrationId / findById */
    static class FakeRepoRepository {
        final Map<Long, ProjectRepoEntity> store = new HashMap<>();
        private long seq = 0;

        ProjectRepoEntity add(String remoteUrl, Long integrationId) {
            ProjectRepoEntity e = new ProjectRepoEntity();
            e.setId(++seq);
            e.setProjectId("p1");
            e.setRemoteUrl(remoteUrl);
            e.setIntegrationId(integrationId);
            store.put(e.getId(), e);
            return e;
        }

        ProjectRepoRepository jpa() {
            return proxy(ProjectRepoRepository.class, (p, m, args) -> switch (m.getName()) {
                case "findByIntegrationId" -> store.values().stream()
                        .filter(e -> args[0].equals(e.getIntegrationId())).toList();
                case "findById" -> Optional.ofNullable(store.get((Long) args[0]));
                default -> throw new UnsupportedOperationException(m.getName());
            });
        }
    }

    /** 内存 integration_bindings：findByIntegrationId */
    static class FakeBindingRepository {
        final List<IntegrationBindingEntity> store = new ArrayList<>();

        IntegrationBindingEntity add(Long integrationId, Long repoId, String status) {
            IntegrationBindingEntity b = new IntegrationBindingEntity();
            b.setIntegrationId(integrationId);
            b.setRepoId(repoId);
            b.setStatus(status);
            store.add(b);
            return b;
        }

        IntegrationBindingRepository jpa() {
            return proxy(IntegrationBindingRepository.class, (p, m, args) -> switch (m.getName()) {
                case "findByIntegrationId" -> store.stream()
                        .filter(b -> args[0].equals(b.getIntegrationId())).toList();
                default -> throw new UnsupportedOperationException(m.getName());
            });
        }
    }

    /** ls-remote 结果可编程的 GitRemoteOps */
    static class FakeGitOps extends GitRemoteOps {
        GitResult next = new GitResult(true, "HEAD");
        String lastUrl;

        FakeGitOps() {
            super(null);
        }

        @Override
        public GitResult lsRemote(String remoteUrl, String token) {
            lastUrl = remoteUrl;
            return next;
        }
    }

    private final FakeRepoRepository repos = new FakeRepoRepository();
    private final FakeBindingRepository bindings = new FakeBindingRepository();
    private final FakeGitOps gitOps = new FakeGitOps();

    private final IntegrationService service = new IntegrationService(
            null, bindings.jpa(), null, null, null, null, gitOps, null,
            repos.jpa(), null, null, null, null, List.of());

    private IntegrationEntity gitlab(long id) {
        IntegrationEntity e = new IntegrationEntity();
        e.setId(id);
        e.setType(IntegrationEntity.TYPE_GITLAB);
        e.setBaseUrl("https://gitlab.example.com");
        return e;
    }

    private static IntegrationConnector.TestResult apiOk() {
        return new IntegrationConnector.TestResult(true, "连接成功：用户 bob", "GitLab 17.0");
    }

    @Test
    void noRepo_probeSkippedWithHint() {
        IntegrationConnector.TestResult r = service.probeGitAccess(gitlab(1), "tok", apiOk());
        assertTrue(r.ok());
        assertTrue(r.message().contains("未探测"), r.message());
    }

    @Test
    void onlyFileRepo_probeSkipped() {
        repos.add("file:///tmp/x", 1L);
        IntegrationConnector.TestResult r = service.probeGitAccess(gitlab(1), "tok", apiOk());
        assertTrue(r.ok());
        assertTrue(r.message().contains("未探测"), r.message());
    }

    @Test
    void gitOk_messageExtended() {
        repos.add("https://gitlab.example.com/g/r", 1L);
        IntegrationConnector.TestResult r = service.probeGitAccess(gitlab(1), "tok", apiOk());
        assertTrue(r.ok());
        assertTrue(r.message().contains("git 访问正常"), r.message());
        assertEquals("https://gitlab.example.com/g/r", gitOps.lastUrl);
    }

    @Test
    void apiOkButGit401_overallFailNamesScope() {
        repos.add("https://gitlab.example.com/g/r", 1L);
        gitOps.next = new GitRemoteOps.GitResult(false,
                "remote: HTTP Basic: Access denied\nfatal: Authentication failed");
        IntegrationConnector.TestResult r = service.probeGitAccess(gitlab(1), "tok", apiOk());
        assertFalse(r.ok());
        assertTrue(r.message().contains("read_repository"), r.message());
        assertTrue(r.message().contains("Authentication failed"), r.message());
    }

    @Test
    void lsRemoteThrows_treatedAsGitFailure() {
        repos.add("https://gitlab.example.com/g/r", 1L);
        gitOps.next = null;
        FakeGitOps throwing = new FakeGitOps() {
            @Override
            public GitResult lsRemote(String remoteUrl, String token) {
                throw new IllegalStateException("出口节点离线");
            }
        };
        IntegrationService svc = new IntegrationService(
                null, bindings.jpa(), null, null, null, null, throwing, null,
                repos.jpa(), null, null, null, null, List.of());
        IntegrationConnector.TestResult r = svc.probeGitAccess(gitlab(1), "tok", apiOk());
        assertFalse(r.ok());
        assertTrue(r.message().contains("出口节点离线"), r.message());
    }

    @Test
    void bindingFallback_repoUrlFromBinding() {
        ProjectRepoEntity repo = repos.add("https://gitlab.example.com/g/bound", 99L);
        bindings.add(1L, repo.getId(), IntegrationBindingEntity.STATUS_ENABLED);
        IntegrationConnector.TestResult r = service.probeGitAccess(gitlab(1), "tok", apiOk());
        assertTrue(r.ok());
        assertEquals("https://gitlab.example.com/g/bound", gitOps.lastUrl);
    }

    @Test
    void disabledBinding_skipped() {
        ProjectRepoEntity repo = repos.add("https://gitlab.example.com/g/bound", 99L);
        bindings.add(1L, repo.getId(), IntegrationBindingEntity.STATUS_DISABLED);
        IntegrationConnector.TestResult r = service.probeGitAccess(gitlab(1), "tok", apiOk());
        assertTrue(r.message().contains("未探测"), r.message());
    }

    @Test
    void userInfoFor_patGetsOauth2Prefix() {
        assertEquals("oauth2:glpat-xxx", GitRemoteOps.userInfoFor("glpat-xxx"));
    }

    @Test
    void userInfoFor_basicSecretBecomesUserColonPass() {
        assertEquals("alice:s3cret", GitRemoteOps.userInfoFor("alice\ns3cret"));
    }
}
