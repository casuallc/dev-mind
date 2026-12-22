package com.devmind.todo.service;

import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.todo.dto.ChecklistItemRequest;
import com.devmind.todo.dto.NoteRequest;
import com.devmind.todo.dto.TodoDetailView;
import com.devmind.todo.dto.TodoPage;
import com.devmind.todo.dto.TodoRequest;
import com.devmind.todo.dto.TodoView;
import com.devmind.todo.model.TodoChecklistItemEntity;
import com.devmind.todo.model.TodoItemEntity;
import com.devmind.todo.model.TodoProgressNoteEntity;
import com.devmind.todo.repo.TodoChecklistItemRepository;
import com.devmind.todo.repo.TodoItemRepository;
import com.devmind.todo.repo.TodoProgressNoteRepository;
import com.devmind.auth.IdentityService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 个人待办服务（CAP-124）。全部读写属主隔离（他人 id 一律 404，不暴露存在性）；
 * 子资源寻址双重校验（itemId/noteId ∈ todo ∧ todo ∈ 当前用户，防 IDOR）。
 *
 * <p>进度语义（FR-03）：有 ≥1 条子任务 → progress=round(done*100/total)，每次勾选/增删
 * 子任务时重算，手填值被忽略；无子任务 → 手填值。DONE 强制 100；DONE 改回 TODO/DOING
 * 不重置；DROPPED 不动 progress。</p>
 */
@Service
public class TodoService {

    private static final Set<String> STATUSES = Set.of(
            TodoItemEntity.STATUS_TODO, TodoItemEntity.STATUS_DOING,
            TodoItemEntity.STATUS_DONE, TodoItemEntity.STATUS_DROPPED);
    private static final Set<String> PRIORITIES = Set.of(
            TodoItemEntity.PRIORITY_HIGH, TodoItemEntity.PRIORITY_MEDIUM, TodoItemEntity.PRIORITY_LOW);

    private final TodoItemRepository itemRepo;
    private final TodoChecklistItemRepository checklistRepo;
    private final TodoProgressNoteRepository noteRepo;
    private final IdentityService identity;
    private final AuthorizationService authz;

    public TodoService(TodoItemRepository itemRepo, TodoChecklistItemRepository checklistRepo,
                       TodoProgressNoteRepository noteRepo, IdentityService identity,
                       AuthorizationService authz) {
        this.itemRepo = itemRepo;
        this.checklistRepo = checklistRepo;
        this.noteRepo = noteRepo;
        this.identity = identity;
        this.authz = authz;
    }

    /** 分页列表（FR-02）：默认排序在 repo JPQL 里（未完成优先 → 到期日 NULL 最后 → 优先级 → 更新时间倒序）。 */
    public TodoPage list(String status, String priority, String tag, String keyword, int page, int size) {
        String me = identity.currentActor();
        String st = status == null || status.isBlank() ? null : status.strip();
        String pr = priority == null || priority.isBlank() ? null : priority.strip();
        String tg = tag == null || tag.isBlank() ? null : tag.strip();
        String kw = keyword == null || keyword.isBlank() ? null : keyword.strip();
        Page<TodoItemEntity> result = itemRepo.search(me, st, pr, tg, kw, PageRequest.of(page, size));
        return new TodoPage(result.getContent().stream().map(TodoView::of).toList(),
                result.getTotalElements(), page, size);
    }

    /** 本人去重标签集合（FR-07）：解析 tags 列（,a,b, 形态），排序返回。 */
    public List<String> listTags() {
        String me = identity.currentActor();
        Set<String> tags = new TreeSet<>();
        for (String raw : itemRepo.findTagsByUserId(me)) {
            if (raw == null) {
                continue;
            }
            for (String t : raw.split(",")) {
                if (!t.isBlank()) {
                    tags.add(t.strip());
                }
            }
        }
        return List.copyOf(tags);
    }

    /** 详情聚合（FR-06）：本体 + 子任务（sortNo 升序）+ 进展（created_at 倒序）。他人 404。 */
    public TodoDetailView detail(Long id) {
        TodoItemEntity e = requireOwned(id);
        return new TodoDetailView(TodoView.of(e),
                checklistRepo.findByTodoIdOrderBySortNoAscIdAsc(e.getId()),
                noteRepo.findByTodoIdOrderByCreatedAtDescIdDesc(e.getId()));
    }

    public TodoView create(TodoRequest req) {
        String me = identity.currentActor();
        requireManage(me);
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        TodoItemEntity e = new TodoItemEntity();
        e.setUserId(me);
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        applyTo(e, req);
        if (TodoItemEntity.STATUS_DONE.equals(e.getStatus())) {
            e.setProgress(100);
        }
        return TodoView.of(itemRepo.save(e));
    }

    /** 更新（他人 404）。有子任务时忽略手填 progress 按勾选比例重算；DONE 强制 100，反向不重置。 */
    public TodoView update(Long id, TodoRequest req) {
        TodoItemEntity e = requireOwned(id);
        requireManage(e.getUserId());
        applyTo(e, req);
        e.setUpdatedAt(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        if (TodoItemEntity.STATUS_DONE.equals(e.getStatus())) {
            // DONE 强制 100（即使仍有未勾子任务；勾选比例只在子任务变更时重算）
            e.setProgress(100);
            return TodoView.of(itemRepo.save(e));
        }
        TodoItemEntity saved = itemRepo.save(e);
        recomputeProgressIfChecklisted(saved);
        return TodoView.of(saved);
    }

    /** 删除（他人 404）：服务层先删子任务与进展记录子行（无数据库外键）。
     *  派生删除 deleteByTodoId 需要真实事务（同步请求路径，非异步触发，可 @Transactional）。 */
    @Transactional
    public void delete(Long id) {
        TodoItemEntity e = requireOwned(id);
        requireManage(e.getUserId());
        checklistRepo.deleteByTodoId(e.getId());
        noteRepo.deleteByTodoId(e.getId());
        itemRepo.delete(e);
    }

    // ---- 子任务（FR-04） ----

    public TodoChecklistItemEntity addItem(Long todoId, ChecklistItemRequest req) {
        TodoItemEntity todo = requireOwned(todoId);
        requireManage(todo.getUserId());
        if (req.content() == null || req.content().isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "子任务内容不能为空");
        }
        List<TodoChecklistItemEntity> existing = checklistRepo.findByTodoIdOrderBySortNoAscIdAsc(todoId);
        int nextSortNo = existing.stream().mapToInt(TodoChecklistItemEntity::getSortNo).max().orElse(0) + 1;
        TodoChecklistItemEntity item = new TodoChecklistItemEntity();
        item.setTodoId(todoId);
        item.setContent(req.content().strip());
        item.setDone(Boolean.TRUE.equals(req.done()));
        item.setSortNo(nextSortNo);
        item.setCreatedAt(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        TodoChecklistItemEntity saved = checklistRepo.save(item);
        recomputeProgressIfChecklisted(todo);
        return saved;
    }

    /** 改子任务（content 和/或 done）；itemId 必须属于该 todo，否则 404。 */
    public TodoChecklistItemEntity updateItem(Long todoId, Long itemId, ChecklistItemRequest req) {
        TodoItemEntity todo = requireOwned(todoId);
        requireManage(todo.getUserId());
        TodoChecklistItemEntity item = checklistRepo.findByIdAndTodoId(itemId, todoId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "子任务不存在: " + itemId));
        if (req.content() != null) {
            if (req.content().isBlank()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "子任务内容不能为空");
            }
            item.setContent(req.content().strip());
        }
        if (req.done() != null) {
            item.setDone(req.done());
        }
        TodoChecklistItemEntity saved = checklistRepo.save(item);
        recomputeProgressIfChecklisted(todo);
        return saved;
    }

    public void deleteItem(Long todoId, Long itemId) {
        TodoItemEntity todo = requireOwned(todoId);
        requireManage(todo.getUserId());
        TodoChecklistItemEntity item = checklistRepo.findByIdAndTodoId(itemId, todoId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "子任务不存在: " + itemId));
        checklistRepo.delete(item);
        // 子任务清空后回到手填口径：不再重算，保留当前 progress 供用户编辑
        recomputeProgressIfChecklisted(todo);
    }

    // ---- 进展记录（FR-05） ----

    public TodoProgressNoteEntity addNote(Long todoId, NoteRequest req) {
        TodoItemEntity todo = requireOwned(todoId);
        requireManage(todo.getUserId());
        TodoProgressNoteEntity note = new TodoProgressNoteEntity();
        note.setTodoId(todoId);
        note.setContentMd(req.contentMd().strip());
        note.setCreatedAt(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        return noteRepo.save(note);
    }

    public void deleteNote(Long todoId, Long noteId) {
        TodoItemEntity todo = requireOwned(todoId);
        requireManage(todo.getUserId());
        TodoProgressNoteEntity note = noteRepo.findByIdAndTodoId(noteId, todoId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "进展记录不存在: " + noteId));
        noteRepo.delete(note);
    }

    // ---- 内部 ----

    /** owner 强制：他人 id 一律 404（不区分不存在与无权，防枚举） */
    private TodoItemEntity requireOwned(Long id) {
        String me = identity.currentActor();
        return itemRepo.findByIdAndUserId(id, me)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "待办不存在: " + id));
    }

    /** CAP-108 写边界硬授权：归属主体取服务端身份，OWNER_ONLY 不因 ADMIN 扩展 */
    private void requireManage(String me) {
        if (authz != null) {
            authz.require("todo.item.manage", ResourceTarget.owned("TODO_ITEM", null, me));
        }
    }

    private void applyTo(TodoItemEntity e, TodoRequest req) {
        e.setTitle(req.title().strip());
        e.setContentMd(req.contentMd());
        if (req.status() != null && !req.status().isBlank()) {
            String st = req.status().strip();
            if (!STATUSES.contains(st)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "非法状态: " + st + "（仅 TODO/DOING/DONE/DROPPED）");
            }
            e.setStatus(st);
        }
        if (req.priority() != null && !req.priority().isBlank()) {
            String pr = req.priority().strip();
            if (!PRIORITIES.contains(pr)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "非法优先级: " + pr + "（仅 HIGH/MEDIUM/LOW）");
            }
            e.setPriority(pr);
        }
        if (req.tags() != null) {
            e.setTags(normalizeTags(req.tags()));
        }
        e.setDueDate(req.dueDate());
        if (req.progress() != null) {
            e.setProgress(req.progress());
        }
    }

    /** 标签归一化：trim + lowercase + 去重（保序），空 → NULL，否则 ",a,b," 逗号包裹形态 */
    static String normalizeTags(List<String> tags) {
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String t : tags) {
            if (t == null) {
                continue;
            }
            String v = t.strip().toLowerCase();
            if (!v.isEmpty()) {
                normalized.add(v);
            }
        }
        if (normalized.isEmpty()) {
            return null;
        }
        return "," + String.join(",", normalized) + ",";
    }

    /** 有 ≥1 条子任务时按勾选比例重算 progress（round(done*100/total)）；无子任务不动（手填口径） */
    private void recomputeProgressIfChecklisted(TodoItemEntity todo) {
        List<TodoChecklistItemEntity> items = checklistRepo.findByTodoIdOrderBySortNoAscIdAsc(todo.getId());
        if (items.isEmpty()) {
            return;
        }
        long done = items.stream().filter(TodoChecklistItemEntity::isDone).count();
        int progress = Math.round(done * 100f / items.size());
        if (!Integer.valueOf(progress).equals(todo.getProgress())) {
            todo.setProgress(progress);
            todo.setUpdatedAt(Instant.now().truncatedTo(ChronoUnit.SECONDS));
            itemRepo.save(todo);
        }
    }
}
