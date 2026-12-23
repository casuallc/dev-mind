// CAP-125 数据备份：对应后端 devmind-backup 的视图 DTO（GET /api/backups/**）

/** 备份策略配置（GET/PUT /backups/config；无配置行时后端返回默认值不落库） */
export interface BackupConfig {
  enabled: boolean
  runHour: number
  retentionDays: number
  archiveMonths: number
  pgDumpPath?: string | null
  verifyRestore: boolean
  targetType: string
  targetDir?: string | null
  sshHost?: string | null
  sshPort?: number | null
  sshUser?: string | null
  lastRunAt?: string | null
  lastSuccessAt?: string | null
  lastReport?: string | null
}

/** 状态聚合（GET /backups/status）；postgresql=false 时能力不可用、页面整页置灰 */
export interface BackupStatus {
  enabled: boolean
  postgresql: boolean
  lastSuccessAt?: string | null
  lastSuccessSizeBytes?: number | null
  lastSuccessDurationMs?: number | null
  nextRunAt?: string | null
  overdue: boolean
  runningRecordId?: number | null
}

/** 备份执行记录 */
export interface BackupRecord {
  id: number
  triggerType: string
  backupType: string
  status: string
  fileName?: string | null
  sizeBytes?: number | null
  sha256?: string | null
  transferStatus?: string | null
  transferTarget?: string | null
  verifyStatus?: string | null
  errorMessage?: string | null
  startedAt?: string | null
  finishedAt?: string | null
  durationMs?: number | null
}

/** 分页响应（对应后端 PageView） */
export interface BackupRecordPage {
  items: BackupRecord[]
  total: number
  page: number
  size: number
}
