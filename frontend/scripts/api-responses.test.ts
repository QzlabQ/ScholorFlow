// @vitest-environment node
import { parseYaml } from '@redocly/openapi-core'
import { readFileSync } from 'node:fs'
import type { OperationObject } from 'openapi-typescript'
import { expect, it } from 'vitest'
import { successResponses } from 'virtual:api-responses'

it('每个操作都有对应的成功响应规则，接口文档中的 JSON 正例均能通过', () => {
  const file = new URL('../../docs/构件设计/接口设计/openapi.yaml', import.meta.url)
  const api = parseYaml(readFileSync(file, 'utf8')) as {
    paths: Record<string, Record<string, OperationObject>>
  }
  const keys: string[] = []
  let examples = 0
  for (const [path, item] of Object.entries(api.paths)) {
    for (const [method, action] of Object.entries(item)) {
      if (!action.responses) continue
      for (const [status, response] of Object.entries(action.responses)) {
        if (!status.startsWith('2')) continue
        const key = method.toUpperCase() + ' ' + path + ' ' + status
        keys.push(key)
        const rule = successResponses[key]
        if (status === '204') {
          expect(rule, key).toBeNull()
          continue
        }
        if (!('content' in response) || !response.content) throw new Error(key)
        const content = response.content
        const json = content['application/json']
        if (!json) {
          expect(rule, key).toEqual(Object.keys(content))
          continue
        }
        if (typeof rule !== 'function') throw new Error(key)
        expect(rule({}), key).toBe(false)
        if (json.example) {
          expect(rule(json.example), key).toBe(true)
          examples++
        }
      }
    }
  }
  expect(examples).toBeGreaterThan(0)
  expect(Object.keys(successResponses).sort()).toEqual(keys.sort())
})
