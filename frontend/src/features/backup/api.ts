// CAP-125 数据备份的接口封装：页面只依赖本文件，不直接碰 shared client
import { api } from '../../shared/api/client'
import type { BackupConfig, BackupRecord, BackupRecordPage, BackupStatus } from './types'

export function getBackupConfig(): Promise<BackupConfig> {
  return api.get<BackupConfig>('/backups/config')
}

export function saveBackupConfig(body: BackupConfig): Promise<BackupConfig> {
  return api.put<BackupConfig>('/backups/config', body)
}

export function getBackupStatus(): Promise<BackupStatus> {
  return api.get<BackupStatus>('/backups/status')
}

export function listBackupRecords(page = 0, size = 10): Promise<BackupRecordPage> {
  return api.get<BackupRecordPage>(`/backups?page=${page}&size=${size}`)
}

/** 手动立即备份（RUNNING 冲突时后端 409，由 showError 透出） */
export function runBackupNow(): Promise<BackupRecord> {
  return api.post<BackupRecord>('/backups/run')
}

/** 对已有记录重跑 pg_restore --list 校验（演练抽验用） */
export function verifyBackupRecord(id: number): Promise<BackupRecord> {
  return api.post<BackupRecord>(`/backups/${id}/verify`)
}

/** 传输失败重试（异步，返回 PENDING 记录） */
export function retryBackupTransfer(id: number): Promise<BackupRecord> {
  return api.post<BackupRecord>(`/backups/${id}/transfer`)
}
