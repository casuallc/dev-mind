import type { AgentNode, RunnerArch, RunnerOS, RunnerPackage } from '../types'

export const RUNNER_PACKAGE_SLOTS: ReadonlyArray<{ os: RunnerOS; arch: RunnerArch }> = [
  { os: 'windows', arch: 'amd64' },
  { os: 'windows', arch: 'arm64' },
  { os: 'linux', arch: 'amd64' },
  { os: 'linux', arch: 'arm64' },
  { os: 'darwin', arch: 'amd64' },
  { os: 'darwin', arch: 'arm64' },
]

/** hello 上报的 OS 可能是 windows、windows/amd64 或带版本的描述串，与服务端归一化口径一致。 */
export function nodeRunnerOs(node: AgentNode): RunnerOS | undefined {
  const os = node.os?.trim().toLowerCase() ?? ''
  return (['windows', 'linux', 'darwin'] as const).find(
    (candidate) => os === candidate || os.startsWith(`${candidate} `) || os.startsWith(`${candidate}/`),
  )
}

/** 只有明确上报 Go + 架构，且对应槽位已上传时，节点才可进入升级流程。 */
export function packageForNode(packages: RunnerPackage[], node: AgentNode): RunnerPackage | undefined {
  if (node.runnerKind?.toLowerCase() !== 'go' || !node.runnerArch) return undefined
  const os = nodeRunnerOs(node)
  if (!os) return undefined
  const arch = node.runnerArch.toLowerCase()
  return packages.find(
    (pkg) => pkg.runnerKind?.toUpperCase() === 'GO' && pkg.targetOs === os && pkg.targetArch === arch,
  )
}
