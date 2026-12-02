#!/usr/bin/env node
/*
 * 生成「笔顺动画」内置数据（app/src/main/assets/hanzi/*.hzz）。
 *
 * 数据来源：
 *  - 笔画矢量/中线：hanzi-writer-data（Make Me a Hanzi，Arphic Public License）
 *      npm pack hanzi-writer-data && tar -xzf hanzi-writer-data-*.tgz
 *      解包后每字一个 JSON：{ strokes: [svgPath...], medians: [[[x,y]...]...] }
 *  - 笔画名称/顺序：cnchar-order（MIT）
 *      npm pack cnchar-order && tar -xzf cnchar-order-*.tgz
 *      dict.orders[char] 是笔画字母串（如「你」= sfsegsk），strokeTable 给字母→名称。
 *
 * 输出格式：每个字一行，制表符分隔：
 *   char \t N \t path1..pathN \t median1..medianN \t name1,name2,...
 * median 写成 "x,y x,y"；按字形码点低 8 位分 256 个分片（<hex>.hzz，内容是 gzip；
 * 不用 .gz 后缀是因为 AGP 打包时会自动解压 .gz 资源并去掉扩展名）。
 * 客户端按码点定位分片、扫描该字所在行，内存里只保留最近用过的几个字。
 *
 * 用法：
 *   node tools/gen_hanzi_stroke_data.js --hwd <hanzi-writer-data 解包目录> \
 *        --cnchar <cnchar-order/package/cnchar.order.min.js> \
 *        --out app/src/main/assets/hanzi
 */

const fs = require('fs')
const path = require('path')
const zlib = require('zlib')

const args = {}
for (let i = 2; i < process.argv.length; i += 2) {
  const key = process.argv[i].replace(/^--/, '')
  args[key] = process.argv[i + 1]
}
const HWD_DIR = args.hwd
const CNCHAR_JS = args.cnchar
const OUT_DIR = args.out
if (!HWD_DIR || !CNCHAR_JS || !OUT_DIR) {
  console.error('usage: node gen_hanzi_stroke_data.js --hwd <dir> --cnchar <js> --out <dir>')
  process.exit(1)
}

// cnchar-order 是 UMD 包，里面直接带 orders + strokeTable
const cnchar = require(path.resolve(CNCHAR_JS))
const orders = cnchar.dict.orders
const strokeTable = cnchar.dict.strokeTable

/** 歧义笔画 e（横撇/横钩）按「尾巴长度 / 横段长度」区分：钩短、撇长 */
function classifyE(median) {
  if (!median || median.length < 3) return '横撇'
  let imax = 0
  for (let i = 1; i < median.length; i++) {
    if (median[i][0] > median[imax][0]) imax = i
  }
  const pm = median[imax]
  const pe = median[median.length - 1]
  const horiz = Math.max(1, pm[0] - median[0][0])
  const tail = Math.hypot(pe[0] - pm[0], pe[1] - pm[1])
  return tail / horiz < 0.32 ? '横钩' : '横撇'
}

function nameFor(letter, median) {
  const raw = (strokeTable[letter] && strokeTable[letter].name) || letter
  if (raw === '点2') return '点' // cnchar 把「火」的首点记作点2，实际就是点
  if (raw === '横撇|横钩') return classifyE(median)
  return raw
}

const shards = new Map()
let written = 0
let skipped = 0

for (const ch of Object.keys(orders)) {
  const file = path.join(HWD_DIR, ch + '.json')
  if (!fs.existsSync(file)) { skipped++; continue }
  const glyph = JSON.parse(fs.readFileSync(file, 'utf8'))
  const letters = orders[ch]
  if (!Array.isArray(glyph.strokes) || !Array.isArray(glyph.medians)) { skipped++; continue }
  if (glyph.strokes.length !== letters.length || glyph.strokes.length !== glyph.medians.length) {
    skipped++
    continue
  }
  const names = letters.split('').map((l, i) => nameFor(l, glyph.medians[i]))
  const medians = glyph.medians.map(m => m.map(p => `${p[0]},${p[1]}`).join(' '))
  // 防御：字段里不允许出现制表符/换行
  const clean = s => String(s).replace(/[\t\r\n]/g, ' ')
  const line = [
    ch,
    String(glyph.strokes.length),
    ...glyph.strokes.map(clean),
    ...medians.map(clean),
    names.map(clean).join(','),
  ].join('\t')

  const shard = (ch.codePointAt(0) & 0xff).toString(16).padStart(2, '0')
  if (!shards.has(shard)) shards.set(shard, [])
  shards.get(shard).push({ ch, line })
  written++
}

fs.mkdirSync(OUT_DIR, { recursive: true })
for (const [shard, rows] of shards) {
  rows.sort((a, b) => a.ch.codePointAt(0) - b.ch.codePointAt(0))
  const data = rows.map(r => r.line).join('\n') + '\n'
  fs.writeFileSync(path.join(OUT_DIR, shard + '.hzz'), zlib.gzipSync(Buffer.from(data, 'utf8'), { level: 9 }))
}

const totalBytes = [...shards.keys()].reduce((n, s) => n + fs.statSync(path.join(OUT_DIR, s + '.hzz')).size, 0)
console.log(`written ${written} chars -> ${shards.size} shards, ${(totalBytes / 1048576).toFixed(2)} MB gz, skipped ${skipped}`)
