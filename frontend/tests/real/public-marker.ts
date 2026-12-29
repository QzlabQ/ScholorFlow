import { randomUUID } from 'node:crypto'

// 公开姓名、来源名和路径不能包含疑似电话的连续数字。
export function publicMarker(value: string = randomUUID()) {
  return value.slice(0, 8).replace(/[0-9]/g, (n) => String.fromCharCode(103 + Number(n)))
}
