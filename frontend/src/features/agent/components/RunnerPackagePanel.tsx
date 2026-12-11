import { useEffect, useState } from 'react'
import {
  Alert,
  Button,
  Modal,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
  Upload,
  message,
} from 'antd'
import { DownloadOutlined, InboxOutlined, UploadOutlined } from '@ant-design/icons'
import {
  downloadRunnerPackage,
  listRunnerPackages,
  uploadRunnerPackage,
} from '../api'
import type { RunnerArch, RunnerOS, RunnerPackage } from '../types'
import { RUNNER_PACKAGE_SLOTS } from '../utils/runnerPackages'
import { fmtTime } from '../../../shared/utils/format'
import { pagePaneScrollStyle } from '../../../shared/utils/pageLayout'
import { showError } from '../../../shared/utils/showError'
import { isApiRequestError } from '../../../shared/api/error'
import { usePermissions } from '../../auth/usePermissions'

const OS_LABELS: Record<RunnerOS, string> = { windows: 'Windows', linux: 'Linux', darwin: 'macOS' }

type PackageRow = { os: RunnerOS; arch: RunnerArch; pkg?: RunnerPackage }

/**
 * CAP-121「Runner 包」页签：只管理 Go 六平台槽位，不再展示或维护历史 Java 单包。
 * 上传从规范文件名识别版本、OS 与架构；节点列表/详情按相同平台元数据选包升级。
 */
export default function RunnerPackagePanel() {
  const { canAction } = usePermissions()
  const canUpload = canAction('admin.agent-nodes.action.upload-package')
  const [packages, setPackages] = useState<RunnerPackage[]>([])
  const [loading, setLoading] = useState(false)
  const [file, setFile] = useState<File | null>(null)
  const [uploading, setUploading] = useState(false)

  const reload = () => {
    setLoading(true)
    listRunnerPackages()
      .then(setPackages)
      .catch((e) => showError(e, '加载 Runner 包失败'))
      .finally(() => setLoading(false))
  }

  useEffect(reload, [])

  const doUpload = async (force: boolean) => {
    if (!file) return
    setUploading(true)
    try {
      const res = await uploadRunnerPackage(file, force)
      const updated = Array.isArray(res) ? res : [res]
      message.success(updated.length > 1
        ? `已更新全部 ${updated.length} 个 Go runner 平台槽位，版本 ${updated[0].version}`
        : `已上传 Go runner ${updated[0].targetOs}/${updated[0].targetArch} 包 ${updated[0].version}`)
      setFile(null)
      reload()
    } catch (e) {
      if (!force && isApiRequestError(e) && e.status === 409) {
        Modal.confirm({
          title: '旧构建会覆盖新构建',
          content: `${e.message}。确认要降级覆盖${file.name.endsWith('-all.zip') ? '全部六个平台槽位' : '该平台槽位'}吗？`,
          okText: '强制覆盖',
          okButtonProps: { danger: true },
          cancelText: '取消',
          onOk: () => doUpload(true),
        })
      } else {
        showError(e, '上传失败')
      }
    } finally {
      setUploading(false)
    }
  }

  const rows: PackageRow[] = RUNNER_PACKAGE_SLOTS.map(({ os, arch }) => ({
    os,
    arch,
    pkg: packages.find((pkg) => pkg.targetOs === os && pkg.targetArch === arch),
  }))

  return (
    <div style={pagePaneScrollStyle}>
      <Alert
        type="info"
        showIcon
        style={{ marginBottom: 12 }}
        message="Go runner 按 OS/架构分别托管。可上传单个平台包，或上传 devmind-agent-runner-go-<版本>-all.zip 一次更新全部六个槽位；汇总包须由 package-runner 生成，包含六平台包及 SHA-256 清单。旧版 Go runner 首次需手工部署支持自升级的基线，之后即可在节点列表或详情页升级。"
      />
      {canUpload && (
        <Space direction="vertical" style={{ width: '100%', maxWidth: 720, marginBottom: 16 }}>
          <Upload.Dragger
            accept=".zip,.tar.gz,.gz"
            maxCount={1}
            beforeUpload={(f) => {
              setFile(f)
              return false
            }}
            onRemove={() => setFile(null)}
            fileList={file ? [{ uid: '-1', name: file.name }] : []}
          >
            <p className="ant-upload-drag-icon"><InboxOutlined /></p>
            <p className="ant-upload-text">点击或拖拽 Go runner 单平台包 / 六平台汇总包到此</p>
            <p className="ant-upload-hint">all.zip 一次更新全部槽位；单平台 Windows 使用 .zip，Linux / macOS 使用 .tar.gz</p>
          </Upload.Dragger>
          <div>
            <Button
              type="primary"
              icon={<UploadOutlined />}
              disabled={!file}
              loading={uploading}
              onClick={() => doUpload(false)}
            >
              {file?.name.endsWith('-all.zip') ? '上传并更新全部平台' : '上传到对应平台'}
            </Button>
          </div>
        </Space>
      )}
      <Table<PackageRow>
        rowKey={(row) => `${row.os}-${row.arch}`}
        loading={loading}
        dataSource={rows}
        pagination={false}
        size="small"
        scroll={{ x: 1000 }}
        columns={[
          { title: '系统', dataIndex: 'os', width: 100, render: (os: RunnerOS) => OS_LABELS[os] },
          { title: '架构', dataIndex: 'arch', width: 90, render: (arch: RunnerArch) => <Tag>{arch}</Tag> },
          {
            title: '当前版本',
            width: 220,
            render: (_, row) => row.pkg?.version || <Typography.Text type="secondary">未上传</Typography.Text>,
          },
          {
            title: '大小',
            width: 100,
            render: (_, row) => row.pkg ? `${(row.pkg.sizeBytes / 1024 / 1024).toFixed(2)} MB` : '-',
          },
          {
            title: 'SHA-256',
            width: 170,
            render: (_, row) => row.pkg ? (
              <Tooltip title={row.pkg.sha256}>
                <Typography.Text copyable={{ text: row.pkg.sha256 }} code>
                  {row.pkg.sha256.slice(0, 12)}…
                </Typography.Text>
              </Tooltip>
            ) : '-',
          },
          { title: '上传时间', width: 170, render: (_, row) => fmtTime(row.pkg?.uploadedAt) },
          { title: '上传人', width: 120, render: (_, row) => row.pkg?.uploadedBy || '-' },
          {
            title: '操作',
            key: 'action',
            fixed: 'right',
            width: 90,
            render: (_, row) => row.pkg ? (
              <Button
                type="link"
                size="small"
                icon={<DownloadOutlined />}
                onClick={() => downloadRunnerPackage(row.pkg!).catch((e) => showError(e))}
              >
                下载
              </Button>
            ) : '-',
          },
        ]}
      />
    </div>
  )
}
