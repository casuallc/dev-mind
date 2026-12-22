package com.devmind.session.service;

import com.devmind.common.agent.AgentNodeConnector;
import com.devmind.common.agent.SessionEvent;
import com.devmind.common.agent.runtime.SessionState;
import com.devmind.common.event.DomainEventPublisher;
import com.devmind.session.config.SessionProperties;
import com.devmind.session.model.SessionEntity;
import com.devmind.session.repo.SessionEventRepository;
import com.devmind.session.repo.SessionRepository;
import com.devmind.session.runtime.SessionEventSaver;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * CAP-34 FR-04 服务端重启后的 hello 对账（DB 兜底）：内存 runtimes 已丢失，
 * 该节点活动状态的存量远程会话——清单内 reattach 挂回（后续 exit 帧可路由），清单外判 FAILED。
 * 仅构造对账路径用得到的依赖，其余传 null。
 */
class SessionManagerReconcileTest {

    private static final String NODE = "node-1";

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    private static SessionEntity remoteRunning(String id) {
        SessionEntity ent = new SessionEntity();
        ent.setId(id);
        ent.setProjectId("p1");
        ent.setStatus(SessionState.RUNNING.name());
        ent.setAgentNodeId(NODE);
        ent.setCreatedAt(Instant.now());
        ent.setUpdatedAt(Instant.now());
        return ent;
    }

    private static SessionManagerService newService(Map<String, SessionEntity> store,
                                                    AgentNodeConnector connector,
                                                    List<Object> published) {
        SessionRepository repo = proxy(SessionRepository.class, (p, m, args) -> switch (m.getName()) {
            case "save" -> {
                SessionEntity e = (SessionEntity) args[0];
                store.put(e.getId(), e);
                yield e;
            }
            case "findById" -> Optional.ofNullable(store.get((String) args[0]));
            case "findByAgentNodeIdAndStatusIn" -> store.values().stream()
                    .filter(e -> args[0].equals(e.getAgentNodeId()))
                    .filter(e -> ((java.util.Collection<?>) args[1]).contains(e.getStatus()))
                    .toList();
            default -> throw new UnsupportedOperationException(m.getName());
        });
        SessionEventRepository eventRepo = proxy(SessionEventRepository.class, (p, m, args) -> switch (m.getName()) {
            case "saveAll" -> args[0];
            case "findBySessionIdAndSeqLessThanAndSeqGreaterThanOrderBySeqDesc" -> List.of();
            default -> null;
        });
        SessionProperties props = new SessionProperties();
        SessionEventSaver saver = new SessionEventSaver(eventRepo, props, JsonMapper.builder().build());
        var connectorProvider = proxy(org.springframework.beans.factory.ObjectProvider.class,
                (p, m, args) -> "getIfAvailable".equals(m.getName()) ? connector : null);
        return new SessionManagerService(null, null, null, null, null, null, null,
                e -> { }, new DomainEventPublisher(published::add),
                repo, eventRepo, null, null, null, saver, props, JsonMapper.builder().build(),
                connectorProvider, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void hello前订阅活动远程会话回放历史并在reattach后接收事件() {
        Map<String, SessionEntity> store = new ConcurrentHashMap<>();
        store.put("s-alive", remoteRunning("s-alive"));
        AgentNodeConnector connector = proxy(AgentNodeConnector.class, (p, m, args) -> null);
        SessionManagerService service = newService(store, connector, new ArrayList<>());
        List<SessionEvent> live = new ArrayList<>();

        List<SessionEvent> replay = service.subscribe("s-alive", live::add);

        assertTrue(replay.isEmpty());
        service.onRemoteHello(NODE, List.of("s-alive"));
        assertEquals(1, live.size(), "对账后的重连事件必须推给等待窗口内已建立的订阅");
        assertEquals("节点已重连，会话继续", live.get(0).content());
        service.onRemoteEvent(NODE, new com.devmind.common.agent.AgentEventFrame(
                "s-alive", "assistant", "after reconnect", "stdout",
                System.currentTimeMillis(), Map.of()));
        assertEquals(2, live.size());
        assertEquals("after reconnect", live.get(1).content());
    }

    @Test
    void 两个等待订阅在reattach后都能接收事件() {
        Map<String, SessionEntity> store = new ConcurrentHashMap<>();
        store.put("s-alive", remoteRunning("s-alive"));
        AgentNodeConnector connector = proxy(AgentNodeConnector.class, (p, m, args) -> null);
        SessionManagerService service = newService(store, connector, new ArrayList<>());
        List<SessionEvent> first = new ArrayList<>();
        List<SessionEvent> second = new ArrayList<>();
        service.subscribe("s-alive", first::add);
        service.subscribe("s-alive", second::add);

        service.onRemoteHello(NODE, List.of("s-alive"));
        service.onRemoteEvent(NODE, new com.devmind.common.agent.AgentEventFrame(
                "s-alive", "assistant", "after reconnect", "stdout",
                System.currentTimeMillis(), Map.of()));

        for (List<SessionEvent> events : List.of(first, second)) {
            assertEquals(2, events.size());
            assertEquals("after reconnect", events.get(1).content());
        }
    }

    @Test
    void reattach恰在订阅加入暂存集合前也不漏挂() throws InterruptedException {
        Map<String, SessionEntity> store = new ConcurrentHashMap<>();
        store.put("s-alive", remoteRunning("s-alive"));
        AgentNodeConnector connector = proxy(AgentNodeConnector.class, (p, m, args) -> null);
        SessionManagerService service = newService(store, connector, new ArrayList<>());
        CountDownLatch addEntered = new CountDownLatch(1);
        CountDownLatch continueAdd = new CountDownLatch(1);
        List<SessionEvent> live = new CopyOnWriteArrayList<>();
        Set<SessionEvent> replay = ConcurrentHashMap.newKeySet();
        Consumer<SessionEvent> consumer = new Consumer<>() {
            @Override
            public void accept(SessionEvent event) {
                live.add(event);
            }

            @Override
            public int hashCode() {
                addEntered.countDown();
                try {
                    if (!continueAdd.await(5, TimeUnit.SECONDS)) {
                        fail("等待 reattach 超时");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return 1;
            }

            @Override
            public boolean equals(Object obj) {
                return this == obj;
            }
        };
        Thread subscribing = new Thread(() -> replay.addAll(service.subscribe("s-alive", consumer)));
        subscribing.start();
        assertTrue(addEntered.await(5, TimeUnit.SECONDS));
        service.onRemoteHello(NODE, List.of("s-alive"));
        continueAdd.countDown();
        subscribing.join(5000);
        assertTrue(!subscribing.isAlive(), "订阅线程未结束");

        service.onRemoteEvent(NODE, new com.devmind.common.agent.AgentEventFrame(
                "s-alive", "assistant", "after reconnect", "stdout",
                System.currentTimeMillis(), Map.of()));

        assertTrue(live.stream().anyMatch(e -> "after reconnect".equals(e.content())),
                "reattach 期间建立的订阅必须收到后续实时事件");
        assertTrue(replay.stream().anyMatch(e -> "节点已重连，会话继续".equals(e.content())),
                "并发接管时必须返回 runtime 的当前回放");
    }

    @Test
    void hello前退订后reattach不再接收事件() {
        Map<String, SessionEntity> store = new ConcurrentHashMap<>();
        store.put("s-alive", remoteRunning("s-alive"));
        AgentNodeConnector connector = proxy(AgentNodeConnector.class, (p, m, args) -> null);
        SessionManagerService service = newService(store, connector, new ArrayList<>());
        List<SessionEvent> live = new ArrayList<>();
        Consumer<SessionEvent> consumer = live::add;
        service.subscribe("s-alive", consumer);
        service.unsubscribe("s-alive", consumer);

        service.onRemoteHello(NODE, List.of("s-alive"));
        service.onRemoteEvent(NODE, new com.devmind.common.agent.AgentEventFrame(
                "s-alive", "assistant", "after reconnect", "stdout",
                System.currentTimeMillis(), Map.of()));

        assertTrue(live.isEmpty());
    }

    @Test
    void hello清单外时通知等待窗口内的订阅并清理() {
        Map<String, SessionEntity> store = new ConcurrentHashMap<>();
        store.put("s-gone", remoteRunning("s-gone"));
        SessionManagerService service = newService(store, null, new ArrayList<>());
        List<SessionEvent> live = new ArrayList<>();

        service.subscribe("s-gone", live::add);
        service.onRemoteHello(NODE, List.of());

        assertEquals(SessionState.FAILED.name(), store.get("s-gone").getStatus());
        assertEquals(1, live.size());
        assertEquals("state", live.get(0).type());
        assertEquals(SessionState.FAILED.name(), live.get(0).payload().get("state"));
        assertEquals(live.get(0).content(), live.get(0).payload().get("reason"),
                "失败状态事件应与普通状态事件同构，payload 携带 reason");
        // WS 关闭后的退订不得因暂存集合已被对账清理而报错。
        service.unsubscribe("s-gone", live::add);
    }

    @Test
    void 清单外存量会话判FAILED() {
        Map<String, SessionEntity> store = new ConcurrentHashMap<>();
        store.put("s-gone", remoteRunning("s-gone"));
        List<Object> published = new ArrayList<>();
        SessionManagerService service = newService(store, null, published);

        service.onRemoteHello(NODE, List.of());

        SessionEntity ent = store.get("s-gone");
        assertEquals(SessionState.FAILED.name(), ent.getStatus());
        assertEquals(1, published.size(), "判死应发布 session.completed 领域事件");
    }

    @Test
    void 清单内存量会话reattach后exit可路由() {
        Map<String, SessionEntity> store = new ConcurrentHashMap<>();
        store.put("s-alive", remoteRunning("s-alive"));
        AgentNodeConnector connector = proxy(AgentNodeConnector.class, (p, m, args) -> null);
        SessionManagerService service = newService(store, connector, new ArrayList<>());

        service.onRemoteHello(NODE, List.of("s-alive"));

        assertEquals(SessionState.RUNNING.name(), store.get("s-alive").getStatus(), "reattach 不改状态");
        // reattach 的证明：后续 exit 帧能路由到重建的 runtime → DONE 落库
        service.onRemoteExit(NODE, "s-alive", 0);
        assertEquals(SessionState.DONE.name(), store.get("s-alive").getStatus());
    }
}
