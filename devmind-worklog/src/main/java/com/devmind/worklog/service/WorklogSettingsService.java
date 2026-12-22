package com.devmind.worklog.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.agent.AgentNodeConnector;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.worklog.dto.SettingsRequest;
import com.devmind.worklog.dto.SettingsView;
import com.devmind.worklog.model.WorklogUserSettingsEntity;
import com.devmind.worklog.repo.WorklogUserSettingsRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/** CAP-28：个人工时开关设置（无设置行 = 默认全开）；CAP-41 FR-05：日报/周报格式模板；
 *  三个定时项的个人执行时间（null/清除 = 跟随全局 devmind.worklog.*-cron）。
 *  CAP-89：远端绑定/活动仓切换随 git 仓链路退役移除（实体三列停读写留存）。
 *  个人执行节点（agentNodeId）：AI 生成会话显式路由节点，null/清除 = 跟随默认路由
 *  （WORKLOG 项目亲和节点 → 平台默认节点）。 */
@Service
public class WorklogSettingsService {

    private final WorklogUserSettingsRepository settingsRepo;
    private final IdentityService identity;
    private final com.devmind.worklog.config.WorklogProperties props;
    private final ObjectProvider<AgentNodeConnector> connectorProvider;

    public WorklogSettingsService(WorklogUserSettingsRepository settingsRepo, IdentityService identity,
                                  com.devmind.worklog.config.WorklogProperties props,
                                  ObjectProvider<AgentNodeConnector> connectorProvider) {
        this.settingsRepo = settingsRepo;
        this.identity = identity;
        this.props = props;
        this.connectorProvider = connectorProvider;
    }

    public SettingsView get() {
        String me = identity.currentActor();
        SettingsView v = settingsRepo.findByUserId(me)
                .map(SettingsView::of).orElseGet(SettingsView::defaults);
        return withGlobalLabels(v);
    }

    @Transactional
    public SettingsView update(SettingsRequest req) {
        String me = identity.currentActor();
        WorklogUserSettingsEntity e = settingsRepo.findByUserId(me)
                .orElseGet(() -> {
                    WorklogUserSettingsEntity n = new WorklogUserSettingsEntity();
                    n.setUserId(me);
                    return n;
                });
        if (req.autoDaily() != null) {
            e.setAutoDaily(req.autoDaily());
        }
        if (req.autoWeekly() != null) {
            e.setAutoWeekly(req.autoWeekly());
        }
        if (req.autoGitImport() != null) {
            e.setAutoGitImport(req.autoGitImport());
        }
        if (req.dailyMinutesTarget() != null) {
            e.setDailyMinutesTarget(req.dailyMinutesTarget());
        }
        // 个人执行时间：null = 不变；空白串 = 清除（跟随全局）；否则校验 HH:mm
        if (req.dailyTime() != null) {
            e.setDailyTime(normalizeTimeOrNull(req.dailyTime()));
        }
        if (req.weeklyTime() != null) {
            e.setWeeklyTime(normalizeTimeOrNull(req.weeklyTime()));
        }
        if (req.gitImportTime() != null) {
            e.setGitImportTime(normalizeTimeOrNull(req.gitImportTime()));
        }
        // 周报星期：null = 不变；0 = 清除；1~7 校验
        if (req.weeklyDay() != null) {
            e.setWeeklyDay(req.weeklyDay() == 0 ? null : WorklogSchedule.validateWeeklyDay(req.weeklyDay()));
        }
        if (req.dailyTemplateMd() != null) {
            e.setDailyTemplateMd(normalizeTemplate(req.dailyTemplateMd()));
        }
        if (req.weeklyTemplateMd() != null) {
            e.setWeeklyTemplateMd(normalizeTemplate(req.weeklyTemplateMd()));
        }
        // 个人执行节点：null = 不变；空白串 = 清除（跟随默认路由）；否则须为已登记节点
        if (req.agentNodeId() != null) {
            e.setAgentNodeId(normalizeNodeId(req.agentNodeId()));
        }
        e.setUpdatedAt(Instant.now());
        return withGlobalLabels(SettingsView.of(settingsRepo.save(e)));
    }

    /** 全局兜底规则的中文展示标签（前端 placeholder/extra 提示用）。 */
    private SettingsView withGlobalLabels(SettingsView v) {
        return v.withGlobalLabels(
                WorklogSchedule.friendlyLabel(props.getDailyCron()),
                WorklogSchedule.friendlyLabel(props.getWeeklyCron()),
                WorklogSchedule.friendlyLabel(props.getGitImportCron()));
    }

    /** 个人执行时间：空白 → null（清除 = 跟随全局）；否则 WorklogSchedule 校验 HH:mm。 */
    private static String normalizeTimeOrNull(String t) {
        return t.isBlank() ? null : WorklogSchedule.normalizeTime(t);
    }

    /** 模板取值（生成用）：无设置行或空白 → null（调用方回退内置默认）。 */
    public String templateOf(String username, boolean daily) {
        return settingsRepo.findByUserId(username)
                .map(s -> daily ? s.getDailyTemplateMd() : s.getWeeklyTemplateMd())
                .orElse(null);
    }

    /** 空白 → null（= 回退内置默认），避免空串与 null 两种语义并存。 */
    private static String normalizeTemplate(String t) {
        return t == null || t.isBlank() ? null : t;
    }

    /**
     * 个人执行节点取值（会话路由用）：无设置行或未配置 → null（跟随默认路由）。
     * 调度线程无 SecurityContext，归属显式传 username。
     */
    public String nodeIdOf(String username) {
        return settingsRepo.findByUserId(username)
                .map(WorklogUserSettingsEntity::getAgentNodeId)
                .orElse(null);
    }

    /** 空白 → null（清除 = 跟随默认路由）；非空校验节点已登记（不查在线性，在线性留 launch 时判定）。 */
    private String normalizeNodeId(String nodeId) {
        if (nodeId.isBlank()) {
            return null;
        }
        String id = nodeId.trim();
        AgentNodeConnector connector = connectorProvider.getIfAvailable();
        if (connector != null && !connector.nodeExists(id)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "执行节点不存在: " + id);
        }
        return id;
    }
}
