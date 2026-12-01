<script lang="ts">
import MarkdownIt from 'markdown-it'
import {tasklist} from '@mdit/plugin-tasklist'

const markdown = new MarkdownIt({html: false, breaks: true, linkify: true}).use(tasklist)
const webUrl = /^(?:https?:)?\/\//i
const rasterDataUrl = /^data:image\/(?:gif|jpeg|png|webp);base64,/i
const hasScheme = /^[a-z][a-z\d+.-]*:/i
const validateLink = markdown.validateLink

markdown.validateLink = url => validateLink(url) &&
  (!hasScheme.test(url) || webUrl.test(url) || /^mailto:/i.test(url) || rasterDataUrl.test(url))

markdown.renderer.rules.link_open = (tokens, index, options, _env, renderer) => {
  const link = tokens[index]
  const href = String(link.attrGet('href') ?? '')
  if (rasterDataUrl.test(href)) return '<a>'
  if (webUrl.test(href) || /^mailto:/i.test(href) || href.startsWith('/api/')) {
    link.attrSet('target', '_blank')
    link.attrSet('rel', 'noopener noreferrer')
  }
  return renderer.renderToken(tokens, index, options)
}

const renderImage = markdown.renderer.rules.image!
markdown.renderer.rules.image = (tokens, index, options, env, renderer) => {
  const image = tokens[index]
  const src = String(image.attrGet('src') ?? '')
  const alt = markdown.utils.escapeHtml(renderer.renderInlineAsText(image.children ?? [], options, env) || '查看图片')
  if (!src || /^mailto:/i.test(src)) return alt

  // 桌面 WebView 不加载外部资源，远程图片由用户点击后打开。
  if (env?.desktop && webUrl.test(src)) {
    const enclosingLink = tokens.slice(0, index).reverse().find(token => token.tag === 'a')
    if (enclosingLink?.type === 'link_open') return alt
    return `<a href="${markdown.utils.escapeHtml(src)}" target="_blank" rel="noopener noreferrer">${alt}</a>`
  }

  image.attrSet('loading', 'lazy')
  image.attrSet('referrerpolicy', 'no-referrer')
  return renderImage(tokens, index, options, env, renderer)
}
</script>

<script lang="ts" setup>
import {computed} from 'vue'
import {desktopBridge} from '../lib/desktop-bridge'

const props = withDefaults(defineProps<{content: string; ragUsed?: boolean}>(), {ragUsed: undefined})
const desktop = Boolean(desktopBridge())
const html = computed(() => markdown.render(props.content, {desktop}))
</script>

<template>
  <p v-if="ragUsed === false" class="retrieval-notice">本轮未使用知识库</p>
  <div class="chat-answer" v-html="html"/>
</template>

<style scoped>
.retrieval-notice { color: var(--warning); font-size: var(--font-small); margin: 0 0 var(--space-2) }
.chat-answer { white-space: normal; overflow-x: auto }
.chat-answer :deep(> :first-child) { margin-block-start: 0 }
.chat-answer :deep(> :last-child) { margin-block-end: 0 }
.chat-answer :deep(ul), .chat-answer :deep(ol) { padding-inline-start: 1.5em }
.chat-answer :deep(.task-list-item) { list-style: none }
.chat-answer :deep(blockquote) {
  margin-inline: 0;
  padding-inline-start: var(--space-3);
  border-inline-start: 3px solid var(--control-line);
  color: var(--secondary);
}
.chat-answer :deep(pre) {
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-small);
  background: var(--surface);
  overflow-x: auto;
  overflow-wrap: normal;
  white-space: pre;
}
.chat-answer :deep(table) { border-collapse: collapse }
.chat-answer :deep(th), .chat-answer :deep(td) {
  border: 1px solid var(--control-line);
  padding: var(--space-1) var(--space-2);
}
.chat-answer :deep(img) { max-width: 100%; height: auto; vertical-align: middle }
</style>
