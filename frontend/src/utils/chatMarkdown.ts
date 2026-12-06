import DOMPurify from 'dompurify'
import MarkdownIt from 'markdown-it'
import { katex } from '@mdit/plugin-katex'

const markdown = new MarkdownIt({ html: false, linkify: false, breaks: true }).use(katex, {
  delimiters: 'all',
  output: 'mathml',
  trust: false,
  throwOnError: false,
  maxExpand: 200,
  maxSize: 20,
})

// 引用链接只允许普通网页。将图片转成文本，避免回答自动向外部地址发起请求。
markdown.validateLink = (url) => /^https?:\/\//i.test(url)
markdown.renderer.rules.image = (tokens, index) => markdown.utils.escapeHtml(tokens[index].content)
markdown.renderer.rules.link_open = (tokens, index, options, _env, renderer) => {
  tokens[index].attrSet('rel', 'noopener noreferrer')
  tokens[index].attrSet('target', '_blank')
  return renderer.renderToken(tokens, index, options)
}

export function renderChatMarkdown(content: string) {
  return DOMPurify.sanitize(markdown.render(content), {
    USE_PROFILES: { html: true, mathMl: true },
    ADD_ATTR: ['target'],
    FORBID_TAGS: ['style', 'img'],
    FORBID_ATTR: ['style', 'id', 'name'],
  })
}
