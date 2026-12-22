package com.devmind.todo.dto;

import jakarta.validation.constraints.NotBlank;

/** 进展记录新建请求（CAP-124 FR-05）：Markdown 正文，必填非空白。 */
public record NoteRequest(@NotBlank String contentMd) {}
