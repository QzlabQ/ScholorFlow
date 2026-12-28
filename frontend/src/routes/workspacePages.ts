import type { Account } from '@/features/auth'

export const workspacePages = [
  {
    to: '/researcher',
    kind: 'researcher',
    title: '个人门户',
    description: '管理本人门户的公开资料和展示设置。',
    status: '门户已连接',
  },
  {
    to: '/researcher/works',
    kind: 'researcher',
    title: '成果展示',
    description: '检查已选成果的展示状态，并调整本人门户中的排列。',
    status: '展示设置已保存',
  },
  {
    to: '/researcher/claims',
    kind: 'researcher',
    title: '认领进度',
    description: '查看申请编号、当前状态和下一步办理提示。',
    status: '等待核验',
  },
  {
    to: '/researcher/account',
    kind: 'researcher',
    title: '账号安全',
    description: '维护个人资料并检查当前账号安全设置。',
    status: '账号正常',
  },
  {
    to: '/researcher/messages',
    kind: 'researcher',
    title: '个人消息',
    description: '查看本人的办理进度。',
    status: '站内消息',
  },
  {
    to: '/admin',
    kind: 'admin',
    title: '管理工作台',
    description: '汇总待办理任务和服务运行状态。',
    status: '服务正常',
  },
  {
    to: '/admin/sources',
    kind: 'admin',
    title: '来源与导入',
    description: '核对来源许可和配置，上传获准使用的文件。',
    status: '查看来源',
  },
  {
    to: '/admin/tasks',
    kind: 'admin',
    title: '采集任务',
    description: '查看任务队列、执行状态与最近一次进度。',
    status: '待运行',
  },
  {
    to: '/admin/matches',
    kind: 'admin',
    title: '候选核实与合并',
    description: '比对原件，确认署名或处理重复记录。',
    status: '待核实',
  },
  {
    to: '/admin/review',
    kind: 'admin',
    title: '成果审核',
    description: '核对成果当前版本和审核状态。',
    status: '待审核',
  },
  {
    to: '/admin/corrections',
    kind: 'admin',
    title: '纠错办理',
    description: '核对原始申请、证据及正式资料，办理纠错与申诉。',
    status: '待核实',
  },
  {
    to: '/admin/claims',
    kind: 'admin',
    title: '认领审核',
    description: '核对申请证据与版本，办理批准或驳回。',
    status: '待审核',
  },
  {
    to: '/admin/accounts',
    kind: 'admin',
    title: '账号管理',
    description: '按账号标识查看状态和角色信息。',
    status: '账号已核验',
  },
  {
    to: '/admin/notifications',
    kind: 'admin',
    title: '投递与操作记录',
    description: '核对通知投递与办理记录。',
    status: '投递历史',
  },
] as const

export type WorkspacePage = (typeof workspacePages)[number]

export function canVisit(page: WorkspacePage, { roles }: Account) {
  if (page.to === '/researcher/account' || page.to === '/researcher/messages') return true
  if (page.kind === 'researcher') return roles.includes('researcher')
  if (roles.includes('admin')) return true
  if (page.to === '/admin/tasks' || page.to === '/admin/sources') return roles.includes('collector')
  if (page.to === '/admin/review' || page.to === '/admin/claims' || page.to === '/admin/matches')
    return roles.includes('reviewer')
  return page.to === '/admin' && roles.some((role) => role !== 'researcher')
}
