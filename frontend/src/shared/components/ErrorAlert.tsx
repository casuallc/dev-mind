// 通用错误异常展示组件：后端结构化错误（ApiRequestError）展示 错误码/路径/时间，
// 带堆栈（devmind.error.include-stacktrace=true 时后端返回）时折叠展示完整 stackTrace。
// 支持一键复制完整异常信息；弹窗用法（shared/utils/showError）下支持最大化切换。
// 内联用法：<ErrorAlert error={e} title="加载失败" />；弹窗用法见 shared/utils/showError。
import React, { useState } from 'react'
import { Alert, Button, Collapse, message, Tooltip } from 'antd'
import { ColumnWidthOutlined, CopyOutlined, FullscreenExitOutlined, FullscreenOutlined } from '@ant-design/icons'
import { isApiRequestError } from '../api/error'
import { fmtTime } from '../utils/format'
import { copyText } from '../utils/clipboard'
import StackTraceView from './StackTraceView'

export interface ErrorAlertProps {
  /** catch 到的原始错误对象（任意类型，组件内部归一化） */
  error: unknown
  /** 业务上下文标题，如「保存失败」 */
  title?: string
  style?: React.CSSProperties
  /**
   * 最大化状态变化回调。传入时展示最大化/还原切换按钮（弹窗场景由外层调整弹窗尺寸），
   * 不传则隐藏该按钮（内联场景无外层容器可调）。
   */
  onMaximizeChange?: (maximized: boolean) => void
}

const errMessage = (e: unknown): string => (e instanceof Error ? e.message : String(e))

const ErrorAlert: React.FC<ErrorAlertProps> = ({ error, title, style, onMaximizeChange }) => {
  const msg = errMessage(error)
  const apiErr = isApiRequestError(error) ? error : null
  const body = apiErr?.body
  const stackTrace = body?.stackTrace

  const [maximized, setMaximized] = useState(false)
  const [stackOpen, setStackOpen] = useState(false)
  // 堆栈默认自动换行（弹窗宽度内看全长行），可切换横向滚动保持原始行结构
  const [stackWrap, setStackWrap] = useState(true)

  const metaLines: string[] = []
  if (apiErr) metaLines.push(`HTTP ${apiErr.status}`)
  if (body?.code) metaLines.push(`错误码 ${body.code}`)
  if (body?.path) metaLines.push(`路径 ${body.path}`)
  if (body?.timestamp) metaLines.push(`时间 ${fmtTime(body.timestamp)}`)

  // 组装纯文本完整异常信息，便于粘贴到 issue / 群聊
  const buildFullText = (): string => {
    const lines: string[] = []
    if (title) lines.push(title)
    lines.push(`错误信息：${msg}`)
    if (apiErr) lines.push(`HTTP 状态：${apiErr.status}`)
    if (body?.code) lines.push(`错误码：${body.code}`)
    if (body?.path) lines.push(`请求路径：${body.path}`)
    if (body?.timestamp) lines.push(`时间：${fmtTime(body.timestamp)}`)
    if (stackTrace) lines.push('', '异常堆栈：', stackTrace)
    return lines.join('\n')
  }

  const handleCopy = async (content: string, tip: string) => {
    try {
      await copyText(content)
      message.success(`${tip}已复制`)
    } catch (copyError) {
      console.error(copyError)
      message.error('复制失败')
    }
  }

  const toggleMaximize = () => {
    const next = !maximized
    setMaximized(next)
    // 最大化时自动展开堆栈面板，还原时保持当前展开状态
    if (next) setStackOpen(true)
    onMaximizeChange?.(next)
  }

  return (
    <Alert
      type="error"
      style={style}
      message={title ? `${title}：${msg}` : msg}
      action={
        <div style={{ display: 'flex', gap: 4 }}>
          <Tooltip title="复制完整异常信息">
            <Button
              size="small"
              type="text"
              icon={<CopyOutlined />}
              onClick={() => handleCopy(buildFullText(), '异常信息')}
            />
          </Tooltip>
          {onMaximizeChange && (
            <Tooltip title={maximized ? '还原' : '最大化'}>
              <Button
                size="small"
                type="text"
                icon={maximized ? <FullscreenExitOutlined /> : <FullscreenOutlined />}
                onClick={toggleMaximize}
              />
            </Tooltip>
          )}
        </div>
      }
      description={
        <>
          {metaLines.length > 0 && (
            <div
              style={{
                display: 'flex',
                flexWrap: 'wrap',
                gap: '2px 16px',
                color: '#666',
                fontSize: 12,
                marginBottom: stackTrace ? 8 : 0,
              }}
            >
              {metaLines.map((line) => (
                <span key={line}>{line}</span>
              ))}
            </div>
          )}
          {stackTrace && (
            <Collapse
              size="small"
              activeKey={stackOpen ? ['stack'] : []}
              onChange={(keys) => setStackOpen(keys.includes('stack'))}
              items={[
                {
                  key: 'stack',
                  label: '异常堆栈（本地排错信息）',
                  extra: (
                    <div style={{ display: 'flex', gap: 0 }}>
                      <Tooltip title={stackWrap ? '切换为横向滚动（保持原始行结构）' : '切换为自动换行'}>
                        <Button
                          size="small"
                          type="text"
                          icon={<ColumnWidthOutlined />}
                          onClick={(e) => {
                            e.stopPropagation()
                            setStackWrap((prev) => !prev)
                          }}
                        />
                      </Tooltip>
                      <Tooltip title="复制堆栈">
                        <Button
                          size="small"
                          type="text"
                          icon={<CopyOutlined />}
                          onClick={(e) => {
                            e.stopPropagation()
                            void handleCopy(stackTrace, '堆栈')
                          }}
                        />
                      </Tooltip>
                    </div>
                  ),
                  children: (
                    <StackTraceView
                      stackTrace={stackTrace}
                      maxHeight={maximized ? 'calc(100vh - 280px)' : 320}
                      wrap={stackWrap}
                    />
                  ),
                },
              ]}
            />
          )}
        </>
      }
    />
  )
}

export default ErrorAlert
