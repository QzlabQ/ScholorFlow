import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { useState } from 'react'
import { afterEach, expect, it, onTestFinished, vi } from 'vitest'
import { Button } from './Button'
import { Card } from './Card'
import { ConfirmDialog } from './ConfirmDialog'
import { DataTable } from './DataTable'
import { ErrorState, LoadingState } from './Feedback'
import { Input } from './Input'
import { Pagination } from './Pagination'
import { StatusBadge } from './StatusBadge'

afterEach(cleanup)

it('provides accessible button states and does not invoke disabled actions', () => {
  const onClick = vi.fn()
  render(
    <>
      <Button disabled onClick={onClick}>
        保存
      </Button>
      <Button loading>提交中</Button>
    </>,
  )

  fireEvent.click(screen.getByRole('button', { name: '保存' }))
  expect(onClick).not.toHaveBeenCalled()
  const loadingButton = screen.getByRole('button', { name: '提交中' }) as HTMLButtonElement
  expect(loadingButton.disabled).toBe(true)
  expect(loadingButton.getAttribute('aria-busy')).toBe('true')
})

it('keeps a field value and connects its error message to the input', () => {
  render(<Input defaultValue="保留内容" error="格式不正确" label="邮箱" />)

  const input = screen.getByRole('textbox', { name: '邮箱' })
  const error = screen.getByText('格式不正确')
  expect((input as HTMLInputElement).value).toBe('保留内容')
  expect(input.getAttribute('aria-invalid')).toBe('true')
  expect(input.getAttribute('aria-describedby')).toContain(error.id)
})

it('returns focus to the trigger when Escape closes the confirmation dialog', () => {
  // jsdom 尚未实现原生模态窗口，真实遮罩和焦点另由 Chromium 测试验证。
  const proto = HTMLDialogElement.prototype
  const showModal = proto.showModal
  const close = proto.close
  proto.showModal = function () {
    this.open = true
  }
  proto.close = function () {
    this.open = false
  }
  onTestFinished(() => {
    proto.showModal = showModal
    proto.close = close
  })
  function DialogExample() {
    const [open, setOpen] = useState(false)
    return (
      <>
        <Button aria-haspopup="dialog" onClick={() => setOpen(true)}>
          删除成果
        </Button>
        <ConfirmDialog
          confirmLabel="确认删除"
          description="删除后无法恢复。"
          onCancel={() => setOpen(false)}
          onConfirm={() => setOpen(false)}
          open={open}
          title="确认删除成果"
        />
      </>
    )
  }

  render(<DialogExample />)
  const trigger = screen.getByRole('button', { name: '删除成果' })
  // 模拟点击前焦点仍在其他位置的浏览器。
  expect(document.activeElement).not.toBe(trigger)
  fireEvent.click(trigger)

  const dialog = screen.getByRole('alertdialog', { name: '确认删除成果' })
  expect(document.activeElement).toBe(screen.getByRole('button', { name: '取消' }))
  const closeButton = screen.getByRole('button', { name: '关闭' })
  const confirmButton = screen.getByRole('button', { name: '确认删除' })
  closeButton.focus()
  fireEvent.keyDown(closeButton, { key: 'Tab', shiftKey: true })
  expect(document.activeElement).toBe(confirmButton)
  fireEvent.keyDown(confirmButton, { key: 'Tab' })
  expect(document.activeElement).toBe(closeButton)
  fireEvent.keyDown(dialog, { key: 'Escape' })

  expect(screen.queryByRole('alertdialog')).toBeNull()
  expect(document.activeElement).toBe(trigger)
})

it('renders reusable cards, status labels, table rows, and pagination actions', () => {
  const onPageChange = vi.fn()
  render(
    <Card title="采集任务">
      <StatusBadge label="运行中" tone="info" />
      <DataTable
        columns={[{ key: 'name', header: '名称', render: (row: { name: string }) => row.name }]}
        label="采集任务列表"
        rowKey={(row: { name: string }) => row.name}
        rows={[{ name: '本地样本导入' }]}
      />
      <Pagination onPageChange={onPageChange} page={2} pageCount={3} />
    </Card>,
  )

  expect(screen.getByRole('region', { name: '采集任务' })).toBeTruthy()
  expect(screen.getByRole('status').textContent).toContain('运行中')
  expect(screen.getByRole('table', { name: '采集任务列表' }).textContent).toContain('本地样本导入')
  fireEvent.click(screen.getByRole('button', { name: '下一页' }))
  expect(onPageChange).toHaveBeenCalledWith(3)
})

it('announces loading and errors and exposes retry only when requested', () => {
  const onRetry = vi.fn()
  render(
    <>
      <LoadingState label="正在读取资料" />
      <ErrorState message="服务暂不可用" onRetry={onRetry} />
    </>,
  )

  expect(screen.getByRole('status').textContent).toContain('正在读取资料')
  fireEvent.click(screen.getByRole('button', { name: '重试' }))
  expect(onRetry).toHaveBeenCalledOnce()
  expect(screen.getByRole('alert').textContent).toContain('服务暂不可用')
})
