<template>
  <div class="paper-container">
    <div class="header">
      <div class="back-button" @click="goBack">返回</div>
      <h1 class="title">AI 论文助手</h1>
      <div class="chat-id">会话ID: {{ chatId }}</div>
    </div>

    <div class="toolbar">
      <div class="toolbar-row">
        <label class="field-label" for="module-select">写作模块</label>
        <select id="module-select" v-model="selectedModule" class="module-select">
          <option v-for="(desc, code) in modules" :key="code" :value="code">
            {{ desc }}
          </option>
        </select>
        <span class="module-hint">检索文献时会优先限定该模块</span>
      </div>

      <div class="stats-bar">
        <span class="stats-item">云端文献库：<b>{{ stats.papers }}</b> 篇</span>
        <span class="stats-item">摘要向量：<b>{{ stats.vectors }}</b> 条</span>
        <span class="stats-item" title="PDF 全文页级索引，支持页码级引用">
          PDF 全文：<b>{{ stats.fullText?.pages ?? 0 }}</b> 页 /
          <b>{{ stats.fullText?.chunks ?? 0 }}</b> 块
          <span v-if="stats.fullText?.papers">（{{ stats.fullText.papers }} 篇）</span>
        </span>
        <span v-if="movesTagged !== null" class="stats-item" title="已打修辞功能标签的页块 / 全部页块">
          写法标签：<b>{{ movesTagged }}</b> / {{ stats.fullText?.chunks ?? 0 }} 块
        </span>
        <span v-if="zoteroStatus.configured" class="stats-item" title="Zotero Web API v3 增量同步状态">
          Zotero 增量：<b>{{ zoteroStatus.enabled ? '已启用' : '已停用' }}</b>
          · 版本 {{ zoteroStatus.libraryVersion ?? 0 }}
          <span v-if="!zoteroStatus.checkpointPersisted">（内存检查点）</span>
        </span>
        <span v-if="stats.error" class="stats-error">{{ stats.error }}</span>
        <button class="refresh-btn" @click="loadStats">刷新</button>
      </div>

      <div v-if="moduleDistribution.length" class="distribution">
        <span v-for="item in moduleDistribution" :key="item.code" class="dist-chip">
          {{ moduleLabel(item.code) }} {{ item.count }}
        </span>
      </div>

      <div class="rag-hint">
        三级检索：① 标题/摘要/关键词筛相关文献 → ② 按模块在 PDF 页块里找带物理页码的原文证据
        → ③ 按修辞功能（指出空白、陈述贡献、对比基线…）取真实原文句式启发表达。
        引用页码由服务端依据检索结果写入，模型不自行编写；公开候选不会自动入库。
      </div>
    </div>

    <div class="draft-panel">
      <div class="draft-head">
        <span class="draft-title">结构化写作草稿</span>
        <span class="draft-sub">摘要找论文 → PDF 页级找证据 → 生成段落 → 服务端反查 DOI 并注入页码</span>
      </div>
      <div class="draft-form">
        <input v-model="draftTopic" class="topic-input" type="text"
               placeholder="写作主题，例如：蛋白质语言模型的参数高效微调"
               @keyup.enter="generateDraft" />
        <input v-model="draftInstructions" class="instructions-input" type="text"
               placeholder="补充要求（可选）" @keyup.enter="generateDraft" />
        <button class="generate-btn" :disabled="draftLoading" @click="generateDraft">
          {{ draftLoading ? '生成中…' : '生成草稿' }}
        </button>
      </div>
      <div v-if="copyTip" class="copy-tip">{{ copyTip }}</div>
      <div v-if="draftError" class="draft-error">{{ draftError }}</div>

      <div v-if="draft" class="draft-result">
        <div class="draft-note">{{ draft.note }}</div>
        <div v-for="(p, i) in draft.paragraphs" :key="i" class="draft-paragraph">
          <div class="para-title">{{ p.section }}</div>
          <div class="para-text">{{ p.text }}</div>
          <div v-if="p.doiRefs && p.doiRefs.length" class="para-refs">
            引用：
            <span v-for="doi in p.doiRefs" :key="doi" class="ref-chip">{{ citationIndex(doi) }}</span>
          </div>
        </div>

        <div v-if="draft.citations && draft.citations.length" class="citation-list">
          <div class="citation-head">已核验引用（{{ draft.citations.length }}）</div>
          <div v-for="c in draft.citations" :key="c.doi" class="citation-item">
            <span class="cite-index">[{{ c.index }}]</span>
            {{ c.title }}
            <span v-if="c.year">（{{ c.year }}）</span>
            <span v-if="c.pages && c.pages.length" class="page-chip">
              PDF p. {{ c.pages.join(', ') }}
            </span>
            <a :href="'https://doi.org/' + c.doi" target="_blank" rel="noopener">{{ c.doi }}</a>
          </div>
        </div>

        <div v-if="draft.evidence && draft.evidence.length" class="evidence-list">
          <div class="evidence-head">
            页级原文证据（{{ draft.evidenceCount || draft.evidence.length }}）
            <span class="evidence-hint">页码为 PDF 物理页，片段来自云端全文索引</span>
          </div>
          <div v-for="(e, i) in draft.evidence" :key="e.doi + '-' + e.page + '-' + e.chunkIndex + '-' + i"
               class="evidence-item">
            <span class="evidence-page">p.{{ e.page }}</span>
            <div class="evidence-body">
              <div class="evidence-title">{{ e.title || e.doi }}</div>
              <div class="evidence-snippet">{{ e.snippet }}</div>
              <div v-if="e.similarity" class="evidence-score">相似度 {{ e.similarity.toFixed(3) }}</div>
            </div>
          </div>
        </div>

        <div v-if="draft.rejectedDois && draft.rejectedDois.length" class="rejected-list">
          已剔除库内不存在的 DOI：{{ draft.rejectedDois.join('、') }}
        </div>

        <div class="export-row">
          <div class="export-block">
            <div class="export-head">
              <span>BibTeX</span>
              <button class="copy-btn" @click="copyText(draft.bibtex, 'BibTeX')">复制</button>
            </div>
            <textarea class="export-text" readonly :value="draft.bibtex" rows="6"></textarea>
          </div>
          <div class="export-block">
            <div class="export-head">
              <span>Markdown 参考文献</span>
              <button class="copy-btn" @click="copyText(draft.markdown, 'Markdown')">复制</button>
            </div>
            <textarea class="export-text" readonly :value="draft.markdown" rows="6"></textarea>
          </div>
        </div>
      </div>
    </div>

    <div class="pattern-panel">
      <div class="pattern-head">
        <span class="pattern-title">表达写法启发</span>
        <span class="pattern-sub">
          文献级 → 页块级 → 修辞功能级；句式逐字摘自库内 PDF 原文，不是模型生成的范文
        </span>
      </div>
      <div class="pattern-form">
        <select v-model="selectedMove" class="move-select" aria-label="修辞功能">
          <option v-for="(item, code) in moves" :key="code" :value="code">
            {{ item.label }}
          </option>
        </select>
        <input v-model="patternTopic" class="topic-input" type="text"
               placeholder="写作主题，留空则复用草稿主题；例如：parameter-efficient fine-tuning"
               @keyup.enter="generatePatterns" />
        <button class="generate-btn" :disabled="patternLoading" @click="generatePatterns">
          {{ patternLoading ? '检索中…' : '找句式' }}
        </button>
      </div>
      <div v-if="patternError" class="draft-error">{{ patternError }}</div>

      <div v-if="patternResult" class="pattern-result">
        <div class="draft-note">{{ patternResult.note }}</div>
        <div v-for="card in patternResult.cards" :key="card.move" class="pattern-card">
          <div class="pattern-card-head">
            <span class="pattern-tag">{{ card.label }}</span>
            <span class="pattern-count">{{ card.examples.length }} 句 / {{ card.paperCount }} 篇</span>
          </div>
          <div class="pattern-hint">{{ card.hint }}</div>
          <div v-for="(ex, i) in card.examples"
               :key="ex.doi + '-' + ex.page + '-' + i" class="pattern-example">
            <div class="pattern-sentence">“{{ ex.sentence }}”</div>
            <div class="pattern-source">
              <span>{{ ex.title || ex.doi }}</span>
              <span class="page-chip">PDF p. {{ ex.page }}</span>
              <a :href="'https://doi.org/' + ex.doi" target="_blank" rel="noopener">{{ ex.doi }}</a>
              <button class="copy-btn" @click="copyText(ex.sentence, '原句')">复制</button>
            </div>
          </div>
        </div>
      </div>
    </div>

    <div v-if="citationAudit" class="audit-bar" :class="{ 'audit-warn': citationAudit.rejectedCount > 0 }">
      <b>引用核验</b>
      库内已核实 {{ citationAudit.verifiedCount }} 条
      <span v-if="citationAudit.rejectedCount"> · 未核实 {{ citationAudit.rejectedCount }} 条</span>
      <span v-if="!citationAudit.available"> · 文献库暂不可用，校验未完成</span>
      <span v-if="indexedCitationCount" class="audit-detail">
        · {{ indexedCitationCount }} 条引用已建立 PDF 全文索引
      </span>
      <span v-if="citationAudit.citations && citationAudit.citations.length" class="audit-detail">
        {{ citationAudit.citations.map(c => c.title).slice(0, 3).join(' / ') }}
      </span>
    </div>

    <div class="content-wrapper">
      <div class="chat-area">
        <ChatRoom
          :messages="messages"
          :connection-status="connectionStatus"
          ai-type="super"
          @send-message="sendMessage"
        />
      </div>
    </div>

  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { useHead } from '@vueuse/head'
import ChatRoom from '../components/ChatRoom.vue'
import {
  chatWithPaperApp, getPaperModules, getPaperLibraryStats, generateWritingDraft,
  getWritingMoves, generateWritingPatterns, getZoteroSyncStatus
} from '../api'

useHead({
  title: 'AI 论文写作助手 - 云端',
  meta: [
    {
      name: 'description',
      content: '三级检索：文献级筛选、PDF 页级证据、修辞功能级写法启发；生成带引用核验的草稿与 BibTeX'
    }
  ]
})

const router = useRouter()
const messages = ref([])
const chatId = ref('')
const connectionStatus = ref('disconnected')
const selectedModule = ref('general')
const modules = ref({ general: '通用，任意模块检索均可命中' })
const stats = ref({ papers: '…', vectors: '…', modules: {}, fullText: { pages: 0, chunks: 0, papers: 0 } })
const draftTopic = ref('')
const draftInstructions = ref('')
const draft = ref(null)
const draftLoading = ref(false)
const draftError = ref('')
const copyTip = ref('')
const citationAudit = ref(null)
const moves = ref({ general: { label: '不限定修辞功能', hint: '' } })
const selectedMove = ref('general')
const movesTagged = ref(null)
const patternTopic = ref('')
const patternResult = ref(null)
const patternLoading = ref(false)
const patternError = ref('')
const zoteroStatus = ref({ enabled: false, configured: false })
const AUDIT_PREFIX = '[[CITATION_AUDIT]]'
const AUDIT_SUFFIX = '[[/CITATION_AUDIT]]'
let eventSource = null

const moduleDistribution = computed(() => {
  const dist = stats.value.modules || {}
  return Object.entries(dist)
    .filter(([code]) => code !== 'general')
    .map(([code, count]) => ({ code, count }))
    .sort((a, b) => b.count - a.count)
})

const moduleLabel = (code) => {
  const desc = modules.value[code]
  return desc ? desc.split(' / ')[0] : code
}

const indexedCitationCount = computed(() => {
  const list = citationAudit.value?.citations || []
  return list.filter(c => (c.pageCount || 0) > 0 || (c.pages || []).length > 0).length
})

const generateChatId = () => {
  // 会话 ID 只保留安全字符，后端 PgChatMemoryRepository 会做同样的规范化
  return 'paper_' + Math.random().toString(36).substring(2, 10)
}

const addMessage = (content, isUser) => {
  messages.value.push({ content, isUser, time: Date.now() })
}

const loadModules = async () => {
  try {
    const res = await getPaperModules()
    if (res.data && res.data.modules) {
      modules.value = res.data.modules
    }
  } catch (e) {
    console.warn('写作模块加载失败，使用默认列表', e)
  }
}

const loadStats = async () => {
  try {
    const res = await getPaperLibraryStats()
    stats.value = res.data || {
      papers: 0, vectors: 0, modules: {},
      fullText: { pages: 0, chunks: 0, papers: 0 }, error: '统计暂不可用'
    }
  } catch (e) {
    stats.value = {
      papers: 0, vectors: 0, modules: {},
      fullText: { pages: 0, chunks: 0, papers: 0 }, error: '文献库状态暂不可用'
    }
  }
  movesTagged.value = stats.value.fullText?.movesTagged ?? null
}

const loadMoves = async () => {
  try {
    const res = await getWritingMoves()
    if (res.data && res.data.moves) {
      moves.value = res.data.moves
    }
  } catch (e) {
    console.warn('修辞功能加载失败，使用默认列表', e)
  }
}

const loadZoteroStatus = async () => {
  try {
    const res = await getZoteroSyncStatus()
    zoteroStatus.value = res.data || { enabled: false, configured: false }
  } catch (e) {
    zoteroStatus.value = { enabled: false, configured: false, error: '同步状态暂不可用' }
  }
}

const generatePatterns = async () => {
  const topic = patternTopic.value.trim() || draftTopic.value.trim()
  if (!topic) {
    patternError.value = '请先填写写作主题（也可用上方草稿主题）'
    return
  }
  patternLoading.value = true
  patternError.value = ''
  patternResult.value = null
  try {
    const res = await generateWritingPatterns({
      module: selectedModule.value,
      move: selectedMove.value,
      topic,
      topK: 8
    })
    patternResult.value = res.data
    if (res.data.status !== 'OK') {
      patternError.value = res.data.note || '本次没有可核验的原文句式'
    }
  } catch (e) {
    patternError.value = '写法检索失败：' + (e.response?.data?.error || e.message || '网络异常')
  } finally {
    patternLoading.value = false
  }
}

const sendMessage = (message) => {
  addMessage(message, true)

  if (eventSource) {
    eventSource.close()
  }

  const aiMessageIndex = messages.value.length
  addMessage('', false)
  connectionStatus.value = 'connecting'

  eventSource = chatWithPaperApp(message, chatId.value, selectedModule.value)

  eventSource.onmessage = (event) => {
    const data = event.data
    // 最后一个 SSE 事件是服务端追加的引用核验结果，不进正文
    if (data && data.startsWith(AUDIT_PREFIX)) {
      try {
        const end = data.indexOf(AUDIT_SUFFIX)
        const json = end > 0
          ? data.slice(AUDIT_PREFIX.length, end)
          : data.slice(AUDIT_PREFIX.length)
        citationAudit.value = JSON.parse(json)
      } catch (e) {
        console.warn('引用核验块解析失败', e)
      }
      connectionStatus.value = 'disconnected'
      eventSource.close()
      return
    }
    if (data && data !== '[DONE]' && aiMessageIndex < messages.value.length) {
      messages.value[aiMessageIndex].content += data
    }
    if (data === '[DONE]') {
      connectionStatus.value = 'disconnected'
      eventSource.close()
    }
  }

  eventSource.onerror = (error) => {
    console.error('SSE Error:', error)
    connectionStatus.value = 'error'
    eventSource.close()
    if (aiMessageIndex < messages.value.length && !messages.value[aiMessageIndex].content) {
      messages.value[aiMessageIndex].content = '连接中断，请稍后重试。'
    }
  }
}

const generateDraft = async () => {
  const topic = draftTopic.value.trim()
  if (!topic) {
    draftError.value = '请先填写写作主题'
    return
  }
  draftLoading.value = true
  draftError.value = ''
  draft.value = null
  try {
    const res = await generateWritingDraft({
      module: selectedModule.value,
      topic,
      instructions: draftInstructions.value.trim()
    })
    draft.value = res.data
    if (res.data.status === 'NO_SOURCE' || res.data.status === 'EMPTY_TOPIC') {
      draftError.value = res.data.note
    }
  } catch (e) {
    draftError.value = '生成失败：' + (e.response?.data?.error || e.message || '网络异常')
  } finally {
    draftLoading.value = false
  }
}

const citationIndex = (doi) => {
  const hit = draft.value?.citations?.find(c => c.doi === doi)
  return hit ? `[${hit.index}]` : doi
}

const copyText = async (text, label) => {
  try {
    await navigator.clipboard.writeText(text || '')
    copyTip.value = label + ' 已复制到剪贴板'
  } catch (e) {
    copyTip.value = '复制失败，请在文本框中手动选择'
  }
  setTimeout(() => { copyTip.value = '' }, 2500)
}

const goBack = () => {
  router.push('/')
}

onMounted(() => {
  chatId.value = generateChatId()
  loadModules()
  loadMoves()
  loadStats()
  loadZoteroStatus()
  addMessage(
    '欢迎使用 AI 论文助手。选择写作模块后提问，我会按「找文献 → 找 PDF 页级证据 → 找表达写法」' +
    '三级检索我的云端文献库；需要补充新文献时才去公开学术库找候选。' +
    '问「这句话怎么写」时可以直接说，我会给出带 DOI 与 PDF 页码的原文句式。',
    false
  )
})

onBeforeUnmount(() => {
  if (eventSource) {
    eventSource.close()
  }
})
</script>

<style scoped>
.paper-container {
  display: flex;
  flex-direction: column;
  min-height: 100vh;
  background-color: #f7fafc;
}

.header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 16px 24px;
  background-color: #2b6cb0;
  color: white;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.1);
  position: sticky;
  top: 0;
  z-index: 10;
}

.back-button {
  font-size: 16px;
  cursor: pointer;
  transition: opacity 0.2s;
}

.back-button:hover {
  opacity: 0.8;
}

.back-button:before {
  content: '←';
  margin-right: 8px;
}

.title {
  font-size: 20px;
  font-weight: bold;
  margin: 0;
}

.chat-id {
  font-size: 14px;
  opacity: 0.8;
}

.toolbar {
  background: #fff;
  border-bottom: 1px solid #e2e8f0;
  padding: 12px 24px;
}

.toolbar-row {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.field-label {
  font-size: 14px;
  font-weight: 600;
  color: #2d3748;
}

.module-select {
  padding: 6px 12px;
  border: 1px solid #cbd5e0;
  border-radius: 6px;
  background: #fff;
  font-size: 14px;
  color: #2d3748;
  min-width: 220px;
}

.module-hint {
  font-size: 12px;
  color: #718096;
}

.stats-bar {
  display: flex;
  align-items: center;
  gap: 20px;
  margin-top: 10px;
  font-size: 13px;
  color: #4a5568;
}

.stats-item b {
  color: #2b6cb0;
}

.stats-error {
  color: #c53030;
}

.refresh-btn {
  margin-left: auto;
  padding: 4px 12px;
  border: 1px solid #cbd5e0;
  border-radius: 6px;
  background: #fff;
  color: #4a5568;
  cursor: pointer;
  font-size: 12px;
}

.refresh-btn:hover {
  background: #edf2f7;
}

.distribution {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}

.dist-chip {
  padding: 3px 10px;
  background: #ebf8ff;
  color: #2c5282;
  border-radius: 12px;
  font-size: 12px;
}

.rag-hint {
  margin-top: 10px;
  font-size: 12px;
  color: #718096;
  line-height: 1.6;
}

.content-wrapper {
  display: flex;
  flex-direction: column;
  flex: 1;
}

.chat-area {
  flex: 1;
  padding: 16px;
  overflow: hidden;
  position: relative;
  min-height: calc(100vh - 56px - 230px);
  margin-bottom: 16px;
}

@media (max-width: 768px) {
  .header {
    padding: 12px 16px;
  }

  .title {
    font-size: 18px;
  }

  .chat-id {
    font-size: 12px;
  }

  .toolbar {
    padding: 10px 16px;
  }

  .chat-area {
    padding: 12px;
    min-height: calc(100vh - 48px - 230px);
  }
}

@media (max-width: 480px) {
  .chat-id {
    display: none;
  }

  .module-select {
    min-width: 100%;
  }
}

.draft-panel {
  background: #fff;
  border-bottom: 1px solid #e2e8f0;
  padding: 14px 24px;
}

.draft-head {
  display: flex;
  align-items: baseline;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.draft-title {
  font-size: 15px;
  font-weight: 600;
  color: #2d3748;
}

.draft-sub {
  font-size: 12px;
  color: #718096;
}

.draft-form {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.topic-input,
.instructions-input {
  padding: 8px 12px;
  border: 1px solid #cbd5e0;
  border-radius: 6px;
  font-size: 14px;
  color: #2d3748;
  background: #fff;
}

.topic-input {
  flex: 2 1 280px;
}

.instructions-input {
  flex: 1 1 180px;
}

.generate-btn {
  padding: 8px 20px;
  border: none;
  border-radius: 6px;
  background: #2b6cb0;
  color: #fff;
  font-size: 14px;
  cursor: pointer;
  white-space: nowrap;
}

.generate-btn:hover:not(:disabled) {
  background: #2c5282;
}

.generate-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.copy-tip {
  margin-top: 8px;
  font-size: 12px;
  color: #2f855a;
}

.draft-error {
  margin-top: 8px;
  font-size: 13px;
  color: #c53030;
}

.draft-result {
  margin-top: 14px;
  padding: 14px;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
  background: #f7fafc;
}

.draft-note {
  font-size: 12px;
  color: #4a5568;
  line-height: 1.6;
  margin-bottom: 12px;
}

.draft-paragraph {
  background: #fff;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  padding: 12px;
  margin-bottom: 10px;
}

.para-title {
  font-size: 14px;
  font-weight: 600;
  color: #2b6cb0;
  margin-bottom: 6px;
}

.para-text {
  font-size: 14px;
  line-height: 1.8;
  color: #2d3748;
  white-space: pre-wrap;
}

.para-refs {
  margin-top: 8px;
  font-size: 12px;
  color: #718096;
}

.ref-chip,
.cite-index {
  color: #2c5282;
  font-weight: 600;
}

.ref-chip {
  display: inline-block;
  margin-right: 6px;
  padding: 2px 8px;
  border-radius: 10px;
  background: #ebf8ff;
}

.citation-list {
  margin-top: 12px;
}

.citation-head {
  font-size: 13px;
  font-weight: 600;
  color: #2d3748;
  margin-bottom: 6px;
}

.citation-item {
  font-size: 13px;
  color: #4a5568;
  line-height: 1.8;
}

.citation-item a {
  color: #2b6cb0;
  margin-left: 6px;
  text-decoration: none;
}

.citation-item a:hover {
  text-decoration: underline;
}

.page-chip {
  display: inline-block;
  margin-left: 8px;
  padding: 1px 8px;
  border-radius: 10px;
  background: #f0fff4;
  color: #276749;
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
}

.evidence-list {
  margin-top: 14px;
  padding-top: 10px;
  border-top: 1px dashed #e2e8f0;
}

.evidence-head {
  font-size: 13px;
  font-weight: 600;
  color: #2d3748;
  margin-bottom: 8px;
}

.evidence-hint {
  margin-left: 8px;
  font-size: 11px;
  font-weight: 400;
  color: #a0aec0;
}

.evidence-item {
  display: flex;
  gap: 10px;
  padding: 9px 11px;
  margin-bottom: 8px;
  border-radius: 8px;
  background: #f7fafc;
}

.evidence-page {
  flex: 0 0 auto;
  align-self: flex-start;
  padding: 2px 8px;
  border-radius: 10px;
  background: #ebf8ff;
  color: #2c5282;
  font-size: 12px;
  font-weight: 700;
  white-space: nowrap;
}

.evidence-body {
  flex: 1 1 auto;
  min-width: 0;
}

.evidence-title {
  font-size: 12px;
  font-weight: 600;
  color: #2d3748;
}

.evidence-snippet {
  margin-top: 3px;
  max-height: 96px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
  font-size: 12px;
  line-height: 1.6;
  color: #4a5568;
}

.evidence-score {
  margin-top: 3px;
  font-size: 11px;
  color: #a0aec0;
}

.rejected-list {
  margin-top: 10px;
  font-size: 12px;
  color: #c53030;
  line-height: 1.6;
}

.export-row {
  display: flex;
  gap: 12px;
  margin-top: 14px;
  flex-wrap: wrap;
}

.export-block {
  flex: 1 1 260px;
}

.export-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  font-weight: 600;
  color: #2d3748;
  margin-bottom: 6px;
}

.copy-btn {
  padding: 2px 10px;
  border: 1px solid #cbd5e0;
  border-radius: 4px;
  background: #fff;
  color: #4a5568;
  font-size: 12px;
  cursor: pointer;
}

.copy-btn:hover {
  background: #edf2f7;
}

.export-text {
  width: 100%;
  box-sizing: border-box;
  padding: 8px;
  border: 1px solid #cbd5e0;
  border-radius: 6px;
  font-family: monospace;
  font-size: 12px;
  line-height: 1.5;
  background: #fff;
  color: #2d3748;
  resize: vertical;
}

.audit-bar {
  padding: 8px 24px;
  background: #f0fff4;
  border-bottom: 1px solid #c6f6d5;
  font-size: 12px;
  color: #276749;
}

.audit-bar.audit-warn {
  background: #fffaf0;
  border-bottom-color: #feebc8;
  color: #975a16;
}

.audit-detail {
  margin-left: 8px;
  opacity: 0.8;
}

/* ===== 表达写法启发（第三级检索） ===== */
.pattern-panel {
  background: #f7fafc;
  border-bottom: 1px solid #e2e8f0;
  padding: 14px 24px;
}

.pattern-head {
  display: flex;
  align-items: baseline;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.pattern-title {
  font-size: 15px;
  font-weight: 600;
  color: #2d3748;
}

.pattern-sub {
  font-size: 12px;
  color: #718096;
}

.pattern-form {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.move-select {
  flex: 0 1 200px;
  padding: 8px 10px;
  border: 1px solid #cbd5e0;
  border-radius: 6px;
  font-size: 13px;
  color: #2d3748;
  background: #fff;
}

.pattern-result {
  margin-top: 12px;
}

.pattern-card {
  margin-top: 10px;
  padding: 12px 14px;
  background: #fff;
  border: 1px solid #e2e8f0;
  border-radius: 8px;
}

.pattern-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.pattern-tag {
  font-size: 13px;
  font-weight: 600;
  color: #2b6cb0;
}

.pattern-count {
  font-size: 11px;
  color: #a0aec0;
}

.pattern-hint {
  margin: 6px 0 10px;
  font-size: 12px;
  color: #4a5568;
  line-height: 1.6;
  padding-left: 10px;
  border-left: 3px solid #bee3f8;
}

.pattern-example {
  padding: 8px 0;
  border-top: 1px dashed #edf2f7;
}

.pattern-sentence {
  font-size: 13px;
  line-height: 1.65;
  color: #2d3748;
  font-family: Georgia, "Times New Roman", serif;
}

.pattern-source {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 5px;
  font-size: 11px;
  color: #718096;
}

.pattern-source a {
  color: #2b6cb0;
  text-decoration: none;
}

@media (max-width: 768px) {
  .draft-panel,
  .pattern-panel {
    padding: 12px 16px;
  }

  .move-select {
    flex: 1 1 100%;
  }

  .audit-bar {
    padding: 8px 16px;
  }
}
</style>
