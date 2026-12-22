package com.devmind.project.dto;

/**
 * CAP-62 FR-02 负责人转让请求：目标用户（username）升 OWNER，原 OWNER 降 MEMBER。
 */
public record TransferOwnerRequest(String username) {
}
