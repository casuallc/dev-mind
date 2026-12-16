// catch 块一行式错误提示：
//   .catch((e) => showError(e, '保存失败'))
// 普通错误退化为 message.error 轻提示（不打扰现有体验）；
// 后端返回了堆栈（本地排错模式）时弹 Modal 展示 ErrorAlert 完整信息，
// 弹窗内支持最大化/还原（经静态 Modal 实例 update 切换尺寸）与一键复制。
import { Modal, message } from 'antd'
import { isApiRequestError } from '../api/error'
import ErrorAlert from '../components/ErrorAlert'

export function showError(e: unknown, title?: string): void {
  const msg = e instanceof Error ? e.message : String(e)
  if (isApiRequestError(e) && e.body?.stackTrace) {
    const instance = Modal.error({
      title: title ?? '操作失败',
      width: 760,
      content: (
        <ErrorAlert
          error={e}
          onMaximizeChange={(maximized) => {
            instance.update(
              maximized
                ? {
                    width: '100vw',
                    style: { top: 0, maxWidth: '100vw', margin: 0, paddingBottom: 0 },
                  }
                : { width: 760, style: {} },
            )
          }}
        />
      ),
    })
    return
  }
  message.error(title ? `${title}：${msg}` : msg)
}
