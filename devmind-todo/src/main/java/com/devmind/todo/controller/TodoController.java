package com.devmind.todo.controller;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.todo.dto.ChecklistItemRequest;
import com.devmind.todo.dto.NoteRequest;
import com.devmind.todo.dto.TodoDetailView;
import com.devmind.todo.dto.TodoPage;
import com.devmind.todo.dto.TodoRequest;
import com.devmind.todo.dto.TodoView;
import com.devmind.todo.model.TodoChecklistItemEntity;
import com.devmind.todo.model.TodoProgressNoteEntity;
import com.devmind.todo.service.TodoService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 个人待办 REST（CAP-124）。全部接口属主隔离：他人 id 一律 404（不暴露存在性）；
 * 子资源寻址校验 itemId/noteId 属于该 todo 且 todo 属于当前用户（防 IDOR）。
 * 时间序列化走全局 JacksonConfig，不散点 @JsonFormat。
 */
@RestController
@RequestMapping("/api/todos")
public class TodoController {

    private final TodoService service;

    public TodoController(TodoService service) {
        this.service = service;
    }

    /** 分页列表：status/priority/tag/keyword 均可空；size 取值 1-200。 */
    @GetMapping
    public TodoPage list(@RequestParam(required = false) String status,
                         @RequestParam(required = false) String priority,
                         @RequestParam(required = false) String tag,
                         @RequestParam(required = false) String keyword,
                         @RequestParam(defaultValue = "0") int page,
                         @RequestParam(defaultValue = "20") int size) {
        if (size < 1 || size > 200) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "size 取值范围 1-200");
        }
        return service.list(status, priority, tag, keyword, Math.max(page, 0), size);
    }

    /** 本人去重标签集合（筛选下拉数据源）；必须声明在 /{id} 之前避免被 id 路由吞掉 */
    @GetMapping("/tags")
    public List<String> tags() {
        return service.listTags();
    }

    @GetMapping("/{id}")
    public TodoDetailView detail(@PathVariable Long id) {
        return service.detail(id);
    }

    @PostMapping
    public TodoView create(@Valid @RequestBody TodoRequest req) {
        return service.create(req);
    }

    @PutMapping("/{id}")
    public TodoView update(@PathVariable Long id, @Valid @RequestBody TodoRequest req) {
        return service.update(id, req);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id) {
        service.delete(id);
    }

    // ---- 子任务 ----

    @PostMapping("/{id}/items")
    public TodoChecklistItemEntity addItem(@PathVariable Long id, @Valid @RequestBody ChecklistItemRequest req) {
        return service.addItem(id, req);
    }

    @PutMapping("/{id}/items/{itemId}")
    public TodoChecklistItemEntity updateItem(@PathVariable Long id, @PathVariable Long itemId,
                                              @Valid @RequestBody ChecklistItemRequest req) {
        return service.updateItem(id, itemId, req);
    }

    @DeleteMapping("/{id}/items/{itemId}")
    public void deleteItem(@PathVariable Long id, @PathVariable Long itemId) {
        service.deleteItem(id, itemId);
    }

    // ---- 进展记录 ----

    @PostMapping("/{id}/notes")
    public TodoProgressNoteEntity addNote(@PathVariable Long id, @Valid @RequestBody NoteRequest req) {
        return service.addNote(id, req);
    }

    @DeleteMapping("/{id}/notes/{noteId}")
    public void deleteNote(@PathVariable Long id, @PathVariable Long noteId) {
        service.deleteNote(id, noteId);
    }
}
