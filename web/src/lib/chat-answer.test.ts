import assert from 'node:assert/strict'
import test from 'node:test'
import {createSSRApp, h} from 'vue'
import {renderToString} from 'vue/server-renderer'
import {createServer} from 'vite'

test('renders chat answer formatting while preserving literal symbols and escaping model markup', async () => {
    const server = await createServer({optimizeDeps: {noDiscovery: true}, server: {middlewareMode: true, ws: false}})
    try {
        const answer = (await server.ssrLoadModule('/src/components/ChatAnswer.vue')).default
        const content = [
            '根据资料，文档的**策划**是：',
            '',
            '*   **机构：** 示例机构',
            '*   **个人：** 示例人员',
            '',
            '2 * 3、*.pdf、`*`',
            '保留换行',
            '',
            '<img src=x onerror=alert(1)>',
            '',
            '![外部图片](https://example.com/image.png)',
            '[外部链接](https://example.com/)',
        ].join('\n')
        const html = await renderToString(createSSRApp({render: () => h(answer, {content})}))
        assert.match(html, /文档的<strong>策划<\/strong>是/)
        assert.match(html, /<ul>\s*<li><strong>机构：<\/strong> 示例机构<\/li>\s*<li><strong>个人：<\/strong> 示例人员<\/li>\s*<\/ul>/)
        assert.match(html, /2 \* 3、\*\.pdf、<code>\*<\/code><br>\s*保留换行/)
        assert.match(html, /&lt;img src=x onerror=alert\(1\)&gt;/)
        assert.doesNotMatch(html, /<(img|a)\b/)
    } finally {
        await server.close()
    }
})
