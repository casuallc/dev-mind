package com.devmind.model.dto;

/**
 * CAP-48 FR-03 连接测试结果。
 *
 * <p>CHAT 探针打 {@code /chat/completions}，模型回复摘要走 {@code message}（不再新增字段——
 * 它已经流到 toast / Alert / 抽屉 / 落库）；DECISION 探针是 {@code /healthz} + 一条固定样例
 * {@code /v1/predict}，常驻 checkpoint 清单、样例答案与 {@code routing.reason} 都压进 {@code message}。</p>
 *
 * <p>CAP-116：向量调用链随 EMBEDDING 端点下线，{@code dimensions} / {@code dimensionChanged}
 * 两个向量语义字段随之删除（存量 EMBEDDING 端点的连接测试直接返回「已停用」失败结果，
 * 不再发任何探测请求）。</p>
 *
 * @param ok        是否连通
 * @param latencyMs 往返耗时
 * @param model     端点模型名
 * @param message   诊断信息（失败原因已脱敏，不含 apiKey；成功时带回复摘要/边车状态）
 */
public record EndpointTestResult(
        boolean ok,
        long latencyMs,
        String model,
        String message) {
}
