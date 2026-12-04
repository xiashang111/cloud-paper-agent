// CloudBase 静态托管没有配置 errorDocument（404 回退），
// 用 createWebHistory 时直接访问 /love-master 这类子路径会 404。
// 构建后把 index.html 复制到每个路由目录下，静态托管会自动用
// indexDocument(index.html) 返回 SPA 入口，前端路由再接管渲染。
//
// 好处：不改路由模式（URL 仍是干净的 /paper-assistant），
// 也不需要云控制台配置，纯构建产物自洽。
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = dirname(dirname(fileURLToPath(import.meta.url)))
const dist = join(root, 'dist')
const entry = readFileSync(join(dist, 'index.html'), 'utf-8')

// 与 src/router/index.js 中的 routes 保持一致；新增页面时同步加到这里
const routes = ['/love-master', '/super-agent', '/paper-assistant']

for (const route of routes) {
  const dir = join(dist, route.replace(/^\//, ''))
  mkdirSync(dir, { recursive: true })
  writeFileSync(join(dir, 'index.html'), entry, 'utf-8')
  console.log('spa-fallback:', route, '-> index.html')
}
