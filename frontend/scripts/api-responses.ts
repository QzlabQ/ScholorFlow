import { validator, type Schema } from '@exodus/schemasafe'
import { parseYaml } from '@redocly/openapi-core'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import type { OpenAPI3, ResponseObject } from 'openapi-typescript'
import type { Plugin } from 'vite'

const source = fileURLToPath(new URL('../../docs/构件设计/接口设计/openapi.yaml', import.meta.url))
const moduleId = 'virtual:api-responses'

function compileResponses(document: OpenAPI3) {
  const code: string[] = []
  const validators = new Map<string, string>()
  // 相同的正文或响应头规则只编译一次，浏览器无需加载 YAML 和编译器。
  function compile(schema: Schema) {
    const key = JSON.stringify(schema)
    const existing = validators.get(key)
    if (existing) return existing
    const name = 'validate' + validators.size
    const check = validator(schema, {
      schemas: { 'openapi.yaml': document as Schema },
      $schemaDefault: 'https://json-schema.org/draft/2020-12/schema',
      formatAssertion: true,
    })
    code.push('const ' + name + ' = ' + check.toModule())
    validators.set(key, name)
    return name
  }

  function compileHeaders(response: ResponseObject) {
    const properties: Record<string, Schema> = {}
    const required: string[] = []
    for (const [name, header] of Object.entries(response.headers ?? {})) {
      const field = name.toLowerCase()
      // Set-Cookie 由浏览器接收，Fetch 不向页面公开该响应头。
      if (field === 'set-cookie') continue
      if ('$ref' in header || !header.schema) throw new Error('缺少响应头定义 ' + name)
      properties[field] = header.schema as Schema
      if (header.required) required.push(field)
    }
    return compile({ type: 'object', properties, required })
  }

  const entries: string[] = []
  const headerRules = new Map<string, string>()
  for (const [path, item] of Object.entries(document.paths ?? {})) {
    if ('$ref' in item) throw new Error('接口路径须直接声明操作 ' + path)
    for (const method of ['get', 'post', 'put', 'patch', 'delete'] as const) {
      const operation = item[method]
      if (!operation) continue
      if ('$ref' in operation) throw new Error('接口操作须直接声明响应 ' + path)
      for (const [status, response] of Object.entries(operation.responses ?? {})) {
        if (!status.startsWith('2')) {
          // 所有操作共用相同的错误响应定义（E401、E429 等）。
          const error = document.components?.responses?.['E' + status]
          if (
            !error ||
            '$ref' in error ||
            !('$ref' in response) ||
            response.$ref !== '#/components/responses/E' + status
          )
            throw new Error('无法确定错误响应的定义 ' + status)
          if (!headerRules.has(status)) headerRules.set(status, compileHeaders(error))
          continue
        }
        const key = [method.toUpperCase(), path, status].join(' ')
        const field = JSON.stringify(key) + ': '
        if ('$ref' in response) throw new Error('成功响应须直接声明内容 ' + key)
        headerRules.set(key, compileHeaders(response))
        const content = response.content ?? {}
        const json = content['application/json']?.schema
        if (status === '204') {
          entries.push(field + 'null')
        } else if (json && '$ref' in json) {
          entries.push(field + compile({ $ref: 'openapi.yaml' + json.$ref }))
        } else if (
          Object.keys(content).length &&
          Object.values(content).every(
            ({ schema }) => schema && 'format' in schema && schema.format === 'binary',
          )
        ) {
          entries.push(field + JSON.stringify(Object.keys(content)))
        } else {
          throw new Error('无法生成响应校验规则 ' + key)
        }
      }
    }
  }
  const problem = compile({ $ref: 'openapi.yaml#/components/schemas/Problem' })
  const profileEdit = compile({ $ref: 'openapi.yaml#/components/schemas/EditProfile' })
  const headers = Array.from(headerRules, ([key, rule]) => JSON.stringify(key) + ': ' + rule)
  return [
    ...code,
    'export const isProblem = ' + problem,
    'export const isProfileEdit = ' + profileEdit,
    'export const responseHeaders = {' + headers.join(',') + '}',
    'export const successResponses = {' + entries.join(',') + '}',
  ].join('\n')
}

export function apiResponses(): Plugin {
  return {
    name: 'scholarflow-api-responses',
    resolveId(id) {
      if (id === moduleId) return '\0' + id
    },
    load(id) {
      if (id !== '\0' + moduleId) return
      this.addWatchFile(source)
      return {
        code: compileResponses(parseYaml(readFileSync(source, 'utf8')) as OpenAPI3),
        moduleSideEffects: false,
      }
    },
  }
}
