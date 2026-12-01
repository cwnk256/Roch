export interface DesktopWebView extends EventTarget {
    postMessage(message: Record<string, unknown>): void
}

interface DesktopWindow {
    rochDesktop?: unknown
    rochNative?: unknown
    chrome?: {webview?: unknown}
    location: Pick<Location, 'protocol' | 'hostname'>
    top: object | null
}

export interface CredentialStatus {
    firecrawl: boolean
    amapGeo: boolean
    amapWeather: boolean
}

export type CredentialUpdates = Partial<Record<keyof CredentialStatus, string>>

export interface NativeModelStatus {
    origin: string
    hasCli: boolean
    generationBytes: number
    embeddingBytes: number
}

export interface NativeModelDownload {
    origin: string | null
    status: 'idle' | 'downloading' | 'completed' | 'failed' | 'canceled'
    component: string
    bytes: number
    total: number | null
    models: {key: string; type: 'llm' | 'embedding'}[]
    error: string | null
}

export function getDesktopWebView(host: DesktopWindow): DesktopWebView | undefined {
    if (host.top !== host || host.rochDesktop !== true ||
        host.location.protocol !== 'http:' || host.location.hostname !== '127.0.0.1') return undefined

    const channel = host.chrome?.webview as Partial<DesktopWebView> | undefined
    if (typeof channel?.postMessage !== 'function' || typeof channel.addEventListener !== 'function' ||
        typeof channel.removeEventListener !== 'function') return undefined

    return channel as DesktopWebView
}

let nextRequestId = 0

export function createDesktopBridge(webview: DesktopWebView, native = false) {
    function request<T>(action: string, details: Record<string, unknown> = {}, timeoutMs = 180_000,
                        readValue: (event: MessageEvent) => T = event => event.data.value): Promise<T> {
        const id = String(++nextRequestId)
        return new Promise((resolve, reject) => {
            function finish() {
                clearTimeout(timeout)
                webview.removeEventListener('message', receive)
            }

            function receive(event: Event) {
                const reply = event as MessageEvent
                const message = reply.data
                if (message?.id !== id || typeof message.ok !== 'boolean') return
                finish()
                if (message.ok) resolve(readValue(reply))
                else reject(new Error(message.error || 'Windows 操作失败。'))
            }

            const timeout = setTimeout(() => {
                finish()
                reject(new Error('Windows 操作超时，请重试。'))
            }, timeoutMs)
            webview.addEventListener('message', receive)
            try {
                webview.postMessage({id, action, ...details})
            } catch (error) {
                finish()
                reject(error)
            }
        })
    }

    return {
        native,
        chooseDirectory: () => request<string | null>('chooseDirectory'),
        async chooseImportFiles() {
            const handles = await request<readonly FileSystemFileHandle[]>('chooseImportFiles', {}, 3_600_000,
                event => (event as MessageEvent & {additionalObjects?: FileSystemFileHandle[]}).additionalObjects ?? [])
            return Promise.all(handles.map(handle => handle.getFile()))
        },
        credentialStatus: () => request<CredentialStatus>('credentialStatus'),
        saveCredentials: (credentials: CredentialUpdates) => request<void>('saveCredentials', {credentials}),
        openLmStudioDownload: () => request<void>('openLmStudioDownload'),
        nativeModelStatus: () => request<NativeModelStatus>('nativeModelStatus'),
        prepareNativeModels: () => request<string | null>('prepareNativeModels', {}, 3_600_000),
        downloadNativeModels: (modelOrigin: string, kinds: string[]) => request<void>('downloadNativeModels', {modelOrigin, kinds}),
        nativeModelDownloadStatus: () => request<NativeModelDownload>('nativeModelDownloadStatus'),
        cancelNativeModelDownload: () => request<void>('cancelNativeModelDownload'),
        restart: () => request<void>('restart')
    }
}

export function desktopBridge() {
    if (typeof window === 'undefined') return undefined
    const webview = getDesktopWebView(window as Window & DesktopWindow)
    return webview ? createDesktopBridge(webview, (window as Window & DesktopWindow).rochNative === true) : undefined
}
