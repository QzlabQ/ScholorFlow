import type { paths } from './generated/schema'

export type WriteMethod = 'post' | 'put' | 'patch' | 'delete'
type Method = 'get' | WriteMethod

export type Endpoint<M extends Method> = {
  [P in keyof paths]: paths[P][M] extends undefined ? never : P
}[keyof paths]

type ParametersOf<Op> = Op extends { parameters: infer Params }
  ? Pick<Params, keyof Params & ('path' | 'query')>
  : never

type BodyOf<Op> = Op extends { requestBody: { content: infer Content } }
  ? { body: Content[keyof Content] }
  : { body?: never }

// 回执凭据由 OpenAPI 的 securitySchemes 定义，生成类型的 parameters 不包含它。
type ReceiptHeader<P> = P extends '/receipts/{receipt_no}'
  ? { receiptToken: string }
  : { receiptToken?: never }

type ReadOptions<P extends Endpoint<'get'>> = ParametersOf<paths[P]['get']> &
  ReceiptHeader<P> & { signal?: AbortSignal }

export type ReadArgs<P extends Endpoint<'get'>> =
  object extends ReadOptions<P> ? [options?: ReadOptions<P>] : [options: ReadOptions<P>]

export type WriteArgs<M extends WriteMethod, P extends Endpoint<M>> = ParametersOf<paths[P][M]> &
  BodyOf<paths[P][M]>

type Success<Op> = Op extends { responses: infer Responses }
  ? Responses[keyof Responses & (200 | 201 | 202 | 204)]
  : never
type DataOf<Response> = Response extends { content: infer Content }
  ? Content[keyof Content]
  : undefined

export interface ApiResult<T> {
  data: T
  status: number
  requestId: string
  location: string | null
  retryAfter: number | null
  receiptToken: string | null
  contentDisposition: string | null
}

export type Result<M extends Method, P extends Endpoint<M>> = ApiResult<
  DataOf<Success<paths[P][M]>>
>
