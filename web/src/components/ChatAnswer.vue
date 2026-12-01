<script lang="ts">
import MarkdownIt from 'markdown-it'

// 模型回复可能包含文档里的 HTML 或外部地址，气泡只渲染文本格式。
const markdown = new MarkdownIt({html: false, breaks: true})
  .disable(['autolink', 'image', 'link'])
</script>

<script lang="ts" setup>
import {computed} from 'vue'

const props = defineProps<{content: string}>()
const html = computed(() => markdown.render(props.content))
</script>

<template>
  <div class="chat-answer" v-html="html"/>
</template>

<style scoped>
.chat-answer { white-space: normal; overflow-x: auto }
.chat-answer :deep(> :first-child) { margin-block-start: 0 }
.chat-answer :deep(> :last-child) { margin-block-end: 0 }
.chat-answer :deep(ul), .chat-answer :deep(ol) { padding-inline-start: 1.5em }
.chat-answer :deep(pre) { white-space: pre-wrap }
</style>
