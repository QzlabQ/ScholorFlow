import type { Summary } from './tasks'
export function Progress({ counts: c }: { counts: Summary['counts'] }) {
  return (
    <div className="text-sm mt-2">
      <p>
        已处理 {c.processed_count} · 接收 {c.accepted_count} · 拒绝 {c.rejected_count} · 重复{' '}
        {c.duplicate_count} · 暂存 {c.held_count}
      </p>
      <p>
        待复核 {c.review_pending} · 警告 {c.warning_count} · 错误 {c.error_count}
      </p>
      {c.sync_pending > 0 && <p className="text-warning">已保存，尚未同步 {c.sync_pending} 项</p>}
    </div>
  )
}
