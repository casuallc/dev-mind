package com.devmind.todo.dto;

import jakarta.validation.constraints.Size;

/** 子任务新建/更新请求（CAP-124 FR-04）：content 与 done 至少给其一（更新时）；
 *  done 必须 Boolean 包装（Jackson 3 null→primitive 直接抛错）。 */
public record ChecklistItemRequest(
        @Size(max = 512) String content,
        Boolean done) {}
