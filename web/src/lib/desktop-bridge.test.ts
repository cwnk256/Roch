import assert from 'node:assert/strict'
import test from 'node:test'
import {createDesktopBridge, getDesktopWebView, type DesktopWebView} from './desktop-bridge.js'

class TestWebView extends EventTarget implements DesktopWebView {
    requests: Record<string, unknown>[] = []

    postMessage(message: Record<string, unknown>) {
        this.requests.push(message)
    }

    respond(index: number, result: Record<string, unknown>, additionalObjects?: unknown[]) {
        const event = new MessageEvent('message', {data: {id: this.requests[index].id, ...result}})
        this.dispatchEvent(Object.assign(event, {additionalObjects}))
    }
}

function desktopWindow(webview: object, markers: {rochDesktop?: boolean; framed?: boolean; url?: string} = {}) {
    const host = {
        chrome: {webview}, rochDesktop: markers.rochDesktop,
        location: new URL(markers.url ?? 'http://127.0.0.1:49200/settings'),
        top: null as object | null
    }
    host.top = markers.framed ? {} : host
    return host
}

test('requires the installed launcher marker and a complete top-level loopback WebView2 channel', () => {
    const webview = new TestWebView()
    assert.equal(getDesktopWebView(desktopWindow(webview)), undefined)
    assert.equal(getDesktopWebView(desktopWindow({}, {rochDesktop: true})), undefined)
    assert.equal(getDesktopWebView(desktopWindow({postMessage() {}}, {rochDesktop: true})), undefined)
    assert.equal(getDesktopWebView(desktopWindow(webview, {rochDesktop: true, framed: true})), undefined)
    assert.equal(getDesktopWebView(desktopWindow(webview, {rochDesktop: true, url: 'https://example.test/settings'})), undefined)
    assert.equal(getDesktopWebView(desktopWindow(webview, {rochDesktop: true})), webview)
})

test('matches concurrent native replies to the calling action', async () => {
    const webview = new TestWebView()
    const bridge = createDesktopBridge(webview)
    const directory = bridge.chooseDirectory()
    const statuses = bridge.credentialStatus()

    assert.equal(webview.requests[0].action, 'chooseDirectory')
    assert.equal(webview.requests[1].action, 'credentialStatus')
    assert.notEqual(webview.requests[0].id, webview.requests[1].id)

    const credentialStatus = {firecrawl: true, amapGeo: false, amapWeather: false}
    webview.respond(1, {ok: true, value: credentialStatus})
    webview.respond(0, {ok: true, value: null})
    assert.equal(await directory, null)
    assert.deepEqual(await statuses, credentialStatus)
})

test('propagates native restart failures', async () => {
    const webview = new TestWebView()
    const restart = createDesktopBridge(webview).restart()
    assert.equal(webview.requests[0].action, 'restart')
    webview.respond(0, {ok: false, error: '报告任务正在运行'})
    await assert.rejects(restart, {message: '报告任务正在运行'})
})

test('sends only the credentials selected for update', async () => {
    const webview = new TestWebView()
    const save = createDesktopBridge(webview).saveCredentials({firecrawl: '', amapGeo: 'test-key'})
    assert.deepEqual(webview.requests[0].credentials, {firecrawl: '', amapGeo: 'test-key'})
    webview.respond(0, {ok: true})
    await save
})

test('starts a native model download by local origin and type and receives progress separately', async () => {
    const webview = new TestWebView()
    const bridge = createDesktopBridge(webview, true)
    assert.equal(bridge.native, true)
    const start = bridge.downloadNativeModels('http://127.0.0.1:1234', ['embedding'])
    const {id, ...request} = webview.requests[0]
    assert.deepEqual(request, {action: 'downloadNativeModels', modelOrigin: 'http://127.0.0.1:1234', kinds: ['embedding']})
    assert.equal(typeof id, 'string')
    webview.respond(0, {ok: true})
    await start

    const progress = bridge.nativeModelDownloadStatus()
    const state = {origin: 'http://127.0.0.1:1234', status: 'downloading', component: 'BGE-M3', bytes: 12, total: 30, models: [], error: null}
    webview.respond(1, {ok: true, value: state})
    assert.deepEqual(await progress, state)
})

test('reads files from the native chooser and handles cancellation', async () => {
    const webview = new TestWebView()
    const bridge = createDesktopBridge(webview)
    const selection = bridge.chooseImportFiles()
    assert.equal(webview.requests[0].action, 'chooseImportFiles')
    const file = new File(['drag import regression'], '测试.TXT')
    webview.respond(0, {ok: true}, [{getFile: async () => file}])
    assert.deepEqual(await selection, [file])

    const cancellation = bridge.chooseImportFiles()
    webview.respond(1, {ok: true})
    assert.deepEqual(await cancellation, [])
})
