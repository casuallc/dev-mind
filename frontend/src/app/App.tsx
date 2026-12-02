import { BrowserRouter, Routes, Route, Navigate, useLocation, useParams } from 'react-router-dom'
import { useEffect } from 'react'
import AppLayout from './AppLayout'
import AdminLayout from './AdminLayout'
// 各能力 feature 在此注册路由（积木式组装点）
import SessionsBoard from '../features/sessions/pages/SessionsBoard'
import ActiveSessionsPage from '../features/sessions/pages/ActiveSessionsPage'
import ProjectContextPage from '../features/scenarios/pages/ProjectContextPage'
import ProjectsPage from '../features/projects/pages/ProjectsPage'
import ProjectOverviewPage from '../features/projects/pages/ProjectOverviewPage'
import RequirementsPage from '../features/requirements/pages/RequirementsPage'
import ProjectContextGate from './ProjectContextGate'
import RequirementDetailPage from '../features/requirements/pages/RequirementDetailPage'
import AdminProjectsHub from '../features/projects/pages/AdminProjectsHub'
import ProjectSettingsLayout from '../features/projects/pages/admin/ProjectSettingsLayout'
import ReposPage from '../features/projects/pages/admin/ReposPage'
import SummaryPage from '../features/projects/pages/admin/SummaryPage'
import ProjectEnvironmentsPage from '../features/projects/pages/admin/ProjectEnvironmentsPage'
import BuildStepsPage from '../features/projects/pages/admin/BuildStepsPage'
import ReleaseConfigPage from '../features/projects/pages/admin/ReleaseConfigPage'
import JiraSyncPage from '../features/projects/pages/admin/JiraSyncPage'
import LockPage from '../features/projects/pages/admin/LockPage'
import BuildsPage from '../features/build/pages/BuildsPage'
import SecurityPage from '../features/security/pages/SecurityPage'
import VulnIntelAdminPage from '../features/security/pages/VulnIntelAdminPage'
import DeploymentsPage from '../features/deploy/pages/DeploymentsPage'
import ReleasesPage from '../features/deploy/pages/ReleasesPage'
import TestsPage from '../features/test/pages/TestsPage'
import SuiteDetailPage from '../features/test/pages/SuiteDetailPage'
import NotificationCenter from '../features/notifications/pages/NotificationCenter'
import ChangelogPage from '../features/changelog/pages/ChangelogPage'
import AdminNotificationsPage from '../features/notifications/pages/AdminNotificationsPage'
import KnowledgeBaseListPage from '../features/knowledge/pages/KnowledgeBaseListPage'
import KnowledgeBaseDetailPage from '../features/knowledge/pages/KnowledgeBaseDetailPage'
import KnowledgeOpsPage from '../features/knowledge/pages/KnowledgeOpsPage'
import KnowledgeReportsPage from '../features/knowledge/pages/KnowledgeReportsPage'
import SkillsPage from '../features/skills/pages/SkillsPage'
import SkillDetailPage from '../features/skills/pages/SkillDetailPage'
import DocsPage from '../features/docs/pages/DocsPage'
import DocEditorPage from '../features/docs/pages/DocEditorPage'
import AdminAsyncTasksPage from '../features/async-task/pages/AdminAsyncTasksPage'
import IntegrationsPage from '../features/integrations/pages/IntegrationsPage'
import ModelEndpointsPage from '../features/model/pages/ModelEndpointsPage'
import DecisionRecordsPage from '../features/decision/pages/DecisionRecordsPage'
import DecisionLabPage from '../features/decision/pages/DecisionLabPage'
import ClassifyInstancesPage from '../features/classify/pages/ClassifyInstancesPage'
import ClassifyPackagesPage from '../features/classify/pages/ClassifyPackagesPage'
import ClassifyPlaygroundPage from '../features/classify/pages/ClassifyPlaygroundPage'
import ApiKeysPage from '../features/open-api/pages/ApiKeysPage'
import BotOpsPage from '../features/bot/pages/BotOpsPage'
import CopilotOpsPage from '../features/copilot/pages/CopilotOpsPage'
import AgentNodesPage from '../features/agent/pages/AgentNodesPage'
import AgentNodeDetailPage from '../features/agent/pages/AgentNodeDetailPage'
import DashboardPage from '../features/dashboard/pages/DashboardPage'
import HomePage from '../features/home/pages/HomePage'
import WorklogPage from '../features/worklog/pages/WorklogPage'
import BookmarksPage from '../features/bookmarks/pages/BookmarksPage'
import ChatsBoard from '../features/chat/pages/ChatsBoard'
import WorktreeListPage from '../features/terminal-workspace/pages/WorktreeListPage'
import TerminalWorkspacePage from '../features/terminal-workspace/pages/TerminalWorkspacePage'
import AttachmentsPage from '../features/attachments/pages/AttachmentsPage'
import LoginPage from '../features/auth/pages/LoginPage'
import UserManagementPage from '../features/auth/pages/UserManagementPage'
import SettingsPage from '../features/auth/pages/SettingsPage'
import RequireAuth from '../features/auth/RequireAuth'
import RequireAdmin from '../features/auth/RequireAdmin'
import { isAdmin } from '../features/auth/authStore'
import { useMenus } from '../features/auth/useMenus'
import { setCurrentProject } from './currentProjectStore'

/** 旧链接兼容：/projects/:id → 同步当前项目后回概览（原 ProjectDetail 已拆成项目上下文菜单页） */
function LegacyProjectRedirect() {
  const { id } = useParams<{ id: string }>()
  useEffect(() => {
    if (id) setCurrentProject(id)
  }, [id])
  return <Navigate to="/overview" replace />
}

/** 旧链接兼容：/me/settings/:tab → /settings/:tab（设置已上提为一级导航，路径去掉 /me 前缀） */
function LegacySettingsTabRedirect() {
  const { tab } = useParams<{ tab: string }>()
  return <Navigate to={`/settings/${tab ?? 'profile'}`} replace />
}

/** 旧链接兼容：/docs/:id → /admin/docs/:id（文档管理已迁入后台） */
function LegacyDocRedirect() {
  const { id } = useParams<{ id: string }>()
  return <Navigate to={`/admin/docs/${id}`} replace />
}

/** 旧链接兼容：/admin/decision-* 与 /admin/classify/* 已合并为 /admin/laya/:tab（保留 query，如 ?capability=） */
function LegacyLayaRedirect({ tab }: { tab: string }) {
  const location = useLocation()
  return <Navigate to={{ pathname: `/admin/laya/${tab}`, search: location.search }} replace />
}

/** 旧链接兼容：/admin/agent/files 已并入节点页 ?view=files（保留 nodeId 等 query） */
function LegacyNodeFilesRedirect() {
  const location = useLocation()
  const search = new URLSearchParams(location.search)
  search.set('view', 'files')
  return <Navigate to={{ pathname: '/admin/agent/nodes', search: `?${search}` }} replace />
}

/** v1 工作台 URL 兼容（CAP-86 FR-07）：/admin/knowledge?view=|baseId=|tab= → 新路由；
 *  无旧参数（含聊天引用 ?entryId=&chunkId= 深链）时渲染库总览。 */
function LegacyKnowledgeQueryRedirect() {
  const location = useLocation()
  const search = new URLSearchParams(location.search)
  const view = search.get('view')
  const baseId = search.get('baseId')
  const tab = search.get('tab')
  if (view === 'imports') return <Navigate to="/admin/knowledge/ops?tab=tasks" replace />
  if (view === 'governance') return <Navigate to="/admin/knowledge/reports?view=lifecycle" replace />
  if (baseId) {
    if (tab === 'test') return <Navigate to={`/admin/knowledge/ops?tab=search&kbId=${baseId}`} replace />
    if (tab === 'settings') return <Navigate to={`/admin/knowledge?settings=${baseId}`} replace />
    const next = new URLSearchParams()
    if (tab === 'import') next.set('tab', 'upload')
    else if (tab === 'sync') next.set('tab', 'feishu')
    return <Navigate to={{ pathname: `/admin/knowledge/bases/${baseId}`, search: next.size ? `?${next}` : '' }} replace />
  }
  return <KnowledgeBaseListPage />
}

/** 旧「召回验证」页 → 知识运营·召回验证（保留 kbId 预选） */
function LegacyKnowledgeSearchRedirect() {
  const location = useLocation()
  const search = new URLSearchParams(location.search)
  const next = new URLSearchParams({ tab: 'search' })
  const kbId = search.get('kbId')
  if (kbId) next.set('kbId', kbId)
  return <Navigate to={{ pathname: '/admin/knowledge/ops', search: `?${next}` }} replace />
}

/** 旧链接兼容：/knowledge 知识中心已并入后台知识库（聊天引用 ?entryId=&chunkId= 原样带到新入口） */
function LegacyKnowledgeRedirect() {
  const location = useLocation()
  return <Navigate to={{ pathname: '/admin/knowledge', search: location.search }} replace />
}

/** CAP-61 后台入口：ADMIN 保持原跳转（项目管理）；被授予后台菜单的其他角色落到第一个可见菜单 */
function AdminIndexRedirect() {
  const { items, loaded } = useMenus()
  if (isAdmin()) return <Navigate to="/admin/projects" replace />
  if (!loaded) return null
  const first = items.find((m) => m.zone === 'ADMIN')
  return <Navigate to={first?.path ?? '/home'} replace />
}

export default function App() {
  return (
    <BrowserRouter>
      <Routes>
        {/* CAP-01 登录（裸路由，不带布局） */}
        <Route path="/login" element={<LoginPage />} />
        <Route
          element={
            <RequireAuth>
              <AppLayout />
            </RequireAuth>
          }
        >
          <Route path="/" element={<Navigate to="/home" replace />} />
          {/* 个人聚合首页（默认落地页） */}
          <Route path="/home" element={<HomePage />} />
          {/* 设置（一级导航「设置」；页内视图 = 个人信息/第三方账号/Jira 推送模板/工作日志；
              旧 /me/* 个人路径整组兼容跳转） */}
          <Route path="/settings" element={<Navigate to="/settings/profile" replace />} />
          <Route path="/settings/:tab" element={<SettingsPage />} />
          <Route path="/me/settings" element={<Navigate to="/settings/profile" replace />} />
          <Route path="/me/settings/:tab" element={<LegacySettingsTabRedirect />} />
          <Route path="/me/accounts" element={<Navigate to="/settings/accounts" replace />} />
          <Route path="/me/git-credentials" element={<Navigate to="/settings/accounts" replace />} />
          {/* CAP-28 个人工作日志（个人级，不进项目上下文；会话/知识为页内视图） */}
          <Route path="/worklog" element={<WorklogPage />} />
          {/* CAP-30 通用问答（个人级，不进项目上下文） */}
          <Route path="/chats" element={<ChatsBoard />} />
          {/* CAP-110 全局活跃会话（跨项目聚合，不进项目上下文） */}
          <Route path="/active-sessions" element={<ActiveSessionsPage />} />
          {/* CAP-64 收藏夹（个人级 owner 隔离，不进项目上下文） */}
          <Route path="/bookmarks" element={<BookmarksPage />} />
          {/* CAP-67 用量统计已并入工作台页内视图（/home?view=usage），旧 /usage 兼容跳转 */}
          <Route path="/usage" element={<Navigate to="/home?view=usage" replace />} />
          {/* 项目上下文页面（当前项目为主线，无项目时由 Gate 统一空态） */}
          <Route element={<ProjectContextGate />}>
            <Route path="/overview" element={<ProjectOverviewPage />} />
            <Route path="/requirements" element={<RequirementsPage />} />
            {/* CAP-33 项目上下文资产（文档/Skills 只读视图，管理在 /admin；知识库走场景检索） */}
            <Route path="/context" element={<ProjectContextPage />} />
            {/* CAP-05 会话（CAP-31 起归属当前项目；通用问答走个人 /chats） */}
            <Route path="/sessions" element={<SessionsBoard />} />
            {/* CAP-115 终端工作区（直接进 git worktree 用 bash 轻量改动） */}
            <Route path="/terminal-workspaces" element={<WorktreeListPage />} />
            <Route path="/terminal-workspaces/:id" element={<TerminalWorkspacePage />} />
            <Route path="/builds" element={<BuildsPage />} />
            <Route path="/deployments" element={<DeploymentsPage />} />
            <Route path="/releases" element={<ReleasesPage />} />
            <Route path="/tests" element={<TestsPage />} />
            <Route path="/tests/suites/:suiteId" element={<SuiteDetailPage />} />
            {/* CAP-66 安全扫描中心 */}
            <Route path="/security" element={<SecurityPage />} />
          </Route>
          {/* CAP-02 项目：列表仅切换器底部入口；详情页保留双参数 URL（可分享，进入时同步当前项目） */}
          <Route path="/projects" element={<ProjectsPage />} />
          <Route path="/projects/:id" element={<LegacyProjectRedirect />} />
          <Route path="/projects/:id/requirements/:rid" element={<RequirementDetailPage />} />
          {/* CAP-06 通知 */}
          <Route path="/notifications" element={<NotificationCenter />} />
          {/* CAP-87 更新日志（个人级只读页，非项目上下文） */}
          <Route path="/changelog" element={<ChangelogPage />} />
          {/* 通知设置已迁入后台「系统」组（通道为全局配置），旧路径兼容 */}
          <Route path="/settings/notifications" element={<Navigate to="/admin/notifications" replace />} />
          {/* 旧路径兼容：指挥中心/知识库/文档已迁入 /admin 后台 */}
          <Route path="/dashboard" element={<Navigate to="/admin/dashboard" replace />} />
          {/* CAP-86 知识库统一入口（后台知识库）：/knowledge 旧入口整组兼容到后台并保留深链 */}
          <Route path="/knowledge" element={<LegacyKnowledgeRedirect />} />
          <Route path="/docs" element={<Navigate to="/admin/docs" replace />} />
          <Route path="/docs/:id" element={<LegacyDocRedirect />} />
          <Route path="/servers" element={<Navigate to="/admin/execution" replace />} />
          {/* 附件管理已迁入后台「内容」分组，旧路径兼容 */}
          <Route path="/attachments" element={<Navigate to="/admin/attachments" replace />} />
          {/* 会话模板已升级为场景（CAP-33），旧路径兼容 */}
          <Route path="/templates" element={<Navigate to="/admin/scenarios" replace />} />
        </Route>
        {/* 管理后台（仅 ADMIN，RequireAdmin 守卫） */}
        <Route
          element={
            <RequireAdmin>
              <AdminLayout />
            </RequireAdmin>
          }
        >
          <Route path="/admin" element={<AdminIndexRedirect />} />
          {/* CAP-16 指挥中心（全局视角） */}
          <Route path="/admin/dashboard" element={<DashboardPage />} />
          {/* CAP-02 项目管理（六视图聚合页：项目/经验提案/命令模板/代码库/场景/执行审计；项目配置为嵌套子路由） */}
          <Route path="/admin/projects" element={<AdminProjectsHub />} />
          <Route path="/admin/projects/:id" element={<ProjectSettingsLayout />}>
            <Route index element={<Navigate to="repos" replace />} />
            <Route path="repos" element={<ReposPage />} />
            <Route path="summary" element={<SummaryPage />} />
            <Route path="environments" element={<ProjectEnvironmentsPage />} />
            <Route path="build" element={<BuildStepsPage />} />
            <Route path="release" element={<ReleaseConfigPage />} />
            <Route path="jira" element={<JiraSyncPage />} />
            <Route path="lock" element={<LockPage />} />
          </Route>
          {/* CAP-29 全局代码仓库登记已并入项目管理「代码库」tab，旧路径兼容 */}
          <Route path="/admin/repos" element={<Navigate to="/admin/projects?tab=repos" replace />} />
          {/* CAP-01 用户管理（页内视图：用户 / 角色） */}
          <Route path="/admin/users" element={<UserManagementPage />} />
          {/* 原独立菜单权限矩阵已并入用户管理 → 角色（CAP-102） */}
          <Route path="/admin/menus" element={<Navigate to="/admin/users?tab=roles" replace />} />
          {/* CAP-36 执行底座（命令模板 + 执行审计）已并入项目管理 tab，旧路径兼容 */}
          <Route path="/admin/execution" element={<Navigate to="/admin/projects?tab=templates" replace />} />
          {/* CAP-80 任务管理（M4 正名；旧路径兼容跳转） */}
          <Route path="/admin/tasks" element={<AdminAsyncTasksPage />} />
          <Route path="/admin/async-tasks" element={<Navigate to="/admin/tasks" replace />} />
          <Route path="/admin/servers" element={<Navigate to="/admin/projects?tab=templates" replace />} />
          {/* CAP-18/19 平台集成（GitLab / Jira） */}
          <Route path="/admin/integrations" element={<IntegrationsPage />} />
          {/* CAP-48 模型接入（CHAT 对话 / DECISION 决策端点；EMBEDDING 自 CAP-116 下线） */}
          <Route path="/admin/models" element={<ModelEndpointsPage />} />
          {/* 智能决策（laya 专属：CAP-55 决策记录 / CAP-56 决策实验室 / CAP-57 分类服务）：
              三个菜单页；决策记录↔在线试分类、服务实例↔安装包 在页内 Card 头部 Segmented 互跳（LayaViewSwitch） */}
          <Route path="/admin/laya" element={<Navigate to="/admin/laya/records" replace />} />
          <Route path="/admin/laya/records" element={<DecisionRecordsPage />} />
          <Route path="/admin/laya/lab" element={<DecisionLabPage />} />
          <Route path="/admin/laya/instances" element={<ClassifyInstancesPage />} />
          <Route path="/admin/laya/packages" element={<ClassifyPackagesPage />} />
          <Route path="/admin/laya/playground" element={<ClassifyPlaygroundPage />} />
          {/* 旧路径兼容（合并前各自独立菜单） */}
          <Route path="/admin/decision-records" element={<LegacyLayaRedirect tab="records" />} />
          <Route path="/admin/decision-lab" element={<LegacyLayaRedirect tab="lab" />} />
          <Route path="/admin/classify/instances" element={<LegacyLayaRedirect tab="instances" />} />
          <Route path="/admin/classify/packages" element={<LegacyLayaRedirect tab="packages" />} />
          <Route path="/admin/classify/playground" element={<LegacyLayaRedirect tab="playground" />} />
          {/* CAP-20 API 密钥（open-api HMAC 认证凭证） */}
          <Route path="/admin/keys" element={<ApiKeysPage />} />
          {/* CAP-06 FR-07 通知管理（全局通道配置 + 防打扰，页内 Segmented 视图） */}
          <Route path="/admin/notifications" element={<AdminNotificationsPage />} />
          {/* CAP-75 M3 机器人运维（交互日志/群绑定/用户映射） */}
          <Route path="/admin/bot" element={<BotOpsPage />} />
          {/* CAP-76 智能体运维（工具目录/对话审计/确认单） */}
          <Route path="/admin/copilot" element={<CopilotOpsPage />} />
          {/* CAP-21 Agent 执行组：节点（页内含 Runner 包/出口规则/审计日志/文件浏览页签） */}
          <Route path="/admin/agent" element={<Navigate to="/admin/agent/nodes" replace />} />
          <Route path="/admin/agent/nodes" element={<AgentNodesPage />} />
          <Route path="/admin/agent/nodes/:id" element={<AgentNodeDetailPage />} />
          <Route path="/admin/agent/files" element={<LegacyNodeFilesRedirect />} />
          {/* Runner 包/出口规则/审计日志已并入节点页页签，旧路径重定向（/admin/agent/logs 为更早的连接日志路径） */}
          <Route path="/admin/agent/package" element={<Navigate to="/admin/agent/nodes?view=package" replace />} />
          <Route path="/admin/agent/egress-rules" element={<Navigate to="/admin/agent/nodes?view=egress" replace />} />
          <Route path="/admin/agent/audit-logs" element={<Navigate to="/admin/agent/nodes?view=audit" replace />} />
          <Route path="/admin/agent/logs" element={<Navigate to="/admin/agent/nodes?view=audit" replace />} />
          <Route path="/admin/agent-nodes" element={<Navigate to="/admin/agent/nodes" replace />} />
          {/* CAP-33 场景已并入项目管理「场景」tab（会话模板的升级形态；/admin/templates 旧路径重定向） */}
          <Route path="/admin/scenarios" element={<Navigate to="/admin/projects?tab=scenarios" replace />} />
          <Route path="/admin/templates" element={<Navigate to="/admin/projects?tab=scenarios" replace />} />
          {/* CAP-86 知识库菜单组：知识库（列表/库详情）/ 知识运营（待办/召回验证/自动增强）/ 质量报告 + 旧链重定向 */}
          <Route path="/admin/knowledge" element={<LegacyKnowledgeQueryRedirect />} />
          <Route path="/admin/knowledge/ops" element={<KnowledgeOpsPage />} />
          <Route path="/admin/knowledge/reports" element={<KnowledgeReportsPage />} />
          <Route path="/admin/knowledge/imports" element={<Navigate to="/admin/knowledge/ops?tab=tasks" replace />} />
          <Route path="/admin/knowledge/search" element={<LegacyKnowledgeSearchRedirect />} />
          <Route path="/admin/knowledge/health" element={<Navigate to="/admin/knowledge/reports?view=lifecycle" replace />} />
          <Route path="/admin/knowledge/bases/:id" element={<KnowledgeBaseDetailPage />} />
          {/* Skill 管理（基础模块，供其他业务引用；详情页交互对齐文档管理） */}
          <Route path="/admin/skills" element={<SkillsPage />} />
          <Route path="/admin/skills/:id" element={<SkillDetailPage />} />
          {/* CAP-03 文档 */}
          <Route path="/admin/docs" element={<DocsPage />} />
          <Route path="/admin/docs/:id" element={<DocEditorPage />} />
          {/* CAP-32 附件管理（图床+文件统一库；/attachments 旧路径重定向） */}
          <Route path="/admin/attachments" element={<AttachmentsPage />} />
          {/* CAP-66 漏洞情报（EPSS/KEV 落库全表浏览 + 手工维护 + 手动同步） */}
          <Route path="/admin/security/intel" element={<VulnIntelAdminPage />} />
        </Route>
      </Routes>
    </BrowserRouter>
  )
}
