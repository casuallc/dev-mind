// 异常堆栈展示：按行渲染并分级着色——首行异常摘要与 Caused by 链红色高亮、
// 应用包帧（com.devmind）加粗便于定位业务代码、第三方框架帧弱化；
// 等宽字体，默认自动换行，可切换横向滚动保持原始行结构。
import React, { useMemo } from 'react'

/** 应用基础包名：该包下的堆栈帧是业务代码，排错时最需要关注 */
const APP_PACKAGE = 'com.devmind'

type LineKind = 'header' | 'causedBy' | 'appFrame' | 'frame' | 'more' | 'plain'

interface StackLine {
  text: string
  kind: LineKind
}

const classifyLines = (stackTrace: string): StackLine[] => {
  let headerDone = false
  return stackTrace.split('\n').map((raw) => {
    const text = raw.replace(/\s+$/, '')
    const t = text.trim()
    if (!headerDone && t) {
      // 首个非空行是异常摘要（异常类 + message）
      headerDone = true
      return { text, kind: 'header' }
    }
    if (/^(Caused by|Suppressed):/.test(t)) return { text, kind: 'causedBy' }
    if (t.startsWith('at ')) {
      return { text, kind: t.includes(APP_PACKAGE) ? 'appFrame' : 'frame' }
    }
    if (/^\.\.\.\s*\d+\s*(more|common frames omitted)/.test(t)) return { text, kind: 'more' }
    return { text, kind: 'plain' }
  })
}

const KIND_STYLE: Record<LineKind, React.CSSProperties> = {
  header: { color: '#cf1322', fontWeight: 600 },
  causedBy: { color: '#cf1322', fontWeight: 600 },
  appFrame: { color: 'rgba(0, 0, 0, 0.88)', fontWeight: 600 },
  frame: { color: 'rgba(0, 0, 0, 0.45)' },
  more: { color: 'rgba(0, 0, 0, 0.45)', fontStyle: 'italic' },
  plain: { color: 'rgba(0, 0, 0, 0.88)' },
}

export interface StackTraceViewProps {
  stackTrace: string
  /** 可视区最大高度，超出滚动；弹窗最大化时由外层传更大值 */
  maxHeight?: number | string
  /**
   * 是否自动换行。true（默认）长行折行展示无需横向滚动；
   * false 保持原始行结构横向滚动，便于对照堆栈缩进。
   */
  wrap?: boolean
}

const StackTraceView: React.FC<StackTraceViewProps> = ({ stackTrace, maxHeight = 320, wrap = true }) => {
  const lines = useMemo(() => classifyLines(stackTrace), [stackTrace])
  return (
    <div
      style={{
        maxHeight,
        overflow: 'auto',
        overflowX: wrap ? 'hidden' : 'auto',
        background: '#fafafa',
        border: '1px solid #f0f0f0',
        borderRadius: 6,
        padding: '8px 12px',
        fontFamily: 'Consolas, Monaco, "Courier New", monospace',
        fontSize: 12,
        lineHeight: 1.6,
        userSelect: 'text',
      }}
    >
      {lines.map((line, i) => (
        <div
          key={i}
          style={{
            ...KIND_STYLE[line.kind],
            whiteSpace: wrap ? 'pre-wrap' : 'pre',
            wordBreak: wrap ? 'break-all' : 'normal',
            tabSize: 4,
          }}
        >
          {line.text || ' '}
        </div>
      ))}
    </div>
  )
}

export default StackTraceView
