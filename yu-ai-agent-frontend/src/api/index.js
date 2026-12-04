import axios from 'axios'

// 根据环境变量设置 API 基础 URL
// 优先使用 VITE_API_BASE_URL（见 .env.production），用于前后端不同源的云端部署；
// 未配置时：生产环境用相对 /api（同源部署），开发环境指向本地后端。
const API_BASE_URL = import.meta.env.VITE_API_BASE_URL
  || (process.env.NODE_ENV === 'production'
    ? '/api'
    : 'http://localhost:8123/api')

// 创建axios实例
const request = axios.create({
  baseURL: API_BASE_URL,
  timeout: 60000
})

// 封装SSE连接
export const connectSSE = (url, params, onMessage, onError) => {
  // 构建带参数的URL
  const queryString = Object.keys(params)
    .map(key => `${encodeURIComponent(key)}=${encodeURIComponent(params[key])}`)
    .join('&')
  
  const fullUrl = `${API_BASE_URL}${url}?${queryString}`
  
  // 创建EventSource
  const eventSource = new EventSource(fullUrl)
  
  eventSource.onmessage = event => {
    let data = event.data
    
    // 检查是否是特殊标记
    if (data === '[DONE]') {
      if (onMessage) onMessage('[DONE]')
    } else {
      // 处理普通消息
      if (onMessage) onMessage(data)
    }
  }
  
  eventSource.onerror = error => {
    if (onError) onError(error)
    eventSource.close()
  }
  
  // 返回eventSource实例，以便后续可以关闭连接
  return eventSource
}

// AI恋爱大师聊天（普通对话，不检索知识库）
export const chatWithLoveApp = (message, chatId) => {
  return connectSSE('/ai/love_app/chat/sse', { message, chatId })
}

// AI恋爱大师聊天（知识库问答，走 RAG，会调用百炼 embedding 并检索 CloudBase 向量库）
export const chatWithLoveAppRag = (message, chatId) => {
  return connectSSE('/ai/love_app/chat/sse/rag', { message, chatId })
}

// AI超级智能体聊天
export const chatWithManus = (message) => {
  return connectSSE('/ai/manus/chat', { message })
}

// AI论文助手聊天（SSE 流式，module 由后端作为系统提示词注入，不污染会话历史）
export const chatWithPaperApp = (message, chatId, module) => {
  return connectSSE('/ai/paper_app/chat/sse', { message, chatId, module: module || 'general' })
}

// 写作模块枚举（只读）
export const getPaperModules = () => {
  return request.get('/ai/paper_app/library/modules')
}

// 云端文献库概览（只读：篇数 / 向量数 / 模块分布）
export const getPaperLibraryStats = () => {
  return request.get('/ai/paper_app/library/stats')
}

// 结构化写作草稿：按模块检索库内文献 → 生成段落 → 服务端逐条核验引用并生成导出文本
export const generateWritingDraft = (payload) => {
  return request.post('/ai/paper_app/writing/draft', payload, { timeout: 180000 })
}

// 修辞功能枚举（写法层第三级）
export const getWritingMoves = () => {
  return request.get('/ai/paper_app/library/moves')
}

// 表达写法启发：不调 LLM，返回文献原文里的真实句式 + DOI + PDF 页码
export const generateWritingPatterns = (payload) => {
  return request.post('/ai/paper_app/writing/patterns', payload, { timeout: 60000 })
}

// Zotero Web API v3 增量同步状态（只读，不含凭证）
export const getZoteroSyncStatus = () => {
  return request.get('/ai/paper_app/library/zotero/status')
}

export default {
  chatWithLoveApp,
  chatWithLoveAppRag,
  chatWithManus,
  chatWithPaperApp,
  getPaperModules,
  getPaperLibraryStats,
  generateWritingDraft,
  getWritingMoves,
  generateWritingPatterns,
  getZoteroSyncStatus
}