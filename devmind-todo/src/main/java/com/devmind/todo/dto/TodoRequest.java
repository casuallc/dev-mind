package com.devmind.todo.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.List;

/** 待办新建/更新请求（CAP-124 FR-01）。status 仅 TODO/DOING/DONE/DROPPED（非法值服务端 400）；
 *  tags ≤8 个、单个 ≤32 字符，服务端 trim+lowercase+去重归一化；progress 0-100，
 *  有子任务时服务端忽略手填值按勾选比例推导。 */
public record TodoRequest(
        @NotBlank @Size(max = 256) String title,
        String contentMd,
        @Size(max = 16) String status,
        @Size(max = 16) String priority,
        @Size(max = 8) List<@Size(max = 32) String> tags,
        LocalDate dueDate,
        @Min(0) @Max(100) Integer progress) {}
