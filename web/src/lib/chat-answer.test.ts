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
            '[文件链接](file:///local.txt) [其他协议](custom:example)',
            '[脚本链接](javascript:alert) [HTML 链接](data:text/html,example)',
            '![SVG 图片](data:image/svg+xml;base64,AAAA)',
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

test('renders standard Markdown and common GFM formatting in chat answers', async () => {
    const server = await createServer({optimizeDeps: {noDiscovery: true}, server: {middlewareMode: true, ws: false}})
    try {
        const answer = (await server.ssrLoadModule('/src/components/ChatAnswer.vue')).default
        const content = [
            '## 标题', '',
            '> *引用*和~~删除线~~', '',
            '3. 有序项', '   - 嵌套项', '',
            '- [x] 已完成', '- [ ] 待完成', '',
            '---', '',
            '```text', '  **代码原样保留**', '```', '',
            '| 项目 | 结果 |', '| --- | ---: |', '| 甲 | 通过 |', '',
            '[资料][ref]、<https://example.com/a>、https://example.com/b、[本地](/reports)、[跳转](#section)', '',
            '![示例](https://example.com/image.png "示例图")', '',
            '[ref]: https://example.com/reference'
        ].join('\n')
        const html = await renderToString(createSSRApp({render: () => h(answer, {content})}))
        assert.match(html, /<h2>标题<\/h2>/)
        assert.match(html, /<blockquote>\s*<p><em>引用<\/em>和<s>删除线<\/s>/)
        assert.match(html, /<ol start="3">\s*<li>有序项\s*<ul>\s*<li>嵌套项<\/li>/)
        assert.match(html, /<input\b(?=[^>]*type="checkbox")(?=[^>]*disabled)(?=[^>]*checked)[^>]*>/)
        assert.match(html, /<input\b(?=[^>]*type="checkbox")(?=[^>]*disabled)(?![^>]*\bchecked(?:[\s=>]))[^>]*>/)
        assert.match(html, /<hr>/)
        assert.match(html, /<pre><code class="language-text">  \*\*代码原样保留\*\*/)
        assert.match(html, /<table>[\s\S]*?<th>项目<\/th>[\s\S]*?<td style="text-align:right">通过<\/td>/)
        for (const path of ['reference', 'a', 'b']) {
            assert.match(html, new RegExp(`<a href="https://example\\.com/${path}" target="_blank" rel="noopener noreferrer">`))
        }
        assert.match(html, /<a href="\/reports">本地<\/a>/)
        assert.match(html, /<a href="#section">跳转<\/a>/)
        assert.match(html, /<img src="https:\/\/example\.com\/image\.png" alt="示例" title="示例图" loading="lazy" referrerpolicy="no-referrer">/)
    } finally {
        await server.close()
    }
})

test('only a reply explicitly marked as using no knowledge base carries the notice', async () => {
    const server = await createServer({optimizeDeps: {noDiscovery: true}, server: {middlewareMode: true, ws: false}})
    try {
        const answer = (await server.ssrLoadModule('/src/components/ChatAnswer.vue')).default
        for (const ragUsed of [false, true, undefined]) {
            const html = await renderToString(createSSRApp({render: () => h(answer, {content: '回复', ragUsed})}))
            assert.equal(html.includes('本轮未使用知识库'), ragUsed === false)
        }
    } finally {
        await server.close()
    }
})
