<script lang="ts" setup>
import {computed, onMounted, ref, watch} from 'vue'
import {CheckCircle2, FileUp, X} from 'lucide-vue-next'
import {api} from '../api'
import {desktopBridge} from '../lib/desktop-bridge'
import type {DocumentImportResult, PdfImportJob} from '../types'

interface SelectedFile {
  id: number
  file: File
  kind: string
  error: string
}

interface TrackedOcrImport {
  jobId: string
  name: string
}

interface OcrImport extends TrackedOcrImport {
  job: PdfImportJob | null
  statusError: string
  retryError: string
  retrying: boolean
}

const selectedFiles = ref<SelectedFile[]>([])
const completedImports = ref<{id: number; name: string; result: DocumentImportResult}[]>([])
const ocrImports = ref<OcrImport[]>([])
const loading = ref(false)
const filePickerOpen = ref(false)
const desktop = desktopBridge()
const selectionError = ref('')
const dragDepth = ref(0)
let nextFileId = 0
const storageKey = 'roch.pdfImportJobs'
const legacyStorageKey = 'roch.pdfImportJobId'
const uploadKinds = new Map([['txt', ''], ['docx', 'word'], ['pdf', 'pdf'], ['xlsx', 'excel'], ['xls', 'excel']])
const acceptedExtensions = Array.from(uploadKinds.keys(), extension => `.${extension}`).join(',')
const jobLabels: Record<PdfImportJob['status'], string> = {
  QUEUED: '等待 OCR 识别',
  RUNNING: '正在识别扫描页',
  INDEXING: '正在建立文档索引',
  SUCCEEDED: 'OCR 导入完成',
  FAILED: 'OCR 导入失败'
}
const singleFile = computed(() => selectedFiles.value.length === 1 ? selectedFiles.value[0] : null)
const hasPendingPdf = computed(() => selectedFiles.value.some(entry => entry.kind === 'pdf'))
const activeOcrImports = computed(() => ocrImports.value.filter(entry =>
    entry.job?.status !== 'SUCCEEDED' && entry.job?.status !== 'FAILED'))
const isDropActive = computed(() => dragDepth.value > 0 && !loading.value)

onMounted(() => {
  try {
    const tracked = readTrackedOcrImports()
    const legacyId = sessionStorage.getItem(legacyStorageKey)
    if (legacyId && !tracked.some(entry => entry.jobId === legacyId)) {
      tracked.push({jobId: legacyId, name: ''})
    }
    ocrImports.value = tracked.map(entry => ({
      ...entry, job: null, statusError: '', retryError: '', retrying: false
    }))
  } catch {
    // 浏览器禁用会话存储时，仍可在当前页面跟踪任务。
  }
})

function readTrackedOcrImports(): TrackedOcrImport[] {
  const stored = sessionStorage.getItem(storageKey)
  if (!stored) return []
  try {
    const entries: unknown = JSON.parse(stored)
    return Array.isArray(entries) ? entries.filter(entry =>
        typeof entry?.jobId === 'string' && entry.jobId && typeof entry.name === 'string') : []
  } catch {
    return []
  }
}

function rememberOcrImport(entry: TrackedOcrImport, status: PdfImportJob['status']) {
  try {
    const tracked = readTrackedOcrImports().filter(saved => saved.jobId !== entry.jobId)
    if (status !== 'SUCCEEDED') tracked.push({jobId: entry.jobId, name: entry.name})
    if (tracked.length) sessionStorage.setItem(storageKey, JSON.stringify(tracked))
    else sessionStorage.removeItem(storageKey)
    if (sessionStorage.getItem(legacyStorageKey) === entry.jobId) sessionStorage.removeItem(legacyStorageKey)
  } catch {
    // 任务已保存在服务端。
  }
}

watch(() => activeOcrImports.value.length > 0, (active, _, onCleanup) => {
  if (!active) return
  const controller = new AbortController()
  let timer: number
  onCleanup(() => {
    controller.abort()
    window.clearTimeout(timer)
  })
  const poll = async () => {
    await Promise.all(activeOcrImports.value.map(async entry => {
      try {
        const job = await api.pdfImport(entry.jobId, controller.signal)
        if (controller.signal.aborted) return
        entry.job = job
        entry.statusError = ''
        if (job.status === 'SUCCEEDED') rememberOcrImport(entry, job.status)
      } catch (problem) {
        if (!controller.signal.aborted) entry.statusError = String(problem)
      }
    }))
    if (!controller.signal.aborted && activeOcrImports.value.length) {
      timer = window.setTimeout(poll, 1800)
    }
  }
  void poll()
})

function addFiles(files: File[], droppedItems: DataTransferItem[] = []) {
  if (loading.value) return
  const unsupported: string[] = []
  for (const [index, file] of files.entries()) {
    const extension = file.name.match(/\.([^.]+)$/)?.[1].toLowerCase()
    const kind = extension ? uploadKinds.get(extension) : undefined
    if (kind === undefined || droppedItems[index]?.webkitGetAsEntry?.()?.isDirectory) {
      unsupported.push(file.name)
    } else {
      selectedFiles.value.push({id: ++nextFileId, file, kind, error: ''})
    }
  }
  selectionError.value = unsupported.length
      ? `已跳过不支持的文件或文件夹：${unsupported.join('、')}。请选择 TXT、DOCX、PDF、XLSX 或 XLS 文件。`
      : files.length ? '' : '请选择 TXT、DOCX、PDF、XLSX 或 XLS 文件。'
}

function removeFile(id: number) {
  selectedFiles.value = selectedFiles.value.filter(entry => entry.id !== id)
}

function choose(event: Event) {
  const input = event.currentTarget as HTMLInputElement
  const files = Array.from(input.files ?? [])
  input.value = ''
  if (files.length) addFiles(files)
}

async function chooseDesktopFiles() {
  if (!desktop || filePickerOpen.value || loading.value) return
  filePickerOpen.value = true
  try {
    const files = await desktop.chooseImportFiles()
    if (files.length) addFiles(files)
  } catch (problem) {
    selectionError.value = String(problem)
  } finally {
    filePickerOpen.value = false
  }
}

function enterDropArea(event: DragEvent) {
  if (!event.dataTransfer?.types.includes('Files')) return
  event.preventDefault()
  if (!loading.value) dragDepth.value++
}

function allowFileDrop(event: DragEvent) {
  const transfer = event.dataTransfer
  if (!transfer?.types.includes('Files')) return
  event.preventDefault()
  transfer.dropEffect = loading.value ? 'none' : 'copy'
}

function leaveDropArea() {
  dragDepth.value = Math.max(0, dragDepth.value - 1)
}

function dropFiles(event: DragEvent) {
  const transfer = event.dataTransfer
  dragDepth.value = 0
  if (!transfer?.types.includes('Files')) return
  event.preventDefault()
  addFiles(Array.from(transfer.files), Array.from(transfer.items).filter(item => item.kind === 'file'))
}

function trackOcrImport(name: string, job: PdfImportJob) {
  const existing = ocrImports.value.find(entry => entry.jobId === job.jobId)
  if (existing) {
    existing.job = job
    existing.name ||= name
    existing.statusError = ''
    rememberOcrImport(existing, job.status)
  } else {
    const tracked = {jobId: job.jobId, name}
    ocrImports.value.push({...tracked, job, statusError: '', retryError: '', retrying: false})
    rememberOcrImport(tracked, job.status)
  }
}

async function upload() {
  if (!selectedFiles.value.length || loading.value) return
  loading.value = true
  selectionError.value = ''
  try {
    for (const entry of selectedFiles.value.slice()) {
      entry.error = ''
      const {id, file, kind} = entry
      try {
        const submission = kind === 'pdf'
            ? await api.importPdf(file)
            : {kind: 'completed', result: await api.upload(file, kind)} as const
        if (submission.kind === 'ocr') {
          trackOcrImport(file.name, submission.job)
        } else {
          completedImports.value.push({id, name: file.name, result: submission.result})
        }
        removeFile(id)
      } catch (problem) {
        entry.error = String(problem)
      }
    }
  } finally {
    loading.value = false
  }
}

async function retry(entry: OcrImport) {
  if (entry.retrying || entry.job?.status !== 'FAILED') return
  entry.retrying = true
  entry.retryError = ''
  try {
    entry.job = await api.retryPdfImport(entry.jobId)
    rememberOcrImport(entry, entry.job.status)
  } catch (problem) {
    entry.retryError = String(problem)
  } finally {
    entry.retrying = false
  }
}
</script>
<template>
  <div class="page-intro narrow-panel import-intro"><p>将本地资料加入知识库，用于检索、问答和生成报告。</p></div>
  <div class="panel panel-pad narrow-panel flow import-panel">
    <div class="file-picker-area" :class="{'is-dragging': isDropActive}"
         @dragenter="enterDropArea" @dragover="allowFileDrop" @dragleave="leaveDropArea" @drop="dropFiles">
      <span class="file-picker-icon"><FileUp :size="25" aria-hidden="true"/></span>
      <strong>将文档拖到此处</strong>
      <span class="muted">{{ isDropActive ? '松开即可选择文件' : '支持 TXT、DOCX、PDF、XLSX、XLS' }}</span>
      <button v-if="desktop" type="button" class="button file-picker"
              :disabled="loading || filePickerOpen" @click="chooseDesktopFiles">
        选择文件
      </button>
      <label v-else class="button file-picker" :class="{disabled: loading}">
        <input :accept="acceptedExtensions" type="file" multiple :disabled="loading" @change="choose"/>
        选择文件
      </label>
    </div>
    <ul v-if="selectedFiles.length" class="selected-files" aria-label="待导入文件">
      <li v-for="entry in selectedFiles" :key="entry.id" class="selected-file">
        <div>
          <span>{{ entry.file.name }}</span>
          <p v-if="entry.error" class="file-error" role="alert">{{ entry.error }}</p>
        </div>
        <button type="button" class="icon-button" :aria-label="'移除 ' + entry.file.name"
                title="移除文件" :disabled="loading" @click="removeFile(entry.id)">
          <X :size="16" aria-hidden="true"/>
        </button>
      </li>
    </ul>
    <div class="form-grid">
      <div v-if="singleFile" class="field">
        <label for="import-file-kind">文件类型</label>
        <select id="import-file-kind" v-model="singleFile.kind" :disabled="loading">
          <option value="">TXT</option>
          <option value="word">Word / DOCX</option>
          <option value="pdf">PDF</option>
          <option value="excel">Excel</option>
        </select>
      </div>
      <div class="form-action">
        <button :disabled="!selectedFiles.length || loading" class="button primary" type="button" @click="upload">
          <FileUp :size="15" aria-hidden="true"/>
          {{ loading ? '导入中…' : '开始导入' }}
        </button>
      </div>
    </div>
    <p v-if="hasPendingPdf" class="import-hint">上传后自动检测并识别扫描页。</p>
    <div v-if="selectionError" class="notice error" role="alert">{{ selectionError }}</div>
    <div v-for="entry in ocrImports" :key="entry.jobId" class="notice"
         :class="{error: entry.job?.status === 'FAILED' || entry.statusError}">
      <div role="status">
        <strong v-if="entry.name" class="import-filename">{{ entry.name }}</strong>
        <template v-if="entry.job">
          <span>{{ jobLabels[entry.job.status] }}</span>
          <span v-if="entry.job.status === 'FAILED' && entry.job.failedPage" class="import-detail">失败页：第 {{ entry.job.failedPage }} 页</span>
          <span v-else-if="entry.job.totalPages > 0" class="import-detail">{{ entry.job.currentPage }} / {{ entry.job.totalPages }} 页</span>
          <p v-if="entry.job.message" class="import-detail">{{ entry.job.message }}</p>
          <p v-if="entry.job.result && !entry.job.result.duplicated" class="import-detail">已建立 {{ entry.job.result.chunkCount }} 个切片。</p>
        </template>
        <span v-else-if="!entry.statusError">正在查询 OCR 任务…</span>
        <p v-if="entry.statusError" class="import-detail">暂时无法更新 OCR 进度，将自动重试。{{ entry.statusError }}</p>
      </div>
      <p v-if="entry.retryError" class="import-detail" role="alert">{{ entry.retryError }}</p>
      <button v-if="entry.job?.status === 'FAILED'" type="button" class="button retry-button"
              :disabled="entry.retrying" @click="retry(entry)">
        {{ entry.retrying ? '正在重试…' : '重试 OCR 导入' }}
      </button>
    </div>
    <div v-for="entry in completedImports" :key="entry.id" class="notice" role="status">
      <strong class="import-filename">{{ entry.name }}</strong>
      <CheckCircle2 :size="15" class="import-result-icon" aria-hidden="true"/>
      {{ entry.result.message }}
      <span v-if="!entry.result.duplicated"> 已建立 {{ entry.result.chunkCount }} 个切片。</span>
    </div>
  </div>
</template>

<style scoped>
.import-intro, .import-panel { width: 100%; margin-inline: auto }
.import-panel .form-action { grid-column: 1 / -1; justify-content: center }
.file-picker-area { display: grid; justify-items: center; text-align: center; gap: var(--space-2); background: var(--inset); border: 1px dashed var(--control-line); padding: var(--space-5); border-radius: var(--radius-control) }
.file-picker-area.is-dragging { background: var(--selection); border-style: solid; border-color: var(--accent) }
.file-picker-area .muted { font-size: var(--font-small) }
.file-picker-icon { display: grid; place-items: center; width: 48px; height: 48px; border-radius: 14px; background: var(--selection); color: var(--accent) }
.file-picker { margin-top: var(--space-2); cursor: pointer }
.file-picker:focus-within { outline: 2px solid var(--accent); outline-offset: 2px }
.file-picker.disabled { cursor: not-allowed; opacity: .55 }
.file-picker input { display: block; position: absolute; width: 1px; height: 1px; clip-path: inset(50%); overflow: hidden }
.selected-files { display: grid; gap: var(--space-2); list-style: none; margin: 0; padding: 0 }
.selected-file { display: flex; align-items: center; justify-content: space-between; gap: var(--space-2); min-width: 0; padding: 4px var(--space-2) 4px var(--space-3); border: 1px solid var(--line); border-radius: var(--radius-control); overflow-wrap: anywhere }
.selected-file > div { min-width: 0 }
.file-error { color: var(--danger); font-size: var(--font-small); margin: 4px 0 0 }
.import-hint { color: var(--secondary); font-size: var(--font-small); margin: 0 }
.import-filename { display: block; margin-bottom: 4px }
.import-result-icon { vertical-align: -3px; color: var(--success) }
span.import-detail { margin-left: 8px }
p.import-detail { margin: 5px 0 0 }
.retry-button { margin-top: 10px }
</style>
