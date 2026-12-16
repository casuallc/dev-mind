// 通用复制到剪贴板：优先 navigator.clipboard；
// 非安全上下文（如 http 局域网访问）clipboard API 不可用，退化为 execCommand。
export async function copyText(content: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(content)
  } catch {
    const ta = document.createElement('textarea')
    ta.value = content
    ta.style.position = 'fixed'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    document.execCommand('copy')
    document.body.removeChild(ta)
  }
}
