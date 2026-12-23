// CAP-126 Runner 配置建议抽屉：展示完整 runner.json、逐项参数说明，并支持复制/下载。
// 这里只是服务端生成的建议稿，不读取也不写入节点上的真实配置。
import { useEffect, useState } from 'react'
import { Alert, Button, Drawer, Flex, Segmented, Space, Spin, Table, Tag, Typography, message } from 'antd'
import { DownloadOutlined } from '@ant-design/icons'
import { getRunnerConfig } from '../api'
import type { RunnerConfigFieldView, RunnerConfigView } from '../types'
import { DRAWER_SCREEN } from '../../../shared/utils/overlay'
import { showError } from '../../../shared/utils/showError'

const FIELD_COLUMNS = [
  {
    title: '参数',
    dataIndex: 'name',
    width: 190,
    fixed: 'left' as const,
    render: (v: string) => <Typography.Text code>{v}</Typography.Text>,
  },
  { title: '类型', dataIndex: 'type', width: 90 },
  {
    title: '必填',
    dataIndex: 'required',
    width: 70,
    render: (v: boolean) => (v ? <Tag color="red">必填</Tag> : <Typography.Text type="secondary">可选</Typography.Text>),
  },
  {
    title: '默认值',
    dataIndex: 'defaultValue',
    width: 150,
    render: (v: string) => (v ? <Typography.Text code>{v}</Typography.Text> : <Typography.Text type="secondary">-</Typography.Text>),
  },
  {
    title: '本次生成值',
    dataIndex: 'generatedValue',
    width: 220,
    render: (v: string) => <Typography.Text code style={{ wordBreak: 'break-all' }}>{v}</Typography.Text>,
  },
  { title: '说明', dataIndex: 'description', width: 320 },
  { title: '如何填写', dataIndex: 'howToFill', width: 360 },
  {
    title: '示例',
    dataIndex: 'example',
    width: 220,
    render: (v: string) => <Typography.Text code style={{ wordBreak: 'break-all' }}>{v}</Typography.Text>,
  },
]

export default function RunnerConfigDrawer({
  open,
  nodeId,
  nodeName,
  nodeOs,
  onClose,
}: {
  open: boolean
  nodeId: number
  nodeName: string
  /** 节点上报的 OS，用来决定初始选项；不匹配时默认 linux */
  nodeOs?: string
  onClose: () => void
}) {
  const [os, setOs] = useState<'windows' | 'linux'>('linux')
  const [data, setData] = useState<RunnerConfigView | null>(null)
  const [loading, setLoading] = useState(false)

  // 每次打开都按节点 OS 重置选项，避免沿用上一个节点的选择
  useEffect(() => {
    if (!open) return
    setOs(nodeOs?.toLowerCase().includes('win') ? 'windows' : 'linux')
    setData(null)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, nodeId])

  useEffect(() => {
    if (!open) return
    let cancelled = false
    setLoading(true)
    getRunnerConfig(nodeId, os)
      .then((res) => {
        if (!cancelled) setData(res)
      })
      .catch((e) => {
        if (!cancelled) {
          setData(null)
          showError(e, '生成 Runner 配置失败')
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false)
      })
    return () => {
      cancelled = true
    }
  }, [open, nodeId, os])

  const onDownload = () => {
    if (!data) return
    const blob = new Blob([data.config], { type: 'application/json;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = data.fileName || 'runner.json'
    a.click()
    URL.revokeObjectURL(url)
    message.success('已下载配置建议稿，请按字段说明核对后再部署到节点')
  }

  return (
    <Drawer
      title={`Runner 配置（runner.json）· ${nodeName}`}
      open={open}
      onClose={onClose}
      width={DRAWER_SCREEN}
      destroyOnHidden
      footer={
        <Flex justify="space-between" align="center">
          <Typography.Text type="secondary">
            仅生成建议稿，不会修改节点上的真实 runner.json
          </Typography.Text>
          <Space>
            <Button onClick={onClose}>关闭</Button>
            <Button type="primary" icon={<DownloadOutlined />} disabled={!data} onClick={onDownload}>
              下载 runner.json
            </Button>
          </Space>
        </Flex>
      }
    >
      <Space direction="vertical" style={{ width: '100%' }} size={12}>
        <Space wrap>
          <Segmented
            value={os}
            onChange={(v) => setOs(v as 'windows' | 'linux')}
            options={[
              { label: 'Linux', value: 'linux' },
              { label: 'Windows', value: 'windows' },
            ]}
          />
          {data && (
            <Typography.Text type="secondary">
              serverUrl：<Typography.Text code>{data.serverUrl}</Typography.Text>
            </Typography.Text>
          )}
        </Space>

        {data?.notes.map((n, idx) => (
          <Alert key={idx} type={idx === 0 ? 'info' : 'warning'} showIcon message={n} />
        ))}

        {loading && !data ? (
          <Spin style={{ display: 'block', margin: '48px auto' }} />
        ) : data ? (
          <>
            <Typography.Title level={5} style={{ marginBottom: 0 }}>
              完整配置建议（{data.fileName}）
            </Typography.Title>
            <Typography.Paragraph
              code
              copyable
              style={{ marginBottom: 0, maxHeight: 360, overflow: 'auto', whiteSpace: 'pre-wrap' }}
            >
              {data.config}
            </Typography.Paragraph>

            <Typography.Title level={5} style={{ marginBottom: 0 }}>
              参数说明与填写方式（共 {data.fields.length} 项）
            </Typography.Title>
            <Table<RunnerConfigFieldView>
              rowKey="name"
              size="small"
              loading={loading}
              dataSource={data.fields}
              columns={FIELD_COLUMNS}
              pagination={false}
              scroll={{ x: 1620 }}
            />
          </>
        ) : null}
      </Space>
    </Drawer>
  )
}
