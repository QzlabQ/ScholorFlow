import { expect, it } from 'vitest'
import { publicMarker } from '../tests/real/public-marker'

it('公开样本的 UUID 前八位即使全是数字也不会被识别为联系方式', () => {
  expect(publicMarker('01234567-0000-4000-8000-000000000001')).toBe('ghijklmn')
  expect(publicMarker('89abcdef-0000-4000-8000-000000000002')).toBe('opabcdef')
})
