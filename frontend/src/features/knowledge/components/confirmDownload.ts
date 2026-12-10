// 原件下载二次确认（资料列表操作列与资料详情页修订表同一口径，避免误点直接拉文件）。
import { Modal } from 'antd'
import { downloadOriginal } from '../api'
import type { RevisionView } from '../types'
import { showError } from '../../../shared/utils/showError'

export function confirmDownloadOriginal(revision: RevisionView) {
  Modal.confirm({
    title: '下载原件？',
    content: `将下载「${revision.title}」第 ${revision.revisionNo} 版原件（${revision.format}）。`,
    okText: '下载',
    onOk: () => downloadOriginal(revision).catch((e) => showError(e, '下载原件失败')),
  })
}
