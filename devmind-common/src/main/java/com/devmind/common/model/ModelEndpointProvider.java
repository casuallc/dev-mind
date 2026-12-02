package com.devmind.common.model;

import java.util.Optional;

/**
 * CAP-48 FR-04 模型端点解析 SPI：devmind-model 实现，消费方以
 * {@code ObjectProvider<ModelEndpointProvider>} 探测注入。
 *
 * <p>未装配实现（模块未上线/滚动升级期）= 无端点 = 调用方自行降级，零反向依赖。</p>
 *
 * <p>CAP-116 起去向量化：知识库的库级向量端点解析链（{@code resolve}/{@code defaultEndpoint()}
 * 无参版）随 EMBEDDING 端点下线一并删除，剩余消费方（CAP-49 问答执行体、CAP-55 决策、
 * CAP-85 知识补全）只走按类型取默认 / 按 ID 取 active 两条路。</p>
 *
 * <p><b>kind 由消费方过滤</b>（FR-11）：本 SPI 只负责"取端点"，不替调用方判断类型——
 * 返回的 {@link ModelEndpointView} 带 {@code kind}，对话消费方走
 * {@link #defaultEndpoint(String)} 后用 {@link ModelEndpointView#chat()} 过滤，
 * 决策消费方同理用 {@link ModelEndpointView#decision()}。</p>
 */
public interface ModelEndpointProvider {

    /**
     * 平台默认<b>指定类型</b>端点（is_default 且 active 且 kind 相符）；无 → empty。
     *
     * <p>调用方传 {@link ModelEndpointView#KIND_CHAT} 之类常量。默认端点按类型各自唯一
     * （{@code is_default} 的唯一性由 ModelEndpointService 在单事务内保证），故这里是"该类型的默认"，
     * 不是"任意类型的默认"。<b>empty 表示没配</b>，不要回落其它类型。</p>
     */
    Optional<ModelEndpointView> defaultEndpoint(String kind);

    /** 按 ID 取 active 端点；不存在/已停用 → empty */
    Optional<ModelEndpointView> activeEndpoint(long id);
}
