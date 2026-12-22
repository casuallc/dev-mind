package com.devmind.todo.dto;

import java.util.List;

/** 待办分页（CAP-124 FR-02）：服务端分页（size ≤200）。 */
public record TodoPage(List<TodoView> items, long total, int page, int size) {}
