// Pre-installs the impeccable engine binary into the launcher's version-pinned cache
// ($HOME/.impeccable/bin/<version>/impeccable). The launcher downloads it with curl or wget,
// which node:24-slim lacks; node's fetch does the same job here.
// The download is verified against the skill's own engine-checksums.txt, as the launcher does.
//   node impeccable-engine.mjs /root/.dsh/skills/impeccable/scripts
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'

const dir = process.argv[2]
const version = fs.readFileSync(path.join(dir, 'VERSION'), 'utf8').trim().split(/\s/)[0]
const arch = { arm64: 'arm64', x64: 'x64' }[process.arch]
if (!arch) throw new Error(`impeccable has no engine for ${process.arch}`)
const asset = `impeccable-linux-${arch}`
const line = fs.readFileSync(path.join(dir, 'engine-checksums.txt'), 'utf8').split('\n')
  .map((l) => l.trim().split(/\s+/)).find(([v, a]) => v === version && a === asset)
if (!line) throw new Error(`no checksum for ${asset} ${version}`)

const dest = path.join(process.env.IMPECCABLE_HOME || path.join(os.homedir(), '.impeccable'), 'bin', version, 'impeccable')
if (fs.existsSync(dest) && createHash('sha256').update(fs.readFileSync(dest)).digest('hex') === line[2]) {
  console.log(`impeccable engine ${version} already installed`)
  process.exit(0)
}
const res = await fetch(`https://github.com/pbakaus/impeccable/releases/download/engine-v${version}/${asset}`)
if (!res.ok) throw new Error(`download failed: HTTP ${res.status}`)
const data = Buffer.from(await res.arrayBuffer())
const digest = createHash('sha256').update(data).digest('hex')
if (digest !== line[2]) throw new Error(`checksum mismatch for ${asset}: got ${digest}`)
fs.mkdirSync(path.dirname(dest), { recursive: true })
fs.writeFileSync(`${dest}.part`, data, { mode: 0o755 })
fs.renameSync(`${dest}.part`, dest)
console.log(`impeccable engine ${version} installed (${(data.length / 1e6).toFixed(1)} MB)`)
