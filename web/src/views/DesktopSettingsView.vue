<script lang="ts">
// 保留凭据的重启提示，直到桌面工作台重新加载。
const credentialRestartPending = ref(false)
const manualSelections = ref(new Map<string, ManualModelSelection>())
const reboundSelections = ref(new Map<string, ManualModelSelection>())
</script>

<script setup lang="ts">
import {computed, onMounted, onUnmounted, ref, watch} from 'vue'
import {RouterLink} from 'vue-router'
import {http} from '../api/http'
import {desktopBridge, type CredentialStatus, type NativeModelDownload, type NativeModelStatus} from '../lib/desktop-bridge'
import {normalizeModelOrigin, selectDesktopModels, type DesktopModel, type DesktopModelSelection, type ManualModelSelection} from '../lib/desktop-model-setup'

interface Connection {
  modelOrigin: string
  embeddingModel: string
  embeddingDimension: number
}
interface Settings extends Connection {
  model: string
  temperature: number | null
  topP: number | null
  maxTokens: number | null
  outputDirectory: string
}
type SettingsDraft = Omit<Settings, 'temperature' | 'topP' | 'maxTokens'> & {
  temperature: Settings['temperature'] | ''
  topP: Settings['topP'] | ''
  maxTokens: Settings['maxTokens'] | ''
}
interface State {
  settings: Settings
  activeConnection: Connection
  generationSettings: Settings
  configured?: boolean
  restartRequired: boolean
  activeTasks: boolean
  embeddingLocked: boolean
}

const bridge = desktopBridge()!
const state = ref<State>()
const draft = ref<SettingsDraft>()
const detected = ref<{origin: string; models: DesktopModel[]}>()
const detecting = ref(false)
const detectionError = ref('')
const removedSelection = ref(false)
const setupReady = ref(false)
let detectionRequest: AbortController | undefined
let committedModelOrigin: string | undefined
let mounted = false
const busy = ref(false)
const status = ref('')
const error = ref('')
const credentialStatus = ref<CredentialStatus>()
const nativeStatus = ref<NativeModelStatus>()
const nativeDownload = ref<NativeModelDownload>()
const downloading = ref(false)
const keys = ref({firecrawl: '', amapGeo: '', amapWeather: ''})
const credentials = [
  {key: 'firecrawl', label: 'Firecrawl'},
  {key: 'amapGeo', label: '高德地理编码'},
  {key: 'amapWeather', label: '高德天气'}
] as const

const lockedEmbeddingId = computed(() => state.value?.embeddingLocked ? state.value.activeConnection.embeddingModel : undefined)
const modelAddress = computed(() => state.value?.embeddingLocked ? state.value.activeConnection.modelOrigin : draft.value?.modelOrigin ?? '')
const modelOrigin = computed(() => normalizeModelOrigin(modelAddress.value))
const hasSavedSettings = computed(() => state.value?.configured ?? Boolean(state.value?.settings.model))
const models = computed(() => detected.value?.origin === modelOrigin.value ? detected.value?.models ?? [] : [])
const generationModels = computed(() => models.value.filter(model => model.type === 'llm'))
const embeddingModels = computed(() => models.value.filter(model => model.type === 'embedding'))
const savedSelection = computed<Partial<DesktopModelSelection>>(() => {
  const settings = state.value?.settings
  return settings && hasSavedSettings.value && normalizeModelOrigin(settings.modelOrigin) === modelOrigin.value
    ? {generationModelId: settings.model, embeddingModelId: settings.embeddingModel}
    : {}
})
const selection = computed(() => selectDesktopModels(models.value, savedSelection.value,
  manualSelections.value.get(modelOrigin.value ?? ''), lockedEmbeddingId.value))
const selectedGeneration = computed(() => generationModels.value.find(model => model.id === selection.value.generationModelId))
const selectedEmbedding = computed(() => embeddingModels.value.find(model => model.id === selection.value.embeddingModelId))
const embeddingCatalogEntry = computed(() => selectedEmbedding.value ??
  embeddingModels.value.find(model => model.key === lockedEmbeddingId.value))
const awaitingReselection = computed(() => reboundSelections.value.get(modelOrigin.value ?? '') ?? {})
const missingSavedSelection = computed(() => {
  const {generationModelId, embeddingModelId} = savedSelection.value
  const missing = (candidates: DesktopModel[], id?: string) => Boolean(id &&
    !candidates.some(model => model.id === id || model.key === id))
  return detected.value && (missing(generationModels.value, generationModelId) ||
    (!lockedEmbeddingId.value && missing(embeddingModels.value, embeddingModelId)))
})
const pendingSelectionChanged = computed(() => {
  if (!state.value?.restartRequired) return false
  const saved = state.value.settings
  const matches = (model: DesktopModel | undefined, id: string) => model?.id === id || model?.key === id
  return normalizeModelOrigin(saved.modelOrigin) !== modelOrigin.value ||
    !matches(selectedGeneration.value, saved.model) ||
    (!lockedEmbeddingId.value && !matches(selectedEmbedding.value, saved.embeddingModel))
})
const canConfigure = computed(() => Boolean(modelOrigin.value && detected.value && !detecting.value && !busy.value &&
  selectedGeneration.value && embeddingCatalogEntry.value &&
  !awaitingReselection.value.generationModelId && !awaitingReselection.value.embeddingModelId &&
  (!state.value?.restartRequired || pendingSelectionChanged.value)))

watch(modelOrigin, () => {
  detectionRequest?.abort()
  detectionRequest = undefined
  detecting.value = false
  detectionError.value = ''
  detected.value = undefined
  removedSelection.value = false
  setupReady.value = false
}, {flush: 'sync'})

function applyState(value: State) {
  state.value = value
  draft.value = {...value.settings}
}

async function perform(operation: () => Promise<void>) {
  if (busy.value) return
  error.value = ''
  status.value = ''
  busy.value = true
  try {
    await operation()
  } catch (reason) {
    error.value = reason instanceof Error ? reason.message : String(reason)
  } finally {
    busy.value = false
  }
}

const load = () => perform(async () => {
  const {data} = await http.get<State>('/desktop/settings')
  applyState(data)
  void refreshModels()
  credentialStatus.value = await bridge.credentialStatus()
  if (bridge.native) nativeStatus.value = await bridge.nativeModelStatus()
})

const loadCredentials = () => perform(async () => {
  credentialStatus.value = await bridge.credentialStatus()
})

async function refreshModels(fresh = false) {
  if (!mounted) return
  const origin = modelOrigin.value
  committedModelOrigin = origin
  if (!origin) {
    detectionError.value = '请输入有效的本机 LM Studio 地址，例如 http://127.0.0.1:1234。'
    return
  }
  if (detectionRequest && !fresh) return
  detectionRequest?.abort()

  const request = new AbortController()
  detectionRequest = request
  detecting.value = true
  detectionError.value = ''
  try {
    const {data} = await http.post<{models: DesktopModel[]}>('/desktop/settings/models', {modelOrigin: origin}, {signal: request.signal})
    if (detectionRequest !== request || modelOrigin.value !== origin) return

    const manual = manualSelections.value.get(origin)
    const rebound = {...reboundSelections.value.get(origin)}
    const previous = {generationModelId: selectedGeneration.value, embeddingModelId: embeddingCatalogEntry.value}
    for (const [field, type] of [['generationModelId', 'llm'], ['embeddingModelId', 'embedding']] as const) {
      const prior = manual?.[field] ?? previous[field]
      const candidates = data.models.filter(model => model.type === type)
      const sameId = candidates.find(model => model.id === prior?.id)
      if (prior && sameId && sameId.key !== prior.key) rebound[field] ??= {id: prior.id, key: prior.key}
      else if (prior && !sameId) removedSelection.value = true
      if (manual?.[field] && sameId?.key !== manual[field]?.key) delete manual[field]
      const pending = rebound[field]
      if (field === 'embeddingModelId' && lockedEmbeddingId.value && pending &&
          candidates.some(model => model.id === pending.id && model.key === pending.key)) delete rebound[field]
    }
    reboundSelections.value.set(origin, rebound)
    detected.value = {origin, models: data.models}
  } catch (reason) {
    if (detectionRequest !== request || modelOrigin.value !== origin) return
    detected.value = undefined
    detectionError.value = reason instanceof Error ? reason.message : String(reason)
  } finally {
    if (detectionRequest === request) {
      detectionRequest = undefined
      detecting.value = false
    }
  }
}

function selectModel(field: keyof DesktopModelSelection, event: Event) {
  const origin = modelOrigin.value
  const id = (event.target as HTMLSelectElement).value
  const candidates = field === 'generationModelId' ? generationModels.value : embeddingModels.value
  const model = candidates.find(candidate => candidate.id === id)
  if (!origin || !model) return
  selectCatalogModel(origin, field, model)
}

function selectCatalogModel(origin: string, field: keyof DesktopModelSelection, model: DesktopModel) {
  manualSelections.value.set(origin, {...manualSelections.value.get(origin), [field]: {id: model.id, key: model.key}})
  const rebound = reboundSelections.value.get(origin)
  if (rebound) delete rebound[field]
  removedSelection.value = false
  setupReady.value = false
}

function modelOptionLabel(model: DesktopModel) {
  const title = model.name === model.id ? model.name : `${model.name}（${model.id}）`
  return `${model.loaded ? '已加载' : '未加载'} · ${title}`
}

const configureModels = () => {
  const generationModelKey = selectedGeneration.value?.key
  const embeddingModelKey = embeddingCatalogEntry.value?.key
  if (!canConfigure.value || !modelOrigin.value || !generationModelKey || !embeddingModelKey) return
  const origin = modelOrigin.value
  const requestedSelection = selection.value
  const firstSetup = !hasSavedSettings.value
  return perform(() => saveModelSelection(origin, requestedSelection, generationModelKey, embeddingModelKey, firstSetup))
}

async function saveModelSelection(origin: string, requestedSelection: DesktopModelSelection,
                                  generationModelKey: string, embeddingModelKey: string, firstSetup: boolean) {
    const {data} = await http.post<State>('/desktop/settings/configure-models', {
      modelOrigin: origin, ...requestedSelection, generationModelKey, embeddingModelKey
    })
    state.value = data
    if (draft.value) {
      const {model, modelOrigin, embeddingModel, embeddingDimension} = data.settings
      Object.assign(draft.value, {model, modelOrigin, embeddingModel, embeddingDimension})
    }
    manualSelections.value.delete(origin)
    reboundSelections.value.delete(origin)
    removedSelection.value = false
    detected.value = undefined
    if (!data.restartRequired && !credentialRestartPending.value) {
      setupReady.value = firstSetup
      status.value = '已验证并保存模型设置。'
      void refreshModels()
      return
    }

    status.value = data.activeTasks ? '模型设置已保存。当前有任务在运行，请在任务完成后重启 Roch。' : '模型设置已保存，正在重启 Roch…'
    if (data.activeTasks) {
      void refreshModels()
      return
    }
    try {
      await bridge.restart()
    } catch (reason) {
      status.value = '模型设置已保存。请使用重启按钮重试。'
      void refreshModels()
      throw reason
    }
}

const recommendedKinds = computed<DesktopModel['type'][]>(() => {
  const kinds: DesktopModel['type'][] = []
  if (!generationModels.value.length) kinds.push('llm')
  if (!lockedEmbeddingId.value && !embeddingModels.value.length) kinds.push('embedding')
  return kinds
})

const recommendedBytes = computed(() => recommendedKinds.value.reduce((sum, kind) => sum +
  (kind === 'llm' ? nativeStatus.value?.generationBytes ?? 0 : nativeStatus.value?.embeddingBytes ?? 0), 0))

function formatBytes(bytes: number) {
  return bytes >= 1024 ** 3 ? `${(bytes / 1024 ** 3).toFixed(2)} GB` : `${(bytes / 1024 ** 2).toFixed(1)} MB`
}

const prepareNative = () => perform(async () => {
  const address = await bridge.prepareNativeModels()
  nativeStatus.value = await bridge.nativeModelStatus()
  if (!address || !draft.value) return
  if (lockedEmbeddingId.value && address !== modelOrigin.value) {
    status.value = '知识库已绑定原模型服务地址。请在该地址恢复服务。'
    return
  }
  draft.value.modelOrigin = address
  credentialRestartPending.value = true
  await refreshModels()
})

async function downloadRecommended() {
  const origin = modelOrigin.value
  const kinds = [...recommendedKinds.value]
  if (!origin || !kinds.length || busy.value || downloading.value) return
  downloading.value = true
  error.value = ''
  status.value = ''
  try {
    await bridge.downloadNativeModels(origin, kinds)
    await observeDownload(origin)
  } catch (reason) {
    error.value = reason instanceof Error ? reason.message : String(reason)
  } finally {
    downloading.value = false
  }
}

async function observeDownload(origin: string) {
    while (mounted) {
      nativeDownload.value = await bridge.nativeModelDownloadStatus()
      const download = nativeDownload.value
      if (download.status === 'failed') throw new Error(download.error || '下载未完成。请重试。')
      if (download.status === 'canceled') { status.value = '模型下载已取消。'; return }
      if (download.status === 'completed') {
        if (modelOrigin.value !== origin) return
        await refreshModels(true)
        if (modelOrigin.value !== origin) return
        for (const model of download.models) {
          const present = models.value.find(candidate => candidate.key === model.key && candidate.type === model.type)
          if (present) selectCatalogModel(origin, model.type === 'llm' ? 'generationModelId' : 'embeddingModelId', present)
        }
        if (canConfigure.value) await configureModels()
        else status.value = '推荐模型已下载。确认现有选择后可点击一键配置。'
        return
      }
      await new Promise(resolve => setTimeout(resolve, 600))
    }
}

async function resumeDownload() {
  if (!bridge.native || !mounted || downloading.value) return
  try {
    const active = await bridge.nativeModelDownloadStatus()
    if (active.status !== 'downloading' || !active.origin || !mounted || downloading.value) return
    downloading.value = true
    nativeDownload.value = active
    await observeDownload(active.origin)
  } catch (reason) {
    error.value = reason instanceof Error ? reason.message : String(reason)
  } finally {
    downloading.value = false
  }
}

async function cancelDownload() {
  try { await bridge.cancelNativeModelDownload() }
  catch (reason) { error.value = reason instanceof Error ? reason.message : String(reason) }
}

const testModel = (type: DesktopModel['type']) => perform(async () => {
  const settings = draft.value!
  const {data} = await http.post<{message: string; dimension: number | null}>('/desktop/settings/test-model', {
    modelOrigin: settings.modelOrigin,
    model: type === 'llm' ? settings.model : settings.embeddingModel,
    type
  })
  if (data.dimension != null && !state.value?.embeddingLocked) settings.embeddingDimension = data.dimension
  status.value = data.dimension == null ? data.message : data.message + ' 向量维度 ' + data.dimension + '。'
})

const chooseDirectory = () => perform(async () => {
  const directory = await bridge.chooseDirectory()
  if (directory && draft.value) draft.value.outputDirectory = directory
})

function optionalNumber(value: number | null | '') {
  return value === '' ? null : value
}

const save = () => perform(async () => {
  const settings = draft.value!
  const {data} = await http.put<State>('/desktop/settings', {
    ...settings, temperature: optionalNumber(settings.temperature),
    topP: optionalNumber(settings.topP), maxTokens: optionalNumber(settings.maxTokens)
  })
  applyState(data)
  status.value = data.restartRequired ? '已保存。重启后应用新的嵌入连接。' : '设置已保存。'
})

const updateCredential = (key: keyof CredentialStatus, value: string) => perform(async () => {
  await bridge.saveCredentials({[key]: value})
  keys.value[key] = ''
  credentialRestartPending.value = true
  if (credentialStatus.value) credentialStatus.value[key] = value !== ''
  status.value = '密钥设置已保存。重启后生效。'
})

function detectOnFocus() {
  if (draft.value && !busy.value && modelOrigin.value && modelOrigin.value === committedModelOrigin) void refreshModels()
}
onMounted(() => {
  mounted = true
  window.addEventListener('focus', detectOnFocus)
  void load().then(resumeDownload)
})
onUnmounted(() => {
  mounted = false
  window.removeEventListener('focus', detectOnFocus)
  detectionRequest?.abort()
  detectionRequest = undefined
})
</script>

<template>
  <div class="flow narrow-panel">
    <p v-if="error" role="alert" class="notice error">{{ error }}</p>
    <p v-if="status" role="status" class="notice">{{ status }}</p>
    <div v-if="state?.restartRequired || credentialRestartPending" class="notice restart-notice">
      <span>有设置将在重启后生效。</span>
      <button class="button primary" type="button" :disabled="busy || (state?.restartRequired && missingSavedSelection)" @click="perform(() => bridge.restart())">重启 Roch</button>
    </div>
    <div v-if="!draft"><button class="button" :disabled="busy" @click="load">{{ busy ? '正在读取…' : '重新读取设置' }}</button></div>
    <template v-else>
      <fieldset class="panel panel-pad flow" :disabled="busy">
        <legend>{{ bridge.native ? '本地模型配置' : 'LM Studio 模型配置' }}</legend>
        <div class="setup-guide">
          <p v-if="bridge.native">选择已有的生成与嵌入模型。需要安装或连接本机服务时，打开「准备模型服务」。</p>
          <p v-else>在 LM Studio 中下载一个生成模型和一个嵌入模型，在 Developer 页面启动本地服务器，然后回到 Roch 检测。</p>
          <p>推荐使用 <b>google/gemma-4-e4b</b> 和 <b>text-embedding-bge-m3</b>，也可以选择已有模型。</p>
        </div>
        <div class="actions">
          <button v-if="bridge.native" class="button" type="button" :disabled="downloading" @click="prepareNative">准备模型服务</button>
          <button v-else class="button" type="button" @click="perform(() => bridge.openLmStudioDownload())">打开 LM Studio 下载页</button>
          <button class="button" type="button" :disabled="detecting" @click="refreshModels()">重新检测</button>
          <button v-if="bridge.native && nativeStatus?.hasCli && detected && recommendedKinds.length" class="button" type="button"
                  :disabled="downloading || detecting || Boolean(lockedEmbeddingId && !embeddingCatalogEntry)" @click="downloadRecommended">下载并配置（约 {{ formatBytes(recommendedBytes) }}）</button>
          <button v-if="downloading" class="button" type="button" @click="cancelDownload">取消下载</button>
        </div>
        <div v-if="downloading && nativeDownload?.status === 'downloading'" role="status" class="flow">
          <span>{{ nativeDownload.component }} · {{ formatBytes(nativeDownload.bytes) }}</span>
          <progress v-if="nativeDownload.total" :value="nativeDownload.bytes" :max="nativeDownload.total" aria-label="模型下载进度"/>
          <progress v-else aria-label="模型下载进度"/>
        </div>
        <p v-if="detecting" role="status">正在检测本机 LM Studio 的模型…</p>
        <p v-else-if="detectionError" role="alert" class="notice error">{{ detectionError }}</p>
        <p v-else-if="detected" role="status">
          {{ models.length ? `检测到 ${generationModels.length} 个生成模型和 ${embeddingModels.length} 个嵌入模型。` : bridge.native ? '还没有检测到模型。可以下载推荐模型。' : '还没有检测到模型，请先在 LM Studio 下载。' }}
        </p>
        <p v-if="!detecting && (removedSelection || missingSavedSelection)" class="notice" role="status">先前的模型已不在当前列表。请检查候选模型后再配置。</p>
        <p v-if="!detecting && (awaitingReselection.generationModelId || (!lockedEmbeddingId && awaitingReselection.embeddingModelId))"
           class="notice" role="status">LM Studio 中同一实例 ID 对应的模型已改变，请重新选择。</p>
        <p v-if="lockedEmbeddingId" :class="{notice: detected && (!embeddingCatalogEntry || awaitingReselection.embeddingModelId)}">
          {{ detected && (!embeddingCatalogEntry || awaitingReselection.embeddingModelId) ? '请在 LM Studio 恢复原来的嵌入模型实例。' : '知识库已有索引，嵌入模型和地址已锁定。' }}
        </p>
        <div class="row">
          <label class="field">生成模型
            <select :value="awaitingReselection.generationModelId ? '' : selection.generationModelId" :disabled="detecting || !generationModels.length" @change="selectModel('generationModelId', $event)">
              <option v-if="awaitingReselection.generationModelId || !generationModels.length" value="">{{ generationModels.length ? '请选择生成模型' : '暂无可选生成模型' }}</option>
              <option v-for="model in generationModels" :key="model.id" :value="model.id">{{ modelOptionLabel(model) }}</option>
            </select>
          </label>
          <label v-if="lockedEmbeddingId" class="field">嵌入模型
            <input :value="selectedEmbedding ? modelOptionLabel(selectedEmbedding) : lockedEmbeddingId" readonly>
          </label>
          <label v-else class="field">嵌入模型
            <select :value="awaitingReselection.embeddingModelId ? '' : selection.embeddingModelId" :disabled="detecting || !embeddingModels.length" @change="selectModel('embeddingModelId', $event)">
              <option v-if="awaitingReselection.embeddingModelId || !embeddingModels.length" value="">{{ embeddingModels.length ? '请选择嵌入模型' : '暂无可选嵌入模型' }}</option>
              <option v-for="model in embeddingModels" :key="model.id" :value="model.id">{{ modelOptionLabel(model) }}</option>
            </select>
          </label>
        </div>
        <div class="actions">
          <button class="button primary" type="button" :disabled="!canConfigure" @click="configureModels">{{ canConfigure && pendingSelectionChanged ? '重新配置模型' : '一键配置' }}</button>
          <RouterLink v-if="setupReady" class="button" to="/dashboard">前往仪表盘</RouterLink>
        </div>
      </fieldset>
      <details class="panel panel-pad advanced-settings">
        <summary>高级设置</summary>
        <form class="flow" @submit.prevent="save">
          <fieldset class="panel panel-pad flow" :disabled="busy">
            <legend>模型连接</legend>
            <p>当前连接 {{ state?.activeConnection.modelOrigin }} · {{ state?.activeConnection.embeddingModel }} · {{ state?.activeConnection.embeddingDimension }} 维</p>
            <p v-if="state?.embeddingLocked">知识库已有索引，嵌入连接已锁定。</p>
            <div class="row">
              <label class="field">LM Studio 地址 <input v-model.trim="draft.modelOrigin" :readonly="state?.embeddingLocked" required @change="refreshModels()" @keydown.enter.prevent="refreshModels()"></label>
            </div>
            <div class="row">
              <label class="field">嵌入模型
                <input v-model.trim="draft.embeddingModel" :readonly="state?.embeddingLocked" list="embedding-models" required>
                <datalist id="embedding-models">
                  <option v-for="model in embeddingModels" :key="model.id" :value="model.id" :label="modelOptionLabel(model)"/>
                </datalist>
              </label>
              <label class="field">向量维度 <input :value="draft.embeddingDimension" readonly></label>
              <button class="button" type="button" @click="testModel('embedding')">测试嵌入</button>
            </div>
          </fieldset>
          <fieldset class="panel panel-pad flow" :disabled="busy">
            <legend>生成与问答</legend>
            <p>当前生成模型 {{ state?.generationSettings.model || '未配置' }}。参数留空时使用 LM Studio 默认值。</p>
            <div class="row">
              <label class="field">生成模型
                <input v-model.trim="draft.model" list="generate-models" required>
                <datalist id="generate-models">
                  <option v-for="model in generationModels" :key="model.id" :value="model.id" :label="modelOptionLabel(model)"/>
                </datalist>
              </label>
              <button class="button" type="button" @click="testModel('llm')">测试结构化生成</button>
            </div>
            <div class="row">
              <label class="field">温度 <input v-model.number="draft.temperature" type="number" min="0" max="2" step="any" placeholder="服务默认"></label>
              <label class="field">Top P <input v-model.number="draft.topP" type="number" min="0" max="1" step="any" placeholder="服务默认"></label>
              <label class="field">最大输出 token 数 <input v-model.number="draft.maxTokens" type="number" min="1" max="131072" placeholder="服务默认"></label>
            </div>
          </fieldset>
          <fieldset class="panel panel-pad flow" :disabled="busy">
            <legend>报告输出</legend>
            <div class="row">
              <label class="field">输出目录 <input :value="draft.outputDirectory" readonly></label>
              <button class="button" type="button" @click="chooseDirectory">选择目录</button>
            </div>
          </fieldset>
          <div><button class="button primary" :disabled="busy">保存设置</button></div>
        </form>
      </details>
    </template>
    <fieldset v-if="credentialStatus" class="panel panel-pad flow" :disabled="busy">
      <legend>外部服务密钥</legend>
      <div v-for="{key, label} in credentials" :key="key" class="row">
        <label class="field">{{ label }} · {{ credentialStatus[key] ? '已配置' : '未配置' }}
          <input v-model.trim="keys[key]" type="password" autocomplete="off" spellcheck="false" placeholder="输入新密钥">
        </label>
        <div class="actions">
          <button class="button" type="button" :disabled="!keys[key]" @click="updateCredential(key, keys[key])">保存密钥</button>
          <button class="button" type="button" :disabled="!credentialStatus[key]" @click="updateCredential(key, '')">清除</button>
        </div>
      </div>
    </fieldset>
    <div v-else-if="draft && !busy"><button class="button" type="button" @click="loadCredentials">重新读取密钥状态</button></div>
  </div>
</template>

<style scoped>
fieldset { margin: 0 }
legend { padding-inline: var(--space-2); font-size: var(--font-heading); font-weight: 650 }
label.field { color: var(--secondary); font-size: var(--font-small); font-weight: 550; flex: 1 1 170px }
.field input[readonly] { background: var(--inset) }
.row { display: flex; align-items: end; flex-wrap: wrap; gap: var(--space-3) }
fieldset p { margin: 0; color: var(--secondary); font-size: var(--font-small) }
.notice { margin: 0 }
.setup-guide { display: grid; gap: var(--space-1) }
.advanced-settings summary { font-weight: 650 }
.advanced-settings form { margin-block-start: var(--space-4) }
.restart-notice {
  display: flex; align-items: center; flex-wrap: wrap; justify-content: space-between; gap: var(--space-2);
  background: var(--warning-surface); color: var(--warning);
}
</style>
