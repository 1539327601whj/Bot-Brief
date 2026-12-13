#!/usr/bin/env node
/**
 * 构建后静态校验 dist/assets/*.js 是否存在 ES module 静态循环依赖。
 * 目的：彻底拦截手工 manualChunks 将 vendor-antd 与 vendor-react 拆成双向环导致的线上白屏
 * （历史事故：446627b、c28e681 -> Uncaught TypeError: Cannot read properties of undefined (reading 'version')）。
 */
import fs from 'node:fs'
import path from 'node:path'

const assetsDir = path.resolve(process.cwd(), 'dist', 'assets')
if (!fs.existsSync(assetsDir)) {
  console.error(`[check-chunk-cycles] Missing build output directory: ${assetsDir}`)
  process.exit(1)
}

const jsFiles = fs.readdirSync(assetsDir).filter((f) => f.endsWith('.js')).sort()
const fileSet = new Set(jsFiles)

// 匹配 Rollup 压缩后的静态 ESM 导入：import{...}from"./xxx.js" / import*as x from"./xxx.js" / import"./xxx.js"
// 注意排除动态 import("./xxx.js")（带左括号的异步加载不会造成初始化阶段 TDZ/undefined 环）
const staticImportRe = /(?:^|[;}\n])\s*import(?:\s*(?:[^'"()\n]+?\s*from\s*)?)['"]\.\/([^'"]+\.js)['"]/g

/** @type {Map<string, string[]>} */
const graph = new Map()
for (const file of jsFiles) {
  const content = fs.readFileSync(path.join(assetsDir, file), 'utf8')
  const deps = new Set()
  for (const m of content.matchAll(staticImportRe)) {
    const dep = m[1]
    if (fileSet.has(dep) && dep !== file) {
      deps.add(dep)
    }
  }
  graph.set(file, [...deps].sort())
}

const WHITE = 0
const GRAY = 1
const BLACK = 2
const color = new Map(jsFiles.map((f) => [f, WHITE]))
const stack = []
const cycles = []

function dfs(node) {
  color.set(node, GRAY)
  stack.push(node)
  for (const next of graph.get(node) || []) {
    const st = color.get(next)
    if (st === GRAY) {
      const idx = stack.indexOf(next)
      cycles.push([...stack.slice(idx), next])
    } else if (st === WHITE) {
      dfs(next)
    }
  }
  stack.pop()
  color.set(node, BLACK)
}

for (const file of jsFiles) {
  if (color.get(file) === WHITE) {
    dfs(file)
  }
}

if (cycles.length > 0) {
  console.error('[check-chunk-cycles] ERROR: Detected static ES chunk circular dependencies!')
  for (const cycle of cycles) {
    console.error('  Cycle:', cycle.join(' -> '))
  }
  console.error('Do NOT split React / Ant Design / rc-* into separate manualChunks in vite.config.ts.')
  process.exit(1)
}

console.log(`[check-chunk-cycles] OK: checked ${jsFiles.length} JS chunks, 0 static circular dependencies.`)
