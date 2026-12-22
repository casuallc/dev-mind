package com.devmind.worklog.dto;

/**
 * 个人设置更新请求（Jackson 3：布尔必用包装类型）。
 * dailyTemplateMd/weeklyTemplateMd：null = 不变；空白串 = 清除自定义（回退内置默认）。
 *
 * <p>个人执行时间（dailyTime/weeklyTime/gitImportTime，"HH:mm"）：null = 不变；空白串 = 清除
 * 个人设置（跟随全局）。weeklyDay：null = 不变；0 = 清除（跟随全局）；1=周一 … 7=周日。
 * 周报覆盖需 weeklyDay 与 weeklyTime 同时有值，任一清除即整体回落全局。</p>
 *
 * <p>CAP-89：remoteUrl/remoteBranch/activeRepoKey 已随 git 仓链路退役移除（传了被 Jackson 忽略）。</p>
 *
 * <p>agentNodeId：null = 不变；空白串 = 清除（跟随默认路由：WORKLOG 项目亲和节点 → 平台
 * 默认节点）；非空须为已登记节点 id（不存在 400）。</p>
 */
public record SettingsRequest(Boolean autoDaily, Boolean autoWeekly, Boolean autoGitImport,
                              Integer dailyMinutesTarget,
                              String dailyTemplateMd, String weeklyTemplateMd,
                              String dailyTime, Integer weeklyDay, String weeklyTime, String gitImportTime,
                              String agentNodeId) {}
