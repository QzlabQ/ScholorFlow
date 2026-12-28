import { useQuery } from '@tanstack/react-query'
import { ApiError, type createApiClient } from '@/api/client'
import type { components } from '@/api/generated/schema'

export type ReviewItem = components['schemas']['ReviewItem']
export type QueueFilters = {
  status: ReviewItem['review_status'] | ''
  q: string
  page: number
  size: number
}
export type ReviewSession = {
  api: ReturnType<typeof createApiClient>
  verify: () => Promise<boolean>
  admin: boolean
  accountId: string
}

export const statuses = { pending: '待审核', reviewed: '已通过', rejected: '已驳回' }
export const types = { paper: '论文', project: '项目', patent: '专利', award: '奖励' }
export const actions = {
  approve: {
    label: '审核通过',
    hint: '通过后保持私有，需要另行公开。',
    review_status: 'reviewed',
    visibility: 'private',
  },
  reject: {
    label: '驳回',
    hint: '成果将标为已驳回，保持私有。',
    review_status: 'rejected',
    visibility: 'private',
  },
  publish: {
    label: '公开成果',
    hint: '所有访客都能查到这项成果。',
    review_status: 'reviewed',
    visibility: 'public',
  },
  withdraw: {
    label: '撤回公开',
    hint: '所有公开入口将停止展示，审核结论仍为已通过。',
    review_status: 'reviewed',
    visibility: 'private',
  },
  batch: {
    label: '批量通过',
    hint: '全部通过后仍为私有。只要一项不符合条件，整批都不会生效。',
    review_status: 'reviewed',
    visibility: 'private',
  },
} as const
export type Action = keyof typeof actions

export function useReviewQueue({ api, accountId }: ReviewSession, filters: QueueFilters) {
  return useQuery({
    queryKey: ['achievement-reviews', accountId, filters],
    queryFn: async ({ signal }) =>
      (
        await api.get('/achievement-reviews', {
          signal,
          query: {
            ...(filters.status && { review_status: filters.status }),
            ...(filters.q && { q: filters.q }),
            page: filters.page,
            page_size: filters.size,
          },
        })
      ).data,
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  })
}

export function describeError(error: unknown) {
  return error instanceof ApiError
    ? error.message + ' 请求编号 ' + error.requestId
    : '无法确认处理结果，请刷新列表后核对。'
}

// 提交前固定成果编号、读取时的版本和理由。响应丢失时用同一个请求键取回结果。
export function prepareReview(
  api: ReviewSession['api'],
  items: ReviewItem[],
  action: Action,
  reason: string,
) {
  const { review_status, visibility } = actions[action]
  const works = items.map(({ achievement_id, record_version }) => ({
    achievement_id,
    expected_version: record_version,
  }))
  const request =
    action === 'batch'
      ? api.prepare('post', '/achievement-approvals', { body: { works, reason } })
      : api.prepare('post', '/achievements/{achievement_id}/decisions', {
          path: { achievement_id: works[0]!.achievement_id },
          body: { expected_version: works[0]!.expected_version, review_status, visibility, reason },
        })
  return async () => {
    const { data, requestId } = await request.send()
    const updated = 'items' in data ? data.items : [data.work]
    if (
      updated.length !== works.length ||
      updated.some(
        (item, i) =>
          item.achievement_id !== works[i]!.achievement_id ||
          item.record_version !== works[i]!.expected_version + 1 ||
          item.review_status !== review_status ||
          item.visibility !== visibility,
      )
    )
      throw new ApiError(200, 'INVALID_RESPONSE', requestId)
  }
}
