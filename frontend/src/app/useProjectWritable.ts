// CAP-62 FR-05 当前项目可写性 hook：非成员只读体验的统一判定入口。
// 口径与后端 PROJECT_WRITE 策略一致（ProjectView.writable 由 ProjectAccess.canWrite 判定）：
// 加载中 / 无当前项目 / 字段缺省 / WORKLOG 空间 → true（不误锁）；仅明确 false 才锁写。
import { useCurrentProject } from './useCurrentProject'

export function useProjectWritable(fixedProjectId?: string): boolean {
  const { project, loading } = useCurrentProject(fixedProjectId)
  if (loading || !project) {
    return true
  }
  if (project.kind === 'WORKLOG') {
    return true
  }
  return project.writable !== false
}
