import { ChartNoAxesColumnIncreasing, Package, ReceiptText, MessageSquare, BookOpen } from '@lucide/vue'

export const navigation = [
  { name: 'dashboard', path: '/overview', label: '经营概览', icon: ChartNoAxesColumnIncreasing },
  { name: 'products', path: '/products', label: '商品管理', icon: Package,
    description: '在这里查看店铺商品、价格和在售状态。' },
  { name: 'orders', path: '/orders', label: '订单管理', icon: ReceiptText,
    description: '在这里筛选订单，查看商品明细和退款记录。' },
  { name: 'assistant', path: '/assistant', label: '经营助手', icon: MessageSquare,
    description: '在这里发起经营问答，回看会话和回复。' },
  { name: 'knowledge', path: '/knowledge', label: '知识库管理', icon: BookOpen,
    description: '在这里管理店铺文档和索引状态。' },
] as const
