import { useQuery } from '@tanstack/react-query'
import { ApiError, type createApiClient } from '@/api/client'
import type { components } from '@/api/generated/schema'

export type Source = components['schemas']['SourceConfig']
export type Draft = components['schemas']['NewSource']
export type Receipt = components['schemas']['ImportReceipt']
export type Access = {
  api: ReturnType<typeof createApiClient>
  admin: boolean
  verify: () => Promise<boolean>
}

export function useSources(api: Access['api'], status: string, page: number) {
  return useQuery({
    queryKey: ['sources', status, page],
    queryFn: async ({ signal }) =>
      (
        await api.get('/sources', {
          query: { ...(status && { enabled: status === 'enabled' }), page, page_size: 20 },
          signal,
        })
      ).data,
    gcTime: 0,
    retry: false,
  })
}

export function useSource(api: Access['api'], id: string) {
  return useQuery({
    queryKey: ['source', id],
    queryFn: async ({ signal }) => {
      const { data, requestId } = await api.get('/sources/{source_id}', {
        path: { source_id: id },
        signal,
      })
      if (data.source.source_id !== id) throw new ApiError(200, 'INVALID_RESPONSE', requestId)
      return data.source
    },
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  })
}

export function problem(error: unknown, upload = false) {
  if (!(error instanceof ApiError)) return '操作未能确认，请刷新后核对。'
  let message = error.message
  if (error.status === 409 || error.code === 'SOURCE_NOT_APPROVED')
    message = upload
      ? '来源已停用或许可已变化，请重新选择并核对来源。'
      : '配置版本已变化或来源登记冲突，请重新读取来源后再修改。'
  else if (error.status === 404) message = '找不到对应记录，请核对来源和文件编号是否匹配。'
  else if (error.status === 413) message = '文件超过 50 MiB，请拆分后上传。'
  else if (error.status === 400 || error.status === 415 || error.status === 422)
    message = upload
      ? '请检查文件编码和格式，使用 UTF-8 CSV 或 JSON Lines 文件。'
      : '请检查来源名称、许可说明、入口和访问间隔。仅供人工核验的来源不能启用。'
  return message + ' 请求编号 ' + error.requestId
}

export function validateSource(draft: Draft) {
  if (!draft.source_name || !draft.endpoint || !draft.license_note)
    return '请填写来源名称、读取入口和许可说明。'
  if (!Number.isInteger(draft.min_interval_ms) || draft.min_interval_ms < 1000)
    return '访问间隔至少为 1000 毫秒，请填写整数。'
  if (draft.enabled && !draft.verified_at) return '启用前请核实许可并填写核验时间。'
  if (draft.verified_at && Date.parse(draft.verified_at) > Date.now())
    return '核验时间不能晚于当前时间。'
  const entry = draft.endpoint
  const secret =
    /^(?:api[_-]?key|key|(?:access|auth)[_-]?token|token|auth|authorization|bearer|client[_-]?secret|credential|passwd|password|secret|sig|signature)$/i
  if (/^[a-z][a-z0-9+.-]*:/i.test(entry)) {
    if (!URL.canParse(entry) || new URL(entry).protocol !== 'https:')
      return '自动采集请填写有效的 HTTPS 地址。'
    const url = new URL(entry)
    if (
      url.username ||
      url.password ||
      url.hash ||
      [...url.searchParams.keys()].some((key) => secret.test(key))
    )
      return '请从入口中移除账号、密钥、令牌和片段标识。'
  } else if (
    entry
      .split(/[\s&?;,，（(]/)
      .some((part) => secret.test(part.split(/[=:]/)[0]!) && /[=:]/.test(part))
  )
    return '请从读取入口移除密钥和凭据。'
  else if (draft.enabled && !/^文件导入[，,:：\s]+\S/.test(entry))
    return '请填写 HTTPS 地址，或以“文件导入，”开头说明文件来源。'
  if (
    draft.enabled &&
    (/人工核验|人工查阅|manual\s+verif/i.test(
      [draft.source_name, entry, draft.license_note].join(' '),
    ) ||
      /\bD0[48]\b/i.test(draft.source_name) ||
      /仅审核人|仅(?:在)?核准后由审核人查阅/.test(draft.license_note))
  )
    return '仅供人工核验的来源必须保持停用。'
  return ''
}

export function validateFile(file: File) {
  if (file.size > 50 * 1024 * 1024) return '文件超过 50 MiB，请拆分后上传。'
  if (!file.size) return '文件为空，请重新选择。'
  if (!/\.(csv|jsonl)$/i.test(file.name)) return '请选择扩展名为 .csv 或 .jsonl 的文件。'
  return ''
}

export function saveSource(api: Access['api'], draft: Draft, source?: Source) {
  const request = source
    ? api.prepare('put', '/sources/{source_id}', {
        path: { source_id: source.source_id },
        body: { ...draft, expected_config_version: source.config_version },
      })
    : api.prepare('post', '/sources', { body: draft })
  return async () => {
    const { data, requestId } = await request.send()
    if (
      (source && data.source.source_id !== source.source_id) ||
      data.source.enabled !== draft.enabled
    )
      throw new ApiError(200, 'INVALID_RESPONSE', requestId)
    return data.source
  }
}

export function uploadFile(api: Access['api'], source: Source, file: File) {
  const path = { source_id: source.source_id }
  const request = api.prepare('post', '/sources/{source_id}/imports', { path, body: { file } })
  return async () => {
    if (!request.sent) {
      const { data, requestId } = await api.get('/sources/{source_id}', { path })
      const current = data.source
      if (
        current.source_id !== source.source_id ||
        !current.enabled ||
        !current.verified_at ||
        current.config_version !== source.config_version
      )
        throw new ApiError(409, 'SOURCE_NOT_APPROVED', requestId)
    }
    const { data, requestId } = await request.send()
    if (data.source_id !== source.source_id || data.size_bytes !== file.size)
      throw new ApiError(
        201,
        'INVALID_RESPONSE',
        requestId,
        '上传回执中的来源或文件大小不符，请先核对当前来源，暂勿使用该文件。',
      )
    return data
  }
}
