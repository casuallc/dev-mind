package com.devmind.todo.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.authz.AuthorizationDecision;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.todo.dto.ChecklistItemRequest;
import com.devmind.todo.dto.NoteRequest;
import com.devmind.todo.dto.TodoDetailView;
import com.devmind.todo.dto.TodoRequest;
import com.devmind.todo.model.TodoChecklistItemEntity;
import com.devmind.todo.model.TodoItemEntity;
import com.devmind.todo.model.TodoProgressNoteEntity;
import com.devmind.todo.repo.TodoChecklistItemRepository;
import com.devmind.todo.repo.TodoItemRepository;
import com.devmind.todo.repo.TodoProgressNoteRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CAP-124 待办服务层钉线：属主隔离（他人读/改/删 404、跨待办子资源寻址 404）、
 * 非法状态 400、DONE 强制 progress=100 且反向不重置、子任务比例推导与清空后回到手填、
 * 标签归一化（大小写/空白/去重）。
 *
 * <p>JPQL（默认排序、tag 精确匹配、keyword CLOB 模糊）不在此层——与全仓库一致，
 * Spring Boot 4 无 JPA 切片，查询正确性由上下文启动与 E2E（tests/e2e/cap124-personal-todo）兜住。</p>
 */
class TodoServiceTest {

    /** 记录调用的授权桩（对照 WorklogEntryCreateAuthzTest）。 */
    static class RecordingAuthz implements AuthorizationService {
        final List<String> calls = new ArrayList<>();

        @Override
        public void require(String operationId, ResourceTarget target) {
            calls.add(operationId + " @" + target.ownerId());
        }

        @Override
        public AuthorizationDecision check(String operationId, ResourceTarget target) {
            return AuthorizationDecision.allow();
        }
    }

    private final TodoItemRepository itemRepo = mock(TodoItemRepository.class);
    private final TodoChecklistItemRepository checklistRepo = mock(TodoChecklistItemRepository.class);
    private final TodoProgressNoteRepository noteRepo = mock(TodoProgressNoteRepository.class);
    private final IdentityService identity = mock(IdentityService.class);
    private final RecordingAuthz authz = new RecordingAuthz();

    /** 内存里的三张“表”：够覆盖 save/find/delete 往返，不带 JPA 启动成本 */
    private final Map<Long, TodoItemEntity> todos = new LinkedHashMap<>();
    private final Map<Long, TodoChecklistItemEntity> items = new LinkedHashMap<>();
    private final Map<Long, TodoProgressNoteEntity> notes = new LinkedHashMap<>();
    private long todoSeq;
    private long itemSeq;
    private long noteSeq;

    private TodoService service;

    @BeforeEach
    void setUp() {
        lenient().when(identity.currentActor()).thenReturn("alice");

        when(itemRepo.save(any(TodoItemEntity.class))).thenAnswer(inv -> {
            TodoItemEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(++todoSeq);
            }
            todos.put(e.getId(), e);
            return e;
        });
        when(itemRepo.findByIdAndUserId(anyLong(), anyString())).thenAnswer(inv -> {
            TodoItemEntity e = todos.get(inv.<Long>getArgument(0));
            return e != null && e.getUserId().equals(inv.getArgument(1)) ? Optional.of(e) : Optional.empty();
        });
        doAnswer(inv -> {
            todos.remove(((TodoItemEntity) inv.getArgument(0)).getId());
            return null;
        }).when(itemRepo).delete(any(TodoItemEntity.class));

        when(checklistRepo.save(any(TodoChecklistItemEntity.class))).thenAnswer(inv -> {
            TodoChecklistItemEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(++itemSeq);
            }
            items.put(e.getId(), e);
            return e;
        });
        when(checklistRepo.findByTodoIdOrderBySortNoAscIdAsc(anyLong())).thenAnswer(inv -> items.values().stream()
                .filter(i -> i.getTodoId().equals(inv.<Long>getArgument(0)))
                .sorted((a, b) -> a.getSortNo() != b.getSortNo()
                        ? Integer.compare(a.getSortNo(), b.getSortNo())
                        : Long.compare(a.getId(), b.getId()))
                .toList());
        when(checklistRepo.findByIdAndTodoId(anyLong(), anyLong())).thenAnswer(inv -> {
            TodoChecklistItemEntity e = items.get(inv.<Long>getArgument(0));
            return e != null && e.getTodoId().equals(inv.getArgument(1)) ? Optional.of(e) : Optional.empty();
        });
        doAnswer(inv -> {
            items.values().removeIf(i -> i.getTodoId().equals(inv.getArgument(0)));
            return null;
        }).when(checklistRepo).deleteByTodoId(anyLong());
        doAnswer(inv -> {
            items.remove(((TodoChecklistItemEntity) inv.getArgument(0)).getId());
            return null;
        }).when(checklistRepo).delete(any(TodoChecklistItemEntity.class));

        when(noteRepo.save(any(TodoProgressNoteEntity.class))).thenAnswer(inv -> {
            TodoProgressNoteEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(++noteSeq);
            }
            notes.put(e.getId(), e);
            return e;
        });
        when(noteRepo.findByTodoIdOrderByCreatedAtDescIdDesc(anyLong())).thenAnswer(inv -> notes.values().stream()
                .filter(n -> n.getTodoId().equals(inv.<Long>getArgument(0)))
                .sorted((a, b) -> Long.compare(b.getId(), a.getId()))
                .toList());
        when(noteRepo.findByIdAndTodoId(anyLong(), anyLong())).thenAnswer(inv -> {
            TodoProgressNoteEntity e = notes.get(inv.<Long>getArgument(0));
            return e != null && e.getTodoId().equals(inv.getArgument(1)) ? Optional.of(e) : Optional.empty();
        });
        doAnswer(inv -> {
            notes.values().removeIf(n -> n.getTodoId().equals(inv.getArgument(0)));
            return null;
        }).when(noteRepo).deleteByTodoId(anyLong());
        doAnswer(inv -> {
            notes.remove(((TodoProgressNoteEntity) inv.getArgument(0)).getId());
            return null;
        }).when(noteRepo).delete(any(TodoProgressNoteEntity.class));

        service = new TodoService(itemRepo, checklistRepo, noteRepo, identity, authz);
    }

    private static TodoRequest req(String title, String status, Integer progress, List<String> tags) {
        return new TodoRequest(title, null, status, null, tags, null, progress);
    }

    private TodoItemEntity owned(String title) {
        return todos.get(service.create(req(title, null, null, null)).id());
    }

    // ---- 属主隔离 ----

    @Test
    void 他人待办读改删一律404() {
        TodoItemEntity e = owned("私有事项");
        when(identity.currentActor()).thenReturn("bob");

        assertNotFound(() -> service.detail(e.getId()));
        assertNotFound(() -> service.update(e.getId(), req("改", null, null, null)));
        assertNotFound(() -> service.delete(e.getId()));
        assertNotFound(() -> service.addItem(e.getId(), new ChecklistItemRequest("x", null)));
        assertNotFound(() -> service.addNote(e.getId(), new NoteRequest("x")));
        assertTrue(todos.containsKey(e.getId()));
    }

    @Test
    void 跨待办子资源寻址404() {
        TodoItemEntity a = owned("A");
        TodoItemEntity b = owned("B");
        TodoChecklistItemEntity itemOfB = service.addItem(b.getId(), new ChecklistItemRequest("B 的子任务", null));
        TodoProgressNoteEntity noteOfB = service.addNote(b.getId(), new NoteRequest("B 的进展"));

        // itemId/noteId 属于别的 todo → 404（防 IDOR）
        assertNotFound(() -> service.updateItem(a.getId(), itemOfB.getId(), new ChecklistItemRequest(null, true)));
        assertNotFound(() -> service.deleteItem(a.getId(), itemOfB.getId()));
        assertNotFound(() -> service.deleteNote(a.getId(), noteOfB.getId()));
        assertTrue(items.containsKey(itemOfB.getId()));
        assertTrue(notes.containsKey(noteOfB.getId()));
    }

    // ---- 字段校验与状态机 ----

    @Test
    void 非法状态400() {
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.create(req("t", "DOINGG", null, null)));
        assertEquals(ErrorCode.BAD_REQUEST, e.getErrorCode());

        TodoItemEntity todo = owned("t2");
        DevMindException e2 = assertThrows(DevMindException.class,
                () -> service.update(todo.getId(), req("t2", "CARRIED", null, null)));
        assertEquals(ErrorCode.BAD_REQUEST, e2.getErrorCode());
    }

    @Test
    void 非法优先级400() {
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.create(new TodoRequest("t", null, null, "URGENT", null, null, null)));
        assertEquals(ErrorCode.BAD_REQUEST, e.getErrorCode());
    }

    @Test
    void 置DONE强制进度100且改回不重置() {
        TodoItemEntity e = owned("t");
        service.update(e.getId(), req("t", "DOING", 30, null));
        assertEquals(30, todos.get(e.getId()).getProgress());

        service.update(e.getId(), req("t", "DONE", null, null));
        assertEquals(100, todos.get(e.getId()).getProgress());

        // DONE → TODO 不重置 progress
        service.update(e.getId(), req("t", "TODO", null, null));
        assertEquals(100, todos.get(e.getId()).getProgress());
    }

    // ---- 子任务与进度推导 ----

    @Test
    void 子任务按比例推导进度并压过手填() {
        TodoItemEntity e = owned("t");
        TodoChecklistItemEntity i1 = service.addItem(e.getId(), new ChecklistItemRequest("s1", null));
        service.addItem(e.getId(), new ChecklistItemRequest("s2", null));
        // 2 项全未勾 → 0；手填 55 被忽略
        service.update(e.getId(), req("t", null, 55, null));
        assertEquals(0, todos.get(e.getId()).getProgress());

        service.updateItem(e.getId(), i1.getId(), new ChecklistItemRequest(null, true));
        assertEquals(50, todos.get(e.getId()).getProgress());
    }

    @Test
    void 子任务清空后回到手填口径() {
        TodoItemEntity e = owned("t");
        TodoChecklistItemEntity i1 = service.addItem(e.getId(), new ChecklistItemRequest("s1", null));
        service.updateItem(e.getId(), i1.getId(), new ChecklistItemRequest(null, true));
        assertEquals(100, todos.get(e.getId()).getProgress());

        service.deleteItem(e.getId(), i1.getId());
        // 无子任务 → 不再重算；手填重新生效
        service.update(e.getId(), req("t", null, 40, null));
        assertEquals(40, todos.get(e.getId()).getProgress());
    }

    @Test
    void 子任务内容与完成态可分别更新且空白内容400() {
        TodoItemEntity e = owned("t");
        TodoChecklistItemEntity i1 = service.addItem(e.getId(), new ChecklistItemRequest("s1", null));

        TodoChecklistItemEntity renamed = service.updateItem(e.getId(), i1.getId(),
                new ChecklistItemRequest("s1改", null));
        assertEquals("s1改", renamed.getContent());

        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.updateItem(e.getId(), i1.getId(), new ChecklistItemRequest("  ", null)));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
    }

    // ---- 进展记录 ----

    @Test
    void 进展记录追加删除且详情倒序() throws InterruptedException {
        TodoItemEntity e = owned("t");
        service.addNote(e.getId(), new NoteRequest("第一段"));
        // created_at 截断到秒，倒序同秒按 id 兜底
        service.addNote(e.getId(), new NoteRequest("第二段"));

        TodoDetailView detail = service.detail(e.getId());
        assertEquals(2, detail.notes().size());
        assertEquals("第二段", detail.notes().get(0).getContentMd());

        service.deleteNote(e.getId(), detail.notes().get(1).getId());
        assertEquals(1, service.detail(e.getId()).notes().size());
    }

    @Test
    void 删除待办级联清子行() {
        TodoItemEntity e = owned("t");
        service.addItem(e.getId(), new ChecklistItemRequest("s1", null));
        service.addNote(e.getId(), new NoteRequest("n1"));

        service.delete(e.getId());
        assertTrue(todos.isEmpty());
        assertTrue(items.isEmpty());
        assertTrue(notes.isEmpty());
    }

    // ---- 标签归一化 ----

    @Test
    void 标签归一化去大小写空白与重复() {
        assertEquals(",reading,fitness,",
                TodoService.normalizeTags(List.of(" Reading ", "reading", "FITNESS", " ", "")));
        assertNull(TodoService.normalizeTags(List.of(" ", "")));
        assertNull(TodoService.normalizeTags(List.of()));
    }

    @Test
    void 创建时标签入库为归一化形态() {
        Long id = service.create(req("t", null, null, List.of(" Work ", "work", "Life"))).id();
        assertEquals(",work,life,", todos.get(id).getTags());
    }

    // ---- 授权接线 ----

    @Test
    void 写操作经核心授权且归属为当前用户() {
        TodoItemEntity e = owned("t");
        service.update(e.getId(), req("t", "DOING", null, null));
        service.delete(e.getId());
        assertTrue(authz.calls.stream().allMatch(c -> c.startsWith("todo.item.manage @alice")));
        assertEquals(3, authz.calls.size());
    }

    @Test
    void 创建即DONE进度为100() {
        assertEquals(100, service.create(req("t", "DONE", 10, null)).progress());
    }

    @Test
    void 详情聚合子任务升序与待办本体() {
        TodoItemEntity e = owned("t");
        service.addItem(e.getId(), new ChecklistItemRequest("s1", null));
        service.addItem(e.getId(), new ChecklistItemRequest("s2", null));

        TodoDetailView detail = service.detail(e.getId());
        assertEquals("t", detail.item().title());
        assertEquals(2, detail.checklist().size());
        assertTrue(detail.checklist().get(0).getSortNo() < detail.checklist().get(1).getSortNo());
    }

    private static void assertNotFound(Runnable r) {
        DevMindException e = assertThrows(DevMindException.class, r::run);
        assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode());
    }
}
