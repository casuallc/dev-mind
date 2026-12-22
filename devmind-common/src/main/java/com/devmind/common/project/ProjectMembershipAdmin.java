package com.devmind.common.project;

/**
 * CAP-62 FR-02 用户删除联动（SPI）：auth 删除用户时经 ObjectProvider 探测调用，
 * project 模块实现——清理该用户的项目成员行，其作为 OWNER 的项目转让给删除操作人。
 * 反向依赖隔离：auth 不依赖 project 实现；无实现（模块缺席）时跳过。
 */
public interface ProjectMembershipAdmin {

    /**
     * 用户删除后的项目侧归属清理。
     *
     * @param username      被删用户名
     * @param fallbackOwner 兜底归属人（删除操作人，必为可登录 ADMIN）
     */
    void onUserDeleted(String username, String fallbackOwner);
}
