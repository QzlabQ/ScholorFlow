declare module 'virtual:api-responses' {
  // JSON 正文使用校验函数，下载使用媒体类型列表，204 没有正文。
  type SuccessResponse = ((value: unknown) => boolean) | readonly string[] | null
  export const successResponses: Readonly<Record<string, SuccessResponse>>
  export const responseHeaders: Readonly<
    Record<string, (headers: Record<string, unknown>) => boolean>
  >
  export function isProblem(
    value: unknown,
  ): value is import('./generated/schema').components['schemas']['Problem']
  export function isProfileEdit(
    value: unknown,
  ): value is import('./generated/schema').components['schemas']['EditProfile']
}
