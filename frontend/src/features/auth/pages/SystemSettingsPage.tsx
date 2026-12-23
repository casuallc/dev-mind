// 后台「系统设置」页（仅 ADMIN，/admin/system-settings/:tab）：
// 平台级设置统一收口——「用户通知」（通知通道/防打扰，CAP-06 FR-07）与「数据备份」（CAP-125）。
// 布局约定：Card 头部 = 页面名 + Segmented 页内页签（用户通知下再嵌通知通道/防打扰二级页签），
// 操作按钮随视图进 Card extra，各视图只管 body。
import { useRef, useState } from 'react'
import { useNavigate, useParams, useSearchParams } from 'react-router-dom'
import { Button, Card, Segmented, Space } from 'antd'
import { PlayCircleOutlined, ReloadOutlined, SaveOutlined } from '@ant-design/icons'
import NotificationChannelsPanel, {
  type NotificationChannelsPanelHandle,
} from '../../notifications/components/NotificationChannelsPanel'
import NotificationPrefsPanel, {
  type NotificationPrefsPanelHandle,
} from '../../notifications/components/NotificationPrefsPanel'
import BackupPanel, { type BackupPanelHandle } from '../../backup/components/BackupPanel'
import { pageCardBodyScrollStyle, pageCardStyle } from '../../../shared/utils/pageLayout'
import { usePermissions, usePermittedView } from '../usePermissions'

const TABS = ['notifications', 'db-backup'] as const
type SystemSettingsTab = (typeof TABS)[number]
const TAB_LABELS: Record<SystemSettingsTab, string> = {
  notifications: '用户通知',
  'db-backup': '数据备份',
}
const TAB_PERMISSIONS: Record<SystemSettingsTab, string> = {
  notifications: 'admin.notifications',
  'db-backup': 'admin.system-settings.tab.db-backup',
}

const NOTIFICATION_VIEWS = ['channels', 'prefs'] as const
type NotificationsView = (typeof NOTIFICATION_VIEWS)[number]
const VIEW_LABELS: Record<NotificationsView, string> = { channels: '通知通道', prefs: '防打扰' }
const VIEW_PERMISSIONS: Record<NotificationsView, string> = {
  channels: 'admin.notifications.tab.channels',
  prefs: 'admin.notifications.tab.prefs',
}
const SAVE_ACTIONS: Record<NotificationsView, string> = {
  channels: 'admin.notifications.action.manage-channel',
  prefs: 'admin.notifications.action.save-prefs',
}

export default function SystemSettingsPage() {
  const { tab } = useParams<{ tab: string }>()
  const navigate = useNavigate()
  const [searchParams, setSearchParams] = useSearchParams()
  const rawTab = tab as SystemSettingsTab | undefined
  const view: SystemSettingsTab = rawTab && TABS.includes(rawTab) ? rawTab : 'notifications'
  const permittedTabs = usePermittedView(TABS, (v) => TAB_PERMISSIONS[v], view, (v) =>
    navigate(`/admin/system-settings/${v}`, { replace: true }),
  )

  const rawSub = searchParams.get('view') as NotificationsView | null
  const subView: NotificationsView =
    rawSub && NOTIFICATION_VIEWS.includes(rawSub) ? rawSub : 'channels'
  const switchSub = (v: NotificationsView) =>
    setSearchParams(v === 'channels' ? {} : { view: v }, { replace: true })
  const permittedSubs = usePermittedView(
    NOTIFICATION_VIEWS,
    (v) => VIEW_PERMISSIONS[v],
    subView,
    switchSub,
    view === 'notifications',
  )
  const { canAction } = usePermissions()

  // 工具栏在 extra 里，刷新/保存/立即备份要触发面板内部动作 → 面板以 ref 暴露最小句柄
  const channelsRef = useRef<NotificationChannelsPanelHandle>(null)
  const prefsRef = useRef<NotificationPrefsPanelHandle>(null)
  const backupRef = useRef<BackupPanelHandle>(null)
  const [saving, setSaving] = useState(false)
  const [runningBackup, setRunningBackup] = useState(false)

  const onSave = async () => {
    setSaving(true)
    try {
      if (view === 'db-backup') {
        await backupRef.current?.save()
      } else {
        await (subView === 'channels' ? channelsRef.current?.save() : prefsRef.current?.save())
      }
    } finally {
      setSaving(false)
    }
  }

  const onRunBackup = async () => {
    setRunningBackup(true)
    try {
      await backupRef.current?.runNow()
    } finally {
      setRunningBackup(false)
    }
  }

  const onReload = () => {
    if (view === 'db-backup') backupRef.current?.reload()
    else if (subView === 'channels') channelsRef.current?.reload()
    else prefsRef.current?.reload()
  }

  const canSave =
    view === 'db-backup'
      ? canAction('admin.system-settings.action.manage-db-backup')
      : canAction(SAVE_ACTIONS[subView])

  return (
    <Card
      style={pageCardStyle}
      styles={{ body: pageCardBodyScrollStyle }}
      title={
        <Space size={12}>
          <span>系统设置</span>
          <Segmented
            value={view}
            onChange={(v) => navigate(`/admin/system-settings/${v}`, { replace: true })}
            options={permittedTabs.map((v) => ({ value: v, label: TAB_LABELS[v] }))}
          />
          {view === 'notifications' && (
            <Segmented
              value={subView}
              onChange={(v) => switchSub(v as NotificationsView)}
              options={permittedSubs.map((v) => ({ value: v, label: VIEW_LABELS[v] }))}
            />
          )}
        </Space>
      }
      extra={
        <Space>
          <Button icon={<ReloadOutlined />} onClick={onReload}>
            刷新
          </Button>
          {view === 'db-backup' && canSave && (
            <Button icon={<PlayCircleOutlined />} loading={runningBackup} onClick={onRunBackup}>
              立即备份
            </Button>
          )}
          {canSave && (
            <Button type="primary" icon={<SaveOutlined />} loading={saving} onClick={onSave}>
              保存
            </Button>
          )}
        </Space>
      }
    >
      {view === 'notifications' && subView === 'channels' && (
        <NotificationChannelsPanel ref={channelsRef} />
      )}
      {view === 'notifications' && subView === 'prefs' && (
        <NotificationPrefsPanel ref={prefsRef} />
      )}
      {view === 'db-backup' && <BackupPanel ref={backupRef} />}
    </Card>
  )
}
