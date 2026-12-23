package com.devmind.auth.menu;

import com.devmind.auth.model.MenuItemEntity;

import java.util.List;

/**
 * CAP-61 FR-01 权限目录（代码单一数据源）；CAP-103 扩展为 MENU → TAB → ACTION 三级。
 * 新增菜单/页签/按钮：在此登记一行 + 前端补路由/图标 key/权限判断，启动自动落库并补默认授权。
 * 父节点必须先于子节点登记（启动同步按顺序继承父节点授权）。
 * ADMIN 区的分组（项目与资源/知识库/智能体/智能决策/系统）不是节点，只作为 groupName。
 */
public final class MenuCatalog {

    public record Item(String menuKey, String title, String path, String zone,
                       String groupName, String icon, int sortNo,
                       String nodeType, String parentKey, boolean writeAction,
                       /** CAP-108：新节点默认授权改从这些兄弟节点取并集（为空则继承父节点） */
                       List<String> seedFromKeys) {
    }

    private static final List<Item> ITEMS = List.of(
            // ---------- 工作台顶部导航 ----------
            menu("top.home", "工作台", "/home", MenuItemEntity.ZONE_TOP, null, "home", 10),
            menu("top.projects", "项目", "/overview", MenuItemEntity.ZONE_TOP, null, "folder", 20),
            // CAP-110：全局活跃会话页（跨项目）；manage 动作默认授权派生自项目内会话管理
            menu("top.sessions", "活跃会话", "/active-sessions", MenuItemEntity.ZONE_TOP, null, "robot", 25),
            action("top.sessions", "manage", "管理会话（对话/结束/挂起/恢复/终止/删除）", 10, true,
                    List.of("project.sessions.action.manage")),
            menu("top.chats", "AI 问答", "/chats", MenuItemEntity.ZONE_TOP, null, "comment", 30),
            menu("top.bookmarks", "收藏夹", "/bookmarks", MenuItemEntity.ZONE_TOP, null, "star", 40),
            menu("top.worklog", "工作日志", "/worklog", MenuItemEntity.ZONE_TOP, null, "field-time", 50),
            // CAP-124 个人待办（个人级页面，介于工作日志与设置之间）
            menu("top.todo", "待办", "/todos", MenuItemEntity.ZONE_TOP, null, "check-square", 55),
            menu("top.settings", "设置", "/settings", MenuItemEntity.ZONE_TOP, null, "setting", 60),
            tab("top.home", "overview", "概览", 10),
            tab("top.home", "usage", "用量", 20),
            tab("top.chats", "chat", "对话", 10),
            tab("top.chats", "list", "对话列表", 20),
            action("top.chats", "create", "新建问答", 10, true),
            action("top.chats", "manage", "管理问答（结束/挂起/恢复/删除）", 20, true),
            tab("top.bookmarks", "mine", "我的收藏", 10),
            tab("top.bookmarks", "shared", "与我分享", 20),
            tab("top.bookmarks", "shares", "分享管理", 30),
            tab("top.bookmarks", "tags", "标签", 40),
            action("top.bookmarks", "manage-bookmark", "管理收藏", 10, true),
            action("top.bookmarks", "manage-group", "管理分组", 20, true),
            action("top.bookmarks", "manage-tag", "管理标签", 30, true),
            action("top.bookmarks", "copy-shared", "复制共享收藏", 40, true),
            tab("top.worklog", "entries", "工作条目", 10),
            tab("top.worklog", "plan", "计划", 20),
            tab("top.worklog", "goals", "目标", 30),
            tab("top.worklog", "daily", "日报", 40),
            tab("top.worklog", "weekly", "周报", 50),
            tab("top.worklog", "chat", "对话", 60),
            tab("top.worklog", "list", "对话列表", 70),
            action("top.todo", "manage", "管理待办", 10, true),
            action("top.worklog", "manage-entry", "管理工作条目", 10, true),
            action("top.worklog", "manage-plan", "管理计划", 20, true),
            action("top.worklog", "manage-goal", "管理目标与 OKR", 30, true),
            action("top.worklog", "suggest-okr", "AI 生成 OKR", 40, true),
            action("top.worklog", "manage-report", "管理日报/周报", 50, true),
            action("top.worklog", "manage-subscription", "管理仓库订阅", 60, true),
            action("top.worklog", "create-session", "新建会话", 70, true),
            action("top.worklog", "manage-session", "管理会话", 80, true),
            tab("top.settings", "profile", "个人信息", 10),
            tab("top.settings", "accounts", "第三方账号", 20),
            tab("top.settings", "jira-templates", "Jira 推送模板", 30),
            tab("top.settings", "worklog", "工作日志", 40),
            // CAP-114：工作区定时清理策略为平台级配置，tab 默认授权 seed 自 admin 区（普通用户默认不可见）
            tab("top.settings", "workspace-cleanup", "工作区清理", 50,
                    List.of("admin.notifications.tab.channels")),
            action("top.settings", "change-password", "修改密码", 10, true),
            action("top.settings", "manage-account", "绑定/解绑第三方账号", 20, true),
            action("top.settings", "manage-jira-template", "管理 Jira 推送模板", 30, true),
            action("top.settings", "save-worklog-settings", "保存工作日志偏好", 40, true),
            action("top.settings", "manage-workspace-cleanup", "管理工作区清理策略", 50, true,
                    List.of("admin.notifications.tab.channels")),

            // ---------- 项目二级页签 ----------
            menu("project.overview", "概览", "/overview", MenuItemEntity.ZONE_PROJECT, null, null, 10),
            // CAP-62 FR-02：成员管理页签 + 管理动作（默认授权随项目区全员，引擎 WRITE 角色底线收口）
            tab("project.overview", "members", "成员", 10),
            action("project.overview", "manage-members", "管理成员/可见性/负责人", 10, true),
            menu("project.sessions", "会话", "/sessions", MenuItemEntity.ZONE_PROJECT, null, null, 20),
            menu("project.requirements", "需求", "/requirements", MenuItemEntity.ZONE_PROJECT, null, null, 30),
            menu("project.context", "知识", "/context", MenuItemEntity.ZONE_PROJECT, null, null, 40),
            menu("project.builds", "构建", "/builds", MenuItemEntity.ZONE_PROJECT, null, null, 50),
            menu("project.deployments", "部署", "/deployments", MenuItemEntity.ZONE_PROJECT, null, null, 60),
            menu("project.tests", "测试", "/tests", MenuItemEntity.ZONE_PROJECT, null, null, 70),
            menu("project.releases", "发版", "/releases", MenuItemEntity.ZONE_PROJECT, null, null, 80),
            menu("project.security", "安全", "/security", MenuItemEntity.ZONE_PROJECT, null, null, 90),
            // CAP-115：终端工作区（直接进 git worktree 用 bash 轻量改动，无 claude 会话）
            menu("project.terminal", "工作区终端", "/terminal-workspaces", MenuItemEntity.ZONE_PROJECT, null, null, 95),
            tab("project.terminal", "list", "终端工作区列表", 10),
            action("project.terminal", "manage", "管理终端工作区（新建/挂接/打开/加锁）", 20, true),
            action("project.terminal", "finalize", "收口/释放终端工作区", 30, true),
            tab("project.sessions", "chat", "对话", 10),
            tab("project.sessions", "list", "会话列表", 20),
            tab("project.sessions", "workspace", "工作区", 30),
            action("project.sessions", "create", "新建会话", 10, true),
            action("project.sessions", "manage", "管理会话（结束/挂起/恢复/删除）", 20, true),
            action("project.sessions", "outputs", "收集/推送产出", 30, true),
            action("project.sessions", "finalize", "收口工作区", 40, true),
            tab("project.requirements", "analysis", "需求分析", 10),
            tab("project.requirements", "design", "方案设计", 20),
            tab("project.requirements", "outputs", "开发产出", 30),
            tab("project.requirements", "work-items", "工作单元", 40),
            tab("project.requirements", "verify", "验证", 50),
            tab("project.requirements", "timeline", "时间线", 60),
            tab("project.requirements", "records", "关联记录", 70),
            tab("project.requirements", "attachments", "附件", 80),
            action("project.requirements", "create", "新建需求", 10, true),
            // CAP-108 requirement.draft.generate：默认授权从需求创建/编辑派生（迁移证据见 CAP-108 §4.2.2）
            action("project.requirements", "generate-draft", "AI 扩充需求草稿", 15, true,
                    List.of("project.requirements.action.create", "project.requirements.action.manage")),
            action("project.requirements", "manage", "编辑/变更状态/删除需求", 20, true),
            action("project.requirements", "flow", "发起分析/开发会话", 30, true),
            action("project.requirements", "push-jira", "推送/同步 Jira", 40, true),
            action("project.requirements", "manage-design", "管理方案设计", 50, true),
            action("project.requirements", "manage-workitem", "管理工作单元", 60, true),
            action("project.requirements", "manage-attachment", "管理需求附件", 70, true),
            action("project.requirements", "verify", "发起需求验证", 80, true),
            tab("project.context", "doc", "文档", 10),
            tab("project.context", "skill", "Skills", 20),
            action("project.builds", "trigger", "触发构建", 10, true),
            action("project.builds", "manage", "保存构建配置/删除构建", 20, true),
            tab("project.deployments", "history", "部署历史", 10),
            tab("project.deployments", "config", "部署配置", 20),
            action("project.deployments", "create", "新建部署", 10, true),
            action("project.deployments", "execute", "执行/确认部署", 20, true),
            action("project.deployments", "rollback", "回滚部署", 30, true),
            action("project.deployments", "save-config", "保存部署配置", 40, true),
            action("project.deployments", "delete", "删除部署", 50, true),
            tab("project.tests", "suites", "测试套件", 10),
            tab("project.tests", "runs", "运行历史", 20),
            tab("project.tests", "plans", "测试方案", 25),
            tab("project.tests", "cases", "用例库", 30),
            tab("project.tests", "assets", "测试资产", 40),
            tab("project.tests", "stats", "测试统计", 50),
            action("project.tests", "manage-suite", "管理测试套件", 10, true),
            action("project.tests", "run", "运行测试", 20, true),
            action("project.tests", "manage-run", "管理运行记录（复核/删除/建工作项）", 30, true),
            action("project.tests", "publish", "发布套件为回归", 40, true),
            action("project.tests", "manage-case", "管理用例与模块", 50, true),
            action("project.tests", "review-case", "评审用例/资产/套件", 60, true),
            action("project.tests", "manage-asset", "管理测试资产", 70, true),
            action("project.tests", "manage-plan", "管理测试方案", 80, true),
            action("project.tests", "run-plan", "运行/取消/重跑测试方案", 90, true),
            action("project.tests", "export-evidence", "导出证据包/生成上传凭据", 100, true),
            action("project.tests", "manage-baseline", "管理基线", 110, true),
            action("project.releases", "create", "新建发版", 10, true),
            action("project.releases", "execute", "执行发版", 20, true),
            action("project.releases", "rollback", "回滚发版", 30, true),
            action("project.releases", "save-config", "保存发版配置", 40, true),
            action("project.releases", "delete", "删除发版记录", 50, true),
            tab("project.security", "scans", "扫描任务", 10),
            tab("project.security", "findings", "发现列表", 20),
            tab("project.security", "suppressions", "抑制管理", 30),
            tab("project.security", "config", "扫描配置", 40),
            action("project.security", "scan", "发起/取消扫描", 10, true),
            action("project.security", "suppress", "管理抑制规则", 20, true),
            action("project.security", "ai", "AI 复核/修复", 30, true),
            action("project.security", "export", "导出报告", 40, true),
            action("project.security", "config", "保存扫描配置", 50, true),

            // ---------- 后台侧边 ----------
            menu("admin.dashboard", "指挥中心", "/admin/dashboard", MenuItemEntity.ZONE_ADMIN, null, "dashboard", 10),
            menu("admin.projects", "项目管理", "/admin/projects", MenuItemEntity.ZONE_ADMIN, "项目与资源", "folder", 20),
            menu("admin.docs", "文档管理", "/admin/docs", MenuItemEntity.ZONE_ADMIN, "项目与资源", "file-text", 30),
            menu("admin.attachments", "附件管理", "/admin/attachments", MenuItemEntity.ZONE_ADMIN, "项目与资源", "paper-clip", 40),
            menu("admin.skills", "技能管理", "/admin/skills", MenuItemEntity.ZONE_ADMIN, "项目与资源", "tool", 50),
            menu("admin.agent-nodes", "Agent 节点", "/admin/agent/nodes", MenuItemEntity.ZONE_ADMIN, "项目与资源", "robot", 60),
            menu("admin.vuln-intel", "漏洞情报", "/admin/security/intel", MenuItemEntity.ZONE_ADMIN, "项目与资源", "bug", 65),
            // CAP-119：知识收集与分析底座（M0 手工提交/解析/审核发布/检索/授权）
            menu("admin.knowledge", "知识收集", "/admin/knowledge", MenuItemEntity.ZONE_ADMIN, "知识库", "read", 70),
            // CAP-123：知识查询（知识问答 + 检索）从知识收集抽出为独立菜单，默认授权 seed 自知识收集
            // （2026-12-23 菜单名由「查询」改为「知识查询」，syncCatalog 启动同步标题，存量库免迁移）
            menu("admin.query", "知识查询", "/admin/query", MenuItemEntity.ZONE_ADMIN, "知识库", "search", 71,
                    List.of("admin.knowledge")),
            menu("admin.bot", "机器人运维", "/admin/bot", MenuItemEntity.ZONE_ADMIN, "智能体", "comment", 100),
            menu("admin.copilot", "智能体运维", "/admin/copilot", MenuItemEntity.ZONE_ADMIN, "智能体", "interaction", 110),
            menu("admin.laya-instances", "服务实例", "/admin/laya/instances", MenuItemEntity.ZONE_ADMIN, "智能决策", "partition", 120),
            menu("admin.laya-records", "决策记录", "/admin/laya/records", MenuItemEntity.ZONE_ADMIN, "智能决策", "fork", 130),
            menu("admin.laya-lab", "决策实验室", "/admin/laya/lab", MenuItemEntity.ZONE_ADMIN, "智能决策", "experiment", 140),
            menu("admin.tasks", "任务调度", "/admin/tasks", MenuItemEntity.ZONE_ADMIN, "系统", "schedule", 150),
            menu("admin.integrations", "平台集成", "/admin/integrations", MenuItemEntity.ZONE_ADMIN, "系统", "api", 160),
            menu("admin.models", "模型接入", "/admin/models", MenuItemEntity.ZONE_ADMIN, "系统", "thunderbolt", 170),
            menu("admin.keys", "API 密钥", "/admin/keys", MenuItemEntity.ZONE_ADMIN, "系统", "key", 180),
            menu("admin.users", "用户管理", "/admin/users", MenuItemEntity.ZONE_ADMIN, "系统", "safety-certificate", 190),
            // 系统设置：平台级设置统一收口，页内三个平铺页签：通知通道 / 防打扰 / 数据备份；
            // 新菜单默认授权取原通知管理与原数据备份授权的并集，存量自定义角色不丢可见性
            menu("admin.system-settings", "系统设置", "/admin/system-settings", MenuItemEntity.ZONE_ADMIN, "系统", "setting", 200,
                    List.of("admin.notifications", "top.settings.tab.db-backup")),
            // 原独立「通知管理」的页签下沉为系统设置直属页签，key 沿用（存量授权不丢）
            tabByKey("admin.system-settings", "admin.notifications.tab.channels", "通知通道", 10),
            tabByKey("admin.system-settings", "admin.notifications.tab.prefs", "防打扰", 20),
            tab("admin.system-settings", "db-backup", "数据备份", 30,
                    List.of("top.settings.tab.db-backup")),
            // 通知动作 key 沿用原编码（API 权限规则与存量授权不变），父节点改挂系统设置
            actionByKey("admin.system-settings", "admin.notifications.action.manage-channel", "保存通知通道", 10, true),
            actionByKey("admin.system-settings", "admin.notifications.action.test-channel", "测试通知通道", 20, true),
            actionByKey("admin.system-settings", "admin.notifications.action.save-prefs", "保存防打扰设置", 30, true),
            action("admin.system-settings", "manage-db-backup", "管理数据备份", 10, true,
                    List.of("top.settings.action.manage-db-backup")),

            tab("admin.projects", "projects", "项目", 10),
            tab("admin.projects", "templates", "命令模板", 30),
            tab("admin.projects", "repos", "代码库", 40),
            tab("admin.projects", "scenarios", "场景", 50),
            tab("admin.projects", "audit", "执行审计", 60),
            tab("admin.projects", "settings-repos", "项目设置 - 仓库", 110),
            tab("admin.projects", "settings-summary", "项目设置 - 上下文摘要", 120),
            tab("admin.projects", "settings-environments", "项目设置 - 环境", 130),
            tab("admin.projects", "settings-build", "项目设置 - 构建配置", 140),
            tab("admin.projects", "settings-release", "项目设置 - 发版配置", 150),
            tab("admin.projects", "settings-jira", "项目设置 - Jira 同步", 160),
            tab("admin.projects", "settings-lock", "项目设置 - 锁定", 170),
            action("admin.projects", "onboard-project", "AI 智能接入", 10, true),
            action("admin.projects", "create-project", "新建项目", 20, true),
            action("admin.projects", "edit-project", "编辑项目/项目设置", 30, true),
            action("admin.projects", "delete-project", "删除项目", 40, true),
            action("admin.projects", "manage-template", "管理命令模板", 70, true),
            action("admin.projects", "manage-repo", "管理代码库", 80, true),
            action("admin.projects", "manage-scenario", "管理场景", 90, true),
            action("admin.docs", "create", "新建文档", 10, true),
            action("admin.docs", "edit", "编辑/变更状态/回退文档", 20, true),
            action("admin.docs", "delete", "删除文档", 30, true),
            action("admin.attachments", "upload", "上传附件", 10, true),
            action("admin.attachments", "edit", "编辑附件信息/归属", 20, true),
            action("admin.attachments", "delete", "删除附件", 30, true),
            action("admin.skills", "import", "导入技能", 10, true),
            action("admin.skills", "create", "新建技能", 20, true),
            action("admin.skills", "edit", "编辑技能/变更状态", 30, true),
            action("admin.skills", "delete", "删除技能", 40, true),
            action("admin.skills", "manage-files", "管理技能文件", 50, true),
            tab("admin.agent-nodes", "nodes", "节点列表", 10),
            tab("admin.agent-nodes", "package", "Runner 包", 20),
            tab("admin.agent-nodes", "egress", "出口规则", 30),
            tab("admin.agent-nodes", "audit", "审计日志", 40),
            tab("admin.agent-nodes", "files", "文件浏览", 50),
            tab("admin.agent-nodes", "detail-overview", "节点详情 - 概览", 60),
            tab("admin.agent-nodes", "detail-config", "节点详情 - 配置", 70),
            action("admin.agent-nodes", "manage-node", "创建/编辑/启停/删除节点", 10, true),
            action("admin.agent-nodes", "upgrade-node", "升级节点 Runner", 20, true),
            action("admin.agent-nodes", "install-node", "生成安装脚本", 30, true),
            action("admin.agent-nodes", "upload-package", "上传 Runner 包", 40, true),
            action("admin.agent-nodes", "manage-egress", "管理出口规则", 50, true),
            action("admin.agent-nodes", "write-files", "写入/上传/重命名/删除节点文件", 60, true),
            action("admin.vuln-intel", "manage", "新增/编辑/删除情报记录", 10, true),
            action("admin.vuln-intel", "sync", "手动同步 EPSS/KEV/NVD 情报", 20, true),
            // CAP-119：知识收集（sources/analysis 页签随 M1/M2 交付，先占位保证权限矩阵稳定）
            tab("admin.knowledge", "sources", "来源实例", 10),
            tab("admin.knowledge", "materials", "资料与提交", 20),
            tab("admin.knowledge", "analysis", "分析任务", 30),
            tab("admin.knowledge", "review", "审核发布", 40),
            tab("admin.knowledge", "grants", "授权管理", 60),
            // CAP-123：问答/检索页签迁至「查询」菜单，原 admin.knowledge.tab.qa/search 下架（retired），
            // 新页签默认授权从原节点复制，存量角色零迁移
            tab("admin.query", "qa", "知识问答", 10,
                    List.of("admin.knowledge.tab.qa")),
            tab("admin.query", "search", "检索与阅读", 20,
                    List.of("admin.knowledge.tab.search")),
            action("admin.knowledge", "manage-source", "管理来源实例/接收异常", 10, true),
            action("admin.knowledge", "contribute", "提交资料/重试解析", 20, true),
            action("admin.knowledge", "manage-analysis", "管理分析模板与任务", 30, true),
            action("admin.knowledge", "review", "知识草稿/提交/审核发布/关系确认", 40, true),
            action("admin.knowledge", "manage-grant", "管理资料与结论授权", 50, true),
            action("admin.knowledge", "read", "阅读资料与已发布知识", 60, false),
            tab("admin.bot", "interactions", "交互日志", 10),
            tab("admin.bot", "bindings", "群绑定", 20),
            tab("admin.bot", "mappings", "用户映射", 30),
            tab("admin.bot", "copilot", "智能体", 40),
            action("admin.bot", "unbind", "解绑群/用户", 10, true),
            tab("admin.copilot", "tools", "工具目录", 10),
            tab("admin.copilot", "turns", "对话审计", 20),
            tab("admin.copilot", "actions", "确认单", 30),
            tab("admin.copilot", "plans", "计划", 40),
            action("admin.copilot", "cancel-confirmation", "取消确认单", 10, true),
            tab("admin.laya-instances", "instances", "服务实例", 10),
            tab("admin.laya-instances", "sidecar-packages", "边车程序包", 20),
            tab("admin.laya-instances", "model-packages", "模型权重包", 30),
            tab("admin.laya-instances", "corpus-packages", "语料/数据包", 40),
            action("admin.laya-instances", "manage-instance", "创建/编辑/启停/删除实例", 10, true),
            action("admin.laya-instances", "manage-package", "上传/安装/删除安装包", 20, true),
            tab("admin.laya-records", "records", "决策记录", 10),
            tab("admin.laya-records", "playground", "在线试分类", 20),
            action("admin.laya-records", "export-training-set", "导出训练集", 10, false),
            action("admin.laya-records", "run-playground", "在线试分类", 20, true),
            tab("admin.laya-lab", "datasets", "评测集", 10),
            tab("admin.laya-lab", "evaluations", "评测运行", 20),
            tab("admin.laya-lab", "finetunes", "微调任务", 30),
            tab("admin.laya-lab", "checkpoints", "Checkpoint 登记", 40),
            action("admin.laya-lab", "manage-dataset", "管理评测集", 10, true),
            action("admin.laya-lab", "manage-evaluation", "管理评测运行", 20, true),
            action("admin.laya-lab", "manage-finetune", "管理微调任务", 30, true),
            action("admin.laya-lab", "manage-checkpoint", "管理 Checkpoint", 40, true),
            tab("admin.tasks", "tasks", "任务", 10),
            tab("admin.tasks", "runs", "执行记录", 20),
            action("admin.tasks", "manage-task", "创建/编辑任务", 10, true),
            action("admin.tasks", "control-task", "触发/暂停/恢复/取消任务", 20, true),
            action("admin.integrations", "manage", "管理平台集成", 10, true),
            action("admin.integrations", "test", "测试集成连接", 20, true),
            action("admin.models", "manage", "管理模型端点", 10, true),
            action("admin.models", "test", "测试模型连接", 20, true),
            action("admin.keys", "manage", "管理 API 密钥", 10, true),
            tab("admin.users", "users", "用户", 10),
            tab("admin.users", "roles", "角色", 20),
            action("admin.users", "manage-user", "管理用户", 10, true),
            action("admin.users", "manage-role", "管理角色", 20, true),
            action("admin.users", "grant-menu", "配置角色权限", 30, true)
    );

    private MenuCatalog() {
    }

    public static List<Item> items() {
        return ITEMS;
    }

    private static Item menu(String key, String title, String path, String zone,
                             String groupName, String icon, int sortNo) {
        return new Item(key, title, path, zone, groupName, icon, sortNo,
                MenuItemEntity.TYPE_MENU, null, false, List.of());
    }

    /** CAP-123：默认授权从指定兄弟节点并集派生的 MENU（如拆分出的新菜单沿用原菜单授权）。 */
    private static Item menu(String key, String title, String path, String zone,
                             String groupName, String icon, int sortNo, List<String> seedFromKeys) {
        return new Item(key, title, path, zone, groupName, icon, sortNo,
                MenuItemEntity.TYPE_MENU, null, false, seedFromKeys);
    }

    private static Item tab(String parent, String name, String title, int sortNo) {
        return tabByKey(parent, parent + ".tab." + name, title, sortNo);
    }

    /** 页签节点可指定独立 key（沿用既有菜单 key 时保持存量授权与子节点编码不变）。 */
    private static Item tabByKey(String parent, String key, String title, int sortNo) {
        return new Item(key, title, "", "",
                null, null, sortNo, MenuItemEntity.TYPE_TAB, parent, false, List.of());
    }

    /** CAP-114：默认授权从指定兄弟节点并集派生的 TAB（如平台级设置项沿用 admin 区授权）。 */
    private static Item tab(String parent, String name, String title, int sortNo, List<String> seedFromKeys) {
        return new Item(parent + ".tab." + name, title, "", "",
                null, null, sortNo, MenuItemEntity.TYPE_TAB, parent, false, seedFromKeys);
    }

    private static Item action(String parent, String name, String title, int sortNo, boolean writeAction) {
        return actionByKey(parent, parent + ".action." + name, title, sortNo, writeAction);
    }

    /** 动作节点可指定独立 key（沿用既有动作编码时保持 API 权限规则与存量授权不变）。 */
    private static Item actionByKey(String parent, String key, String title, int sortNo, boolean writeAction) {
        return new Item(key, title, "", "",
                null, null, sortNo, MenuItemEntity.TYPE_ACTION, parent, writeAction, List.of());
    }

    /** CAP-108：默认授权从指定兄弟节点并集派生的 ACTION（如生成类能力沿用创建/编辑授权）。 */
    private static Item action(String parent, String name, String title, int sortNo, boolean writeAction,
                               List<String> seedFromKeys) {
        return new Item(parent + ".action." + name, title, "", "",
                null, null, sortNo, MenuItemEntity.TYPE_ACTION, parent, writeAction, seedFromKeys);
    }
}
